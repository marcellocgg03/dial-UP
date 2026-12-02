// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

// Renaming: the names the author gave their renderers. The map lives in <dataDir>/names.json next to
// hidden.json and manual.json, as a JSON object keyed by UDN: {"uuid": {"name": "Kitchen"}}. A user name replaces the whole shown
// name (card and DIAL friendly name) exactly as typed, trimmed. Matching (hide, manual, ports, the name filter) never uses it.

import dev.t2u.upnp.stringOrNull
import dev.t2u.upnp.stripInvalidXmlChars
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** A UPnP friendlyName "should be < 64 characters"; counted in code points, so an emoji counts once. */
const val MAX_RENDERER_NAME = 63

/** T-dcg-02: the names map never holds more than this many renderers (a damaged or runaway file cannot grow it). */
const val MAX_NAMES = 128

/**
 * Why [raw] cannot be a renderer name, or null when it can: blank, a control character (line break, tab; so none can reach an
 * XML body or a log line), or more than [MAX_RENDERER_NAME] characters. The text is judged trimmed.
 */
fun rendererNameProblem(raw: String): String? {
    val text = raw.trim()
    return when {
        text.isEmpty() -> "Enter a name"
        text.any { Character.isISOControl(it) } -> "No line breaks or tabs"
        text.codePointCount(0, text.length) > MAX_RENDERER_NAME -> "At most $MAX_RENDERER_NAME characters"
        else -> null
    }
}

/**
 * [raw] as text that is safe to show and to put in an XML document: characters outside XML 1.0 are dropped, other control
 * characters (line breaks, tabs) become a space, the result is trimmed and cut to [maxCodePoints] code points. The one cleaner
 * for a name that comes from a speaker and for the author's prefix.
 */
fun cleanDisplayName(raw: String, maxCodePoints: Int = MAX_RENDERER_NAME): String {
    val text = stripInvalidXmlChars(raw).map { if (Character.isISOControl(it)) ' ' else it }.joinToString("").trim()
    if (text.codePointCount(0, text.length) <= maxCodePoints) return text
    return text.substring(0, text.offsetByCodePoints(0, maxCodePoints)).trim()
}

/** The trimmed [raw] when it is a usable name, else null. */
fun cleanRendererName(raw: String): String? = if (rendererNameProblem(raw) == null) raw.trim() else null

/** The name a renderer shows: the cleaned [userName] when there is a usable one, else the [describedName]. */
fun shownRendererName(userName: String?, describedName: String): String =
    userName?.let { cleanRendererName(it) } ?: describedName

/**
 * The renderer names. [warn] receives one line per problem (unreadable file, dropped entry, refused set, failed write); it is
 * never used for control flow and nothing here throws on a bad file. [get] reads a volatile snapshot, so a renderer can ask from
 * any thread without a lock.
 */
class RendererNames(dataDir: File, private val warn: (String) -> Unit = {}) {
    @Volatile private var snapshot: Map<String, String> = emptyMap()

    private val _entries = MutableStateFlow<Map<String, String>>(emptyMap())

    /** The names by UDN in the order they were set; follows every set and remove. */
    val entries: StateFlow<Map<String, String>> = _entries.asStateFlow()

    private val store = JsonKeyedStore<String>(
        dataDir,
        "names.json",
        warn,
        { name -> JsonObject(mapOf("name" to JsonPrimitive(name))) },
    ) { items ->
        snapshot = LinkedHashMap(items)
        _entries.value = snapshot
    }

    /** Reads names.json. A missing file is empty; anything unreadable is ignored with a warning. */
    fun load(): RendererNames {
        store.load { udn, value, loaded ->
            val name = (value as? JsonObject)?.stringOrNull("name")?.let { cleanRendererName(it) }
            when {
                name == null -> warn("Ignoring entry '$udn' in ${store.file}: it needs a usable string name")
                loaded.size >= MAX_NAMES -> warn("Ignoring entry '$udn' in ${store.file}: more than $MAX_NAMES named renderers")
                else -> loaded[udn] = name
            }
        }
        return this
    }

    /** The name of [udn], or null. Safe from any thread. */
    fun get(udn: String): String? = snapshot[udn]

    /**
     * Names [udn] [raw] (trimmed) and writes the file. False, with a warning, when the name is unusable or [MAX_NAMES] other
     * renderers are named already.
     */
    suspend fun set(udn: String, raw: String): Boolean {
        val name = cleanRendererName(raw)
        if (name == null) {
            warn("Not naming '$udn': ${rendererNameProblem(raw)}")
            return false
        }
        val accepted = store.change { items ->
            if (udn !in items && items.size >= MAX_NAMES) {
                false
            } else {
                items[udn] = name
                true
            }
        }
        if (!accepted) warn("Not naming '$udn': $MAX_NAMES renderers are named already")
        return accepted
    }

    /** Forgets the name of [udn] and writes the file. False when it had none. */
    suspend fun remove(udn: String): Boolean = store.change { it.remove(udn) != null }
}
