package dev.t2u.media

// The relays' shared body pump and upstream header build. GPL-3.0-only.

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.io.readByteArray
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PumpBodyTest {
    private fun info(headers: Map<String, String>) = ResolvedInfo(
        url = "https://example.invalid/a",
        ext = "m4a",
        mime = "audio/mp4",
        headers = headers,
        title = "",
        artist = "",
        album = "",
        thumbnail = "",
        duration = 0.0,
        filesize = 0,
        formatId = null,
    )

    @Test
    fun copiesEveryByteAndCountsThem() = runBlocking<Unit> {
        val data = ByteArray(FILE_CHUNK * 2 + 123) { (it % 251).toByte() }
        val channel = ByteChannel()
        val out = Outcome()
        val received = async { channel.readBuffer().readByteArray() }
        pumpBody(channel, ByteArrayInputStream(data), out)
        channel.close()
        assertContentEquals(data, received.await())
        assertEquals(data.size.toLong(), out.bytes)
        assertNull(out.note)
    }

    @Test
    fun aSpeakerHangUpEndsItWithTheClientClosedNote() = runBlocking<Unit> {
        val channel = ByteChannel()
        channel.cancel(IOException("gone"))
        val out = Outcome()
        pumpBody(channel, ByteArrayInputStream(ByteArray(1000)), out)
        assertTrue(out.note.orEmpty().startsWith("client closed: "), "the note is ${out.note}")
        assertEquals(0L, out.bytes)
    }

    @Test
    fun beforeReadStopsItAndKeepsTheBytesAlreadySent() = runBlocking<Unit> {
        val data = ByteArray(FILE_CHUNK * 3)
        val channel = ByteChannel()
        val out = Outcome()
        val received = async { channel.readBuffer().readByteArray() }
        var reads = 0
        pumpBody(channel, ByteArrayInputStream(data), out) { reads++ >= 1 }
        channel.close()
        assertEquals(FILE_CHUNK, received.await().size)
        assertEquals(FILE_CHUNK.toLong(), out.bytes)
    }

    @Test
    fun aFailingBodyReadPropagates() = runBlocking<Unit> {
        val body = object : InputStream() {
            override fun read(): Int = throw IOException("upstream broke")
            override fun read(b: ByteArray): Int = throw IOException("upstream broke")
        }
        val channel = ByteChannel()
        val out = Outcome()
        assertFailsWith<IOException> { pumpBody(channel, body, out) }
        assertEquals(0L, out.bytes)
    }

    @Test
    fun upstreamHeadersKeepTheResolversFirstThenEncodingThenRange() {
        val headers = upstreamHeaders(info(linkedMapOf("User-Agent" to "ua", "X-A" to "1")), "bytes=0-")
        assertEquals(listOf("User-Agent", "X-A", "Accept-Encoding", "Range"), headers.keys.toList())
        assertEquals("identity", headers["Accept-Encoding"])
        assertEquals("bytes=0-", headers["Range"])
    }

    @Test
    fun upstreamHeadersHaveNoRangeWithoutOne() {
        val headers = upstreamHeaders(info(mapOf("User-Agent" to "ua")), null)
        assertEquals(listOf("User-Agent", "Accept-Encoding"), headers.keys.toList())
    }
}
