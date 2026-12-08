package dev.t2u.media

import java.net.HttpURLConnection
import java.net.URI

/** A real HTTP fetch, standing in for the OkHttp fetcher of the app. */
internal class TestHttpFetcher : UpstreamFetcher {
    override suspend fun fetch(request: UpstreamRequest): UpstreamResponse {
        val c = URI(request.url).toURL().openConnection() as HttpURLConnection
        c.requestMethod = request.method
        request.headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        val status = c.responseCode
        val headers = c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.first() }
        val body = if (request.method == "HEAD" || status >= 400) null else c.inputStream
        return UpstreamResponse(status, headers, body) { runCatching { c.disconnect() } }
    }
}
