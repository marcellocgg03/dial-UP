package dev.t2u.upnp

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SVC-05: plain HTTP may only reach private LAN IP literals; redirects are never followed. */
class PrivateLanGuardTest {
    private fun allowed(host: String) = isPrivateLanAddress(InetAddress.getByName(host))

    @Test
    fun `parseIpv4Literal reads plain dotted decimal only`() {
        assertEquals(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 40)), parseIpv4Literal("192.168.1.40"))
        assertEquals("0.0.0.0", parseIpv4Literal("0.0.0.0")?.hostAddress)
        for (bad in listOf("192.168.001.40", "0x7f.0.0.1", "1.2.3", "1.2.3.4.5", "256.1.1.1", "speaker.local", "", " 1.2.3.4", "1.2.3.-4", "::1")) {
            assertNull(parseIpv4Literal(bad), "'$bad' must not parse")
        }
    }

    @Test
    fun `private ranges are allowed`() {
        for (h in listOf(
            "10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.255", "192.168.0.1", "192.168.50.239",
            "127.0.0.1", "127.255.0.9", "169.254.1.1", "::1", "fe80::1", "fc00::1", "fd12:3456::1",
        )) {
            assertTrue(allowed(h), "$h should be allowed")
        }
    }

    @Test
    fun `boundary and public addresses are refused`() {
        for (h in listOf("172.15.255.255", "172.32.0.1", "100.64.0.1", "8.8.8.8", "11.0.0.1", "192.169.0.1", "169.253.1.1", "2001:4860:4860::8888", "fec0::1", "fbff::1")) {
            assertFalse(allowed(h), "$h should be refused")
        }
    }

    @Test
    fun `mapped, unspecified and multicast addresses follow the range of what they carry`() {
        for (h in listOf("::ffff:192.168.50.45", "::ffff:10.0.0.1", "::ffff:127.0.0.1")) assertTrue(allowed(h), "$h should be allowed")
        for (h in listOf("::ffff:8.8.8.8", "0.0.0.0", "::", "224.0.0.1", "239.255.255.250", "255.255.255.255", "ff02::1")) {
            assertFalse(allowed(h), "$h should be refused")
        }
    }

    @Test
    fun `cleartext to a hostname is refused before any DNS lookup`() {
        val guard = PrivateLanGuard()
        assertFailsWith<IOException> { guard.checkCleartext("http://example.com/".toHttpUrl()) }
        val e = assertFailsWith<IOException> { guard.checkCleartext("http://localhost/".toHttpUrl()) }
        assertTrue(e.message!!.contains("localhost"), e.message)
        // through a real client: the interceptor throws, nothing is resolved or connected
        assertFailsWith<IOException> { lanHttpClient().newCall(Request.Builder().url("http://example.invalid/").build()).execute() }
    }

    @Test
    fun `cleartext to IP literals follows the private-range rule`() {
        val guard = PrivateLanGuard()
        guard.checkCleartext("http://192.168.1.10:1400/x".toHttpUrl())
        guard.checkCleartext("http://[::1]:8000/".toHttpUrl())
        guard.checkCleartext("http://[fe80::1]/".toHttpUrl())
        for (u in listOf("http://8.8.8.8/", "http://172.32.0.1/", "http://[2001:4860:4860::8888]/", "http://0x7f.0.0.1/", "http://010.0.0.1/")) {
            assertFailsWith<IOException>(u) { guard.checkCleartext(u.toHttpUrl()) }
        }
    }

    @Test
    fun `a trailing dot or a bracketed mapped address does not slip past the rule`() {
        val guard = PrivateLanGuard()
        for (u in listOf(
            "http://8.8.8.8./", "http://localhost./", "http://example.com./", "http://[::ffff:8.8.8.8]/", "http://[::ffff:808:808]/",
            "http://[::]/", "http://0.0.0.0/", "http://224.0.0.1/",
        )) {
            assertFailsWith<IOException>(u) { guard.checkCleartext(u.toHttpUrl()) }
        }
        // a private address with a trailing dot is not an IP literal to the guard: refused rather than guessed at
        assertFailsWith<IOException> { guard.checkCleartext("http://192.168.1.10./".toHttpUrl()) }
        guard.checkCleartext("http://[::ffff:192.168.1.10]/".toHttpUrl())
    }

    @Test
    fun `HTTPS passes the guard unchanged`() {
        PrivateLanGuard().checkCleartext("https://example.com/".toHttpUrl())
        PrivateLanGuard().checkCleartext("https://8.8.8.8/".toHttpUrl())
    }

    @Test
    fun `a 302 from a private address to a public address is returned unfollowed`() {
        val server = embeddedServer(
            CIO,
            serverConfig {
                module {
                    routing {
                        get("/go") {
                            call.response.header(HttpHeaders.Location, "http://8.8.8.8/evil")
                            call.respond(HttpStatusCode.Found)
                        }
                        get("/ok") { call.respondText("fine") }
                    }
                }
            },
        ) {
            connectors.add(EngineConnectorBuilder().apply { host = "127.0.0.1"; port = 0 })
        }
        server.start(wait = false)
        try {
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            val client = lanHttpClient()
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/go").build()).execute().use { r ->
                assertEquals(302, r.code)
                assertEquals("http://8.8.8.8/evil", r.header("Location"))
            }
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/ok").build()).execute().use { r ->
                assertEquals("fine", r.body.string())
            }
            assertFalse(client.followRedirects)
            assertFalse(client.followSslRedirects)
        } finally {
            server.stop(100, 500)
        }
    }

    /** A system proxy that nothing answers on, as a manual Wi-Fi proxy that cannot reach the LAN. */
    private fun withSystemProxy(block: (Proxy) -> Unit) {
        val deadPort = ServerSocket(0).use { it.localPort }
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", deadPort))
        val before = ProxySelector.getDefault()
        ProxySelector.setDefault(
            object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> = listOf(proxy)
                override fun connectFailed(uri: URI, sa: SocketAddress, e: IOException) = Unit
            },
        )
        try {
            block(proxy)
        } finally {
            ProxySelector.setDefault(before)
        }
    }

    @Test
    fun `a private LAN address is never sent through the system proxy`() = withSystemProxy { proxy ->
        // built while the proxy is set, and derived as the speaker and lounge clients are
        val client = lanHttpClient().newBuilder().build()
        for (url in listOf(
            "http://192.168.1.50:1400/xml/device_description.xml", "http://10.0.0.7/", "http://172.16.3.4/",
            "http://169.254.1.1/", "http://127.0.0.1:1400/", "http://[fe80::1]/", "http://[fd12:3456::1]/", "https://192.168.1.50/",
        )) {
            assertEquals(listOf(Proxy.NO_PROXY), client.proxySelector.select(url.toHttpUrl().toUri()), url)
        }
        for (url in listOf("https://www.youtube.com/", "https://api.github.com/", "https://8.8.8.8/", "http://example.com/")) {
            assertEquals(listOf(proxy), client.proxySelector.select(url.toHttpUrl().toUri()), url)
        }
    }

    @Test
    fun `a request to a private address connects directly while a system proxy is set`() {
        val server = embeddedServer(
            CIO,
            serverConfig { module { routing { get("/ok") { call.respondText("fine") } } } },
        ) {
            connectors.add(EngineConnectorBuilder().apply { host = "127.0.0.1"; port = 0 })
        }
        server.start(wait = false)
        try {
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            withSystemProxy {
                lanHttpClient().newCall(Request.Builder().url("http://127.0.0.1:$port/ok").build()).execute().use { r ->
                    assertEquals("fine", r.body.string())
                }
            }
        } finally {
            server.stop(100, 500)
        }
    }
}
