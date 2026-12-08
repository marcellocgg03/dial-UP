// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

// The speakers the author hid from the cast menus. The set lives in <dataDir>/hidden.json next to
// ports.json, as a JSON object keyed by UDN: {"uuid": {"name": "Kitchen", "address": "192.168.1.20"}}. The name and address are
// kept only so the Hidden section can show something the author recognises while the speaker is not running.

import dev.t2u.lounge.PlayerStatus
import dev.t2u.upnp.isPrivateLanAddress
import dev.t2u.upnp.parseIpv4Literal
import dev.t2u.upnp.stringOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** The hidden set never holds more than this many speakers (a damaged or runaway file cannot grow it). */
const val MAX_HIDDEN = 128

/** A speaker the author hid: its UDN and what it was called and where it was when it was hidden. */
data class HiddenSpeaker(val udn: String, val name: String, val address: String)

/**
 * The hidden set. [warn] receives one line per problem (unreadable file, dropped entry, refused add, failed write); it is
 * never used for control flow and nothing here throws on a bad file. [contains] reads a volatile snapshot, so the registry
 * can ask from any thread without a lock.
 */
class HiddenSpeakers(dataDir: File, private val warn: (String) -> Unit = {}) {
    @Volatile private var snapshot: Set<String> = emptySet()

    private val _entries = MutableStateFlow<List<HiddenSpeaker>>(emptyList())

    /** The hidden speakers in the order they were hidden; follows every add and remove. */
    val entries: StateFlow<List<HiddenSpeaker>> = _entries.asStateFlow()

    private val store = JsonKeyedStore<HiddenSpeaker>(
        dataDir,
        "hidden.json",
        warn,
        { e -> JsonObject(mapOf("name" to JsonPrimitive(e.name), "address" to JsonPrimitive(e.address))) },
    ) { items ->
        snapshot = items.keys.toSet()
        _entries.value = items.values.toList()
    }

    /** Reads hidden.json. A missing file is empty; anything unreadable is ignored with a warning. */
    fun load(): HiddenSpeakers {
        store.load { udn, value, loaded ->
            val name = (value as? JsonObject)?.stringOrNull("name")
            val address = (value as? JsonObject)?.stringOrNull("address")
            when {
                name == null || address == null ->
                    warn("Ignoring entry '$udn' in ${store.file}: it needs a string name and a string address")
                loaded.size >= MAX_HIDDEN ->
                    warn("Ignoring entry '$udn' in ${store.file}: more than $MAX_HIDDEN hidden speakers")
                else -> loaded[udn] = HiddenSpeaker(udn, name, address)
            }
        }
        return this
    }

    /** True when [udn] is hidden. Safe from any thread. */
    fun contains(udn: String): Boolean = udn in snapshot

    /**
     * Hides [entry] (a second add of the same UDN refreshes its name and address) and writes the file. False, with a warning,
     * when [MAX_HIDDEN] other speakers are hidden already.
     */
    suspend fun add(entry: HiddenSpeaker): Boolean {
        val accepted = store.change { items ->
            if (entry.udn !in items && items.size >= MAX_HIDDEN) {
                false
            } else {
                items[entry.udn] = entry
                true
            }
        }
        if (!accepted) warn("Not hiding '${entry.udn}': $MAX_HIDDEN speakers are hidden already")
        return accepted
    }

    /** Brings [udn] back and writes the file. False when it was not hidden. */
    suspend fun remove(udn: String): Boolean = store.change { it.remove(udn) != null }
}

/** The manual list never holds more than this many speakers (a damaged or runaway file cannot grow it). */
const val MAX_MANUAL = 32

/** A speaker the author added by typing its IPv4 address, kept so it is probed at every start. */
data class ManualSpeaker(val ip: String, val udn: String, val name: String, val location: String)

/**
 * The speakers added by address, in `<dataDir>/manual.json` as a JSON object keyed by UDN:
 * {"uuid": {"ip": "192.168.1.40", "name": "Kitchen", "location": "http://192.168.1.40:1400/xml/device_description.xml"}}.
 * The bridge probes every entry at start (through the same guards as the first add) so the card is back without adding it again.
 * [warn] receives one line per problem and is never used for control flow; nothing here throws on a bad file.
 */
