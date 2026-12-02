// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

// The machinery the hidden, manual, pinned and renamed speaker stores share: a JSON object keyed by UDN in one file under the data
// directory, read tolerantly, kept in insertion order, and written atomically one writer at a time. Each store keeps only its
// entry codec and its rules.

import dev.t2u.upnp.AtomicWriteOptions
import dev.t2u.upnp.writeTextAtomic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.NoSuchFileException

private val prettyJson = Json { prettyPrint = true }

/**
 * One keyed file. [encode] turns an entry into the JSON object written under its key. [onChange] is called with the live map,
 * with the lock held, after every load and every change, so the store that owns this one can publish its own views; it must
 * copy what it keeps. [warn] receives one line per problem and is never used for control flow.
 */
internal class JsonKeyedStore<V>(
    dataDir: File,
    fileName: String,
    private val warn: (String) -> Unit,
    private val encode: (V) -> JsonObject,
    private val onChange: (Map<String, V>) -> Unit,
) {
    val file = File(dataDir, fileName)
    private val lock = Any()
    private val items = LinkedHashMap<String, V>()
    private val writeMutex = Mutex()

    /**
     * Reads the file. [decode] gets each key and value in file order and the entries kept so far; it adds the entry to them or
     * calls [warn] itself. A missing file is empty; anything unreadable is ignored with a warning and loads empty.
     */
    fun load(decode: (udn: String, value: JsonElement, loaded: MutableMap<String, V>) -> Unit) {
        val loaded = LinkedHashMap<String, V>()
        try {
            val data = Json.parseToJsonElement(file.readText())
            if (data !is JsonObject) throw IllegalArgumentException("not a JSON object")
            for ((udn, value) in data) decode(udn, value, loaded)
        } catch (_: FileNotFoundException) {
            // nothing saved yet
        } catch (_: NoSuchFileException) {
        } catch (e: Exception) {
            warn("Ignoring unreadable $file: ${e.message}")
            loaded.clear()
        }
        synchronized(lock) {
            items.clear()
            items.putAll(loaded)
            onChange(items)
        }
    }

    /**
     * Runs [block] on the entries with the lock held. When it returns true the change is published and the file is written
     * (every writer in turn, so the last one writes every entry); when it returns false nothing is published or written.
     * Returns what [block] returned.
     */
    suspend fun change(block: (MutableMap<String, V>) -> Boolean): Boolean {
        val changed = synchronized(lock) {
            val result = block(items)
            if (result) onChange(items)
            result
        }
        if (changed) persist()
        return changed
    }

    private suspend fun persist() {
        // Several writes share one temp file, so run them one at a time; the snapshot is taken inside the mutex, so the last
        // writer always writes every entry.
        writeMutex.withLock {
            val current = synchronized(lock) { LinkedHashMap(items) }
            try {
                withContext(Dispatchers.IO) {
                    val json = JsonObject(current.mapValues { (_, entry) -> encode(entry) })
                    writeTextAtomic(file, prettyJson.encodeToString(JsonObject.serializer(), json), AtomicWriteOptions.RENDERER)
                }
            } catch (e: IOException) {
                warn("Could not save $file: ${e.message}")
            }
        }
    }
}
