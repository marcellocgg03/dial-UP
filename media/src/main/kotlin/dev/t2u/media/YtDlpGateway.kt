package dev.t2u.media

data class YtDlpOption(val name: String, val value: String?)

/**
 * Discrete options plus the URL. The gateway must put a `--` between the two; the URL never sits in an option value.
 * [url] is null for the `--load-info-json` form, where yt-dlp reads the extraction result from a file instead of
 * extracting again; the gateway adds the end-of-options marker only when there is a URL.
 */
data class YtDlpCall(val options: List<YtDlpOption>, val url: String?)

/**
 * [stderrTail] is the last few KiB (for the error text), [stderrHead] the first 64 KiB (for the
 * `-v` JS-runtime line, which yt-dlp prints before it extracts). Both may be empty.
 */
data class GatewayResult(
    val exitCode: Int,
    val stdout: String,
    val stderrTail: String,
    val wallMs: Long,
    val stderrHead: String = "",
)

interface YtDlpGateway {
    fun run(call: YtDlpCall): GatewayResult

    fun version(): String?

    /** [channel] is "stable" or "nightly"; returns a short status string such as DONE or ALREADY_UP_TO_DATE. */
    fun update(channel: String): String

    /**
     * The newest yt-dlp version published on [channel], without installing it; null when it cannot be told (offline, rate
     * limited, no support). Default null so a gateway that cannot look ahead still compiles.
     */
    fun latestVersion(channel: String): String? = null
}
