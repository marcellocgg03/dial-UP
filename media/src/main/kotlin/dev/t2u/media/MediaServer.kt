package dev.t2u.media

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.httpMethod
import io.ktor.server.request.httpVersion
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Token media server, a port of reference/tube2upnp/src/mediaServer.js.
 *
 * Only `GET` and `HEAD` on `/stream/<32 lowercase hex>.<ext>` for a registered token are served; every other
 * path, method or token answers 404 (Node parity, and there is no route that takes a URL or a path, which
 * keeps the server from becoming an open proxy). Body lengths are set only through the
 * OutgoingContent content length: a Content-Length header written by hand is duplicated by Ktor CIO.
 *
 * [mp3Bitrate] and [ffmpegLogLevel] are the `mp3Bitrate` and `ffmpegLogLevel` config switches: the caller
 * passes values that already passed `Config.validate`, so only a whitelisted name or a `NNNk` shape reaches ffmpeg.
 *
 * [bufferDir] is where HTTP/1.0 clients get ffmpeg output buffered first (they cannot parse chunked framing).
 *
 * Ranged GETs on video pipe tokens: the first response is always the live chunked stream, with no
 * length and no Accept-Ranges. While it streams, the bytes are also kept in a bounded file under
 * `bufferDir/range-cache` ([PipeRangeCache], limits in [pipeRanges]); once the run has ended cleanly, a `Range`
 * request on that token is answered 206 with the true total from those bytes, without a new ffmpeg run. A
 * resume-type Range on an adts token with no finished run (the speaker hung up the first fetch, or the request
 * overtook it) gets one bounded ffmpeg fill into a temp file instead ([coldFill]); mp3 is not filled, because its
 * file output differs from its pipe output, but its warm cache is served as usual. Anything the caps or the time
 * budget refuse falls back to today's live 200 from byte 0. Files are removed when their token is evicted, on
 * [stop] and on [start]. Node's `#pipe` ignores Range; this is a Kotlin-only addition (PARITY.md Adaptation 11).
 */
