// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

// The exact text each speaker store writes to its file, and what each says about a bad entry, pinned so the stores can share
// one implementation without changing a byte on the phone.

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals

class SpeakerStoreFilesTest {
    @TempDir lateinit var dir: File

    private val warnings = CopyOnWriteArrayList<String>()
    private val warn: (String) -> Unit = { warnings.add(it) }

    @Test
    @DisplayName("hidden.json holds name and address per UDN, pretty printed, in the order hidden")
    fun hiddenFileText() = runBlocking {
        val s = HiddenSpeakers(dir, warn).load()
        s.add(HiddenSpeaker("uuid:a", "Küche \"left\"", "192.168.1.20"))
        s.add(HiddenSpeaker("uuid:b", "Deck", "192.168.1.21"))
        s.add(HiddenSpeaker("uuid:a", "Kitchen", "192.168.1.22"))
        val expected = """
            {
                "uuid:a": {
                    "name": "Kitchen",
                    "address": "192.168.1.22"
                },
                "uuid:b": {
                    "name": "Deck",
                    "address": "192.168.1.21"
                }
            }
        """.trimIndent()
        assertEquals(expected, File(dir, "hidden.json").readText())
        assertEquals(listOf("hidden.json"), dir.list()!!.sorted())
    }

    @Test
    @DisplayName("hidden.json: a bad entry is dropped with the usual warning and the good one stays")
    fun hiddenBadEntry() {
        File(dir, "hidden.json").writeText("""{"bad": {"name": "x"}, "good": {"name": "Kitchen", "address": "192.168.1.20"}}""")
        val s = HiddenSpeakers(dir, warn).load()
        assertEquals(listOf(HiddenSpeaker("good", "Kitchen", "192.168.1.20")), s.entries.value)
        assertEquals(
            listOf("Ignoring entry 'bad' in ${File(dir, "hidden.json")}: it needs a string name and a string address"),
            warnings.toList(),
        )
    }

    @Test
    @DisplayName("manual.json holds ip, name and location per UDN; an add with the same address replaces and moves to the end")
    fun manualFileText() = runBlocking {
        val s = ManualSpeakers(dir, warn).load()
        s.add(ManualSpeaker("192.168.1.40", "uuid:a", "Kitchen", "http://192.168.1.40:1400/xml/device_description.xml"))
        s.add(ManualSpeaker("192.168.1.41", "uuid:b", "Deck", "http://192.168.1.41:1400/xml/device_description.xml"))
        s.add(ManualSpeaker("192.168.1.40", "uuid:c", "Küche", "http://192.168.1.40:1400/xml/device_description.xml"))
        val expected = """
            {
                "uuid:b": {
                    "ip": "192.168.1.41",
                    "name": "Deck",
                    "location": "http://192.168.1.41:1400/xml/device_description.xml"
                },
                "uuid:c": {
                    "ip": "192.168.1.40",
                    "name": "Küche",
                    "location": "http://192.168.1.40:1400/xml/device_description.xml"
                }
            }
        """.trimIndent()
        assertEquals(expected, File(dir, "manual.json").readText())
        assertEquals(listOf("manual.json"), dir.list()!!.sorted())
    }

    @Test
    @DisplayName("manual.json: a public address and a missing field are dropped with the usual warnings")
    fun manualBadEntries() {
        File(dir, "manual.json").writeText(
            """
            {
              "pub": {"ip": "8.8.8.8", "name": "x", "location": "http://8.8.8.8/d.xml"},
              "none": {"ip": "192.168.1.40", "name": "x"},
              "good": {"ip": "192.168.1.41", "name": "Deck", "location": "http://192.168.1.41:1400/d.xml"}
            }
            """.trimIndent(),
        )
        val s = ManualSpeakers(dir, warn).load()
        assertEquals(listOf("good"), s.entries.value.map { it.udn })
        val file = File(dir, "manual.json")
        assertEquals(
            listOf(
                "Ignoring entry 'pub' in $file: '8.8.8.8' is not a private LAN IPv4 address",
                "Ignoring entry 'none' in $file: it needs a UDN and a string ip, name and location",
            ),
            warnings.toList(),
        )
    }

    @Test
    @DisplayName("pinned.json holds name and address per UDN, pretty printed; a second pin keeps its place")
    fun pinnedFileText() = runBlocking {
        val s = PinnedSpeakers(dir, warn).load()
        s.add(PinnedSpeaker("uuid:a", "Kitchen", "192.168.1.20"))
        s.add(PinnedSpeaker("uuid:b", "Deck", "192.168.1.21"))
        s.add(PinnedSpeaker("uuid:a", "Küche", "192.168.1.22"))
        val expected = """
            {
                "uuid:a": {
                    "name": "Küche",
                    "address": "192.168.1.22"
                },
                "uuid:b": {
                    "name": "Deck",
                    "address": "192.168.1.21"
                }
            }
        """.trimIndent()
        assertEquals(expected, File(dir, "pinned.json").readText())
        assertEquals(listOf("pinned.json"), dir.list()!!.sorted())
    }

    @Test
    @DisplayName("pinned.json: a bad entry is dropped with the usual warning and the good one stays")
    fun pinnedBadEntry() {
        File(dir, "pinned.json").writeText("""{"bad": {"address": "192.168.1.20"}, "good": {"name": "Kitchen", "address": "192.168.1.20"}}""")
        val s = PinnedSpeakers(dir, warn).load()
        assertEquals(listOf("good"), s.entries.value.map { it.udn })
        assertEquals(
            listOf("Ignoring entry 'bad' in ${File(dir, "pinned.json")}: it needs a UDN and a string name and address"),
            warnings.toList(),
        )
    }

    @Test
    @DisplayName("names.json holds one name object per UDN, trimmed, in the order set")
    fun namesFileText() = runBlocking {
        val s = RendererNames(dir, warn).load()
        s.set("uuid:a", "  Kitchen  ")
        s.set("uuid:b", "Küche \"2\"")
        s.set("uuid:a", "Kitchen 2")
        val expected = """
            {
                "uuid:a": {
                    "name": "Kitchen 2"
                },
                "uuid:b": {
                    "name": "Küche \"2\""
                }
            }
        """.trimIndent()
        assertEquals(expected, File(dir, "names.json").readText())
        assertEquals(listOf("names.json"), dir.list()!!.sorted())
    }

    @Test
    @DisplayName("names.json: an unusable name is dropped with the usual warning and the good one stays")
    fun namesBadEntry() {
        File(dir, "names.json").writeText("""{"bad": {"name": "   "}, "good": {"name": " Kitchen "}}""")
        val s = RendererNames(dir, warn).load()
        assertEquals(mapOf("good" to "Kitchen"), s.entries.value)
        assertEquals(
            listOf("Ignoring entry 'bad' in ${File(dir, "names.json")}: it needs a usable string name"),
            warnings.toList(),
        )
    }
}
