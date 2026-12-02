package dev.t2u.lounge

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the sender's bar should show now, from the last state told and the clock. */
class SenderPositionLedgerTest {
    private var now = 1_000L
    private val ledger = SenderPositionLedger { now }

    @Test
    fun thereIsNoPositionBeforeTheFirstState() {
        assertNull(ledger.position())
    }

    @Test
    fun aPlayingStateCountsOnWithTheClock() {
        ledger.record(12.0, PlayerStatus.PLAYING)
        now = 3_500L
        assertEquals(14.5, ledger.position())
    }

    @Test
    fun aPausedStateStaysWhereItWasTold() {
        ledger.record(12.0, PlayerStatus.PAUSED)
        now = 60_000L
        assertEquals(12.0, ledger.position())
    }

    @Test
    fun aLoadingStateStaysWhereItWasTold() {
        ledger.record(12.0, PlayerStatus.LOADING)
        now = 60_000L
        assertEquals(12.0, ledger.position())
    }

    @Test
    fun aNewerStateReplacesTheOlderOne() {
        ledger.record(12.0, PlayerStatus.PLAYING)
        now = 2_000L
        ledger.record(40.0, PlayerStatus.PAUSED)
        now = 9_000L
        assertEquals(40.0, ledger.position())
    }
}
