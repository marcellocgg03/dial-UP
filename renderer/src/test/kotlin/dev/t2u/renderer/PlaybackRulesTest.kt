package dev.t2u.renderer

// The renderer's pure timing and position rules, called with plain values. GPL-3.0-only.

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackRulesTest {
    private fun pos(rel: Double, dur: Double, reported: Boolean = true) =
        PollPosition(rel = rel, dur = dur, uri = null, at = 0L, reported = reported)

    // trackEnded

    @Test
    @DisplayName("a stop with no position, or an unreported one, reads as a track end")
    fun endedWithoutPosition() {
        assertTrue(trackEnded(null, 0))
        assertTrue(trackEnded(pos(50.0, 200.0, reported = false), 0))
    }

    @Test
    @DisplayName("a length of one second or less cannot tell a stop from an end, so it reads as an end")
    fun endedWithUnknownLength() {
        assertTrue(trackEnded(pos(0.5, 1.0), 0))
        assertTrue(trackEnded(pos(0.0, 0.0), 0))
    }

    @Test
    @DisplayName("a position that never moved off the start offset reads as an end")
    fun endedWhenNeverMoved() {
        assertTrue(trackEnded(pos(100.5, 300.0), 100))
        assertTrue(trackEnded(pos(0.0, 300.0), 0))
    }

    @Test
    @DisplayName("a position within the tolerance of the length is an end, an earlier one is not")
    fun endedNearTheEnd() {
        assertTrue(trackEnded(pos(300.0 - TRACK_END_TOLERANCE_S, 300.0), 0))
        assertTrue(trackEnded(pos(299.0, 300.0), 0))
        assertFalse(trackEnded(pos(300.0 - TRACK_END_TOLERANCE_S - 0.5, 300.0), 0))
        assertFalse(trackEnded(pos(120.0, 300.0), 0))
    }
}
