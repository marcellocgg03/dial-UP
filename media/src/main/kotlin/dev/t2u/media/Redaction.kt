package dev.t2u.media

private val URL_WITH_PATH = Regex("(https?://[^/\\s|]+)[^\\s|]*")

private const val MAX_STEPS = 25
private const val MAX_STEP_CHARS = 160

/** The last 3 non-blank stderr lines joined by " | ", as resolver.js builds its error text. */
internal fun errorTail(stderr: String): String =
    redactUrls(stderr.trim().lines().filter { it.isNotBlank() }.takeLast(3).joinToString(" | ")).take(600)

/** Keeps the host of any URL in yt-dlp's error text, drops path and signed query. */
internal fun redactUrls(text: String): String = URL_WITH_PATH.replace(text, "$1/...")

/**
 * The lines of a verbose lookup that say what yt-dlp did: the `[youtube]` steps and the JS runtime/challenge
 * lines. Video ids are dropped and URLs reduced to their host; nothing else from stderr is kept.
 */
internal fun stepLines(result: GatewayResult, id: String): List<String> =
    result.stderrHead.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("[youtube]") || it.contains("JS runtimes") || it.contains("[jsc]") }
        .map { redactUrls(it.replace("$id:", "")).replace(Regex("\\s+"), " ").take(MAX_STEP_CHARS) }
        .distinct()
        .take(MAX_STEPS)
        .toList()

/** yt-dlp prints "[debug] JS runtimes: ..." under -v. */
internal fun jsRuntimeLine(result: GatewayResult): String? {
    for (text in listOf(result.stderrHead, result.stderrTail)) {
        val line = text.lineSequence().firstOrNull { it.contains("JS runtimes") }
        if (line != null) return line.trim().take(300)
    }
    return null
}
