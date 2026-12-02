package dev.t2u.media

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Port of reference/tube2upnp/src/resolver.js. Pure JVM (no android.*): the youtubedl-android adapter lives
// in :app behind YtDlpGateway. [Resolver] is the uncached single resolve the timing measurements use (a memo
// cache would hide the raw yt-dlp timings); [CachingResolver] (CachingResolver.kt) is the resolver of the cast path.

/** resolver.js VIDEO_ID. A YouTube video ID is exactly 11 characters of this alphabet. */
val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")

/** config.js ytdlpFormat default of the Node server, so results stay comparable. */
const val NODE_FORMAT = "bestaudio[ext=m4a]/bestaudio[acodec^=mp4a]/bestaudio/best"

private const val MAX_ECHO = 32

/** Refuses anything that is not an 11-character ID before any yt-dlp process can start (the ID is an argument to yt-dlp). */
fun requireVideoId(id: String): String {
    require(VIDEO_ID.matches(id)) { "Refusing invalid video ID \"${id.take(MAX_ECHO)}\"" }
    return id
}

fun isValidVideoId(id: String): Boolean = VIDEO_ID.matches(id)

fun watchUrl(id: String): String = "https://www.youtube.com/watch?v=${requireVideoId(id)}"

/** resolver.js `#run` arguments (the `--js-runtimes` pair is added by youtubedl-android itself). */
fun dumpJsonCall(id: String, cacheDir: String?, verbose: Boolean): YtDlpCall {
    val url = watchUrl(id)
    val options = mutableListOf(
        YtDlpOption("--dump-json", null),
        YtDlpOption("--no-playlist", null),
        YtDlpOption("--no-warnings", null),
        YtDlpOption("--no-progress", null),
        YtDlpOption("-f", NODE_FORMAT),
    )
    if (cacheDir != null) options += YtDlpOption("--cache-dir", cacheDir)
    if (verbose) options += YtDlpOption("-v", null)
    return YtDlpCall(options, url)
}

/** resolver.js `downloadWithYtdlp` arguments for a plain download of the Node format. */
fun downloadCall(id: String, outTemplate: String, cacheDir: String?): YtDlpCall {
    val url = watchUrl(id)
    val options = mutableListOf(
        YtDlpOption("-f", NODE_FORMAT),
        YtDlpOption("--no-playlist", null),
        YtDlpOption("--no-warnings", null),
        YtDlpOption("--no-progress", null),
        YtDlpOption("--fixup", "never"),
        YtDlpOption("--no-part", null),
        YtDlpOption("--force-overwrites", null),
        YtDlpOption("-o", outTemplate),
    )
    if (cacheDir != null) options += YtDlpOption("--cache-dir", cacheDir)
    return YtDlpCall(options, url)
}

/**
 * resolver.js `downloadWithYtdlp` arguments for the form that reuses the lookup's JSON: yt-dlp reads [infoFile]
 * (`--load-info-json`) instead of extracting again, so the call has no URL. [formatId] is the format the lookup chose
 * ([NODE_FORMAT] when it is unknown). Every value is a constant or a path the app built.
 */
fun loadInfoDownloadCall(infoFile: String, formatId: String?, outPath: String, cacheDir: String?): YtDlpCall {
    val options = mutableListOf(
        YtDlpOption("--load-info-json", infoFile),
        YtDlpOption("-f", formatId ?: NODE_FORMAT),
        YtDlpOption("--no-playlist", null),
        YtDlpOption("--no-warnings", null),
        YtDlpOption("--no-progress", null),
        YtDlpOption("--fixup", "never"),
        YtDlpOption("--no-part", null),
        YtDlpOption("--force-overwrites", null),
        YtDlpOption("-o", outPath),
    )
    if (cacheDir != null) options += YtDlpOption("--cache-dir", cacheDir)
    return YtDlpCall(options, null)
}

data class ResolveRecord(
    val id: String,
    val pass: String,
    val index: Int,
    val ok: Boolean,
    val wallMs: Long,
    val ext: String?,
    val formatId: String?,
    val urlHost: String?,
    val expire: Long?,
    val error: String?,
    val jsRuntimeLine: String?,
) {
    /** Never contains the full URL: only its host and `expire` value. */
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("pass", pass)
        put("index", index)
        put("ok", ok)
        put("wallMs", wallMs)
        put("ext", ext)
        put("formatId", formatId)
        put("urlHost", urlHost)
        put("expire", expire)
        put("error", error)
        put("jsRuntimeLine", jsRuntimeLine)
    }
}

class Resolver(private val gateway: YtDlpGateway) {
    /** One uncached yt-dlp resolve. An invalid ID is refused here and never reaches the gateway. */
    fun resolveOnce(
        id: String,
        pass: String,
        index: Int,
        cacheDir: String?,
        verbose: Boolean,
    ): Pair<ResolveRecord, ResolvedInfo?> {
        if (!isValidVideoId(id)) {
            return ResolveRecord(id.take(MAX_ECHO), pass, index, false, 0, null, null, null, null, "invalid id", null) to null
        }
        val result = gateway.run(dumpJsonCall(id, cacheDir, verbose))
        val js = jsRuntimeLine(result)
        if (result.exitCode != 0) {
            return ResolveRecord(id, pass, index, false, result.wallMs, null, null, null, null, errorTail(result.stderrTail), js) to null
        }
        val info = try {
            parseInfo(result.stdout, id)
        } catch (e: Exception) {
            val why = e.message ?: e.javaClass.simpleName
            return ResolveRecord(id, pass, index, false, result.wallMs, null, null, null, null, why.take(300), js) to null
        }
        val record = ResolveRecord(
            id = id,
            pass = pass,
            index = index,
            ok = true,
            wallMs = result.wallMs,
            ext = info.ext,
            formatId = info.formatId,
            urlHost = urlHost(info.url),
            expire = urlExpire(info.url),
            error = null,
            jsRuntimeLine = js,
        )
        return record to info
    }

    companion object {
        /** The last 3 non-blank stderr lines joined by " | ", as resolver.js builds its error text. */
        fun errorTail(stderr: String): String =
            redactUrls(stderr.trim().lines().filter { it.isNotBlank() }.takeLast(3).joinToString(" | ")).take(600)

        private val URL_WITH_PATH = Regex("(https?://[^/\\s|]+)[^\\s|]*")

        /** Keeps the host of any URL in yt-dlp's error text, drops path and signed query. */
        fun redactUrls(text: String): String = URL_WITH_PATH.replace(text, "$1/...")

        private const val MAX_STEPS = 25
        private const val MAX_STEP_CHARS = 160

        /**
         * The lines of a verbose lookup that say what yt-dlp did: the `[youtube]` steps and the JS runtime/challenge
         * lines. Video ids are dropped and URLs reduced to their host; nothing else from stderr is kept.
         */
        fun stepLines(result: GatewayResult, id: String): List<String> =
            result.stderrHead.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("[youtube]") || it.contains("JS runtimes") || it.contains("[jsc]") }
                .map { redactUrls(it.replace("$id:", "")).replace(Regex("\\s+"), " ").take(MAX_STEP_CHARS) }
                .distinct()
                .take(MAX_STEPS)
                .toList()

        /** yt-dlp prints "[debug] JS runtimes: ..." under -v. */
        fun jsRuntimeLine(result: GatewayResult): String? {
            for (text in listOf(result.stderrHead, result.stderrTail)) {
                val line = text.lineSequence().firstOrNull { it.contains("JS runtimes") }
                if (line != null) return line.trim().take(300)
            }
            return null
        }
    }
}
