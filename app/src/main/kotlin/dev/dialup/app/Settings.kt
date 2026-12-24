package dev.dialup.app

import dev.dialup.app.model.UpdateChannel
import android.content.Context
import dev.t2u.dial.DialAccessMode
import dev.t2u.media.YTDLP_CHANNELS
import dev.t2u.renderer.cleanDisplayName
import dev.t2u.upnp.AtomicWriteOptions
import dev.t2u.upnp.writeTextAtomic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.io.IOException

const val SETTINGS_FILE = "settings.json"

/**
 * Default DIAL access mode: phone only. The single place to flip if a measurement shows YouTube does not
 * list phone-only receivers.
 */
val DEFAULT_DIAL_ACCESS = DialAccessMode.PHONE

/** The speaker emoji every cast-menu name starts with unless the author changes it. */
const val DEFAULT_NAME_PREFIX = "🔊"

/** The longest prefix the Settings field takes, in characters. */
const val MAX_NAME_PREFIX_LENGTH = 16

/** The app's light or dark look. UI-only: the bridge never reads it, and it is not a config.json override. */
enum class ThemeMode(val wire: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark"),
    ;

    companion object {
        /** The mode for a wire name, or null for anything else (the match is case-sensitive). */
        fun fromWire(s: String?): ThemeMode? = entries.firstOrNull { it.wire == s }
    }
}

/** The theme of a fresh install: follow the phone's light or dark setting. */
val DEFAULT_THEME = ThemeMode.SYSTEM

