package dev.t2u.media

/**
 * Waits while [stillWaiting] holds, polling every [pollMs]. Fails at the wait itself when [deadlineNs] (a System.nanoTime
 * value) passes first, so a slow machine shows up here and not as a mismatch in a later assertion.
 */
internal fun awaitWhile(deadlineNs: Long, pollMs: Long = 10, stillWaiting: () -> Boolean) {
    while (stillWaiting()) {
        if (System.nanoTime() >= deadlineNs) throw AssertionError("timed out: the condition still held at the deadline")
        Thread.sleep(pollMs)
    }
}
