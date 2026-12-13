// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

/**
 * Why a cast on a speaker is stopped or ended. Every trigger passes one of these to [Renderer.end], and this is the one
 * place that says what happens to the speaker and its card. [alwaysClears] true: the speaker and the card are emptied
 * whatever the clear-when-cast-ends setting says; false: only when the setting is on, except [PLAYER_CLOSED]. A clear never
 * touches another source's playback.
 */
enum class EndReason(val alwaysClears: Boolean) {
    /** The cast ended for the sender: a disconnect, the idle limit or a playback failure. The player has already stopped. */
    CAST_ENDED(false),

    /** The sender vanished and did not come back, and the cast was not playing or the clear setting is on. */
    SENDER_LOST(true),

    /** The sender closed its player. The card is emptied; the speaker was stopped and keeps its track, whatever the setting. */
    PLAYER_CLOSED(false),

    /** The Stop button on the speaker's card. */
    CARD_STOP(true),

    /** The Sonos group this speaker led broke up. */
    GROUP_BROKE(true),

    /** This speaker left a group that was being cast to. */
    LEFT_GROUP(true),

    /** The bridge is switched off, restarted, or rebuilding its list: playback ends. */
    BRIDGE_OFF(false),

    /** The speaker is hidden: playback ends. */
    HIDDEN(false),
}
