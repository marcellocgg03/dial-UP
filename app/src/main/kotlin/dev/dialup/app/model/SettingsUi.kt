// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.dialup.app.model

import dev.dialup.app.DEFAULT_NAME_PREFIX
import dev.dialup.app.DEFAULT_THEME
import dev.dialup.app.ThemeMode
import dev.t2u.media.CacheInfo
import dev.t2u.media.YTDLP_STATUS_CASTING
import dev.t2u.media.YtDlpUpdateOutcome

/** The settings the tab changes, and whether the running bridge needs a restart to pick the change up. */
enum class SettingKey(val needsRestart: Boolean) {
    PHONE_ONLY(false),
    CLEAR_ON_CAST_END(false),
    IDLE_DISCONNECT(false),
    SHOW_AUDIO_FORMAT(false),
    NAME_PREFIX(true),
    RENAME(true),
    LOG(false),
    PREFETCH(true),
    GAPLESS(true),
    CACHE(false),
    FORMAT(true),
    CHANNEL(false),
    THEME(false),
}

/** The cache sizes offered, in MiB (0 keeps only the file just built). */
val CACHE_STEPS: List<Int> = listOf(0, 64, 128, 256, 512, 1024, 2048, 4096)

/** Shown under the cache size when it is 0 (the pre-work todo, resolved as keep 0 with a warning). */
const val CACHE_ZERO_WARNING =
    "With 0 MB new tracks are temporary and removed after playback; existing cached tracks remain until cleared"

/** Where the yt-dlp Update now button stands. */
sealed interface UpdateUi {
    data object Idle : UpdateUi
    data object Running : UpdateUi
    data class Done(val outcome: YtDlpUpdateOutcome, val restartedBridge: Boolean = false) : UpdateUi

    /** The bridge is off, so there is no updater to ask. */
    data object Unavailable : UpdateUi
}

/** An update is available while a renderer is being cast to: the dialog asks before the cast is ended for it. */
data class UpdatePrompt(val current: String?, val latest: String)

/** Pause between two reads while the new bridge has not answered yet (CastFeature fills its updater and bridge after it is published). */
internal const val USAGE_RETRY_MS = 2_000L

/** Most reads after a bridge comes up before the tab gives up (about 30 s in all). */
internal const val USAGE_ATTEMPTS = 15

/** How often the cache usage is re-read while the Settings tab is on screen, so files added by a cast show up. */
internal const val USAGE_POLL_MS = 5_000L

internal const val BUSY_STATUS = "BUSY"

internal const val CHECK_FAILED_STATUS = "CHECK_FAILED"

/** The one line the result of an Update now press becomes. The arrow is U+2192. */
fun updateMessage(o: YtDlpUpdateOutcome): String = when {
    o.status == YTDLP_STATUS_CASTING -> "A renderer is being cast to; update yt-dlp when the cast ends"
    o.status == CHECK_FAILED_STATUS -> "Could not check for a newer yt-dlp; try again in a moment"
    o.status == BUSY_STATUS -> "An update or a lookup is running; try again in a minute"
    !o.ok -> "Update failed: ${o.error ?: o.status}"
    o.before != null && o.after != null && o.before != o.after -> "Updated ${o.before} \u2192 ${o.after}"
    else -> "Already up to date (${o.after ?: o.before ?: "unknown version"})"
}

/** What the Settings tab shows. */
data class SettingsUi(
    val phoneOnly: Boolean = true,
    val clearOnCastEnd: Boolean = false,
    /** Minutes a paused cast may idle before it is ended; 0 is never. */
    val idleDisconnectMin: Int = 0,
    val showAudioFormat: Boolean = false,
    /** The text before each speaker's own name in the cast menu; empty is allowed. */
    val namePrefix: String = DEFAULT_NAME_PREFIX,
    /** The app's look, applied at once. */
    val theme: ThemeMode = DEFAULT_THEME,
    val logEnabled: Boolean = true,
    val prefetch: Boolean = true,
    val gapless: Boolean = false,
    /** The effective cache size in MiB; one of [CACHE_STEPS], or a custom value when [cacheCustom]. */
    val cacheMb: Int = 256,
    val cacheCustom: Boolean = false,
    val cacheWarning: String? = null,
    /** Files, bytes and cap of the running bridge's cache; null while the bridge is off. */
    val cacheUsage: CacheInfo? = null,
    val outputFormat: String = "streaming",
    val bridgeRunning: Boolean = false,
    /** The installed yt-dlp version; "-" only until it has been read, or when it cannot be read. */
    val ytdlpVersion: String = "-",
    val ytdlpChannel: String = "stable",
    val update: UpdateUi = UpdateUi.Idle,
    /** Set when Update now found a newer yt-dlp while a renderer is being cast to; the tab asks whether to end the cast for it. */
    val updatePrompt: UpdatePrompt? = null,
    /** A one-line result of the last action (cleared cache and so on); null when there is none. */
    val message: String? = null,
    /** The one-line result of the last Clear log, shown under the log buttons; null when there is none. */
    val logMessage: String? = null,
) {
    /** The LAN server mode switch: on when any device on the LAN may cast; the inverse of [phoneOnly]. */
    val lanAccess: Boolean get() = !phoneOnly
}

/** Shown under the log buttons after a successful Clear log. */
const val LOG_CLEARED = "Log cleared"

/** "Cleared 3 files" / "Cleared 1 file". */
fun clearedMessage(count: Int): String = "Cleared $count ${if (count == 1) "file" else "files"}"
