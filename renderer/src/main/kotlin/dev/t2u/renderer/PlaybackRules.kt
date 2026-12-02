// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

import dev.t2u.lounge.PlayerStatus

// The renderer's timing and position rules as pure functions: the track end, the seek hold, the start timeout, the
// drift check and the list of own addresses. Each takes the values it reads and returns a verdict, so a plain test can
// pin it without a fake speaker or a real clock. The Renderer keeps the side effects and calls these at the same points.

/**
 * Does a stop seen on the speaker mean the track played to its end? Yes when the end cannot be told apart
 * from a stop (length unknown, no position, the position never moved off the start: the old Node
 * behaviour applies) or when the last polled position is within [TRACK_END_TOLERANCE_S] of the length.
 */
internal fun trackEnded(p: PollPosition?, startAt: Int): Boolean =
    p == null || !p.reported || p.dur <= 1 || p.rel - startAt < 1 || p.rel >= p.dur - TRACK_END_TOLERANCE_S

/**
 * Has the speaker finished a pending Seek, or have we waited long enough for it? [state] and [raw] are one reading
 * of the speaker (the transport state and the position with our offset; null when unreadable). Settled when the
 * deadline has passed, or the state is STOPPED or NO_MEDIA_PRESENT, or the state is PLAYING or PAUSED_PLAYBACK and
 * either the speaker has been seen TRANSITIONING since the Seek or its position is near the target (a fast speaker
 * that never shows TRANSITIONING). A PLAYING speaker with its old position is not settled: it has not yet noticed
 * the Seek. Records that TRANSITIONING was seen. [startTimeoutMs] is the start timeout of the config.
 */
internal fun seekSettled(p: PendingSeek, state: String?, raw: Double?, now: Long, startTimeoutMs: Long): Boolean {
    if (state != null && state !in SEEK_SETTLED_STATES) p.sawTransitioning = true
    // A start is held until the speaker plays or the start is given up on (the hard cap), not for a Seek's 15 s.
    val deadline = if (p.start) startTimeoutMs * START_HARD_CAP_FACTOR else SEEK_SETTLE_DEADLINE_MS
    if (now - p.startedMs > deadline) return true
    // The hold of a Play after a paused Seek: PAUSED_PLAYBACK at the target is still the old state, only PLAYING ends it.
    // A start hold ends only when the speaker plays, or is paused from its own app: STOPPED is how a speaker looks before it starts.
    if (p.start) return state == "PLAYING" || state == "PAUSED_PLAYBACK"
    if (p.awaitPlay) return state == "PLAYING" || state == "STOPPED" || state == "NO_MEDIA_PRESENT"
    if (state == null || state !in SEEK_SETTLED_STATES) return false
    if (state == "STOPPED" || state == "NO_MEDIA_PRESENT") return true
    if (p.sawTransitioning) return true
    return raw != null && nearSeekTarget(p, state, raw, now)
}

/**
 * Is [raw] where a speaker that has taken the Seek would be? Playing, it has moved on from the target for at most
 * the time since the Seek; paused, it sits at the target. Both within [SEEK_CORRECTION_TOLERANCE_S]. The old
 * position of a lagging speaker is far from the target, which is what tells the two apart.
 */
internal fun nearSeekTarget(p: PendingSeek, state: String, raw: Double, now: Long): Boolean {
    val tol = SEEK_CORRECTION_TOLERANCE_S
    val sinceSeek = if (state == "PLAYING") (now - p.startedMs) / 1000.0 else 0.0
    return raw >= p.target - tol && raw <= p.target + sinceSeek + tol
}

/**
 * Has the wait for the speaker's first PLAYING run out? [Current.loadedAt] is the last command that can delay it (the
 * load, a Play, a Seek), so the start timeout ([startTimeoutMs]) counts from the latest of them. A native Seek the
 * speaker accepted and has not finished ([pending], at most [SEEK_SETTLE_DEADLINE_MS]) also holds the verdict back: a
 * speaker that is busy seeking is not a speaker that cannot play the format (Lamp, 13 s near the end of a file,
 * 2026-10-21 22:01). [Current.startedAt] never moves and caps the whole wait at [START_HARD_CAP_FACTOR] times the start
 * timeout, so a dead speaker that keeps taking Seeks is still given up on. While the media server is recovering from a
 * failed attempt ([Current.recovering]) the verdict is held the same way, so a slow fresh extraction does not read as a
 * speaker that cannot play the format.
 */
internal fun startTimedOut(c: Current, now: Long, startTimeoutMs: Long, pending: PendingSeek?): Boolean {
    if (now - c.startedAt > startTimeoutMs * START_HARD_CAP_FACTOR) return true
    if (c.recovering) return false
    if (now - c.loadedAt <= startTimeoutMs) return false
    val seeking = pending?.let { !it.start && now - it.startedMs <= SEEK_SETTLE_DEADLINE_MS } == true
    return !seeking
}

/**
 * Is the drift check on? Only when the speaker is PLAYING ([state]), the speaker's position [polledRaw] and the
 * sender's expected position [expected] are both known, the player is PLAYING ([status]), no Seek hold is [pending]
 * and a stream [c] is loaded and has been sent Play.
 */
internal fun driftCheckOn(
    state: String,
    polledRaw: Double?,
    expected: Double?,
    status: PlayerStatus,
    pending: PendingSeek?,
    c: Current?,
): Boolean = !(
    state != "PLAYING" || polledRaw == null || expected == null || status != PlayerStatus.PLAYING ||
        pending != null || c == null || !c.playSent
    )

/**
 * Is the speaker's position [polledRaw] further from the sender's [expected] one than [SEEK_CORRECTION_TOLERANCE_S]?
 * Written as "not within", so a difference that is not a number counts as drift, as it did before.
 */
internal fun drifted(polledRaw: Double, expected: Double): Boolean =
    !(Math.abs(polledRaw - expected) <= SEEK_CORRECTION_TOLERANCE_S)

/**
 * The renderer's own earlier addresses after the phone moved from [old] to [fresh]: [old] joins the end of [ownHosts]
 * (a repeat moves to the end), [fresh] is never in the list, and only the last [OWN_HOSTS_KEPT] are kept.
 */
internal fun rememberOwnHost(ownHosts: List<String>, old: String?, fresh: String): List<String> =
    (ownHosts.filter { it != fresh && it != old } + listOfNotNull(old?.takeIf { it != fresh })).takeLast(OWN_HOSTS_KEPT)
