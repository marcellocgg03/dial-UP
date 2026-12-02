package dev.t2u.media

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.net.URI

data class ResolvedInfo(
    val url: String,
    val ext: String,
    val mime: String,
    val headers: Map<String, String>,
    val title: String,
    val artist: String,
    val album: String,
    val thumbnail: String,
    val duration: Double,
    val filesize: Long,
    val formatId: String?,
    /** The raw `yt-dlp --dump-json` text, kept so a download can reuse it (`--load-info-json`). It holds signed URLs. */
    val rawJson: String? = null,
    /** Estimated stream size from yt-dlp, when no exact size is available. It is not a hard upper bound. */
    val filesizeApprox: Long? = null,
    /** Redacted yt-dlp progress lines from a verbose lookup (player download, client attempts, JS solving). */
    val steps: List<String> = emptyList(),
) {
    /** Never prints the signed URL, the headers or [rawJson]: logs and events only see the descriptive fields. */
    override fun toString(): String =
        "ResolvedInfo(title=$title, ext=$ext, mime=$mime, duration=$duration, formatId=$formatId)"
}

private val MIME_BY_EXT = mapOf(
    "m4a" to "audio/mp4",
    "mp4" to "video/mp4",
    "webm" to "audio/webm",
    "mp3" to "audio/mpeg",
    "opus" to "audio/ogg",
    "ogg" to "audio/ogg",
)

/** resolver.js mimeFor: a webm that carries video is video/webm. */
fun mimeFor(ext: String?, vcodec: String?): String {
    if (ext == "webm" && !vcodec.isNullOrEmpty() && vcodec != "none") return "video/webm"
    return MIME_BY_EXT[ext] ?: "application/octet-stream"
}

private fun JsonObject.str(key: String): String? {
    val e = this[key]
    return if (e is JsonPrimitive && e !is JsonNull) e.contentOrNull else null
}

private fun JsonObject.number(key: String): Double? {
    val e = this[key]
    return if (e is JsonPrimitive && e !is JsonNull) e.doubleOrNull ?: e.contentOrNull?.toDoubleOrNull() else null
}

private fun JsonObject.longNumber(key: String): Long? {
    val e = this[key]
    if (e !is JsonPrimitive || e is JsonNull) return null
    return e.longOrNull ?: e.doubleOrNull?.toLong() ?: e.contentOrNull?.toDoubleOrNull()?.toLong()
}

private fun JsonObject.headers(key: String): Map<String, String>? {
    val e = this[key] as? JsonObject ?: return null
    val out = LinkedHashMap<String, String>()
    for ((k, v) in e) {
        if (v is JsonPrimitive && v !is JsonNull) v.contentOrNull?.let { out[k] = it }
    }
    return out
}

/** resolver.js field extraction from `yt-dlp --dump-json`. */
fun parseInfo(json: String, id: String): ResolvedInfo {
    val root = Json.parseToJsonElement(json).jsonObject
    val fmt: JsonObject? = if (!root.str("url").isNullOrEmpty()) {
        root
    } else {
        (root["requested_formats"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { !it.str("url").isNullOrEmpty() }
    }
    val url = fmt?.str("url")
    if (fmt == null || url.isNullOrEmpty()) throw IllegalStateException("yt-dlp returned no direct URL")

    val ext = fmt.str("ext").orEmpty()
    return ResolvedInfo(
        url = url,
        ext = ext,
        mime = mimeFor(ext, fmt.str("vcodec")),
        headers = fmt.headers("http_headers") ?: root.headers("http_headers") ?: emptyMap(),
        title = root.str("track") ?: root.str("title") ?: id,
        artist = root.str("artist") ?: root.str("channel") ?: root.str("uploader") ?: "",
        album = root.str("album").orEmpty(),
        thumbnail = root.str("thumbnail").orEmpty(),
        duration = root.number("duration")?.takeIf { it.isFinite() } ?: 0.0,
        filesize = fmt.longNumber("filesize")?.takeIf { it > 0 } ?: 0L,
        formatId = fmt.str("format_id"),
        rawJson = json,
        filesizeApprox = fmt.longNumber("filesize_approx")?.takeIf { it > 0 },
    )
}

private fun queryParam(url: String, name: String): String? {
    val query = try {
        URI(url).rawQuery
    } catch (_: Exception) {
        null
    } ?: return null
    for (pair in query.split('&')) {
        val eq = pair.indexOf('=')
        val key = if (eq < 0) pair else pair.substring(0, eq)
        if (key == name) return if (eq < 0) "" else pair.substring(eq + 1)
    }
    return null
}

/** The googlevideo `expire` query parameter in epoch seconds, or null. */
fun urlExpire(url: String): Long? = queryParam(url, "expire")?.toLongOrNull()?.takeIf { it != 0L }

/**
 * Descriptive fields of a resolved URL for the event log, so a refused URL (403) can be told apart from a working one:
 * the client that signed it (`c`), the `itag`, the yt-dlp format id, whether a PO token (`pot`) is in the query, and the
 * IP family the URL is bound to. The signed URL, the IP address and the token are never included.
 */
fun urlDiagnostics(url: String, formatId: String?): Map<String, Any?> {
    val ip = queryParam(url, "ip")
    return mapOf(
        "client" to queryParam(url, "c"),
        "itag" to queryParam(url, "itag"),
        "formatId" to formatId,
        "hasPot" to (queryParam(url, "pot") != null),
        "ipFamily" to ip?.let { if (it.contains(':') || it.contains("%3A", ignoreCase = true)) "v6" else "v4" },
    )
}

/** Host of a URL, or null when it does not parse. Evidence records this instead of the signed URL. */
fun urlHost(url: String): String? = try {
    URI(url).host
} catch (_: Exception) {
    null
}
