package dev.t2u.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
     * cancelled request kills it. One deadline, set when the fill has its part file, covers every attempt's input (a
     * resolve) and every restart. Nothing wraps the whole call in a timeout: the promote step must not be cut in the middle.
     * An attempt whose [PipeAttempt.fillable] is false (a download of the whole track) is skipped.
     * [setRecovering] is told true while the fill runs, since nothing is sent until it ends; the caller ends it.
     * The cache also limits how many part files exist at once, so a fill may be refused outright.
     *
     * Only formats whose file output is byte-identical to their pipe output may be filled ([COLD_FILL_FORMATS]);
     * the offset the speaker holds indexes the pipe bytes. The adts equality is measured with ffmpeg 4.4.2 only;
     * the phone's ffmpeg 7.1.1 is checked in the device retest by comparing a fill's total with a plain GET.
     */
    internal suspend fun coldFill(req: PipeRequest, cache: PipeRangeCache, setRecovering: (Boolean) -> Unit): CachedStream? {
        // no permit: no fill; the live path that follows then answers 503
        val permit = (ffmpegSlots.take(req.token) as? FfmpegSlots.Take.Granted)?.permit ?: return null
        try {
            return coldFillHoldingSlot(req, cache, setRecovering)
        } finally {
            permit.release()
        }
    }

    private suspend fun coldFillHoldingSlot(req: PipeRequest, cache: PipeRangeCache, setRecovering: (Boolean) -> Unit): CachedStream? {
        val token = req.token
        val out = req.out
        val part = openPart(cache) ?: return null
        setRecovering(true)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pipeRanges.coldFillTimeoutMs)
        try {
            for (attempt in req.attempts) {
                // the attempt's feed token goes once its process has been killed and waited for (the inner finally), or at once
                // when it never started one; not before: ffmpeg reconnects to the feed inside one process
                try {
                    if (!attempt.fillable()) continue // the live path that follows runs it
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    val opened = (if (remainingMs > 0) withTimeoutOrNull(remainingMs) { attempt.openInput() } else null)
                        ?: return overBudget(out)
                    val input = when (opened) {
                        is InputResult.Ready -> opened.args
                        is InputResult.Failed -> continue // the live path that follows a failed fill records the failure
                    }
                    if (!currentCoroutineContext().isActive) return null
                    withContext(Dispatchers.IO) { runCatching { part.writeBytes(ByteArray(0)) } } // a retry starts from an empty file
                    val proc = try {
                        req.launcher.startOwned(listOf("-y") + stopOnError(input + req.tail + part.absolutePath))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IOException) {
                        return null // ffmpeg cannot be started: the live path that follows records it (ffmpegStartFailure) and answers
                    }
                    try {
                        while (true) {
                            val exited = withContext(Dispatchers.IO) { proc.waitFor(FILL_POLL_MS, TimeUnit.MILLISECONDS) }
                            if (exited) break
                            if (part.length() > pipeRanges.maxBytesPerToken) {
                                cache.markOversize(token)
                                out.note = "range fill passed the size cap"
                                return null
                            }
                            if (System.nanoTime() > deadline) return overBudget(out)
                        }
                        if (proc.exitValue() != 0 || part.length() == 0L) continue
                        if (part.length() > pipeRanges.maxBytesPerToken) {
                            cache.markOversize(token)
                            return null
                        }
                    } finally {
                        killAndWait(proc)
                    }
                    return withContext(Dispatchers.IO) { cache.promote(token, part) }
                } finally {
                    attempt.release()
                }
            }
            return null
        } finally {
            // always: after a promote the slot and the file are gone already and this does nothing, and a cancel that stops
            // the call before the promote runs, or discards its result, must not leave the part behind
            withContext(NonCancellable + Dispatchers.IO) { cache.discard(part) }
        }
    }

    /**
     * A new part file, or null when the cache refuses one. `withContext` discards its result when the caller is cancelled as
     * it resumes, so the block leaves the file in a holder (as [startOwned] does for a process) and a cancel frees it here.
     */
    private suspend fun openPart(cache: PipeRangeCache): File? {
        val holder = AtomicReference<File?>()
        var made = false
        try {
            withContext(Dispatchers.IO) { holder.set(cache.newPartFile()) }
            made = true
        } finally {
            if (!made) holder.get()?.let { cache.discard(it) }
        }
        return holder.get()
    }

    /** The fill gave up at its deadline: the note says so, and the live path answers. */
    private fun overBudget(out: Outcome): CachedStream? {
        out.note = "range fill passed the ${pipeRanges.coldFillTimeoutMs} ms budget"
        return null
    }

    companion object {
        private const val FILL_POLL_MS = 50L
    }
}
