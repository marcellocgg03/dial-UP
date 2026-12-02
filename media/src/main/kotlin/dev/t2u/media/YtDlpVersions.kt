// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.media

// The yt-dlp version rules: which version is newer, which is a nightly, whether an update changes anything. Pure functions.

/**
 * Whether [latest] is a newer yt-dlp version than [current]. Versions are dotted numbers (2026.11.01, or 2026.11.07.021234
 * for nightly builds) compared part by part; anything that does not parse counts as newer when it differs. An unknown
 * [current] is older than any [latest].
 */
fun ytdlpNewer(latest: String, current: String?): Boolean {
    if (current == null) return true
    val a = latest.trim().split('.').map { it.toLongOrNull() }
    val b = current.trim().split('.').map { it.toLongOrNull() }
    if (a.any { it == null } || b.any { it == null }) return latest.trim() != current.trim()
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrNull(i) ?: 0L
        val y = b.getOrNull(i) ?: 0L
        if (x != y) return x > y
    }
    return false
}

/**
 * Whether [version] is a nightly build: nightly tags carry a six-digit time part after the date (`2026.11.07.021234`), stable
 * tags are the plain date (`2026.11.01`). An unreadable or missing version is not taken for a nightly.
 */
fun isNightlyVersion(version: String?): Boolean {
    val parts = version?.trim()?.split('.') ?: return false
    return parts.size >= 4 && parts[3].length == 6 && parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } }
}

/**
 * Whether installing [latest] from [channel] changes anything: it does when it is newer ([ytdlpNewer]), and also when the
 * channel is not the one the installed [current] build came from. Leaving nightly for stable looks like a downgrade by
 * number, but it is the author's choice of channel, so it counts as available.
 */
fun ytdlpAvailable(latest: String, current: String?, channel: String): Boolean {
    if (ytdlpNewer(latest, current)) return true
    return current != null && latest.trim() != current.trim() && isNightlyVersion(current) != (channel == "nightly")
}
