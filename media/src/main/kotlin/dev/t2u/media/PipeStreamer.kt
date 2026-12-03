package dev.t2u.media

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpVersion
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.utils.io.ByteWriteChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The pipe tokens of [MediaServer]: the ffmpeg command per format, the attempt ladder, the live answer, the ranged answer
 * from the cache and the busy answer. [ColdFill] and [BufferedPipe] are its two special paths. The server hands in its own
 * [feedUrl] and [serveFile], so the bound host and port and the file pin stay the server's.
 */
internal class PipeStreamer(
    private val launcher: PipeLauncher?,
    private val bufferDir: File?,
    private val resolver: VideoResolver?,
    private val files: FileBuilder?,
    pipeRanges: PipeRangeConfig,
    private val rangeCache: PipeRangeCache?,
    private val feedRelay: FeedRelay?,
    private val feedTokens: FeedTokens,
    private val ffmpegLogLevel: String,
    private val ffmpegUrlPolicy: FfmpegUrlPolicy,
    private val mp3Bitrate: String,
    private val pipeStallTimeoutMs: Long,
    private val maxConcurrentFfmpeg: Int,
    private val maxFfmpegPerToken: Int,
    private val ffmpegSlots: FfmpegSlots,
    private val feedUrl: (String) -> String,
    private val serveFile: suspend (ApplicationCall, StreamEntry, File, Boolean, Outcome, String) -> Unit,
) {
    private val coldFill = ColdFill(ffmpegSlots, pipeRanges)
    private val buffered = BufferedPipe(serveFile)

    private suspend fun serveFile(call: ApplicationCall, entry: StreamEntry, file: File, head: Boolean, out: Outcome, pipeMode: String) =
        serveFile.invoke(call, entry, file, head, out, pipeMode)

    /** Output side of the ffmpeg command per format (mediaServer.js lines 123-124); null for non-pipe formats. */
    internal fun outputArgs(format: String): List<String>? = when (format) {
        "adts" -> listOf("-c:a", "copy", "-f", "adts")
        "mp3" -> listOf("-c:a", "libmp3lame", "-b:a", mp3Bitrate, "-f", "mp3")
        else -> null
    }

    /**
     * The ladder of mediaServer.js `#pipe`: a [StreamSource.PipeSource] has one attempt. A [StreamSource.VideoPipe]
     * first reads through this server's feed relay when one exists, then YouTube's URL and, when that fails, drops
     * the cached resolve and reads a fresh extraction, and, when a [FileBuilder] is configured, finally lets yt-dlp
     * download the track and feeds ffmpeg the local file. A source that is already downloaded (or downloading)
     * goes first, so YouTube is not asked.
     */
    private fun attemptsFor(src: StreamSource): List<PipeAttempt>? = when (src) {
        is StreamSource.PipeSource -> listOf(PipeAttempt("stream", input = { src.inputArgs }))
        is StreamSource.VideoPipe -> resolver?.let { r ->
            val id = src.entry.videoId
            val startAt = src.entry.startAt
            val attempts = mutableListOf<PipeAttempt>()
            if (feedRelay != null) {
                // the tokens this request's input() made; the ladder, the cold fill and the buffered path each call release()
                val made = CopyOnWriteArrayList<String>()
                attempts += PipeAttempt(
                    "the feed",
                    input = {
                        val token = feedTokens.register(id)
                        made += token
                        feedInputArgs(feedUrl(token), startAt, ffmpegLogLevel)
                    },
                    release = {
                        made.forEach { feedTokens.release(it) }
                        made.clear()
                    },
                )
            }
            attempts += listOf(
                PipeAttempt("YouTube URL", input = { urlInputArgs(r.resolve(id), startAt, ffmpegLogLevel, ffmpegUrlPolicy) }),
                PipeAttempt(
                    "a fresh extraction",
                    input = {
                        r.invalidate(id)
                        urlInputArgs(r.resolve(id), startAt, ffmpegLogLevel, ffmpegUrlPolicy)
                    },
                ),
            )
            files?.let { f ->
                attempts += PipeAttempt(
                    "the yt-dlp download",
                    input = { fileInputArgs(f.sourceFile(id).path, startAt, ffmpegLogLevel) },
                    // a download takes minutes: inside the bounded cold fill only a source that is there already may be used
                    fillable = { f.hasFinishedSource(id) },
                )
                // Node moves the last attempt to the front when the source is there already.
                if (f.hasSource(id)) attempts.add(0, attempts.removeAt(attempts.lastIndex))
            }
            attempts
        }
        is StreamSource.FileSource, is StreamSource.DirectProxy -> null
    }

    suspend fun serve(
        call: ApplicationCall,
        entry: StreamEntry,
        src: StreamSource,
        head: Boolean,
        out: Outcome,
        token: String,
    ) {
        out.pipeMode = "chunked"
        if (head) {
            respondPipeHead(call, entry, out)
            return
        }
        val l = launcher
        val tail = outputArgs(entry.format)
        val attempts = attemptsFor(src)
        if (l == null || tail == null || attempts == null) {
            out.status = 501
            out.note = when {
                l == null -> "no ffmpeg launcher"
                tail == null -> "format ${entry.format} is not a pipe format"
                else -> "no resolver for video tokens"
            }
            call.respond(HttpStatusCode.NotImplemented)
            return
        }
        val req = PipeRequest(call, entry, token, out, attempts, l, tail)
        val onRecovering = (src as? StreamSource.VideoPipe)?.entry?.onRecovering
        // HTTP/1.0 clients cannot parse chunked framing and Ktor CIO answers them chunked:
        // give them a complete, length-delimited body instead.
        val dir = bufferDir
        if (call.request.httpVersion == "HTTP/1.0" && dir != null) {
            // The permit is for ffmpeg: serveBuffered hands it back as soon as the process is done, before the file is sent,
            // so a slow client reading the finished file does not hold one.
            val permit = when (val taken = ffmpegSlots.take(token)) {
                is FfmpegSlots.Take.Granted -> taken.permit
                is FfmpegSlots.Take.Busy -> return respondBusy(call, out, taken.perToken)
            }
            try {
                buffered.serveBuffered(req, dir, permit, onRecovering)
            } finally {
                permit.release()
            }
            return
        }
        // one signal for the rest of the request: the cold fill turns it on, the live path's first byte or the end turns it off
        val setRecovering = recoveringSignal(onRecovering)
        try {
            val cache = if (src is StreamSource.VideoPipe) rangeCache else null
            if (cache != null && serveFromRangeCache(req, cache, setRecovering)) return
            val permit = when (val taken = ffmpegSlots.take(token)) {
                is FfmpegSlots.Take.Granted -> taken.permit
                is FfmpegSlots.Take.Busy -> return respondBusy(call, out, taken.perToken)
            }
            try {
                serveLive(req, cache, setRecovering)
            } finally {
                permit.release()
            }
        } finally {
            setRecovering(false)
        }
    }

    /** A limit is reached (every permit, or the token's own): 503 with Retry-After, nothing started. */
    private suspend fun respondBusy(call: ApplicationCall, out: Outcome, perToken: Boolean) {
        ffmpegSlots.refused(perToken)
        out.status = 503
        out.busy = true
        out.note = if (perToken) {
            "too many ffmpeg processes for this stream ($maxFfmpegPerToken)"
        } else {
            "too many ffmpeg processes ($maxConcurrentFfmpeg)"
        }
        call.response.header(HttpHeaders.RetryAfter, RETRY_AFTER_SECONDS.toString())
        call.respond(HttpStatusCode.ServiceUnavailable)
    }

    /** Headers only, no process and no resolve (a HEAD must never start ffmpeg). */
    private suspend fun respondPipeHead(call: ApplicationCall, entry: StreamEntry, out: Outcome) {
        val type = ContentType.parse(entry.mime)
        dlnaHeaders(call, entry)
        // No length is known, so the answer is chunked, and CIO writes the terminator (0 CRLF CRLF) after the headers
        // even though a HEAD answer has no body. On a kept-alive connection a client reads those bytes as the start
        // of its next response (JDK client: Invalid status line "0"). CIO cannot send this answer without
        // them (NoContent adds Content-Length: 0, which would say the track is empty; Transfer-Encoding is an
        // engine-only header), so the answer ends its connection and the client opens a new one for its GET.
        call.response.header(HttpHeaders.Connection, "close")
        out.status = 200
        call.respond(
            object : OutgoingContent.WriteChannelContent() {
                override val status: HttpStatusCode = HttpStatusCode.OK
                override val contentType: ContentType = type

                override suspend fun writeTo(channel: ByteWriteChannel) {}
            },
        )
    }

    /**
     * A ranged GET on a video token whose first run completed is answered from that run's bytes, before anything is
     * resolved or launched; a token with no finished run may get one bounded fill. A header parseRange rejects falls
     * through to the live path. True when the call was answered.
     */
    private suspend fun serveFromRangeCache(req: PipeRequest, cache: PipeRangeCache, setRecovering: (Boolean) -> Unit): Boolean {
        val call = req.call
        val entry = req.entry
        val token = req.token
        val out = req.out
        val rangeHeader = call.request.headers[HttpHeaders.Range] ?: return false
        val cached = cache.lookup(token)
        if (cached != null && cached.file.exists() && parseRange(rangeHeader, cached.size) != null) {
            out.note = "range $rangeHeader of ${cached.size} bytes from the first run"
            serveFile(call, entry, cached.file, head = false, out, "cached-range")
            return true
        }
        // No finished run for this token (the speaker hung up the first fetch, or this request overtook it).
        // A resume-type Range is worth one bounded fill into a temp file: then 206 with the true total.
        if (cached == null && isResumeRange(rangeHeader) && entry.format in COLD_FILL_FORMATS && !cache.isOversize(token)) {
            val filled = coldFill.coldFill(req, cache, setRecovering)
            if (filled != null) {
                setRecovering(false)
                out.note = "range $rangeHeader of ${filled.size} bytes from a bounded fill"
                serveFile(call, entry, filled.file, head = false, out, "range-fill")
                return true
            }
        }
        return false
    }

    /** The attempt ladder for a live GET: the first attempt that produces a byte answers; 502 with every failure otherwise. */
    private suspend fun serveLive(req: PipeRequest, cache: PipeRangeCache?, setRecovering: (Boolean) -> Unit) {
        val pipeTee = PipeTee(req.launcher, pipeStallTimeoutMs, minOf(5_000L, pipeStallTimeoutMs / 4).coerceAtLeast(10L))
        val failures = mutableListOf<String>()
        runLadder(req, cache, pipeTee, failures, setRecovering)
    }

    private suspend fun runLadder(
        req: PipeRequest,
        cache: PipeRangeCache?,
        pipeTee: PipeTee,
        failures: MutableList<String>,
        setRecovering: (Boolean) -> Unit,
    ) {
        for ((index, attempt) in req.attempts.withIndex()) {
            // An earlier attempt failed and this one has to produce the stream: the speaker is only waiting.
            if (index > 0) setRecovering(true)
            // serve has killed and waited for its process when it returns; an attempt whose input failed has none: either way
            // the attempt's feed token is not needed any more (a reconnect of the same process happens inside serve)
            try {
                val input = when (val opened = attempt.openInput()) {
                    is InputResult.Ready -> opened.args
                    is InputResult.Failed -> {
                        failures += req.failure(attempt.name, opened.message)
                        continue
                    }
                }
                // Hung up while we resolved: an ffmpeg started now would block on a pipe nobody reads (mediaServer.js).
                // Measured with Ktor CIO 3.6.0: the call's coroutine stays active when the peer closes before the first
                // response byte, so this only catches cancellation (engine stop). A hang-up during the lookup is caught by
                // the first write below, which fails and kills ffmpeg within a flush (MediaServerLadderTest).
                if (!currentCoroutineContext().isActive) return
                val failure = pipeTee.serve(
                    req.call, req.entry, req.out, cache, req.token, input + req.tail + "pipe:1", onFirstByte = { setRecovering(false) },
                ) ?: return
                failures += req.failure(attempt.name, failure)
            } finally {
                attempt.release()
            }
        }
        respondLadderFailed(req.call, req.out, failures)
    }

    companion object {
        private const val RETRY_AFTER_SECONDS = 5

        /** Formats a cold token may be filled for: their file output equals their pipe output (see [ColdFill.coldFill]). mp3's does not. */
        private val COLD_FILL_FORMATS = setOf("adts")
    }
}


/**
 * Tells the renderer that the wait for the first byte is the server's work (a recovering ladder, or a buffered run),
 * not a speaker that cannot play. Only changes are reported; the caller ends with false.
 */
internal fun recoveringSignal(onRecovering: ((Boolean) -> Unit)?): (Boolean) -> Unit {
    var recovering = false
    return { on ->
        if (recovering != on) {
            recovering = on
            runCatching { onRecovering?.invoke(on) }
        }
    }
}

/** Every attempt of a ladder failed: 502 with each failure, and whether YouTube refused all of them. */
internal suspend fun respondLadderFailed(call: ApplicationCall, out: Outcome, failures: List<String>) {
    out.status = 502
    out.note = failures.joinToString(" | ").ifEmpty { "ffmpeg produced no output" }
    // Every way of reading the stream was refused by YouTube: another output format would read the same refused source.
    out.upstreamRefused = failures.isNotEmpty() && failures.all(::isUpstreamRefusal)
    call.respond(HttpStatusCode.BadGateway)
}
