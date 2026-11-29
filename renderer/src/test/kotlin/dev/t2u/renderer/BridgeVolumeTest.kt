// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

// A volume button on the phone through a running bridge, with a speaker whose volume cannot be read: the level nobody read
// is not used for the new level and is not reported to the phone.
//
// Every test is `= h.run<Unit> { ... }`: JUnit silently skips a test whose expression body returns a value.

import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** The recorded session ends with the phone leaving; both chunks are left out, so a sender is there to press a button. */
private const val SENDER_LEAVES = 2

class BridgeVolumeTest {
    private val h = BridgeHarness()

    @AfterEach
    fun tearDown() = h.close()

    /**
     * Casts the recorded session and waits until the cast counts and the replay is through: its own volume commands and the
     * reports of its playback are over, so what follows comes from the test alone.
     */
    private suspend fun castAndSettle() {
        val bridge = h.newBridge()
        bridge.start()
        h.launch(bridge)
        h.lounge.replayRecorded("cl", dropLast = SENDER_LEAVES)
        h.awaitUntil("the speaker holding our stream") { h.fakeRenderer.state.currentUri.contains("/stream/") }
        h.awaitUntil("the cast counted") { bridge.castCount.value.casting == 1 }
        var seen: Pair<Int, Int>
        do {
            seen = h.speakerCount("SetVolume") to reportedLevels().size
            delay(2_000)
        } while (h.speakerCount("SetVolume") to reportedLevels().size != seen)
    }

    private fun press(volume: Int, delta: Int) =
        h.rpc("cl", "setVolume", buildJsonObject { put("volume", "$volume"); put("delta", "$delta"); put("muted", "false") })

    private fun reportedLevels(): List<String> = h.messages().filter { it.first == "onVolumeChanged" }.map { it.second.getValue("volume") }

    /** Presses the button and returns the levels the speaker was sent for it. */
    private suspend fun levelsSentFor(volume: Int, delta: Int): List<Int> {
        val before = h.speakerCount("SetVolume")
        press(volume, delta)
        h.awaitUntil("the level sent") { h.speakerCount("SetVolume") > before }
        return h.fakeRenderer.calls.filter { it.action == "SetVolume" }.drop(before)
            .map { it.body.substringAfter("<DesiredVolume>").substringBefore("<").toInt() }
    }

    @Test
    @DisplayName("volume up with a failed volume read sends the requested level, not the 50 nobody read")
    fun volumeUpAfterAFailedReadKeepsTheRequestedLevel() = h.run<Unit> {
        castAndSettle()
        h.fakeRenderer.state.volume = 10
        h.fakeRenderer.bareFaultOn = setOf("GetVolume")

        assertEquals(listOf(12), levelsSentFor(volume = 12, delta = 2))
    }

    @Test
    @DisplayName("volume down with an unreadable volume reply sends the requested level, not the 0 nobody read")
    fun volumeDownAfterAnUnreadableReplyKeepsTheRequestedLevel() = h.run<Unit> {
        castAndSettle()
        h.fakeRenderer.state.volume = 10
        h.fakeRenderer.state.volumeReply = "NOT_IMPLEMENTED"

        assertEquals(listOf(8), levelsSentFor(volume = 8, delta = -2))
    }

    @Test
    @DisplayName("volume up that unmutes a speaker with a failed volume read does not jump it to 50")
    fun unmutingAfterAFailedReadDoesNotJumpTheSpeaker() = h.run<Unit> {
        castAndSettle()
        h.fakeRenderer.state.volume = 10
        h.fakeRenderer.state.mute = true
        h.fakeRenderer.bareFaultOn = setOf("GetVolume")

        assertEquals(listOf(12), levelsSentFor(volume = 12, delta = 2))
    }

    @Test
    @DisplayName("a volume that cannot be read is not reported to the phone")
    fun anUnreadVolumeIsNotReported() = h.run<Unit> {
        castAndSettle()
        h.fakeRenderer.state.volume = 10
        h.rpc("cl", "getVolume")
        h.awaitUntil("the speaker's level reported") { reportedLevels().lastOrNull() == "10" }
        val before = reportedLevels().size

        h.fakeRenderer.bareFaultOn = setOf("GetVolume")
        val reads = h.speakerCount("GetVolume")
        h.rpc("cl", "getVolume")
        h.awaitUntil("the read tried") { h.speakerCount("GetVolume") > reads }
        delay(1_000)
        assertEquals(emptyList(), reportedLevels().drop(before))

        // and the next level that can be read is reported again
        h.fakeRenderer.bareFaultOn = emptySet()
        h.fakeRenderer.state.volume = 11
        h.rpc("cl", "getVolume")
        h.awaitUntil("the level reported again") { reportedLevels().lastOrNull() == "11" }
    }
}
