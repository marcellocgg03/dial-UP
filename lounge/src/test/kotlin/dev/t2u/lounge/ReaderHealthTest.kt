package dev.t2u.lounge

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** The death accounting of the RPC reader: when a dying reader is reopened, handed to a token refresh, or given up. */
class ReaderHealthTest {
    private val health = ReaderHealth()
    private var startingCalls = 0

    private fun quickDeath(starting: Boolean = false): ReaderVerdict =
        health.afterStream(died = true, livedMs = MIN_STREAM_MS - 1) {
            startingCalls++
            starting
        }

    private fun longDeath() = health.afterStream(died = true, livedMs = MIN_STREAM_MS) { false }

    private fun cleanEnd(livedMs: Long) = health.afterStream(died = false, livedMs = livedMs) { false }

    @Test
    fun twoQuickDeathsReopenAndTheThirdRefreshesAndResetsTheCount() {
        assertEquals(ReaderVerdict.REOPEN, quickDeath())
        assertEquals(ReaderVerdict.REOPEN, quickDeath())
        assertEquals(ReaderVerdict.REFRESH, quickDeath())
        assertEquals(ReaderVerdict.REOPEN, quickDeath())
        assertEquals(ReaderVerdict.REOPEN, quickDeath())
        assertEquals(ReaderVerdict.GIVE_UP, quickDeath())
    }

    @Test
    fun theCapAfterTheRefreshGivesUpAndKeepsGivingUp() {
        repeat(3) { quickDeath() }
        repeat(2) { assertEquals(ReaderVerdict.REOPEN, quickDeath()) }
        assertEquals(ReaderVerdict.GIVE_UP, quickDeath())
        assertEquals(ReaderVerdict.GIVE_UP, quickDeath())
    }

    @Test
    fun theCapWhileStartingGivesUpWithoutRefreshing() {
        assertEquals(ReaderVerdict.REOPEN, quickDeath(starting = true))
        assertEquals(ReaderVerdict.REOPEN, quickDeath(starting = true))
        assertEquals(ReaderVerdict.GIVE_UP_STARTING, quickDeath(starting = true))
    }

    @Test
    fun startingIsAskedOnlyAtTheCapAndBeforeTheRefreshedFlag() {
        repeat(2) { quickDeath() }
        assertEquals(0, startingCalls)
        repeat(3) { quickDeath() }
        assertEquals(ReaderVerdict.GIVE_UP_STARTING, quickDeath(starting = true))
    }

    @Test
    fun aDeathOfAStreamThatLivedLongEnoughReopensAndResetsTheCountAndTheFlag() {
        repeat(2) { quickDeath() }
        assertEquals(ReaderVerdict.REOPEN, longDeath())
        repeat(2) { assertEquals(ReaderVerdict.REOPEN, quickDeath()) }
        assertEquals(ReaderVerdict.REFRESH, quickDeath())
        assertEquals(ReaderVerdict.REOPEN, longDeath())
        repeat(2) { assertEquals(ReaderVerdict.REOPEN, quickDeath()) }
        assertEquals(ReaderVerdict.REFRESH, quickDeath())
    }

    @Test
    fun aStreamThatEndedWithoutADeathReopensAndResetsTheCountAndTheFlag() {
        repeat(2) { quickDeath() }
        assertEquals(ReaderVerdict.REOPEN, cleanEnd(MIN_STREAM_MS - 1))
        repeat(2) { assertEquals(ReaderVerdict.REOPEN, quickDeath()) }
        assertEquals(ReaderVerdict.REFRESH, quickDeath())
        assertEquals(ReaderVerdict.REOPEN, cleanEnd(5_000))
        repeat(2) { assertEquals(ReaderVerdict.REOPEN, quickDeath()) }
        assertEquals(ReaderVerdict.REFRESH, quickDeath())
    }
}
