// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

// The shared keyed JSON-file store behind the speaker stores: tolerant load, ordered entries, atomic one-at-a-time writes.

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JsonKeyedStoreTest {
    @TempDir lateinit var dir: File

    private val warnings = CopyOnWriteArrayList<String>()
    private var published: List<Pair<String, String>> = emptyList()

    private fun store() = JsonKeyedStore<String>(
        dir,
        "keyed.json",
        { warnings.add(it) },
        { JsonObject(mapOf("v" to JsonPrimitive(it))) },
        { published = it.toList() },
    )

    private fun JsonKeyedStore<String>.loadAll() = load { udn, value, loaded ->
        val v = ((value as? JsonObject)?.get("v") as? JsonPrimitive)?.content
        if (v == null) warnings.add("Ignoring entry '$udn'") else loaded[udn] = v
    }

    @Test
    @DisplayName("a missing file loads empty with no warning")
    fun missingFile() {
        store().loadAll()
        assertTrue(published.isEmpty())
        assertTrue(warnings.isEmpty(), warnings.toString())
    }

    @Test
    @DisplayName("a file that is not a JSON object warns and loads empty")
    fun notAnObject() {
        File(dir, "keyed.json").writeText("[1, 2]")
        store().loadAll()
        assertTrue(published.isEmpty())
        assertEquals(listOf("Ignoring unreadable ${File(dir, "keyed.json")}: not a JSON object"), warnings.toList())
    }

    @Test
    @DisplayName("broken JSON warns once and loads empty")
    fun brokenJson() {
        File(dir, "keyed.json").writeText("{ not json")
        store().loadAll()
        assertTrue(published.isEmpty())
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings[0].startsWith("Ignoring unreadable ${File(dir, "keyed.json")}: "), warnings[0])
    }

    @Test
    @DisplayName("a decode that throws drops everything loaded so far")
    fun decodeThrows() {
        File(dir, "keyed.json").writeText("""{"a": {"v": "1"}, "b": {"v": "2"}}""")
        store().load { udn, _, loaded ->
            if (udn == "b") throw IllegalStateException("boom")
            loaded[udn] = "x"
        }
        assertTrue(published.isEmpty())
        assertEquals(listOf("Ignoring unreadable ${File(dir, "keyed.json")}: boom"), warnings.toList())
    }

    @Test
    @DisplayName("entries keep insertion order, a refused change writes nothing, and a write leaves no temp file")
    fun orderRefusalAndNoTempFile() = runBlocking {
        val s = store()
        s.loadAll()
        assertTrue(s.change { it["b"] = "2"; true })
        assertTrue(s.change { it["a"] = "1"; true })
        assertFalse(s.change { false })
        assertEquals(listOf("b" to "2", "a" to "1"), published)
        assertEquals(listOf("keyed.json"), dir.list()!!.sorted())

        val again = store()
        again.loadAll()
        assertEquals(listOf("b" to "2", "a" to "1"), published)
    }

    @Test
    @DisplayName("two writes started together leave a file with every entry")
    fun twoWritersKeepEveryEntry() = runBlocking {
        val s = store()
        s.loadAll()
        listOf("a", "b", "c", "d").map { key ->
            async(Dispatchers.Default) { s.change { it[key] = key; true } }
        }.awaitAll()
        val again = store()
        again.loadAll()
        assertEquals(setOf("a", "b", "c", "d"), published.map { it.first }.toSet())
        assertEquals(listOf("keyed.json"), dir.list()!!.sorted())
    }
}
