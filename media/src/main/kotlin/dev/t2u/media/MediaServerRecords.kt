package dev.t2u.media

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import java.util.concurrent.CopyOnWriteArrayList

/** What one request did, filled in as the response is produced and reported in `finally`. */
internal class Outcome {
    var status: Int = 0
    var bytes: Long = 0
    var pipeMode: String? = null
    var label: String? = null
    var note: String? = null

    /** True when the answer was the server's own busy limit (503 with Retry-After), not a failure to produce the stream. */
    var busy: Boolean = false

    /** True when every attempt of the ladder failed because YouTube refused the stream (a 403 or 410), so no other format can work. */
    var upstreamRefused: Boolean = false

    /** The upstream calls of this request, for the log (the direct proxy and the feed relay fill it). */
    val upstream = CopyOnWriteArrayList<UpstreamTiming>()
}

/**
 * One way of getting ffmpeg its input: [input] is evaluated when the attempt starts (it may resolve or throw).
 * [release] hands back what [input] made (a feed token) and is called once the attempt is over: its ffmpeg process has been
 * killed and waited for, or it never started one. It must be safe to call after an [input] that failed, and twice.
 * [fillable] is false when the attempt may not run inside a bounded cold fill (a download of the whole track).
 */
internal class PipeAttempt(
    val name: String,
    val input: suspend () -> List<String>,
    val release: () -> Unit = {},
    val fillable: () -> Boolean = { true },
)

/** One pipe request as the ladders see it: the call, what it asks for, how to start ffmpeg, and the attempts to try in order. */
internal class PipeRequest(
    val call: ApplicationCall,
    val entry: StreamEntry,
    val token: String,
    val out: Outcome,
    val attempts: List<PipeAttempt>,
    val launcher: PipeLauncher,
    val tail: List<String>,
) {
    /** An attempt's failure as one line; it starts with the attempt's name when there is more than one attempt. */
    fun failure(name: String, detail: String): String = failureLine(name, detail, attempts.size > 1)
}

/** What reading an attempt's input gave: the ffmpeg input args, or the text of why it failed. */
internal sealed interface InputResult {
    class Ready(val args: List<String>) : InputResult

    class Failed(val message: String) : InputResult
}

/**
 * Reads the attempt's input. A failure other than cancellation comes back as [InputResult.Failed]; cancellation goes on.
 * It records nothing and never calls [PipeAttempt.release]: each ladder keeps its own policy for both.
 */
internal suspend fun PipeAttempt.openInput(): InputResult = try {
    InputResult.Ready(input())
} catch (e: Exception) {
    e.rethrowIfCancellation()
    InputResult.Failed(e.message ?: e.javaClass.simpleName)
}

private const val MAX_NOTE = 400

private val UPSTREAM_REFUSAL = Regex("""(Server returned|HTTP Error) (403|410)\b""")

/** Does an attempt's failure line say that YouTube refused or expired the stream (ffmpeg "Server returned 403", yt-dlp "HTTP Error 403")? */
internal fun isUpstreamRefusal(line: String): Boolean = UPSTREAM_REFUSAL.containsMatchIn(line)

/** An attempt's failure as one line for [MediaRequest.note]; URLs are cut to their host. */
internal fun failureLine(name: String, detail: String, prefixed: Boolean): String {
    val text = redactUrls(detail).take(MAX_NOTE)
    return if (prefixed) "$name: $text" else text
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
