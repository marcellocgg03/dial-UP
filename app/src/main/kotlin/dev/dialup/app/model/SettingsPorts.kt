// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.dialup.app.model

import dev.dialup.app.AppSettingsData
import dev.t2u.media.CacheInfo
import dev.t2u.media.YtDlpCheck
import dev.t2u.media.YtDlpUpdateOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The saved app settings the Settings tab reads and writes (settings.json behind it). */
interface SettingsPort {
    val data: StateFlow<AppSettingsData>
    fun update(change: (AppSettingsData) -> AppSettingsData)

    /** What is in force now: the app's setting when set, else config.json, else the default. */
    suspend fun effective(): EffectiveSettings
}

/** The settings whose value can come from config.json or the built-in default as well as from the app. */
data class EffectiveSettings(
    val logEnabled: Boolean,
    val prefetch: Boolean,
    val gapless: Boolean,
    val cacheMb: Int,
    val outputFormat: String,
    val ytdlpChannel: String,
)

/**
 * What the Settings tab asks of the running bridge. Every call except [clearLog] is safe with the bridge off and answers null or
 * false then.
 */
interface BridgePort {
    /**
     * The identity of the running bridge (its CastFeature in the app), null while there is none; every restart gives a new
     * value, also when the bridge is up before and after.
     */
    val instance: StateFlow<Any?>

    /** How many renderers are being cast to now; 0 while there is no bridge. Update now is not offered while it is above 0. */
    val casting: StateFlow<Int> get() = NOT_CASTING

    /** The name prefix changed: the running speakers take their new names at once. The default does nothing. */
    suspend fun refreshNames() {}

    /** Whether there is a running bridge now. */
    val running: Boolean get() = instance.value != null

    suspend fun clearCache(): Int?


    /**
     * Empties the event log. Unlike the other calls it works with the bridge off too (the files are deleted directly then);
     * true when cleared.
     */
    suspend fun clearLog(): Boolean
    suspend fun cacheInfo(): CacheInfo?
    suspend fun updateNow(): YtDlpUpdateOutcome?

    /** Asks whether a newer yt-dlp is published without installing it; allowed while casting. Null when there is no updater. */
    suspend fun checkYtdlpUpdate(): YtDlpCheck? = null

    /**
     * Stops the bridge, installs the yt-dlp update and starts the bridge again, which ends every cast. Only call it once the
     * author agreed. A bridge that is off simply updates. Null when there is no updater.
     */
    suspend fun updateStoppingBridge(): YtDlpUpdateOutcome? = updateNow()
    suspend fun ytdlpVersion(): String?

    /** The restart-relevant settings the running bridge was started with; null while there is no bridge. */
    fun runningWith(): RestartFields?

    /** Restarts the bridge; [source] ([RESTART_SOURCE] or [AUTO_RESTART_SOURCE]) lands in the `settings` evidence events. */
    suspend fun restart(source: String): Boolean
}

private val NOT_CASTING: StateFlow<Int> = MutableStateFlow(0)
