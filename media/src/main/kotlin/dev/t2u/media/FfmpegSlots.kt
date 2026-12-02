package dev.t2u.media

import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** The limits on the ffmpeg processes a media server starts for GETs: [maxConcurrent] in all, [maxPerToken] for one stream token. */
internal class FfmpegSlots(val maxConcurrent: Int, val maxPerToken: Int) {
    /** What [take] answers: a [Permit], or the reason there is none. */
    sealed interface Take {
        class Granted(val permit: Permit) : Take

        /** Nothing was taken; [perToken] says the token's own cap was reached, not the global limit. */
        class Busy(val perToken: Boolean) : Take
    }

    /** Permits for ffmpeg processes the server starts for GETs; a GET that finds none left is answered 503 with Retry-After. */
    private val permits = Semaphore(maxConcurrent)
    private val rejected = AtomicLong()
    private val rejectedPerToken = AtomicLong()

    /** Processes running now per token; an entry is removed when its count reaches zero. Guarded by itself. */
    private val tokenSlots = HashMap<String, Int>()

    /** ffmpeg processes the server holds a permit for now (live pipes, range fills, buffered runs). */
    fun inUse(): Int = maxConcurrent - permits.availablePermits()

    /** GETs answered 503 because the server was at a limit (the global one or the per-token one), since the server was created. */
    fun rejectedCount(): Long = rejected.get()

    /** The part of [rejectedCount] that was refused because its own token already had [maxPerToken] processes. */
    fun rejectedPerTokenCount(): Long = rejectedPerToken.get()

    /** How many tokens have a process running now (for tests: the map must not keep finished tokens). */
    fun tokensTracked(): Int = synchronized(tokenSlots) { tokenSlots.size }

    /**
     * One ffmpeg slot: a global permit and a place under [token]'s cap. [Take.Busy], with nothing taken, when either limit is
     * reached; it says which one. Never blocks. It counts nothing: a caller that answers busy calls [refused].
     */
    fun take(token: String): Take = synchronized(tokenSlots) {
        val running = tokenSlots[token] ?: 0
        if (running >= maxPerToken) return Take.Busy(perToken = true)
        if (!permits.tryAcquire()) return Take.Busy(perToken = false)
        tokenSlots[token] = running + 1
        Take.Granted(Permit(token))
    }

    /** A busy answer was sent: counts it, and counts it as per-token when the token's own cap was the reason. */
    fun refused(perToken: Boolean) {
        rejected.incrementAndGet()
        if (perToken) rejectedPerToken.incrementAndGet()
    }

    /** One taken slot; [release] gives it back once, whoever calls it first (the early hand-back or the final cleanup). */
    inner class Permit(private val token: String) {
        private val held = AtomicBoolean(true)

        fun release() {
            if (!held.getAndSet(false)) return
            synchronized(tokenSlots) {
                val left = (tokenSlots[token] ?: 1) - 1
                if (left <= 0) tokenSlots.remove(token) else tokenSlots[token] = left
            }
            permits.release()
        }
    }
}
