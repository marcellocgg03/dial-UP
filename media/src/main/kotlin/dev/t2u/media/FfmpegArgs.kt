package dev.t2u.media

/** ffmpeg's `-rw_timeout` for a network input, in microseconds (30 s). */
internal const val RW_TIMEOUT_US = "30000000"

/**
 * The input side of mediaServer.js `#urlInputArgs`: ffmpeg reads [info]'s URL itself with the headers yt-dlp
 * chose, reconnects on a dropped read, and (input-side `-ss`) range-requests from [startAt] instead of reading from 0.
 * [logLevel] is the `ffmpegLogLevel` config switch (a name from the validated whitelist).
 */
fun urlInputArgs(
    info: ResolvedInfo,
    startAt: Int,
    logLevel: String = "error",
    policy: FfmpegUrlPolicy = FfmpegUrlPolicy.GOOGLEVIDEO,
): List<String> {
    // the resolver's answer is trusted no further than the direct proxy trusts it: same host rule, and only the protocols that rule needs
    require(policy.allows(info.url)) { "ffmpeg input URL is not allowed" }
    // a CR or LF in a header would end the header and start another one
    val hdrs = info.headers.entries.joinToString("") { (k, v) -> "${stripLineBreaks(k)}: ${stripLineBreaks(v)}\r\n" }
    val args = mutableListOf("-hide_banner", "-loglevel", logLevel, "-protocol_whitelist", policy.protocols)
    if (hdrs.isNotEmpty()) args += listOf("-headers", hdrs)
    args += listOf("-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5")
    // a read that goes quiet without the connection closing would otherwise hang for hours; failing it lets -reconnect retry
    args += listOf("-rw_timeout", RW_TIMEOUT_US)
    if (startAt > 0) args += listOf("-ss", startAt.toString())
    args += listOf("-i", info.url, "-vn")
    return args
}

/**
 * ffmpeg's `-recv_buffer_size` for the [FeedRelay] socket, in bytes (the kernel doubles it to 32 KB). ffmpeg reads a forward
 * seek through the open response instead of asking for a new Range when the distance is under its 32 KB buffer plus the
 * socket's receive buffer, and on Android that buffer can be far larger. YouTube sends an open range of a file over 10 MiB
 * at about 30 KB/s, so a resume at 40 s read the 650 KB before it for 21 s and the 20 s first-byte watchdog killed ffmpeg
 * (device log, 2026-11-21). With this buffer a seek further than 64 KB is a new Range request. The feed is on the phone's
 * own address, so the small window should cost no speed. (`-short_seek_size` would say it directly, but ffmpeg 4.4 lacks it.)
 */
internal const val FEED_RECV_BUFFER = "16384"

/**
 * The input for a [FeedRelay] URL (this server, plain http on the phone's own address, no headers): the same reconnect and
 * timeout switches as [urlInputArgs], so a response the feed ends early is continued by a new Range request, and a small
 * receive buffer ([FEED_RECV_BUFFER]) so `-ss` asks for its fragment by Range.
 */
fun feedInputArgs(url: String, startAt: Int, logLevel: String = "error"): List<String> {
    val args = mutableListOf("-hide_banner", "-loglevel", logLevel, "-protocol_whitelist", "http,tcp")
    args += listOf("-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5")
    args += listOf("-rw_timeout", RW_TIMEOUT_US)
    args += listOf("-recv_buffer_size", FEED_RECV_BUFFER)
    if (startAt > 0) args += listOf("-ss", startAt.toString())
    args += listOf("-i", url, "-vn")
    return args
}

/**
 * The input side of mediaServer.js `#fileInputArgs`: ffmpeg reads the downloaded file at [path], seeking on the
 * input side to [startAt] seconds when that is positive. [logLevel] is the `ffmpegLogLevel` config switch.
 */
fun fileInputArgs(path: String, startAt: Int, logLevel: String = "error"): List<String> {
    val args = mutableListOf("-hide_banner", "-loglevel", logLevel)
    if (startAt > 0) args += listOf("-ss", startAt.toString())
    args += listOf("-i", path, "-vn")
    return args
}

/**
 * [args] with `-xerror` in front. A network input that breaks off and cannot reconnect still ends ffmpeg with exit 0, and a
 * clean exit is what makes a run complete, so half a track would be kept as a whole one. With this switch such a run exits
 * non-zero. A decode error then ends the run too. Only a run whose cache write was accepted before it starts uses it.
 */
internal fun stopOnError(args: List<String>): List<String> = listOf("-xerror") + args

private fun stripLineBreaks(s: String): String = s.filterNot { it == '\r' || it == '\n' }

/**
 * Which URLs ffmpeg may read as its network input and which protocols it may use to do so. [GOOGLEVIDEO] is the rule of the
 * direct proxy (`UpstreamPolicy.GOOGLEVIDEO`): https, no user info, port 443, host `googlevideo.com` or a subdomain.
 */
class FfmpegUrlPolicy(val protocols: String, val allows: (String) -> Boolean) {
    fun allows(url: String): Boolean = allows.invoke(url)

    companion object {
        val GOOGLEVIDEO = FfmpegUrlPolicy("https,tls,tcp,crypto") { isGoogleVideoUrl(it) }

        /** Any http(s) URL; for tests that serve the "upstream" from a loopback server. Never used in production wiring. */
        val ANY_HTTP = FfmpegUrlPolicy("http,https,tls,tcp,crypto") { u ->
            runCatching { java.net.URI(u).scheme?.lowercase() in setOf("http", "https") }.getOrDefault(false)
        }
    }
}

/** True for an https URL on port 443, without user info, whose host is `googlevideo.com` or one of its subdomains. */
fun isGoogleVideoUrl(url: String): Boolean {
    val uri = try {
        java.net.URI(url)
    } catch (_: java.net.URISyntaxException) {
        return false
    }
    if (!"https".equals(uri.scheme, ignoreCase = true) || uri.userInfo != null) return false
    if (uri.port != -1 && uri.port != 443) return false
    val host = uri.host?.lowercase() ?: return false
    return host == "googlevideo.com" || host.endsWith(".googlevideo.com")
}
