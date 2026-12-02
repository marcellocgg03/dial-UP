// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.dialup.app

import dev.t2u.renderer.Config
import java.io.File

// The one rule for a setting's value: the in-memory setting, else settings.json, else config.json, else the default.
// loadAppConfig and applySettings (ConfigLoader.kt) do the layering; these functions name the three questions callers ask.

/** The whole config: config.json and settings.json on disk, then the in-memory [data] on top. Reads the files. */
fun effectiveConfig(filesDir: File, data: AppSettingsData): Config = applySettings(loadAppConfig(filesDir).config, data)

/** The yt-dlp channel. The files are read only when [data] has no channel. */
fun effectiveYtdlpChannel(filesDir: File, data: AppSettingsData): String =
    data.ytdlpChannel ?: loadAppConfig(filesDir).config.ytdlpChannel

/** The cache size in MiB. [configured] is called only when [data] has no size. */
inline fun effectiveCacheMb(data: AppSettingsData, configured: () -> Int): Int = data.cacheMb ?: configured()
