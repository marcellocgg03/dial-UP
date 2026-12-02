// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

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
