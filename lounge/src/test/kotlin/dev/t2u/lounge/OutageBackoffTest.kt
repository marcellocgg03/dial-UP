package dev.t2u.lounge

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The wait ladder the RPC reader and the message sends share while the network is down. */
class OutageBackoffTest {
    private var now = 0L

    private fun ladder(
        budgetMs: Long = 120_000,
        waits: List<Long> = listOf(2_000, 4_000, 8_000),
        fallbackMs: Long = 1_000,
        ticksPerMs: Long = 1,
    ) = OutageBackoff(budgetMs, waits, fallbackMs, { now }, ticksPerMs)

    @Test
    fun theWaitsComeInOrderAndTheLastOneRepeats() {
        val backoff = ladder()
        assertEquals(listOf<Long?>(2_000, 4_000, 8_000, 8_000, 8_000), List(5) { backoff.nextWaitMs() })
    }

    @Test
    fun attemptsCountEveryWaitTaken() {
        val backoff = ladder()
        assertEquals(0, backoff.attempts)
        for (n in 1..5) {
            backoff.nextWaitMs()
            assertEquals(n, backoff.attempts)
        }
    }

    @Test
    fun anEmptyListWaitsTheFallback() {
        val backoff = ladder(waits = emptyList(), fallbackMs = 750)
        assertEquals(750L, backoff.nextWaitMs())
        assertEquals(750L, backoff.nextWaitMs())
    }

    @Test
    fun theBudgetIsCountedFromTheFirstFailure() {
        val backoff = ladder(budgetMs = 10_000)
        now = 5_000
        assertEquals(2_000L, backoff.nextWaitMs())
        now = 14_999
        assertEquals(4_000L, backoff.nextWaitMs())
        now = 15_000
        assertNull(backoff.nextWaitMs())
    }

    @Test
    fun oneMillisecondBelowTheBudgetStillWaitsAndTheBudgetItselfDoesNot() {
        val backoff = ladder(budgetMs = 1_000)
        assertEquals(2_000L, backoff.nextWaitMs())
        now = 999
        assertEquals(4_000L, backoff.nextWaitMs())
        now = 1_000
        assertNull(backoff.nextWaitMs())
    }

    @Test
    fun aBudgetOfZeroNeverWaits() {
        val backoff = ladder(budgetMs = 0)
        assertNull(backoff.nextWaitMs())
        assertEquals(0, backoff.attempts)
    }

    @Test
    fun aNanosecondClockIsMeasuredInMilliseconds() {
        val backoff = ladder(budgetMs = 1_000, ticksPerMs = 1_000_000)
        now = 7_000_000_000
        assertEquals(2_000L, backoff.nextWaitMs())
        now = 7_000_000_000 + 999_999_999
        assertEquals(4_000L, backoff.nextWaitMs())
        now = 7_000_000_000 + 1_000_000_000
        assertNull(backoff.nextWaitMs())
    }
}
