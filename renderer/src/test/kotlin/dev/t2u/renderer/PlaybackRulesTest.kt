package dev.t2u.renderer

// The renderer's pure timing and position rules, called with plain values. GPL-3.0-only.

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import dev.t2u.lounge.PlayerStatus
import dev.t2u.lounge.Video
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackRulesTest {
    private fun pos(rel: Double, dur: Double, reported: Boolean = true) =
        PollPosition(rel = rel, dur = dur, uri = null, at = 0L, reported = reported)

    private fun seek(target: Double = 100.0, startedMs: Long = 1_000L, awaitPlay: Boolean = false, start: Boolean = false) =
        PendingSeek(id = 1, target = target, startedMs = startedMs, awaitPlay = awaitPlay, start = start)

    private fun current(loadedAt: Long = 0L, startedAt: Long = 0L, recovering: Boolean = false) =
        Current(Video("dQw4w9WgXcQ"), "m4a", 0, "audio/mp4", false).also {
            it.loadedAt = loadedAt
            it.startedAt = startedAt
            it.recovering = recovering
        }

    private val startTimeout = 20_000L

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

    // seekSettled

    @Test
    @DisplayName("a Seek hold is settled once the settle deadline has passed, whatever the speaker says")
    fun seekDeadline() {
        val p = seek(startedMs = 1_000L)
        assertFalse(seekSettled(p, "PLAYING", 10.0, 1_000L + SEEK_SETTLE_DEADLINE_MS, startTimeout))
        assertTrue(seekSettled(p, "PLAYING", 10.0, 1_000L + SEEK_SETTLE_DEADLINE_MS + 1, startTimeout))
        assertTrue(seekSettled(p, null, null, 1_000L + SEEK_SETTLE_DEADLINE_MS + 1, startTimeout))
    }

    @Test
    @DisplayName("a start hold gives up after the start timeout times the hard cap factor, not after the Seek deadline")
    fun startDeadline() {
        val p = seek(start = true, startedMs = 0L)
        val cap = startTimeout * START_HARD_CAP_FACTOR
        assertFalse(seekSettled(p, "TRANSITIONING", null, SEEK_SETTLE_DEADLINE_MS + 1, startTimeout))
        assertFalse(seekSettled(p, "TRANSITIONING", null, cap, startTimeout))
        assertTrue(seekSettled(p, "TRANSITIONING", null, cap + 1, startTimeout))
    }

    @Test
    @DisplayName("a start hold ends only when the speaker plays or is paused, never on STOPPED")
    fun startHoldEnds() {
        val p = seek(start = true, startedMs = 0L)
        assertTrue(seekSettled(p, "PLAYING", null, 100L, startTimeout))
        assertTrue(seekSettled(p, "PAUSED_PLAYBACK", null, 100L, startTimeout))
        assertFalse(seekSettled(p, "STOPPED", null, 100L, startTimeout))
        assertFalse(seekSettled(p, "NO_MEDIA_PRESENT", null, 100L, startTimeout))
        assertFalse(seekSettled(p, "TRANSITIONING", null, 100L, startTimeout))
        assertFalse(seekSettled(p, null, null, 100L, startTimeout))
    }

    @Test
    @DisplayName("a Play hold after a paused Seek ends on PLAYING, STOPPED or NO_MEDIA_PRESENT, not on PAUSED_PLAYBACK")
    fun awaitPlayHoldEnds() {
        val p = seek(awaitPlay = true, target = 100.0)
        assertTrue(seekSettled(p, "PLAYING", 100.0, 1_100L, startTimeout))
        assertTrue(seekSettled(p, "STOPPED", null, 1_100L, startTimeout))
        assertTrue(seekSettled(p, "NO_MEDIA_PRESENT", null, 1_100L, startTimeout))
        assertFalse(seekSettled(p, "PAUSED_PLAYBACK", 100.0, 1_100L, startTimeout))
        assertFalse(seekSettled(p, "TRANSITIONING", null, 1_100L, startTimeout))
    }

    @Test
    @DisplayName("a Seek is settled when the speaker stopped, and not while its state is unknown or transitioning")
    fun seekStoppedOrUnknown() {
        val p = seek()
        assertTrue(seekSettled(p, "STOPPED", null, 1_100L, startTimeout))
        assertTrue(seekSettled(p, "NO_MEDIA_PRESENT", null, 1_100L, startTimeout))
        assertFalse(seekSettled(seek(), null, 100.0, 1_100L, startTimeout))
        assertFalse(seekSettled(seek(), "TRANSITIONING", 100.0, 1_100L, startTimeout))
    }

    @Test
    @DisplayName("a PLAYING speaker still at its old position has not noticed the Seek")
    fun playingAtOldPosition() {
        val p = seek(target = 100.0)
        assertFalse(seekSettled(p, "PLAYING", 10.0, 1_200L, startTimeout))
        assertFalse(seekSettled(p, "PLAYING", null, 1_200L, startTimeout))
        assertFalse(p.sawTransitioning)
    }

    @Test
    @DisplayName("a TRANSITIONING reading is remembered, and a PLAYING one after it settles the Seek")
    fun transitioningThenPlaying() {
        val p = seek(target = 100.0)
        assertFalse(seekSettled(p, "TRANSITIONING", 10.0, 1_200L, startTimeout))
        assertTrue(p.sawTransitioning)
        assertTrue(seekSettled(p, "PLAYING", 10.0, 1_300L, startTimeout))
    }

    @Test
    @DisplayName("a fast speaker that never shows TRANSITIONING settles the Seek by being near the target")
    fun nearTargetSettles() {
        val p = seek(target = 100.0)
        assertTrue(seekSettled(p, "PLAYING", 100.5, 1_500L, startTimeout))
        assertTrue(seekSettled(seek(target = 100.0), "PAUSED_PLAYBACK", 100.0, 1_500L, startTimeout))
    }

    // nearSeekTarget

    @Test
    @DisplayName("playing, the window above the target grows with the time since the Seek")
    fun nearWhilePlaying() {
        val p = seek(target = 100.0, startedMs = 0L)
        val tol = SEEK_CORRECTION_TOLERANCE_S
        assertTrue(nearSeekTarget(p, "PLAYING", 100.0 - tol, 0L))
        assertFalse(nearSeekTarget(p, "PLAYING", 100.0 - tol - 0.1, 0L))
        assertTrue(nearSeekTarget(p, "PLAYING", 100.0 + tol, 0L))
        assertFalse(nearSeekTarget(p, "PLAYING", 100.0 + tol + 0.1, 0L))
        assertTrue(nearSeekTarget(p, "PLAYING", 100.0 + 5.0 + tol, 5_000L))
        assertFalse(nearSeekTarget(p, "PLAYING", 100.0 + 5.0 + tol + 0.1, 5_000L))
    }

    @Test
    @DisplayName("paused, the speaker sits at the target and the window does not grow")
    fun nearWhilePaused() {
        val p = seek(target = 100.0, startedMs = 0L)
        val tol = SEEK_CORRECTION_TOLERANCE_S
        assertTrue(nearSeekTarget(p, "PAUSED_PLAYBACK", 100.0 + tol, 5_000L))
        assertFalse(nearSeekTarget(p, "PAUSED_PLAYBACK", 100.0 + tol + 0.1, 5_000L))
        assertFalse(nearSeekTarget(p, "PAUSED_PLAYBACK", 100.0 - tol - 0.1, 5_000L))
    }

    // startTimedOut

    @Test
    @DisplayName("the start wait is given up on past the hard cap, even while the server recovers")
    fun startHardCap() {
        val c = current(loadedAt = 0L, startedAt = 0L, recovering = true)
        val cap = startTimeout * START_HARD_CAP_FACTOR
        assertFalse(startTimedOut(c, cap, startTimeout, null))
        assertTrue(startTimedOut(c, cap + 1, startTimeout, null))
    }

    @Test
    @DisplayName("while the media server recovers from a failed attempt the start is not given up on")
    fun startWhileRecovering() {
        val c = current(loadedAt = 0L, startedAt = 0L, recovering = true)
        assertFalse(startTimedOut(c, startTimeout + 5_000L, startTimeout, null))
    }

    @Test
    @DisplayName("the start timeout counts from the latest command, and is not up within it")
    fun startWithinTimeout() {
        val c = current(loadedAt = 30_000L, startedAt = 0L)
        assertFalse(startTimedOut(c, 30_000L + startTimeout, startTimeout, null))
        assertTrue(startTimedOut(c, 30_000L + startTimeout + 1, startTimeout, null))
    }

    @Test
    @DisplayName("a Seek the speaker is still busy with holds the verdict back until its deadline, a start hold does not")
    fun startWithSeekPending() {
        val c = current(loadedAt = 0L, startedAt = 0L)
        val now = startTimeout + 1_000L
        assertFalse(startTimedOut(c, now, startTimeout, seek(startedMs = now - 1_000L)))
        assertFalse(startTimedOut(c, now, startTimeout, seek(startedMs = now - SEEK_SETTLE_DEADLINE_MS)))
        assertTrue(startTimedOut(c, now, startTimeout, seek(startedMs = now - SEEK_SETTLE_DEADLINE_MS - 1)))
        assertTrue(startTimedOut(c, now, startTimeout, seek(startedMs = now - 1_000L, start = true)))
    }

    // the drift check

    private fun driftCheck(
        state: String = "PLAYING",
        polled: Double? = 50.0,
        expected: Double? = 50.0,
        status: PlayerStatus = PlayerStatus.PLAYING,
        pending: PendingSeek? = null,
        c: Current? = current().also { it.playSent = true },
    ) = driftCheckOn(state, polled, expected, status, pending, c)

    @Test
    @DisplayName("the drift check is on when the speaker and the player play our stream with no hold pending")
    fun driftOn() {
        assertTrue(driftCheck())
    }

    @Test
    @DisplayName("the drift check is off unless every condition holds")
    fun driftOff() {
        assertFalse(driftCheck(state = "PAUSED_PLAYBACK"))
        assertFalse(driftCheck(state = "TRANSITIONING"))
        assertFalse(driftCheck(polled = null))
        assertFalse(driftCheck(expected = null))
        assertFalse(driftCheck(status = PlayerStatus.PAUSED))
        assertFalse(driftCheck(status = PlayerStatus.LOADING))
        assertFalse(driftCheck(pending = seek()))
        assertFalse(driftCheck(c = null))
        assertFalse(driftCheck(c = current().also { it.playSent = false }))
    }

    @Test
    @DisplayName("the positions have drifted only beyond the correction tolerance")
    fun driftedOnlyBeyondTolerance() {
        val tol = SEEK_CORRECTION_TOLERANCE_S
        assertFalse(drifted(50.0, 50.0))
        assertFalse(drifted(50.0 + tol, 50.0))
        assertFalse(drifted(50.0 - tol, 50.0))
        assertTrue(drifted(50.0 + tol + 0.1, 50.0))
        assertTrue(drifted(50.0 - tol - 0.1, 50.0))
    }

    // rememberOwnHost

    @Test
    @DisplayName("the old address is kept as ours, newest last, and the fresh one is not in the list")
    fun ownHostKept() {
        assertEquals(listOf("192.168.1.5"), rememberOwnHost(emptyList(), "192.168.1.5", "10.0.0.7"))
        assertEquals(
            listOf("192.168.1.5", "10.0.0.7"),
            rememberOwnHost(listOf("192.168.1.5"), "10.0.0.7", "172.16.0.9"),
        )
        assertEquals(
            listOf("192.168.1.5", "172.16.0.9"),
            rememberOwnHost(listOf("192.168.1.5", "10.0.0.7"), "172.16.0.9", "10.0.0.7"),
        )
    }

    @Test
    @DisplayName("an address seen again moves to the end instead of being listed twice")
    fun ownHostRepeatMovesToEnd() {
        assertEquals(
            listOf("10.0.0.7", "192.168.1.5"),
            rememberOwnHost(listOf("192.168.1.5", "10.0.0.7"), "192.168.1.5", "172.16.0.9"),
        )
    }

    @Test
    @DisplayName("no old address, or an unchanged one, adds nothing")
    fun ownHostNothingToAdd() {
        assertEquals(listOf("10.0.0.7"), rememberOwnHost(listOf("10.0.0.7"), null, "172.16.0.9"))
        assertEquals(listOf("10.0.0.7"), rememberOwnHost(listOf("10.0.0.7"), "172.16.0.9", "172.16.0.9"))
        assertEquals(emptyList(), rememberOwnHost(emptyList(), null, "172.16.0.9"))
    }

    @Test
    @DisplayName("only the last few addresses are kept")
    fun ownHostLimit() {
        val old = (1..OWN_HOSTS_KEPT).map { "10.0.0.$it" }
        val kept = rememberOwnHost(old, "10.0.1.1", "172.16.0.9")
        assertEquals(OWN_HOSTS_KEPT, kept.size)
        assertEquals("10.0.1.1", kept.last())
        assertEquals(old.drop(1) + "10.0.1.1", kept)
    }
}