class ManualSpeakers(dataDir: File, private val warn: (String) -> Unit = {}) {
    private val _entries = MutableStateFlow<List<ManualSpeaker>>(emptyList())

    /** The saved speakers in the order they were added; follows every add and remove. */
    val entries: StateFlow<List<ManualSpeaker>> = _entries.asStateFlow()

    private val store = JsonKeyedStore<ManualSpeaker>(
        dataDir,
        "manual.json",
        warn,
        { e ->
            JsonObject(
                mapOf("ip" to JsonPrimitive(e.ip), "name" to JsonPrimitive(e.name), "location" to JsonPrimitive(e.location)),
            )
        },
    ) { items -> _entries.value = items.values.toList() }

    /** Reads manual.json. A missing file is empty; anything unreadable is ignored with a warning. */
    fun load(): ManualSpeakers {
        store.load { udn, value, loaded ->
            val ip = (value as? JsonObject)?.stringOrNull("ip")
            val name = (value as? JsonObject)?.stringOrNull("name")
            val location = (value as? JsonObject)?.stringOrNull("location")
            when {
                ip == null || name == null || location == null || udn.isEmpty() || location.isEmpty() ->
                    warn("Ignoring entry '$udn' in ${store.file}: it needs a UDN and a string ip, name and location")
                !validAddress(ip) ->
                    warn("Ignoring entry '$udn' in ${store.file}: '$ip' is not a private LAN IPv4 address")
                loaded.size >= MAX_MANUAL && udn !in loaded && loaded.values.none { it.ip == ip } ->
                    warn("Ignoring entry '$udn' in ${store.file}: more than $MAX_MANUAL manual speakers")
                else -> {
                    loaded.entries.removeIf { it.key == udn || it.value.ip == ip }
                    loaded[udn] = ManualSpeaker(ip, udn, name, location)
                }
            }
        }
        return this
    }

    /**
     * Saves [entry], replacing an entry with the same UDN or the same address, and writes the file. False, with a warning, when
     * the address is not a private LAN IPv4 literal or [MAX_MANUAL] other speakers are saved already.
     */
    suspend fun add(entry: ManualSpeaker): Boolean {
        var refusal: String? = null
        val accepted = store.change { items ->
            val replaced = items.values.count { it.udn == entry.udn || it.ip == entry.ip }
            when {
                !validAddress(entry.ip) -> refusal = "'${entry.ip}' is not a private LAN IPv4 address"
                replaced == 0 && items.size >= MAX_MANUAL -> refusal = "$MAX_MANUAL renderers are saved already"
                else -> {
                    items.entries.removeIf { it.key == entry.udn || it.value.ip == entry.ip }
                    items[entry.udn] = entry
                }
            }
            refusal == null
        }
        if (!accepted) warn("Not saving '${entry.udn}': $refusal")
        return accepted
    }

    /** The address is re-checked here, so a damaged file or a careless caller cannot save an aim at a public address. */
    private fun validAddress(ip: String): Boolean {
        val parsed = parseIpv4Literal(ip) ?: return false
        return isPrivateLanAddress(parsed)
    }

    /**
     * Saves the name the card shows now (a group name, or its own after an ungroup). False when [udn] is not saved
     * or the name is the same.
     */
    suspend fun refreshName(udn: String, name: String): Boolean = store.change { items ->
        val e = items[udn]
        if (e == null || e.name == name) false else { items[udn] = e.copy(name = name); true }
    }

    /** Forgets [udn] and writes the file. False when it was not saved. */
    suspend fun remove(udn: String): Boolean = store.change { it.remove(udn) != null }
}

/**
 * The greyed card of every saved renderer whose UDN is not in [hidden], in the saved order: idle, no track,
 * no navigation, not online, marked manual. A hidden saved renderer stays in manual.json but is not listed: a hidden one must
 * not come back as a greyed card, with the bridge on or off. The card shows the saved name as it is: that is the name the live
 * card showed last, or the one [offlineName] made at a rename made while the speaker was not running.
 */