class MediaServer(
    host: String,
    private val port: Int,
    private val launcher: PipeLauncher?,
    private val onRequest: (MediaRequest) -> Unit,
    private val bufferDir: File? = null,
    private val resolver: VideoResolver? = null,
    private val pipeRanges: PipeRangeConfig = PipeRangeConfig(),
    private val upstream: UpstreamFetcher? = null,
    private val files: FileBuilder? = null,
    private val prepareTimeoutMs: Long = 120_000,
    private val mp3Bitrate: String = MP3_BITRATE,
    private val ffmpegLogLevel: String = "error",
    /** Which resolved URLs ffmpeg may read; the default is the direct proxy's googlevideo rule. */
    private val ffmpegUrlPolicy: FfmpegUrlPolicy = FfmpegUrlPolicy.GOOGLEVIDEO,
    /** The most ffmpeg processes the server runs at once for GETs. */
    private val maxConcurrentFfmpeg: Int = MAX_CONCURRENT_FFMPEG,
    /** The most ffmpeg processes the server runs at once for one stream token. */
    private val maxFfmpegPerToken: Int = MAX_FFMPEG_PER_TOKEN,
    /** How long a live pipe may wait on ffmpeg for bytes, after the first, before it is killed and the answer ends. */
    private val pipeStallTimeoutMs: Long = STALL_TIMEOUT_MS,
    private val feedRefreshMarginMs: Long = FeedRelay.REFRESH_MARGIN_MS,
    private val feedCutMarginMs: Long = FeedRelay.CUT_MARGIN_MS,
) : MediaRegistrar {
    /** The address the engine listens on now; [rebindHost] replaces it. */
    @Volatile private var host: String = host

    @Volatile private var server: EmbeddedServer<*, *>? = null

    /** Set by [stop], cleared by [startSuspending]: an engine that finishes binding after a stop is stopped, never published. */
    @Volatile private var stopped = false

    /** Held only for the check-and-publish of an engine and the take-and-clear of [server]; never across a Ktor start or stop. */
    private val publishLock = Any()

    /** True while an engine is bound and accepting; false before [start], after [stop] and after a [rebindHost] whose bind failed. */
    @Volatile private var listening = false

    @Volatile private var boundPort: Int = port
    private val tokens = LinkedHashMap<String, StreamEntry>()
    private val random = SecureRandom()

    /** Token to the release of the cache pin a file token holds from registration. Each release is one-shot. */
    private val tokenPins = ConcurrentHashMap<String, () -> Unit>()

    private val ffmpegSlots = FfmpegSlots(maxConcurrentFfmpeg, maxFfmpegPerToken)

    /** ffmpeg processes the server holds a permit for now (live pipes, range fills, buffered runs). */
    fun ffmpegInUse(): Int = ffmpegSlots.inUse()

    /** GETs answered 503 because the server was at a limit (the global one or the per-token one), since the server was created. */
    fun ffmpegRejectedCount(): Long = ffmpegSlots.rejectedCount()

    /** The part of [ffmpegRejectedCount] that was refused because its own token already had [MAX_FFMPEG_PER_TOKEN] processes. */
    fun ffmpegRejectedPerTokenCount(): Long = ffmpegSlots.rejectedPerTokenCount()

    /** How many tokens have a process running now (for tests: the map must not keep finished tokens). */
    fun ffmpegTokensTracked(): Int = ffmpegSlots.tokensTracked()

    private val directRelay = DirectRelay(resolver, upstream)

    /** The source ffmpeg reads for a video pipe: this server, which asks YouTube per request (see [FeedRelay]). Null without a resolver and fetcher. */
    private val feedRelay: FeedRelay? =
        if (resolver != null && upstream != null) FeedRelay(resolver, upstream, refreshMarginMs = feedRefreshMarginMs, cutMarginMs = feedCutMarginMs) else null

    /**
     * Feed token to video ID; a token is secret and made for one ffmpeg attempt. A token stays until its attempt's ffmpeg
     * has ended ([PipeAttempt.release]); only tokens never fetched are evicted by age (see [FeedTokens]).
     */
    private val feedTokens = FeedTokens(MAX_FEEDS, random)
    private val byteRanges = ByteRangeResponder()

    /** Finished runs of video pipe tokens, for ranged GETs; null when disabled or without a [bufferDir]. */
    private val rangeCache: PipeRangeCache? =
        if (pipeRanges.enabled && bufferDir != null) PipeRangeCache(File(bufferDir, "range-cache"), pipeRanges) else null

    private val pipes = PipeStreamer(
        launcher, bufferDir, resolver, files, pipeRanges, rangeCache, feedRelay, feedTokens, ffmpegLogLevel, ffmpegUrlPolicy,
        mp3Bitrate, pipeStallTimeoutMs, maxConcurrentFfmpeg, maxFfmpegPerToken, ffmpegSlots,
        feedUrl = ::feedUrl,
        serveFile = { call, entry, file, head, out, pipeMode -> serveFile(call, entry, file, head, out, pipeMode) },
    )

    /** Test seam: runs in [startEngine] after the new engine is bound and before it is published, where a [stop] can race. */
    internal var afterEngineStarted: suspend () -> Unit = {}

    suspend fun startSuspending() {
        check(server == null) { "already started" }
        synchronized(publishLock) { stopped = false }
        rangeCache?.clear() // files of an earlier run are never reused
        files?.start() // keeps the finished files of an earlier run, drops half-written ones
        startEngine(host, port)
    }

    /**
     * Blocking form of [startSuspending], for tests and callers that are not in a coroutine. Production calls
     * [startSuspending]: a blocking start inside a coroutine would hold its dispatcher thread through the bind.
     */
    fun start() {
        runBlocking { startSuspending() }
    }

    /**
     * Binds and starts the engine for [startSuspending] and [rebindHostSuspending]. A busy address throws [BindException] to the caller:
     * Ktor CIO binds inside its accept job, where a failure is uncaught and ends the process, so the address
     * is probed first (reuseAddress, as for the real bind: a restart must not hit EADDRINUSE from TIME_WAIT) and the
     * engine gets a supervisor that records a failure that slips past the probe. A failed call leaves [server] untouched.
     */
    private suspend fun startEngine(bindHost: String, bindPort: Int) {
        if (bindPort != 0) requireBindable(bindHost, bindPort)
        val asyncFailure = AtomicReference<Throwable?>(null)
        val handler = CoroutineExceptionHandler { _, e -> asyncFailure.compareAndSet(null, e) }
        val s = embeddedServer(CIO, serverConfig {
            parentCoroutineContext = SupervisorJob() + handler
            module { configure(this) }
        }) {
            reuseAddress = true
            connectors.add(
                EngineConnectorBuilder().apply {
                    host = bindHost
                    port = bindPort
                },
            )
        }
        try {
            s.start(wait = false)
            boundPort = s.engine.resolvedConnectors().first().port
        } catch (e: Throwable) {
            runCatching { s.stop(0, 0) }
            val cause = asyncFailure.get() ?: e
            throw cause as? BindException
                ?: BindException("media server cannot bind $bindHost:$bindPort: ${cause.message}").also { it.initCause(cause) }
        }
        afterEngineStarted()
        val published = synchronized(publishLock) {
            if (stopped) {
                false
            } else {
                server = s
                listening = true
                true
            }
        }
        if (!published) {
            runCatching { s.stop(0, 200) }
            throw IllegalStateException("media server stopped while binding")
        }
    }

    private fun requireBindable(bindHost: String, bindPort: Int) {
        ServerSocket().use { probe ->
            probe.reuseAddress = true
            try {
                probe.bind(InetSocketAddress(bindHost, bindPort))
            } catch (e: BindException) {
                throw BindException("media port $bindHost:$bindPort is busy: ${e.message}").also { it.initCause(e) }
            }
        }
    }

    /**
     * Moves the listener to [newHost] on the port it already has. Only the HTTP engine is restarted:
     * the registered tokens, the pins on cached files, the range cache and the file builder are kept, so a stream URL a
     * speaker was given before the move still answers after it. [stop] is never used to rebind, because it clears the range
     * cache, releases every pin and closes the file builder, which would 404 the track that is playing. A bind failure
     * propagates and leaves the server not listening ([isListening] is false, [isRunning] stays true, so the call can be repeated).
     */
    suspend fun rebindHostSuspending(newHost: String) {
        check(server != null) { "not started" }
        val keepPort = boundPort
        listening = false
        // [server] keeps pointing at the stopped engine until the new one is up, so a failed bind can be retried
        server?.stop(200, 1000)
        host = newHost
        startEngine(newHost, keepPort)
    }

    /** Blocking form of [rebindHostSuspending], for tests and callers that are not in a coroutine; production calls the suspend form. */
    fun rebindHost(newHost: String) {
        runBlocking { rebindHostSuspending(newHost) }
    }

    fun stop() {
        val engine = synchronized(publishLock) {
            stopped = true
            listening = false
            server.also { server = null }
        }
        engine?.stop(200, 1000)
        rangeCache?.clear()
        feedRelay?.close()
        releaseAllTokenPins()
        files?.close()
    }

    /**
     * Only says the server object was started and not stopped. After a failed [rebindHostSuspending] it stays true;
     * [isListening] is the truth about the socket.
     */
    fun isRunning(): Boolean = server != null

    /** True while the socket is bound and accepting. A housekeeping pass rebinds a running server that is not listening. */
    fun isListening(): Boolean = listening

    /** Node `clearCache`: deletes every cached built and source file and returns how many went. */
    fun clearCache(): Int = files?.clear() ?: 0

    /** Node `cacheInfo`: the number and size of cached files and the cap; null without a file builder. */
    fun cacheInfo(): CacheInfo? = files?.info()

    /** How many file builds and source downloads run now; 0 without a file builder. The yt-dlp updater counts them as busy. */
    fun activeBuilds(): Int = files?.activeCount() ?: 0

    fun resolvedPort(): Int = boundPort

    fun tokenCount(): Int = synchronized(tokens) { tokens.size }

    /** What the range cache holds now (zeros when range answering is off or there is no buffer directory). */
    fun rangeCacheStats(): PipeRangeStats = rangeCache?.stats() ?: PipeRangeStats(0, 0)

    /**
     * Registers [entry] and returns the path to hand to a renderer: `/stream/<token>.<ext>`. The token is 16
     * bytes from SecureRandom as 32 lowercase hex characters; at most [MAX_TOKENS] stay registered, the
     * oldest is evicted first (Node MAX_TOKENS).
     */
    fun register(entry: StreamEntry, ext: String = extensionOf(entry.format)): String {
        val raw = ByteArray(16).also(random::nextBytes)
        val token = raw.joinToString("") { "%02x".format(it) }
        val evicted = ArrayList<String>()
        synchronized(tokens) {
            tokens[token] = entry
            while (tokens.size > MAX_TOKENS) {
                val oldest = tokens.keys.first()
                tokens.remove(oldest)
                evicted += oldest
            }
        }
        evicted.forEach {
            rangeCache?.drop(it) // a token that left the table takes its cached bytes with it
            dropReadAhead(it, forget = true)
            releaseTokenPin(it) // and its file may be evicted from the cache again
        }
        return "/stream/$token.$ext"
    }

    /** Drops what is held in memory for the token of [path] and lets the cache evict its file; see [MediaRegistrar.release]. */
    override fun release(path: String) {
        val token = TOKEN_PATH.matchEntire(path.substringBefore('?'))?.groupValues?.get(1) ?: return
        dropReadAhead(token, forget = false)
        releaseTokenPin(token)
    }

    private fun releaseTokenPin(token: String) {
        tokenPins.remove(token)?.invoke()
    }

    private fun releaseAllTokenPins() {
        for (token in tokenPins.keys.toList()) releaseTokenPin(token)
    }

    /** The bytes held for read-ahead now, windows being fetched included (never more than [READ_AHEAD_TOTAL_BYTES]). */
    internal fun readAheadHeldBytes(): Long = directRelay.heldBytes()

    private fun dropReadAhead(token: String, forget: Boolean) = directRelay.dropReadAhead(token, forget)

    override fun cachedFormats(videoId: String): List<String> =
        runCatching { files?.cachedFormats(videoId) }.getOrNull().orEmpty()

    override suspend fun prepare(entry: VideoEntry) {
        if (entry.format !in FILE_FORMATS) return
        val builder = files ?: throw IllegalStateException("no file builder: format ${entry.format} cannot be prepared")
        // The total build time is bounded apart from the speaker's start clock. Giving up only
        // stops waiting: the builder's shared job lives in its own scope, so a later prepare joins it.
        val done = withTimeoutOrNull(prepareTimeoutMs) { builder.ensure(entry.videoId, entry.format, entry.startAt) }
        if (done == null) {
            throw IllegalStateException("preparing ${entry.format} took longer than ${prepareTimeoutMs / 1000} s")
        }
    }

    override suspend fun prepareAndRegister(entry: VideoEntry): String {
        if (entry.format in FILE_FORMATS && files == null) {
            prepare(entry)
        }
        val path = registerVideo(entry)
        try {
            prepare(entry)
            return path
        } catch (e: Throwable) {
            release(path)
            throw e
        }
    }

    override fun registerVideo(entry: VideoEntry): String {
        requireVideoId(entry.videoId)
        if (entry.format == "direct") return registerDirect(entry)
        // Without a FileBuilder the file formats are not served at all: that stays the pipe-format refusal below.
        if (entry.format in FILE_FORMATS && files != null) return registerFile(entry)
        require(pipes.outputArgs(entry.format) != null) { "format ${entry.format} is not a pipe format (adts or mp3)" }
        require(entry.startAt >= 0) { "startAt must not be negative" }
        val mime = FORMATS.getValue(entry.format).mime ?: throw IllegalArgumentException("format ${entry.format} has no fixed MIME")
        return register(StreamEntry(StreamSource.VideoPipe(entry), entry.format, mime, entry.videoId))
    }

    /**
     * A file format: [prepare] normally built the file already, but a missing file does not fail the registration:
     * the token is registered with a rebuild path and the first request builds it. The token pins the file's name in the
     * cache until [release], token eviction or [stop], so the playing and the prefetched file are never evicted.
     */
    private fun registerFile(entry: VideoEntry): String {
        require(entry.startAt >= 0) { "startAt must not be negative" }
        check(files != null) { "no file builder: format ${entry.format} cannot be served" }
        val builder: FileBuilder = files
        val file = builder.fileFor(entry.videoId, entry.format, entry.startAt)
            ?: builder.pathFor(entry.videoId, entry.format, entry.startAt)
        val mime = FORMATS.getValue(entry.format).mime ?: throw IllegalArgumentException("format ${entry.format} has no fixed MIME")
        val unpin = files.pin(file) // by name: a file that does not exist yet is pinned too
        val rebuild: suspend () -> File = { builder.ensure(entry.videoId, entry.format, entry.startAt) }
        val path = try {
            register(StreamEntry(StreamSource.FileSource(file, rebuild), entry.format, mime, entry.videoId))
        } catch (e: Throwable) {
            unpin()
            throw e
        }
        val token = TOKEN_PATH.matchEntire(path)?.groupValues?.get(1)
        if (token != null) {
            tokenPins[token] = { builder.discardWhenUnused(file); unpin() }
        } else {
            unpin()
        }
        return path
    }

    private fun registerDirect(entry: VideoEntry): String {
        require(entry.startAt >= 0) { "startAt must not be negative" }
        val ext = entry.ext
        require(ext != null && DIRECT_EXT.matches(ext)) { "direct needs the source extension" }
        val mime = entry.sourceMime?.trim()?.lowercase()
        require(mime != null && DIRECT_MIME.matches(mime)) { "direct needs the source MIME type" }
        return register(StreamEntry(StreamSource.DirectProxy(entry), "direct", mime, entry.videoId), ext)
    }

    /** Installs the handler into [app]; used by [start] and available to testApplication tests. */
    fun configure(app: Application) {
        app.intercept(ApplicationCallPipeline.Call) { handle(call) }
    }

    private suspend fun handle(call: ApplicationCall) {
        val out = Outcome()
        try {
            val uri = call.request.uri
            val method = call.request.httpMethod
            val feed = FEED_PATH.matchEntire(uri)
            if (feed != null) {
                serveFeed(call, feed.groupValues[1], method, out)
                return
            }
            val match = TOKEN_PATH.matchEntire(uri)
            val token = match?.groupValues?.get(1).orEmpty()
            val entry = match?.let { synchronized(tokens) { tokens[token] } }
            if (entry == null || (method != HttpMethod.Get && method != HttpMethod.Head)) {
                out.status = 404
                call.respond(HttpStatusCode.NotFound)
                return
            }
            out.label = entry.label
            val head = method == HttpMethod.Head
            when (val src = entry.source) {
                is StreamSource.FileSource -> serveFile(call, entry, src.file, head, out, "file", src.rebuild)
                is StreamSource.PipeSource -> pipes.serve(call, entry, src, head, out, token)
                is StreamSource.VideoPipe -> {
                    if (!head) runCatching { src.entry.onRequest?.invoke() }
                    val release = files?.sourcePin(src.entry.videoId)
                    try {
                        pipes.serve(call, entry, src, head, out, token)
                    } finally {
                        if (files?.hasSource(src.entry.videoId) == true) files.discardSourceWhenUnused(src.entry.videoId)
                        release?.invoke()
                    }
                }
                is StreamSource.DirectProxy -> {
                    if (!head) runCatching { src.entry.onRequest?.invoke() }
                    directRelay.serveDirect(call, entry, src, head, out, token)
                }
            }
            if (!head) {
                val src = entry.source
                val video = (src as? StreamSource.VideoPipe)?.entry ?: (src as? StreamSource.DirectProxy)?.entry
                video?.let { v -> runCatching { v.onResponseEnd?.invoke(out.bytes) } }
            }
            if (!head && out.status in 500..599) {
                val src = entry.source
                val video = (src as? StreamSource.VideoPipe)?.entry ?: (src as? StreamSource.DirectProxy)?.entry
                // our own busy answer is not a failure of the format: the renderer must not step down a format for it
                video?.let { v ->
                    runCatching {
                        if (out.busy) {
                            v.onBusy?.invoke()
                        } else {
                            if (out.upstreamRefused) v.onUpstreamRefused?.invoke()
                            v.onFailure?.invoke()
                        }
                    }
                }
            }
        } finally {
            report(call, out)
        }
    }

    /** A GET or HEAD of an ffmpeg feed: only from this phone, only for a token this server made. */
    private suspend fun serveFeed(call: ApplicationCall, token: String, method: HttpMethod, out: Outcome) {
        val relay = feedRelay
        val id = feedTokens.lookup(token)
        val remote = call.request.local.remoteAddress
        val own = remote == "127.0.0.1" || remote == "::1" || remote == host
        if (relay == null || id == null || !own || (method != HttpMethod.Get && method != HttpMethod.Head)) {
            out.status = 404
            call.respond(HttpStatusCode.NotFound)
            return
        }
        out.label = "feed"
        relay.serve(call, id, method == HttpMethod.Head, out)
    }

    /** The URL ffmpeg reads for [token]: this server's own address and the secret token. */
    private fun feedUrl(token: String): String {
        val h = host.takeIf { it != "0.0.0.0" && it != "::" && it.isNotBlank() } ?: "127.0.0.1"
        val shown = if (':' in h) "[$h]" else h
        return "http://$shown:$boundPort/feed/$token"
    }

    private fun report(call: ApplicationCall, out: Outcome) {
        try {
            val req = call.request
            val origin = req.local
            onRequest(
                MediaRequest(
                    method = req.httpMethod.value,
                    uri = req.uri,
                    httpVersion = req.httpVersion,
                    remoteHost = origin.remoteAddress,
                    remotePort = origin.remotePort,
                    range = req.headers[HttpHeaders.Range],
                    userAgent = req.headers[HttpHeaders.UserAgent],
                    status = out.status,
                    bytes = out.bytes,
                    pipeMode = out.pipeMode,
                    label = out.label,
                    note = out.note,
                    upstream = out.upstream.takeIf { it.isNotEmpty() }?.joinToString("; "),
                ),
            )
        } catch (_: Throwable) {
            // reporting must never break request handling
        }
    }

    // ------------------------------------------------------------------------------------ file

    private suspend fun serveFile(
        call: ApplicationCall,
        entry: StreamEntry,
        file: File,
        head: Boolean,
        out: Outcome,
        pipeMode: String,
        rebuild: (suspend () -> File)? = null,
    ) {
        // Pinned while the response is written, so eviction and clearCache skip it (Node `#serveFile` pin).
        // Only files in the builder's directory are pinned; a HEAD answer releases at once. A rebuilt file has the same
        // name as the vanished one, so this pin covers it too.
        val unpin = files?.pin(file)
        try {
            respondFile(call, entry, file, head, out, pipeMode, rebuild)
        } finally {
            unpin?.invoke()
        }
    }

    private suspend fun respondFile(
        call: ApplicationCall,
        entry: StreamEntry,
        original: File,
        head: Boolean,
        out: Outcome,
        pipeMode: String,
        rebuild: (suspend () -> File)?,
    ) {
        out.pipeMode = pipeMode
        var file = original
        if (!file.exists()) {
            if (rebuild == null) {
                // Registered, then gone, and nothing to build it with: a plain 404, never an empty 200.
                out.status = 404
                out.note = "file vanished"
                call.respond(HttpStatusCode.NotFound)
                return
            }
            // Evicted or reclaimed by Android since registration. Build it again (downloading the source again if
            // that is gone too) and serve it; the sender sees nothing. A failure answers 502 with a fixed note: no
            // exception text, which could carry a URL. FileBuilder coalesces per key and the wait is bounded.
            val rebuilt = try {
                withTimeoutOrNull(prepareTimeoutMs) { rebuild() }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                null
            }
            if (rebuilt == null || !rebuilt.exists()) {
                out.status = 502
                out.note = "rebuild failed"
                call.respond(HttpStatusCode.BadGateway)
                return
            }
            file = rebuilt
            out.note = "rebuilt"
        }
        byteRanges.respond(call, entry, file, head, out)
    }

    companion object {
        const val MAX_TOKENS = 256

        /**
         * Default for [MediaServer]'s maxConcurrentFfmpeg: a bound that normal use cannot reach but a runaway can. One cast holds
         * up to 3 permits at its peak (FfmpegCapacityTest): the playing track's live GET, the next track's GET opened early for
         * gapless, and, while another sender takes the speaker over, the old stream's GET, which stays open until the speaker
         * drops it. The bridge is sized for 8 speakers casting at once, so 8 x 3 = 24. A host that hammers one token, or clients
         * that never read, still reach it and are answered 503 with Retry-After.
         */
        const val MAX_CONCURRENT_FFMPEG = 24

        /**
         * Default for [MediaServer]'s maxFfmpegPerToken. One speaker's normal pattern on one token, from the Lamp's recorded
         * sessions and MediaServerCapacityTest: a probe GET that is still open, the real GET, and a Range GET whose cold fill
         * runs beside them (the fill and the live path of one request never overlap: the fill hands its slot back first), so
         * 3; a reconnect that arrives before the server has noticed the old connection is gone makes 4. Anything beyond that is
         * a host hammering one token, answered 503 with Retry-After while other tokens are served as usual.
         */
        const val MAX_FFMPEG_PER_TOKEN = 4
        private const val MP3_BITRATE = "192k"
        private val DIRECT_EXT = Regex("[a-z0-9]{1,5}")
        private val DIRECT_MIME = Regex("[a-z0-9][a-z0-9.+-]*/[a-z0-9][a-z0-9.+-]*")
        private val TOKEN_PATH = Regex("^/stream/([0-9a-f]{32})\\.\\w+$")
        private val FEED_PATH = Regex("^/feed/([0-9a-f]{32})$")
        private const val MAX_FEEDS = 64
    }
}
