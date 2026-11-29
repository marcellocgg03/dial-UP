// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

// Sonos groups through a running bridge: the coordinator takes the group's name, a member leaves the cast menu and comes back.
//
// Every test is `= h.run<Unit> { ... }`: JUnit silently skips a test whose expression body returns a value.

import dev.t2u.lounge.Volume
import kotlinx.coroutines.delay
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SELF = "RINCON_AAA01400"
private const val OTHER = "RINCON_BBB01400"
private const val THIRD = "RINCON_CCC01400"

/**
 * The recorded session ends with the phone leaving (a lounge status without it, then remoteDisconnected). Both chunks are
 * left out, so a sender is still there when the group changes.
 */
private const val SENDER_LEAVES = 2

class BridgeSonosGroupTest {
    private val h = BridgeHarness(rendererUdn = "${SELF}_MR")
    private val udn = "${SELF.lowercase()}_mr"
    private val otherUdn = "${OTHER.lowercase()}_mr"

    @AfterEach
    fun tearDown() = h.close()

    private fun member(uuid: String, room: String) = """<ZoneGroupMember UUID="$uuid" ZoneName="$room"/>"""

    private fun state(coordinator: String, vararg members: String) =
        """<ZoneGroupState><ZoneGroups><ZoneGroup Coordinator="$coordinator">${members.joinToString("")}</ZoneGroup></ZoneGroups></ZoneGroupState>"""

    private val alone = state(SELF, member(SELF, "Lamp"))

    /**
     * Casts the recorded session to the speaker and waits until it holds the stream, has stopped loading (the replay may
     * load more than once) and counts as casting.
     */
    private suspend fun castAndSettle(bridge: Bridge) {
        h.launch(bridge)
        h.lounge.replayRecorded("cl", dropLast = SENDER_LEAVES)
        h.awaitUntil("the speaker holding our stream") { h.fakeRenderer.state.currentUri.contains("/stream/") }
        var loads: Int
        do {
            loads = h.speakerCount("SetAVTransportURI")
            delay(2_000)
        } while (h.speakerCount("SetAVTransportURI") != loads)
        h.awaitUntil("the cast counted") { bridge.castCount.value.casting == 1 }
    }

    @Test
    @DisplayName("a coordinator takes the group's name and gets its own back after the split")
    fun aCoordinatorTakesTheGroupsName() = h.run<Unit> {
        h.fakeRenderer.state.zoneGroupState = alone
        val bridge = h.newBridge(namePrefix = { "🔊" }, sonosGroupPollMs = 100)
        bridge.start()
        h.awaitUntil("the speaker listed") { bridge.speakers.value.size == 1 }
        val own = bridge.speakers.value.single().name

        h.fakeRenderer.state.zoneGroupState = state(SELF, member(OTHER, "Deck"), member(SELF, "Lamp"))
        h.awaitUntil("the group name") { bridge.speakers.value.singleOrNull()?.name == "🔊 Deck + Lamp" }
        assertTrue(bridge.speakers.value.single().grouped)

        // the volume of a group is the group's: the speaker's own stays as it was
        val renderer = checkNotNull(bridge.renderer(udn))
        val ownVolume = h.fakeRenderer.state.volume
        assertTrue(renderer.doSetVolume(Volume(42, true)))
        assertEquals(42, h.fakeRenderer.state.groupVolume)
        assertTrue(h.fakeRenderer.state.groupMute)
        assertEquals(ownVolume, h.fakeRenderer.state.volume)
        assertEquals(Volume(42, true), renderer.doGetVolume())
        assertEquals(1, h.speakerCount("SnapshotGroupVolume"))
        // a group volume that cannot be read is unknown, not the speaker's own and not a made-up level
        h.fakeRenderer.bareFaultOn = setOf("GetGroupVolume")
        assertNull(renderer.doGetVolume())
        h.fakeRenderer.bareFaultOn = emptySet()

        h.fakeRenderer.state.zoneGroupState = alone
        h.awaitUntil("its own name back") { bridge.speakers.value.singleOrNull()?.name == own }
        assertFalse(bridge.speakers.value.single().grouped)
        assertTrue(renderer.doSetVolume(Volume(17, false)))
        assertEquals(17, h.fakeRenderer.state.volume)
        assertEquals(42, h.fakeRenderer.state.groupVolume)
        assertEquals(1, bridge.castCount.value.total)
    }

