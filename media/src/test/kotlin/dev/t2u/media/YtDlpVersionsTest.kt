package dev.t2u.media

// Direct cases for ytdlpAvailable, the rule behind the update look-ahead. GPL-3.0-only.

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class YtDlpVersionsTest {
    @Test
    fun aNewerStableVersionIsAvailableAndAnEqualOrOlderOneIsNot() {
        assertTrue(ytdlpAvailable("2026.11.01", "2026.10.15", "stable"))
        assertFalse(ytdlpAvailable("2026.11.01", "2026.11.01", "stable"))
        assertFalse(ytdlpAvailable("2026.10.15", "2026.11.01", "stable"))
    }

    @Test
    fun anUnknownInstalledVersionIsOlderThanAnyLatest() {
        assertTrue(ytdlpAvailable("2026.11.01", null, "stable"))
        assertTrue(ytdlpAvailable("2026.11.07.021234", null, "nightly"))
    }

    @Test
    fun leavingNightlyForStableCountsAsAvailableEvenWhenOlderByNumber() {
        assertTrue(ytdlpAvailable("2026.11.01", "2026.11.07.021234", "stable"))
        assertFalse(ytdlpAvailable("2026.11.06.010101", "2026.11.07.021234", "nightly"), "an older nightly is no update on nightly")
    }

    @Test
    fun leavingStableForNightlyCountsAsAvailableWhenTheVersionDiffers() {
        assertTrue(ytdlpAvailable("2026.11.06.010101", "2026.11.07", "nightly"))
        assertFalse(ytdlpAvailable("2026.11.07", "2026.11.07", "nightly"), "the same version is nothing to install")
    }
}
