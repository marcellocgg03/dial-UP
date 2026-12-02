package dev.t2u.lounge

/**
 * The last state emitted to the senders: the position the sender's bar was given, when, and the status it showed
 * (LOADING while buffering). [clockMs] is read at call time, so a test or the renderer can move the clock.
 */
internal class SenderPositionLedger(private val clockMs: () -> Long) {
    private class Told(val position: Double, val atMs: Long, val status: PlayerStatus)

    @Volatile
    private var told: Told? = null

    /** Notes that [position] was told to the senders now, showing [status]. */
    fun record(position: Double, status: PlayerStatus) {
        told = Told(position, clockMs(), status)
    }

    /**
     * Where the sender's seekbar should be now: the position of the last state emitted plus the time elapsed since, while
     * that state was PLAYING. Null before the first state.
     */
    fun position(): Double? {
        val t = told ?: return null
        if (t.status != PlayerStatus.PLAYING) return t.position
        return t.position + (clockMs() - t.atMs) / 1000.0
    }
}