    @Test
    @DisplayName("a split ends the group's cast and empties the speaker, with clear-when-cast-ends off")
    fun aSplitEndsAndClearsTheGroupsCast() = h.run<Unit> {
        h.fakeRenderer.state.zoneGroupState = alone
        val bridge = h.newBridge(clearOnCastEnd = { false }, sonosGroupPollMs = 100)
        bridge.start()
        h.awaitUntil("the speaker listed") { bridge.speakers.value.size == 1 }
        castAndSettle(bridge)

        // forming the group ends nothing
        h.fakeRenderer.state.zoneGroupState = state(SELF, member(OTHER, "Deck"), member(SELF, "Lamp"))
        h.awaitUntil("the group name") { bridge.speakers.value.singleOrNull()?.grouped == true }
        assertTrue(h.fakeRenderer.state.currentUri.contains("/stream/"))
        assertEquals(1, bridge.castCount.value.casting)

        h.fakeRenderer.state.zoneGroupState = alone
        h.awaitUntil("the speaker emptied") { h.fakeRenderer.state.currentUri.isEmpty() }
        h.awaitUntil("the cast ended") { bridge.castCount.value.casting == 0 }
        h.awaitUntil("the phone told") { h.count("loungeScreenDisconnected") > 0 }
        assertTrue(h.speakerCount("Stop") > 0)
    }

    @Test
    @DisplayName("a cast goes on while its group keeps another room")
    fun aCastGoesOnWhileItsGroupKeepsAnotherRoom() = h.run<Unit> {
        h.fakeRenderer.state.zoneGroupState = alone
        val bridge = h.newBridge(sonosGroupPollMs = 100)
        bridge.start()
        h.awaitUntil("the speaker listed") { bridge.speakers.value.size == 1 }
        castAndSettle(bridge)
        val loads = h.speakerCount("SetAVTransportURI")
        val loaded = h.fakeRenderer.state.currentUri
        h.fakeRenderer.state.zoneGroupState =
            state(SELF, member(OTHER, "Deck"), member(SELF, "Lamp"), member(THIRD, "Desk"))
        h.awaitUntil("all three in the name") { bridge.speakers.value.singleOrNull()?.name?.contains("Desk") == true }

        h.fakeRenderer.state.zoneGroupState = state(SELF, member(SELF, "Lamp"), member(THIRD, "Desk"))
        h.awaitUntil("the name without the Deck") { bridge.speakers.value.singleOrNull()?.name?.contains("Deck") == false }

        // a few more group reads: nothing is stopped, reloaded or ended later either
        delay(500)
        assertEquals(loaded, h.fakeRenderer.state.currentUri)
        assertEquals(loads, h.speakerCount("SetAVTransportURI"))
        assertEquals(1, bridge.castCount.value.casting)
        assertEquals(0, h.count("loungeScreenDisconnected"))
    }

    @Test
    @DisplayName("a split leaves another source on the speaker alone")
    fun aSplitWithoutACastTouchesNothing() = h.run<Unit> {
        h.fakeRenderer.state.zoneGroupState = state(SELF, member(OTHER, "Deck"), member(SELF, "Lamp"))
        h.fakeRenderer.state.currentUri = "x-sonosapi-radio:station"
        val bridge = h.newBridge(sonosGroupPollMs = 100)
        bridge.start()
        h.awaitUntil("the group name") { bridge.speakers.value.singleOrNull()?.grouped == true }

        h.fakeRenderer.state.zoneGroupState = alone
        h.awaitUntil("its own name back") { bridge.speakers.value.singleOrNull()?.grouped == false }

        assertEquals("x-sonosapi-radio:station", h.fakeRenderer.state.currentUri)
        assertEquals(0, h.speakerCount("Stop"))
        assertEquals(0, h.speakerCount("SetAVTransportURI"))
    }

    @Test
    @DisplayName("a member leaves the cast menu and comes back after the split")
    fun aMemberLeavesTheCastMenuAndComesBack() = h.run<Unit> {
        // the coordinator is a speaker the author hid, which keeps its group out of the menu without a second fake speaker
        val hidden = HiddenSpeakers(h.dataDir).load()
        hidden.add(HiddenSpeaker(otherUdn, "Deck", "127.0.0.1"))
        h.fakeRenderer.state.zoneGroupState = alone
        val bridge = h.newBridge(hidden = hidden, sonosGroupPollMs = 100)
        bridge.start()
        h.awaitUntil("the speaker listed") { bridge.speakers.value.size == 1 }

        h.fakeRenderer.state.zoneGroupState = state(OTHER, member(OTHER, "Deck"), member(SELF, "Lamp"))
        h.awaitUntil("the member gone") { bridge.speakers.value.isEmpty() }
        // the card goes before the removal is logged: the speaker is destroyed in between
        h.awaitUntil("the grouped event") { h.events.any { it.second["event"] == "grouped" && it.second["udn"] == udn } }

        h.fakeRenderer.state.zoneGroupState = alone
        h.awaitUntil("the speaker back") { bridge.speakers.value.singleOrNull()?.udn == udn }
    }
}
