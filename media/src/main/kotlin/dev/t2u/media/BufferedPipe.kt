package dev.t2u.media

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The HTTP/1.0 pipe path: ffmpeg runs to completion into a temp file, which is then served like a file entry. */
internal class BufferedPipe(
    private val serveFile: suspend (ApplicationCall, StreamEntry, File, Boolean, Outcome, String) -> Unit,
) {
    private suspend fun serveFile(call: ApplicationCall, entry: StreamEntry, file: File, head: Boolean, out: Outcome, pipeMode: String) =
        serveFile.invoke(call, entry, file, head, out, pipeMode)

    /** HTTP/1.0 path: run ffmpeg to completion into a temp file, serve it like a file entry, delete it. */
    internal suspend fun serveBuffered(
        req: PipeRequest,
        dir: File,
        permit: FfmpegSlots.Permit,
        onRecovering: ((Boolean) -> Unit)?,
    ) {
        val call = req.call
        val entry = req.entry
        val out = req.out
        val l = req.launcher
        val tmp = withContext(Dispatchers.IO) {
            dir.mkdirs()
            File.createTempFile("pipe-", "." + extensionOf(entry.format), dir)
        }
        val failures = mutableListOf<String>()
        val setRecovering = recoveringSignal(onRecovering)
        try {
            // Nothing reaches the speaker before ffmpeg has finished, also when the first attempt works.
            setRecovering(true)
            for (attempt in req.attempts) {
                var proc: Process? = null
                try {
                    val input = when (val opened = attempt.openInput()) {
                        is InputResult.Ready -> opened.args
                        is InputResult.Failed -> {
                            failures += req.failure(attempt.name, opened.message)
                            continue
                        }
                    }
                    if (!currentCoroutineContext().isActive) return
                    val p = try {
                        l.startOwned(listOf("-y") + input + req.tail + tmp.absolutePath)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IOException) {
                        failures += req.failure(attempt.name, ffmpegStartFailure(e))
                        continue
                    }
                    proc = p
                    // runInterruptible: a stop or a cancel interrupts the wait, so the finally below runs now
                    // instead of after BUFFER_TIMEOUT_SEC
                    val done = runInterruptible(Dispatchers.IO) { p.waitFor(BUFFER_TIMEOUT_SEC, TimeUnit.SECONDS) }
                    if (!done) {
                        killAndWait(p)
                        failures += req.failure(attempt.name, "ffmpeg did not finish within $BUFFER_TIMEOUT_SEC s")
                        continue
                    }
                    val code = p.exitValue()
                    if (code != 0 || tmp.length() == 0L) {
                        val err = withContext(Dispatchers.IO) { l.stderrTail(p) }
                        failures += req.failure(attempt.name, "ffmpeg exit $code: $err".trim())
                        continue
                    }
                } finally {
                    // the feed token goes with the process, never before: ffmpeg reconnects to the feed inside one process
                    proc?.let { killAndWait(it) }
                    attempt.release()
                }
                permit.release()
                setRecovering(false)
                serveFile(call, entry, tmp, head = false, out, "buffered")
                return
            }
            out.pipeMode = "buffered"
            respondLadderFailed(call, out, failures)
        } finally {
            setRecovering(false)
            withContext(NonCancellable + Dispatchers.IO) { tmp.delete() }
        }
    }

    companion object {
        private const val BUFFER_TIMEOUT_SEC = 180L
    }
}
