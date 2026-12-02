package dev.t2u.lounge

// The wait ladder for a network outage, shared by the RPC reader and the message sends.

/**
 * Hands out the waits between retries while the network is down: the waits in [waitsMs] in order with the last one
 * repeating, or [emptyFallbackMs] for an empty list. The first call fixes the start; once [budgetMs] have passed since then
 * [nextWaitMs] returns null and the caller gives up. A budget of 0 turns the tolerance off: the first call returns null
 * (PARITY 47 and 78). The clock counts [ticksPerMs] ticks to the millisecond, so the reader keeps its nanosecond clock and
 * the sender its millisecond one, and the budget edge does not move for either.
 */
internal class OutageBackoff(
    private val budgetMs: Long,
    private val waitsMs: List<Long>,
    private val emptyFallbackMs: Long,
    private val clock: () -> Long,
    private val ticksPerMs: Long = 1,
) {
    private var startedAt = 0L

    /** How many waits have been handed out. */
    var attempts = 0
        private set

    /** The next wait, or null once the budget is used up. */
    fun nextWaitMs(): Long? {
        val now = clock()
        if (attempts == 0) startedAt = now
        if ((now - startedAt) / ticksPerMs >= budgetMs) return null
        val wait = waitsMs.getOrNull(attempts) ?: waitsMs.lastOrNull() ?: emptyFallbackMs
        attempts++
        return wait
    }
}
