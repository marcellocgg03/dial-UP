// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

// A cast that stays paused for the time the setting names is ended through the receiver; anything but a pause cancels the watch.

import dev.t2u.lounge.Video
import dev.t2u.upnp.FakeRenderer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val A = "AAAAAAAAAAA"
private const val THIRTY_MIN = 30 * 60_000L

internal class IdleDisconnectTest {
    private fun withFake(block: suspend (FakeRenderer) -> Unit) {
        val fake = FakeRenderer()
        fake.start()
        try {
            runBlocking { block(fake) }
        } finally {
            fake.close()
        }
    }

    /** The wait of the watch, held until a test lets it out; [waits] are the times it was asked to wait. */
    private class Gate {
        val waits = CopyOnWriteArrayList<Long>()
        @Volatile var open = CompletableDeferred<Unit>()

        suspend fun pause(ms: Long) {
            waits.add(ms)
            open.await()
        }
    }

    @Test
    @DisplayName("a cast paused for the set time is ended through the receiver")
    fun aPausedCastIsEnded() = withFake { fake ->
        val g = Gate()
        RendererHarness(fake, pause = g::pause, idleDisconnectMs = { THIRTY_MIN }).use { h ->
            val r = h.renderer
            r.init()
            assertTrue(r.play(Video(A), 0.0))
            assertTrue(r.pause())
            waitUntil { g.waits.isNotEmpty() }
            assertEquals(listOf(THIRTY_MIN), g.waits)
            assertTrue(h.receiver.endedCasts.isEmpty(), "ended before the time was up")

            g.open.complete(Unit)
            waitUntil { h.receiver.endedCasts.isNotEmpty() }
            assertEquals(listOf("paused for 30 min"), h.receiver.endedCasts.toList())
        }
    }

    @Test
    @DisplayName("with the setting off nothing is watched")
    fun offWatchesNothing() = withFake { fake ->
        val g = Gate()
        RendererHarness(fake, pause = g::pause).use { h ->
            val r = h.renderer
            r.init()
            assertTrue(r.play(Video(A), 0.0))
            assertTrue(r.pause())
            kotlinx.coroutines.delay(300)
            assertTrue(g.waits.isEmpty())
            assertTrue(h.receiver.endedCasts.isEmpty())
        }
    }

    @Test
    @DisplayName("a resume before the time is up cancels the watch")
    fun resumeCancelsTheWatch() = withFake { fake ->
        val g = Gate()
        RendererHarness(fake, pause = g::pause, idleDisconnectMs = { THIRTY_MIN }).use { h ->
            val r = h.renderer
            r.init()
            assertTrue(r.play(Video(A), 0.0))
            assertTrue(r.pause())
            waitUntil { g.waits.isNotEmpty() }

            assertTrue(r.resume())
            g.open.complete(Unit)
            kotlinx.coroutines.delay(300)
            assertTrue(h.receiver.endedCasts.isEmpty(), "a playing cast was ended")
        }
    }

    @Test
    @DisplayName("a stop before the time is up cancels the watch")
    fun stopCancelsTheWatch() = withFake { fake ->
        val g = Gate()
        RendererHarness(fake, pause = g::pause, idleDisconnectMs = { THIRTY_MIN }).use { h ->
            val r = h.renderer
            r.init()
            assertTrue(r.play(Video(A), 0.0))
            assertTrue(r.pause())
            waitUntil { g.waits.isNotEmpty() }

            assertTrue(r.stop())
            g.open.complete(Unit)
            kotlinx.coroutines.delay(300)
            assertTrue(h.receiver.endedCasts.isEmpty(), "a stopped cast was ended")
        }
    }

    @Test
    @DisplayName("a pause that starts again after a resume gets a fresh watch")
    fun aSecondPauseStartsANewWatch() = withFake { fake ->
        val g = Gate()
        RendererHarness(fake, pause = g::pause, idleDisconnectMs = { THIRTY_MIN }).use { h ->
            val r = h.renderer
            r.init()
            assertTrue(r.play(Video(A), 0.0))
            assertTrue(r.pause())
            waitUntil { g.waits.size == 1 }
            assertTrue(r.resume())
            assertTrue(r.pause())
            waitUntil { g.waits.size == 2 }
            assertEquals(listOf(THIRTY_MIN, THIRTY_MIN), g.waits.toList())
        }
    }