/** Whether the app draws dark for [mode], given the phone's own dark setting [systemDark]. */
fun useDarkTheme(mode: ThemeMode, systemDark: Boolean): Boolean = when (mode) {
    ThemeMode.SYSTEM -> systemDark
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

/**
 * Everything the app's own screens can change, as kept in `files/settings.json`. The first three fields
 * always have a value; the nullable ones are overrides of config.json keys, written only once the author sets them in
 * the app. A null field means "config.json or the built-in default decides".
 */
data class AppSettingsData(
    val bridgeEnabled: Boolean = true,
    val dialAccess: DialAccessMode = DEFAULT_DIAL_ACCESS,
    val clearOnCastEnd: Boolean = false,

    /** Minutes a cast may stay paused before it is ended; 0 is never. One of [IDLE_DISCONNECT_MINUTES]. Read live. */
    val idleDisconnectMin: Int = 0,
    val showAudioFormat: Boolean = false,

    /** The text before a speaker's own name in the cast menu. Empty is allowed. Read live; a change renames the running speakers. */
    val namePrefix: String = DEFAULT_NAME_PREFIX,
    val theme: ThemeMode = DEFAULT_THEME,
    /** App-only: whether opening the app checks GitHub for a newer DialUP release. Not a config.json override. */
    val updateCheckEnabled: Boolean = true,
    /** App-only: whether yt-dlp updates itself once a day (never during a cast). Update now works either way. */
    val ytdlpAutoUpdate: Boolean = true,
    /** App-only: a new install has been asked once, at first launch, whether yt-dlp may be updated. Any answer sets it; an earlier install counts as asked. */
    val ytdlpConsentAsked: Boolean = false,
    /** App-only: which DialUP releases the update check follows (stable, or also the nightly builds). */
    val updateChannel: UpdateChannel = UpdateChannel.STABLE,
    /**
     * Which generation of built-in defaults this install was created under. 0 is a file written before the field existed; the app
     * stamps [DEFAULTS_VERSION] once, so a default that changes later can be kept for installs made before the change.
     */
    val defaultsVersion: Int = 0,
    val logEnabled: Boolean? = null,
    val prefetch: Boolean? = null,
    val gapless: Boolean? = null,
    val cacheMb: Int? = null,
    val outputFormat: String? = null,
    val ytdlpChannel: String? = null,
) {
    /** The one rule for an update nobody asked for: the daily switch is on and the first-launch question has been answered. */
    val ytdlpMayAutoUpdate: Boolean get() = ytdlpAutoUpdate && ytdlpConsentAsked
}

/**
 * What [parseSettings] found: the usable [data], the keys this version does not know ([extras], kept on write) and the
 * [problems], key names only, never values (a value may be a secret).
 */
data class ParsedSettings(
    val data: AppSettingsData,
    val extras: Map<String, JsonElement>,
    val problems: List<String>,
)

/** The cache size range Config.validate accepts, in MiB. */
private val CACHE_MB_RANGE = 0..32768

/** The idle times the app offers, in minutes (0 is off). A saved value outside this list is a problem and is ignored. */
val IDLE_DISCONNECT_MINUTES: List<Int> = listOf(0, 15, 30, 60, 120)

/** The app's selectable formats, plus the old automatic value for migration. */
val SETTINGS_OUTPUT_FORMATS = setOf("auto", "streaming", "direct", "mp4")

private const val KEY_BRIDGE_ENABLED = "bridgeEnabled"
private const val KEY_DIAL_ACCESS = "dialAccess"
private const val KEY_CLEAR_ON_CAST_END = "clearOnCastEnd"
private const val KEY_IDLE_DISCONNECT = "idleDisconnectMin"
private const val KEY_SHOW_AUDIO_FORMAT = "showAudioFormat"
private const val KEY_NAME_PREFIX = "namePrefix"
private const val KEY_THEME = "theme"
private const val KEY_UPDATE_CHECK = "updateCheckEnabled"
private const val KEY_YTDLP_AUTO = "ytdlpAutoUpdate"
private const val KEY_YTDLP_CONSENT = "ytdlpConsentAsked"
private const val KEY_UPDATE_CHANNEL = "updateChannel"
private const val KEY_LOG_ENABLED = "logEnabled"
private const val KEY_GAPLESS = "gapless"
private const val KEY_PREFETCH = "prefetch"
private const val KEY_DEFAULTS_VERSION = "defaultsVersion"
private const val KEY_CACHE_MB = "cacheMb"
private const val KEY_OUTPUT_FORMAT = "outputFormat"
private const val KEY_YTDLP_CHANNEL = "ytdlpChannel"

private val KNOWN_KEYS = setOf(
    KEY_BRIDGE_ENABLED, KEY_DIAL_ACCESS, KEY_CLEAR_ON_CAST_END, KEY_IDLE_DISCONNECT, KEY_SHOW_AUDIO_FORMAT, KEY_NAME_PREFIX, KEY_THEME, KEY_UPDATE_CHECK, KEY_YTDLP_AUTO, KEY_YTDLP_CONSENT, KEY_UPDATE_CHANNEL, KEY_LOG_ENABLED,
    KEY_PREFETCH, KEY_GAPLESS, KEY_DEFAULTS_VERSION, KEY_CACHE_MB, KEY_OUTPUT_FORMAT, KEY_YTDLP_CHANNEL,
)

/** Keys of settings that no longer exist; they are dropped from the file at the next write instead of being kept as extras. */
private val RETIRED_KEYS = setOf("notifyGuests")

/**
 * The nullable override keys of [data] that are set, in a stable order. Names only. The theme and the update check are app-only
 * and never listed.
 */
fun settingsOverrideKeys(data: AppSettingsData): List<String> = buildList {
    if (data.logEnabled != null) add(KEY_LOG_ENABLED)
    if (data.prefetch != null) add(KEY_PREFETCH)
    if (data.gapless != null) add(KEY_GAPLESS)
    if (data.cacheMb != null) add(KEY_CACHE_MB)
    if (data.outputFormat != null) add(KEY_OUTPUT_FORMAT)
    if (data.ytdlpChannel != null) add(KEY_YTDLP_CHANNEL)
}

/**
 * Turns the text of settings.json into [AppSettingsData]. Pure: it never throws. Text that is not a JSON object gives
 * the defaults, with the build's yt-dlp auto-update default, and one problem; a key with a wrong type or value falls
 * back alone and adds its name to the problems.
 *
 * [ytdlpAutoDefault] is what the automatic yt-dlp update is when the file does not say: on, but off in an F-Droid build.
 * A damaged file must not turn on a remote-code download in a build that promised it off, so the not-an-object result
 * carries it too.
 */
fun parseSettings(text: String, ytdlpAutoDefault: Boolean = !BuildConfigFacts.fdroid): ParsedSettings {
    val o = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: return ParsedSettings(AppSettingsData(ytdlpAutoUpdate = ytdlpAutoDefault), emptyMap(), listOf("settings.json"))
    val problems = mutableListOf<String>()
    var data = AppSettingsData(ytdlpAutoUpdate = ytdlpAutoDefault)

    fun bool(key: String): Boolean? {
        val e = o[key] ?: return null
        val b = (e as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
        if (b == null) problems += key
        return b
    }

    fun text(key: String, allowed: Set<String>): String? {
        val e = o[key] ?: return null
        val t = (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it in allowed }
        if (t == null) problems += key
        return t
    }

    bool(KEY_BRIDGE_ENABLED)?.let { data = data.copy(bridgeEnabled = it) }
    o[KEY_DIAL_ACCESS]?.let { e ->
        val mode = (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { DialAccessMode.fromWire(it) }
        if (mode != null) data = data.copy(dialAccess = mode) else problems += KEY_DIAL_ACCESS
    }
    bool(KEY_CLEAR_ON_CAST_END)?.let { data = data.copy(clearOnCastEnd = it) }
    o[KEY_IDLE_DISCONNECT]?.let { e ->
        val n = (e as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it in IDLE_DISCONNECT_MINUTES }
        if (n != null) data = data.copy(idleDisconnectMin = n) else problems += KEY_IDLE_DISCONNECT
    }
    bool(KEY_SHOW_AUDIO_FORMAT)?.let { data = data.copy(showAudioFormat = it) }
    o[KEY_NAME_PREFIX]?.let { e ->
        val text = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (text != null) data = data.copy(namePrefix = cleanDisplayName(text, MAX_NAME_PREFIX_LENGTH)) else problems += KEY_NAME_PREFIX
    }
    o[KEY_THEME]?.let { e ->
        val mode = (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { ThemeMode.fromWire(it) }
        if (mode != null) data = data.copy(theme = mode) else problems += KEY_THEME
    }
    bool(KEY_UPDATE_CHECK)?.let { data = data.copy(updateCheckEnabled = it) }
    bool(KEY_YTDLP_AUTO)?.let { data = data.copy(ytdlpAutoUpdate = it) }
    bool(KEY_YTDLP_CONSENT)?.let { data = data.copy(ytdlpConsentAsked = it) }
    o[KEY_UPDATE_CHANNEL]?.let { e ->
        val ch = (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { UpdateChannel.fromWire(it) }
        if (ch != null) data = data.copy(updateChannel = ch) else problems += KEY_UPDATE_CHANNEL
    }
    o[KEY_DEFAULTS_VERSION]?.let { e ->
        val n = (e as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it >= 0 }
        if (n != null) data = data.copy(defaultsVersion = n) else problems += KEY_DEFAULTS_VERSION
    }
    data = data.copy(logEnabled = bool(KEY_LOG_ENABLED), prefetch = bool(KEY_PREFETCH), gapless = bool(KEY_GAPLESS))
    o[KEY_CACHE_MB]?.let { e ->
        val n = (e as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it in CACHE_MB_RANGE }
        if (n != null) data = data.copy(cacheMb = n) else problems += KEY_CACHE_MB
    }
    data = data.copy(
        outputFormat = text(KEY_OUTPUT_FORMAT, SETTINGS_OUTPUT_FORMATS),
        ytdlpChannel = text(KEY_YTDLP_CHANNEL, YTDLP_CHANNELS),
    )
    return ParsedSettings(data, o.filterKeys { it !in KNOWN_KEYS && it !in RETIRED_KEYS }, problems)
}

/** The settings in [file], or the defaults when it is missing or unreadable. Never throws; problems are dropped here. */
fun readSettingsFile(file: File): AppSettingsData =
    try {
        if (file.isFile) parseSettings(file.readText()).data else AppSettingsData(ytdlpAutoUpdate = !BuildConfigFacts.fdroid)
    } catch (_: IOException) {
        AppSettingsData(ytdlpAutoUpdate = !BuildConfigFacts.fdroid)
    } catch (_: SecurityException) {
        AppSettingsData(ytdlpAutoUpdate = !BuildConfigFacts.fdroid)
    }

/** The JSON written for [data]: known keys in a stable order, null overrides and default switches left out. */
private fun settingsJson(data: AppSettingsData, extras: Map<String, JsonElement>, ytdlpAutoDefault: Boolean): JsonObject {
    val known = LinkedHashMap<String, JsonElement>()
    // The two plain switches and the theme are written only when they differ from the fresh-install default, so the file stays small.
    if (!data.bridgeEnabled) known[KEY_BRIDGE_ENABLED] = JsonPrimitive(false)
    known[KEY_DIAL_ACCESS] = JsonPrimitive(data.dialAccess.wire)
    if (data.clearOnCastEnd) known[KEY_CLEAR_ON_CAST_END] = JsonPrimitive(true)
    if (data.idleDisconnectMin != 0) known[KEY_IDLE_DISCONNECT] = JsonPrimitive(data.idleDisconnectMin)
    if (data.showAudioFormat) known[KEY_SHOW_AUDIO_FORMAT] = JsonPrimitive(true)
    if (data.namePrefix != DEFAULT_NAME_PREFIX) known[KEY_NAME_PREFIX] = JsonPrimitive(data.namePrefix)
    if (data.theme != DEFAULT_THEME) known[KEY_THEME] = JsonPrimitive(data.theme.wire)
    if (!data.updateCheckEnabled) known[KEY_UPDATE_CHECK] = JsonPrimitive(false)
    if (data.ytdlpAutoUpdate != ytdlpAutoDefault) known[KEY_YTDLP_AUTO] = JsonPrimitive(data.ytdlpAutoUpdate)
    if (data.ytdlpConsentAsked) known[KEY_YTDLP_CONSENT] = JsonPrimitive(true)
    if (data.updateChannel != UpdateChannel.STABLE) known[KEY_UPDATE_CHANNEL] = JsonPrimitive(data.updateChannel.wire)
    data.logEnabled?.let { known[KEY_LOG_ENABLED] = JsonPrimitive(it) }
    if (data.defaultsVersion > 0) known[KEY_DEFAULTS_VERSION] = JsonPrimitive(data.defaultsVersion)
    data.prefetch?.let { known[KEY_PREFETCH] = JsonPrimitive(it) }
    data.gapless?.let { known[KEY_GAPLESS] = JsonPrimitive(it) }
    data.cacheMb?.let { known[KEY_CACHE_MB] = JsonPrimitive(it) }
    data.outputFormat?.let { known[KEY_OUTPUT_FORMAT] = JsonPrimitive(it) }
    data.ytdlpChannel?.let { known[KEY_YTDLP_CHANNEL] = JsonPrimitive(it) }
    return JsonObject(extras + known)
}

/**
 * App settings kept in `files/settings.json`. Read once at construction: a missing file gives
 * the defaults, malformed JSON or a bad value gives the default for that key and calls [onError] once (the safe default
 * for who may cast is phone only). [update] replaces the file atomically or not at all, so a reader never sees a half-written
 * file; a failed replacement keeps the previous file, calls [onError] and the next update writes the full current settings
 * again. Keys this class does not know are kept.
 */
class Settings(
    private val file: File,
    private val writer: (File, String) -> Unit = { target, text ->
        writeTextAtomic(target, text, AtomicWriteOptions.APP.copy(atomicOnly = true))
    },
    private val fdroid: Boolean = BuildConfigFacts.fdroid,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private var extras: Map<String, JsonElement> = emptyMap()
    private val state = MutableStateFlow(forBuild(AppSettingsData(ytdlpAutoUpdate = !fdroid)))
    private val mode = MutableStateFlow(DEFAULT_DIAL_ACCESS)

    /** What a restart would read for [AppSettingsData.dialAccess]: the last value known to be in the file. */
    private var persistedDialAccess: DialAccessMode = DEFAULT_DIAL_ACCESS

    /** The current settings, as observed by the screens and the bridge gates. */
    val data: StateFlow<AppSettingsData> get() = state

    /** Current mode; read per request by the DIAL gate and the SSDP reply policy. */
    val dialAccess: StateFlow<DialAccessMode> get() = mode

    init {
        load()
    }

    /**
     * Applies [change] to the current settings under the lock, publishes the result and persists it atomically.
     *
     * Who may cast is a safety setting, so a failed write must never leave a looser value than the file would give after a
     * restart: a change that loosens it (phone to LAN) is published only once it is saved, and kept at the stricter saved
     * value when the save fails; a change that tightens it is published at once and stays, with [onError] telling that the
     * file still holds the looser value (the next update writes it again).
     */
    fun update(change: (AppSettingsData) -> AppSettingsData) {
        synchronized(lock) {
            val next = change(state.value)
            val loosens = next.dialAccess == DialAccessMode.LAN && persistedDialAccess != DialAccessMode.LAN
            if (!loosens) publish(next)
            val saved = write(next)
            if (saved) {
                persistedDialAccess = next.dialAccess
            } else if (next.dialAccess != persistedDialAccess) {
                onError(
                    "settings:dialAccess",
                    IllegalStateException(
                        if (loosens) {
                            "dialAccess ${next.dialAccess.wire} was not saved; staying at ${persistedDialAccess.wire}"
                        } else {
                            "dialAccess ${next.dialAccess.wire} is not saved yet; the file still says ${persistedDialAccess.wire}"
                        },
                    ),
                )
            }
            if (loosens) publish(if (saved) next else next.copy(dialAccess = persistedDialAccess))
        }
    }

    /** An F-Droid build holds the app's own update check off, whatever the file says; F-Droid delivers the app's updates. */
    private fun forBuild(data: AppSettingsData): AppSettingsData =
        if (fdroid) data.copy(updateCheckEnabled = false) else data

    private fun publish(data: AppSettingsData) {
        state.value = forBuild(data)
        mode.value = data.dialAccess
    }

    fun setDialAccess(mode: DialAccessMode) {
        update { it.copy(dialAccess = mode) }
    }

    private fun load() {
        if (!file.exists()) return
        try {
            val parsed = parseSettings(file.readText(), !fdroid)
            extras = parsed.extras
            state.value = forBuild(parsed.data)
            mode.value = parsed.data.dialAccess
            persistedDialAccess = parsed.data.dialAccess
            if (parsed.problems.isNotEmpty()) {
                onError("settings:read", IllegalArgumentException("settings.json: ${parsed.problems.joinToString(", ")}"))
            }
        } catch (t: Throwable) {
            onError("settings:read", t)
        }
    }

    /** Writes [data]; true when the file now holds it. A failure is reported through [onError]. */
    private fun write(data: AppSettingsData): Boolean {
        try {
            val json = settingsJson(data, extras, !fdroid).toString()
            file.absoluteFile.parentFile?.mkdirs()
            writer(file, json)
            return true
        } catch (t: Throwable) {
            onError("settings:write", t)
            return false
        }
    }
}

/** One process-wide [Settings] on `filesDir/settings.json`. */
object AppSettings {
    @Volatile private var instance: Settings? = null

    fun of(context: Context): Settings {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val filesDir = context.applicationContext.filesDir
            val file = File(filesDir, SETTINGS_FILE)
            // Read before the Settings object or anything else can create a file: this is what tells an update from a fresh install.
            val earlierInstall = earlierInstall(filesDir)
            val created = Settings(file, onError = { where, t -> Failures.report(where, t) })
            stampDefaults(created, earlierInstall, filesDir)
            instance = created
            return created
        }
    }
}

/**
 * The generation of built-in defaults this build stamps on a settings file. 2: gapless is off for new installs. 3: a new install is
 * asked once whether yt-dlp may be updated; an earlier install is not.
 */
const val DEFAULTS_VERSION = 3

/**
 * Whether [filesDir] already holds data this app wrote (settings.json or the bridge's data directory), so the app was run
 * before. config.json does not count: only the author writes it, and a run that reads it also creates the data directory. Must
 * be asked before the first file of this run is written.
 */
fun earlierInstall(filesDir: File): Boolean =
    File(filesDir, SETTINGS_FILE).exists() || File(filesDir, "cast").exists()

/**
 * Stamps [DEFAULTS_VERSION] on settings that do not have it yet. An earlier install keeps what it has been running with:
 * gapless was on by default, so it is saved as on, unless config.json names the key (it then decides, as before).
 */
internal fun stampDefaults(settings: Settings, earlierInstall: Boolean, filesDir: File) {
    if (settings.data.value.defaultsVersion >= DEFAULTS_VERSION) return
    // Gapless was on by default only before generation 2: a file stamped 2 already holds what it runs with.
    val keepGapless = earlierInstall && settings.data.value.defaultsVersion == 0 && !configNamesKey(filesDir, "gapless")
    settings.update {
        it.copy(
            defaultsVersion = DEFAULTS_VERSION,
            gapless = it.gapless ?: if (keepGapless) true else null,
            ytdlpConsentAsked = it.ytdlpConsentAsked || earlierInstall,
        )
    }
}

/** Does config.json mention [key]? A plain text test: it only decides who owns a default, so a bad file simply says no. */
internal fun configNamesKey(filesDir: File, key: String): Boolean =
    try {
        File(filesDir, CONFIG_FILE).let { it.isFile && it.readText().contains("\"$key\"") }
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