fun savedSpeakerCards(saved: List<ManualSpeaker>, hidden: Set<String>): List<SpeakerUi> =
    saved.filter { it.udn !in hidden }.map { entry ->
        SpeakerUi(
            udn = entry.udn,
            name = entry.name,
            address = entry.ip,
            status = PlayerStatus.IDLE,
            track = null,
            error = null,
            hasPrevious = false,
            hasNext = false,
            queueHasCurrent = false,
            position = null,
            online = false,
            manual = true,
        )
    }

/** The pinned set never holds more than this many speakers (a damaged or runaway file cannot grow it). */
const val MAX_PINNED = 64

/** A speaker the author pinned: its UDN and what it was called and where it was, so a greyed card can show it with the bridge off. */
data class PinnedSpeaker(val udn: String, val name: String, val address: String)

/**
 * The pinned speakers, in `<dataDir>/pinned.json` as a JSON object keyed by UDN: {"uuid": {"name": "Kitchen", "address":
 * "192.168.1.20"}}, in the order they were pinned. [warn] receives one line per problem and is never used for control flow;
 * nothing here throws on a bad file.
 */
class PinnedSpeakers(dataDir: File, private val warn: (String) -> Unit = {}) {
    private val _entries = MutableStateFlow<List<PinnedSpeaker>>(emptyList())

    /** The pinned speakers in the order they were pinned; follows every add and remove. */
    val entries: StateFlow<List<PinnedSpeaker>> = _entries.asStateFlow()

    private val store = JsonKeyedStore<PinnedSpeaker>(
        dataDir,
        "pinned.json",
        warn,
        { e -> JsonObject(mapOf("name" to JsonPrimitive(e.name), "address" to JsonPrimitive(e.address))) },
    ) { items -> _entries.value = items.values.toList() }

    /** Reads pinned.json. A missing file is empty; anything unreadable is ignored with a warning. */
    fun load(): PinnedSpeakers {
        store.load { udn, value, loaded ->
            val name = (value as? JsonObject)?.stringOrNull("name")
            val address = (value as? JsonObject)?.stringOrNull("address")
            when {
                name == null || address == null || udn.isEmpty() ->
                    warn("Ignoring entry '$udn' in ${store.file}: it needs a UDN and a string name and address")
                loaded.size >= MAX_PINNED -> warn("Ignoring entry '$udn' in ${store.file}: more than $MAX_PINNED pinned speakers")
                else -> loaded[udn] = PinnedSpeaker(udn, name, address)
            }
        }
        return this
    }

    /**
     * Pins [entry] (a second pin of the same UDN keeps its place and refreshes its name and address) and writes the file. False,
     * with a warning, when [MAX_PINNED] other speakers are pinned already.
     */
    suspend fun add(entry: PinnedSpeaker): Boolean {
        val accepted = store.change { items ->
            if (entry.udn !in items && items.size >= MAX_PINNED) {
                false
            } else {
                items[entry.udn] = entry
                true
            }
        }
        if (!accepted) warn("Not pinning '${entry.udn}': $MAX_PINNED speakers are pinned already")
        return accepted
    }

    /**
     * Saves the name the card shows now (a group name, or its own after an ungroup). False when [udn] is not pinned
     * or the name is the same.
     */
    suspend fun refreshName(udn: String, name: String): Boolean = store.change { items ->
        val e = items[udn]
        if (e == null || e.name == name) false else { items[udn] = e.copy(name = name); true }
    }

    /** Unpins [udn] and writes the file. False when it was not pinned. */
    suspend fun remove(udn: String): Boolean = store.change { it.remove(udn) != null }
}

/**
 * The name to save for a speaker renamed to [userName] while it is not running: [prefix] in front, as the live card would
 * show it. Null for a name no speaker takes.
 */
fun offlineName(prefix: String, userName: String): String? =
    cleanRendererName(userName)?.let { receiverName(nameTemplateFor(prefix), it, "", "") }

/** An offline card for a pinned speaker that is not saved by address: shown, greyed, while the bridge's own list is not. */
fun pinnedSpeakerCard(entry: PinnedSpeaker): SpeakerUi =
    SpeakerUi(
        udn = entry.udn,
        name = entry.name,
        address = entry.address,
        status = PlayerStatus.IDLE,
        track = null,
        error = null,
        hasPrevious = false,
        hasNext = false,
        queueHasCurrent = false,
        position = null,
        online = false,
        manual = false,
    )