    @Test
    @DisplayName("an endCast that ends nothing does not leave the cast paused for good")
    fun aNoOpEndCastStillResets() = withFake { fake ->
        val g = Gate()
        RendererHarness(fake, pause = g::pause, idleDisconnectMs = { THIRTY_MIN }).use { h ->
            val r = h.renderer
            r.init()
            assertTrue(r.play(Video(A), 0.0))
            assertTrue(r.pause())
            waitUntil { g.waits.isNotEmpty() }

            // the harness receiver only records the call, like a receiver that returned without ending anything
            g.open.complete(Unit)
            waitUntil { h.receiver.endedCasts.isNotEmpty() }
            waitUntil { r.status != dev.t2u.lounge.PlayerStatus.PAUSED }
        }
    }

    @Test
    @DisplayName("a speaker that stops playing without a pause the cast saw is still ended after the idle time")
    fun aSpeakerThatNeverPlaysAgainIsEnded() = withFake { fake ->
        val g = Gate()
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        RendererHarness(fake, clock = now::get, pause = g::pause, idleDisconnectMs = { THIRTY_MIN }).use { h ->
            val r = h.renderer
            r.init()
            assertTrue(r.play(Video(A), 0.0))
            waitUntil { fake.state.transport == "PLAYING" }

            // the speaker names a state that is not a pause, so the status stays PLAYING and no watch starts
            fake.state.transport = "TRANSITIONING"
            kotlinx.coroutines.delay(300)
            assertTrue(h.receiver.endedCasts.isEmpty(), "ended before the time was up")

            now.addAndGet(THIRTY_MIN + 1)
            waitUntil { h.receiver.endedCasts.isNotEmpty() }
            assertEquals(listOf("paused for 30 min"), h.receiver.endedCasts.toList())
        }
    }

    @Test
    @DisplayName("a speaker that plays again before the idle time starts the count over")
    fun aSpeakerThatPlaysAgainIsNotEnded() = withFake { fake ->
        val g = Gate()
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        RendererHarness(fake, clock = now::get, pause = g::pause, idleDisconnectMs = { THIRTY_MIN }).use { h ->
            val r = h.renderer
            r.init()
            assertTrue(r.play(Video(A), 0.0))
            waitUntil { fake.state.transport == "PLAYING" }

            fake.state.transport = "TRANSITIONING"
            kotlinx.coroutines.delay(300)
            now.addAndGet(THIRTY_MIN - 1_000)
            fake.state.transport = "PLAYING"
            kotlinx.coroutines.delay(300)
            fake.state.transport = "TRANSITIONING"
            kotlinx.coroutines.delay(300)
            now.addAndGet(THIRTY_MIN - 1_000)
            kotlinx.coroutines.delay(300)
            assertTrue(h.receiver.endedCasts.isEmpty(), "a speaker that had played again was ended")
        }
    }

    @Test
    @DisplayName("the pause watch and the not-playing rule firing together end the cast once")
    fun bothRulesEndTheCastOnce() = withFake { fake ->
        val g = Gate()
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        RendererHarness(fake, clock = now::get, pause = g::pause, idleDisconnectMs = { THIRTY_MIN }).use { h ->
            val r = h.renderer
            r.init()
            assertTrue(r.play(Video(A), 0.0))
            assertTrue(r.pause())
            waitUntil { g.waits.isNotEmpty() }
            kotlinx.coroutines.delay(300) // a poll has read the paused speaker

            // the watch fires first and is slow to end the cast; then the clock passes the time for the poll's rule too
            h.receiver.endGate = CompletableDeferred()
            g.open.complete(Unit)
            waitUntil { h.receiver.endedCasts.isNotEmpty() }
            now.addAndGet(THIRTY_MIN + 1)
            kotlinx.coroutines.delay(500)
            assertEquals(1, h.receiver.endedCasts.size, "the cast was ended twice")
            h.receiver.endGate?.complete(Unit)
        }
    }

    @Test
    @DisplayName("a paused cast kept through an address change is not ended on the strength of reads from before the outage")
    fun aPausedCastAcrossAnOutageIsNotEndedAtOnce() = withFake { fake ->
        val g = Gate()
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        RendererHarness(fake, clock = now::get, pause = g::pause, idleDisconnectMs = { THIRTY_MIN }).use { h ->
            val r = h.renderer
            r.init()
            assertTrue(r.play(Video(A), 0.0))
            assertTrue(r.pause())
            waitUntil { g.waits.isNotEmpty() }
            kotlinx.coroutines.delay(300) // a poll has read the paused speaker: the count has started

            r.onNetworkLost()
            now.addAndGet(THIRTY_MIN + 1) // the outage outlasts the idle time
            r.onNetworkChanged("127.0.0.2")
            kotlinx.coroutines.delay(800)
            assertTrue(h.receiver.endedCasts.isEmpty(), "ended on the strength of reads from before the outage")
        }
    }
}
