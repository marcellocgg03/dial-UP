// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

import dev.t2u.lounge.Video
import dev.t2u.upnp.FakeRenderer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val VIDEO = "dQw4w9WgXcQ"
private const val OTHER_SOURCE = "http://192.168.1.50/other.mp3"

/** What each way of ending a cast does to the speaker and to the card, with the clear setting off and on. */
class EndReasonTest {
    private fun cast(clearSetting: Boolean, block: suspend (FakeRenderer, RendererHarness) -> Unit) {
        val fake = FakeRenderer()
        fake.start()
        try {
            val harness = RendererHarness(
                fake,
                config = { Config(dataDir = it, pollIntervalMs = 50, startTimeoutMs = 2000, prefetch = false, clearOnCastEnd = clearSetting) },
            )
            harness.use { h ->
                runBlocking<Unit> {
                    h.renderer.init()
                    assertTrue(h.renderer.play(Video(VIDEO)))
                    block(fake, h)
                }
            }
        } finally {
            fake.close()
        }
    }

    @Test
    @DisplayName("a disconnect with the setting off keeps the track on the speaker and on the card")
    fun disconnectKeepsTheCard() = cast(clearSetting = false) { fake, h ->
        h.renderer.reset()

        assertNotNull(h.renderer.nowPlaying)
        assertTrue(fake.state.currentUri.contains("/stream/"), fake.state.currentUri)
    }

    @Test
    @DisplayName("the card Stop after a disconnect empties the speaker and the card, whatever the setting")
    fun cardStopOnAKeptTrack() = cast(clearSetting = false) { fake, h ->
        h.renderer.reset()

        h.renderer.perform(SpeakerAction.STOP)

        assertNull(h.renderer.nowPlaying)
        assertEquals("", fake.state.currentUri)
    }

    @Test
    @DisplayName("the card Stop empties a kept card when the speaker has moved to another source, and leaves the source")
    fun cardStopOnAnotherSource() = cast(clearSetting = false) { fake, h ->
        h.renderer.reset()
        fake.state.currentUri = OTHER_SOURCE

        h.renderer.perform(SpeakerAction.STOP)

        assertNull(h.renderer.nowPlaying)
        assertEquals(OTHER_SOURCE, fake.state.currentUri)
    }

    @Test
    @DisplayName("a cast ended for a lost sender empties the speaker and the card, even with the setting off")
    fun lostSenderClears() = cast(clearSetting = false) { fake, h ->
        h.renderer.reset(abandoned = true)

        assertNull(h.renderer.nowPlaying)
        assertEquals("", fake.state.currentUri)
    }

    @Test
    @DisplayName("a disconnect with no sender session stops the cast, and the clear setting decides what the speaker keeps")
    fun disconnectFromTheNotification() {
        for (clear in listOf(false, true)) {
            cast(clearSetting = clear) { fake, h ->
                h.renderer.disconnect("test")

                assertEquals(false, h.renderer.casting)
                assertEquals("STOPPED", fake.state.transport)
                assertEquals(!clear, fake.state.currentUri.contains("/stream/"), fake.state.currentUri)
            }
        }
    }

    @Test
    @DisplayName("closing the player empties the card and leaves the speaker's track, even with the setting on")
    fun playerClosedEmptiesTheCardOnly() = cast(clearSetting = true) { fake, h ->
        h.renderer.stopVideo()

        assertNull(h.renderer.nowPlaying)
        assertTrue(fake.state.currentUri.contains("/stream/"), fake.state.currentUri)
        assertEquals("STOPPED", fake.state.transport)
    }
}
