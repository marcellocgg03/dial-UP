package dev.t2u.media

import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** The most characters of a Range header a relay passes upstream; a longer one is ignored. */
internal const val MAX_RANGE_HEADER = 64

/** One `bytes=a-b` range with either side optional (not both). */
internal val SIMPLE_RANGE = Regex("bytes=(?:\\d+-\\d*|-\\d+)")

internal fun elapsedMs(startNanos: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

/**
 * The headers of one upstream request: the resolver's own, then identity encoding, then [range] when given. The speaker's
 * Range is the only thing of its request that goes upstream.
 */
internal fun upstreamHeaders(info: ResolvedInfo, range: String?): Map<String, String> {
    val headers = LinkedHashMap<String, String>(info.headers)
    headers["Accept-Encoding"] = "identity"
    if (range != null) headers["Range"] = range
    return headers
}

/**
 * Copies [body] to [channel] and counts what was sent in [out]. Stops when [beforeRead] says so (checked before each
 * read) or when the speaker hangs up (the note says so). A failing upstream read propagates: the connection drops and the
 * speaker sees a short body.
 */
internal suspend fun pumpBody(
    channel: ByteWriteChannel,
    body: InputStream,
    out: Outcome,
    beforeRead: () -> Boolean = { false },
) {
    withContext(Dispatchers.IO) {
        val buf = ByteArray(FILE_CHUNK)
        while (true) {
            if (beforeRead()) break
            val n = body.read(buf)
            if (n < 0) break
            try {
                channel.writeFully(buf, 0, n)
                channel.flush()
            } catch (e: Throwable) {
                e.rethrowIfCancellation()
                // the speaker hung up; the caller closes the upstream
                out.note = "client closed: ${e.javaClass.simpleName}"
                break
            }
            out.bytes += n
        }
    }
}
