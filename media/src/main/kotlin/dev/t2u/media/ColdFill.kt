package dev.t2u.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The bounded range fill of a cold video token: one ffmpeg run into a part file, registered in the range cache. */
internal class ColdFill(
    private val ffmpegSlots: FfmpegSlots,
    private val pipeRanges: PipeRangeConfig,
) {
    /**
     * Runs the attempt ladder once with ffmpeg writing straight into a part file and registers the result, or
     * returns null so the caller falls back to the live path (which then produces the usual 200 or 502). Bounded
     * three ways (a cold fill must not exhaust disk, time or part files): the file may not pass the per-token cap
     * (the token is then remembered as too big), the whole fill may not pass [PipeRangeConfig.coldFillTimeoutMs], and a
     * cancelled request kills it.
     * The cache also limits how many part files exist at once, so a fill may be refused outright.
     *
     * Only formats whose file output is byte-identical to their pipe output may be filled ([COLD_FILL_FORMATS]);
     * the offset the speaker holds indexes the pipe bytes. The adts equality is measured with ffmpeg 4.4.2 only;
     * the phone's ffmpeg 7.1.1 is checked in the device retest by comparing a fill's total with a plain GET.
     */
    internal suspend fun coldFill(req: PipeRequest, cache: PipeRangeCache): CachedStream? {
        // no permit: no fill; the live path that follows then answers 503
        val permit = (ffmpegSlots.take(req.token) as? FfmpegSlots.Take.Granted)?.permit ?: return null
        try {
            return coldFillHoldingSlot(req, cache)
        } finally {
            permit.release()
        }
    }

    private suspend fun coldFillHoldingSlot(req: PipeRequest, cache: PipeRangeCache): CachedStream? {
        val token = req.token
        val out = req.out
        val part = withContext(Dispatchers.IO) { cache.newPartFile() } ?: return null
        var handedOver = false
        try {
            for (attempt in req.attempts) {
                // the attempt's feed token goes once its process has been killed and waited for (the inner finally), or at once
                // when it never started one; not before: ffmpeg reconnects to the feed inside one process
                try {
                    val input = when (val opened = attempt.openInput()) {
                        is InputResult.Ready -> opened.args
                        is InputResult.Failed -> continue // the live path that follows a failed fill records the failure
                    }
                    if (!currentCoroutineContext().isActive) return null
                    withContext(Dispatchers.IO) { runCatching { part.writeBytes(ByteArray(0)) } } // a retry starts from an empty file
                    val proc = try {
                        req.launcher.startOwned(listOf("-y") + input + req.tail + part.absolutePath)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IOException) {
                        return null // ffmpeg cannot be started: the live path that follows records it (ffmpegStartFailure) and answers
                    }
                    try {
                        // Known and deferred to Phase 19 (see TODO.md): media WR-01, this time budget does not cover the attempt
                        // inputs and the restarts of the ladder.
                        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pipeRanges.coldFillTimeoutMs)
                        while (true) {
                            val exited = withContext(Dispatchers.IO) { proc.waitFor(FILL_POLL_MS, TimeUnit.MILLISECONDS) }
                            if (exited) break
                            if (part.length() > pipeRanges.maxBytesPerToken) {
                                cache.markOversize(token)
                                out.note = "range fill passed the size cap"
                                return null
                            }
                            if (System.nanoTime() > deadline) {
                                out.note = "range fill passed the ${pipeRanges.coldFillTimeoutMs} ms budget"
                                return null
                            }
                        }
                        if (proc.exitValue() != 0 || part.length() == 0L) continue
                        if (part.length() > pipeRanges.maxBytesPerToken) {
                            cache.markOversize(token)
                            return null
                        }
                    } finally {
                        killAndWait(proc)
                    }
                    // Known and deferred to Phase 19 (see TODO.md): media WR-03, a run whose input broke off can be registered
                    // here as complete. It is the same known issue as above.
                    handedOver = true
                    return withContext(Dispatchers.IO) { cache.promote(token, part) }
                } finally {
                    attempt.release()
                }
            }
            return null
        } finally {
            if (!handedOver) withContext(NonCancellable + Dispatchers.IO) { cache.discard(part) }
        }
    }

    companion object {
        private const val FILL_POLL_MS = 50L
    }
}
