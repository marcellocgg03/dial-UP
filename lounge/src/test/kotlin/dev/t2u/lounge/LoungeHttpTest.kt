package dev.t2u.lounge

// Tests for LoungeHttp: the User-Agent on every lounge request, the form POST, the http log line and the text read.

import dev.t2u.upnp.EventSink
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LoungeHttpTest {
    private val fake = FakeLoungeServer()
    private val events = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
    private val log = LoungeLog(EventSink { kind, fields -> events.add(kind to fields) }, "cl", "Test screen")
    private val lounge = LoungeHttp(OkHttpClient(), log)

    @AfterEach
    fun tearDown() {
        fake.close()
    }

    @Test
    fun `a request built with loungeRequest carries the lounge User-Agent`() = runBlocking {
        val request = loungeRequest(fake.endpoints.generateScreenId).build()

        lounge.execute(request).close()

        assertEquals(LoungeConstants.USER_AGENT, fake.requests.single().userAgent)
    }

    @Test
    fun `postForm sends the pairs as a form body`() = runBlocking {
        val request = lounge.postForm(fake.endpoints.getLoungeTokenBatch, listOf("screen_ids" to "screen-1"))

        lounge.execute(request).close()

        val seen = fake.requests.single()
        assertEquals("POST", seen.method)
        assertEquals(mapOf("screen_ids" to "screen-1"), seen.form)
        assertEquals(LoungeConstants.USER_AGENT, seen.userAgent)
        assertEquals(lounge.formType, request.body?.contentType())
    }

    @Test
    fun `execute logs method, path without query, status and time`() = runBlocking {
        val request = lounge.postForm(fake.endpoints.getPairingCode, emptyList())

        lounge.execute(request).close()

        val (kind, fields) = events.single()
        assertEquals("lounge-http", kind)
        assertEquals("POST", fields["method"])
        assertEquals("/api/lounge/pairing/get_pairing_code", fields["path"])
        assertEquals(200, fields["status"])
        assertTrue(fields["ms"] is Long)
        assertTrue("error" !in fields, "$fields")
    }

    @Test
    fun `an IO failure is logged with status -1 and rethrown`() {
        val failing = OkHttpClient.Builder().addInterceptor { throw IOException("down") }.build()
        val request = loungeRequest(fake.endpoints.generateScreenId).build()

        assertFailsWith<IOException> { runBlocking { LoungeHttp(failing, log).execute(request) } }

        val (_, fields) = events.single()
        assertEquals("GET", fields["method"])
        assertEquals(-1, fields["status"])
        assertEquals("IOException: down", fields["error"])
    }

    @Test
    fun `the phone's own address is left out of the error text`() {
        val e = IOException("failed to connect to host/203.0.113.5 (port 443) from /2001:db8::1 (port 40000) after 10000ms")

        assertEquals("IOException: failed to connect to host/203.0.113.5 (port 443) after 10000ms", errorText(e))
    }

    @Test
    fun `fetchText returns the body of a 2xx answer`() = runBlocking {
        val text = lounge.fetchText(loungeRequest(fake.endpoints.generateScreenId).build())

        assertTrue(text.trim().isNotEmpty())
    }

    @Test
    fun `fetchText throws LoungeHttpException for a non-2xx answer`() {
        fake.refuseAllTokens = true
        val request = lounge.postForm(fake.endpoints.getLoungeTokenBatch, listOf("screen_ids" to "screen-1"))

        val e = assertFailsWith<LoungeHttpException> { runBlocking { lounge.fetchText(request) } }

        assertEquals(400, e.status)
        assertTrue("error" in events.single().second, "the answer's body is logged: $events")
        assertEquals("/api/lounge/pairing/get_lounge_token_batch", e.path)
    }
}
