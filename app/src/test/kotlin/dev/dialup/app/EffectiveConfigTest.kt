package dev.dialup.app

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

/** The settings-over-config rule: the in-memory setting, else settings.json, else config.json, else the default. */
class EffectiveConfigTest {
    @TempDir
    lateinit var dir: File

    private fun writeConfig(text: String) = File(dir, CONFIG_FILE).writeText(text)

    private fun writeSettings(text: String) = File(dir, SETTINGS_FILE).writeText(text)

    @Test
    fun theInMemoryChannelWinsOverBothFiles() {
        writeConfig("""{"ytdlpChannel": "stable"}""")
        writeSettings("""{"ytdlpChannel": "stable"}""")
        assertEquals("nightly", effectiveYtdlpChannel(dir, AppSettingsData(ytdlpChannel = "nightly")))
    }

    @Test
    fun settingsJsonWinsOverConfigJsonWhenNothingIsInMemory() {
        writeConfig("""{"ytdlpChannel": "stable"}""")
        writeSettings("""{"ytdlpChannel": "nightly"}""")
        assertEquals("nightly", effectiveYtdlpChannel(dir, AppSettingsData()))
    }

    @Test
    fun configJsonWinsOverTheDefault() {
        writeConfig("""{"ytdlpChannel": "nightly"}""")
        assertEquals("nightly", effectiveYtdlpChannel(dir, AppSettingsData()))
    }

    @Test
    fun theDefaultChannelIsStable() {
        assertEquals("stable", effectiveYtdlpChannel(dir, AppSettingsData()))
    }

    @Test
    fun theWholeConfigIsTheFilesWithTheInMemoryDataOnTop() {
        writeConfig("""{"logLevel": "info", "cacheMb": 100, "ytdlpChannel": "nightly", "outputFormat": "mp4"}""")
        writeSettings("""{"prefetch": false, "cacheMb": 200}""")
        val data = AppSettingsData(
            logEnabled = false,
            gapless = true,
            cacheMb = 300,
            outputFormat = "auto",
            clearOnCastEnd = true,
        )
        val c = effectiveConfig(dir, data)
        assertEquals(applySettings(loadAppConfig(dir).config, data), c)
        assertEquals("off", c.logLevel)
        assertEquals(300, c.cacheMb)
        assertEquals("nightly", c.ytdlpChannel)
        assertEquals("streaming", c.outputFormat)
        assertEquals(true, c.gapless)
        assertEquals(false, c.prefetch)
        assertEquals(true, c.clearOnCastEnd)
    }

    @Test
    fun clearOnCastEndComesFromTheDataNotFromConfigJson() {
        writeSettings("""{"clearOnCastEnd": true}""")
        assertEquals(false, effectiveConfig(dir, AppSettingsData(clearOnCastEnd = false)).clearOnCastEnd)
        assertEquals(true, effectiveConfig(dir, AppSettingsData(clearOnCastEnd = true)).clearOnCastEnd)
    }

    @Test
    fun theInMemoryCacheSizeWinsAndTheConfiguredOneIsNotAsked() {
        var asked = false
        val mb = effectiveCacheMb(AppSettingsData(cacheMb = 64)) { asked = true; 256 }
        assertEquals(64, mb)
        assertEquals(false, asked)
    }

    @Test
    fun theConfiguredCacheSizeIsUsedWhenNothingIsInMemory() {
        assertEquals(256, effectiveCacheMb(AppSettingsData()) { 256 })
    }
}
