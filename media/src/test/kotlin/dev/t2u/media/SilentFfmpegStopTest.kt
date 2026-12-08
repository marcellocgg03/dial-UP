package dev.t2u.media

// A stop or a rebind while ffmpeg has gone quiet must kill it and give its permit back. The fake process blocks its
// reader until it is destroyed, like a real ffmpeg that prints nothing. No ffmpeg is needed. GPL-3.0-only.

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SilentFfmpegStopTest {
    @TempDir lateinit var dir: File

    private var server: MediaServer? = null
    private var proc: QuietProcess? = null
    private var client: Socket? = null

    @AfterEach
    fun tearDown() {
        // no thread stays blocked in a read, whatever the test showed
        proc?.destroyForcibly()
        client?.close()
        server?.stop()
    }

    /** A process whose output delivers [first] bytes (none by default) and then blocks until it is destroyed. */
    private class QuietProcess(private val first: Int) : Process() {
        val destroyed = AtomicBoolean(false)
        private val gone = CountDownLatch(1)

        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = object : InputStream() {
            private var sent = false

            override fun read(): Int = throw UnsupportedOperationException()

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!sent && first > 0) {
                    sent = true
                    java.util.Arrays.fill(b, off, off + first, 7)
                    return first
                }
                gone.await()
                return -1
            }
        }

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun waitFor(): Int {
            gone.await()
            return 137
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = gone.await(timeout, unit)

        override fun exitValue(): Int = if (gone.count == 0L) 137 else throw IllegalThreadStateException()

        override fun destroy() {
            destroyForcibly()
        }

        override fun destroyForcibly(): Process {
            destroyed.set(true)
            gone.countDown()
            return this
        }

        override fun isAlive(): Boolean = gone.count > 0
    }

    private class OneProcessLauncher(val process: QuietProcess, val started: CountDownLatch) : PipeLauncher {
        override fun start(args: List<String>): Process {
            started.countDown()
            return process
        }
    }

    /** Starts the server and a GET whose ffmpeg is quiet after [first] bytes; returns once the GET has its first bytes. */
    private fun castWithQuietFfmpeg(first: Int): MediaServer {
        val p = QuietProcess(first).also { proc = it }
        val started = CountDownLatch(1)
        val ms = MediaServer("127.0.0.1", 0, OneProcessLauncher(p, started), {}, File(dir, "buffer")).also {
            it.start()
            server = it
        }
        val path = ms.register(StreamEntry(StreamSource.PipeSource(listOf("-i", "x", "-vn")), "adts", "audio/aac", "unit"))
        val s = Socket("127.0.0.1", ms.resolvedPort()).also {
            client = it
            it.soTimeout = 10_000
        }
        s.getOutputStream().apply {
            write(RawHttp.requestBytes("GET", path, "HTTP/1.1", emptyMap()))
            flush()
        }
        assertTrue(started.await(10, TimeUnit.SECONDS), "ffmpeg never started")
        if (first > 0) {
            val input = s.getInputStream().buffered()
            RawHttp.readHead(input)
            assertTrue(input.read() >= 0, "the client got no first byte")
        }
        awaitTrue("the permit was never taken") { ms.ffmpegInUse() == 1 }
        return ms
    }

    private fun awaitTrue(what: String, timeoutMs: Long = 5000, cond: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!cond() && System.nanoTime() < until) Thread.sleep(10)
        assertTrue(cond(), what)
    }

    private fun assertKilledAndFreed(ms: MediaServer, what: String) {
        awaitTrue("$what: ffmpeg was not destroyed") { proc!!.destroyed.get() }
        awaitTrue("$what: the permit is still held") { ms.ffmpegInUse() == 0 }
    }

    /** Android's process: once killed, the read in progress throws rather than returning the end of the stream. */
    private class AndroidKilledProcess : Process() {
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = object : InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()

            override fun read(b: ByteArray, off: Int, len: Int): Int =
                throw InterruptedIOException("read interrupted by close() on another thread")
        }

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun waitFor(): Int = 143

        override fun exitValue(): Int = 143

        override fun destroy() = Unit
    }

    @Test
    fun aKillBeforeTheFirstByteIsAFailedAttemptNotAServerError() {
        val launcher = object : PipeLauncher {
            override fun start(args: List<String>): Process = AndroidKilledProcess()
        }
        val ms = MediaServer("127.0.0.1", 0, launcher, {}, File(dir, "buffer")).also {
            it.start()
            server = it
        }
        val path = ms.register(StreamEntry(StreamSource.PipeSource(listOf("-i", "x", "-vn")), "adts", "audio/aac", "unit"))
        val s = Socket("127.0.0.1", ms.resolvedPort()).also {
            client = it
            it.soTimeout = 10_000
        }
        s.getOutputStream().apply {
            write(RawHttp.requestBytes("GET", path, "HTTP/1.1", emptyMap()))
            flush()
        }

        val status = s.getInputStream().bufferedReader().readLine()

        assertTrue(" 502 " in status, status)
    }

    @Test
    fun stopBeforeTheFirstByteKillsFfmpegAndFreesItsPermit() {
        val ms = castWithQuietFfmpeg(first = 0)
        ms.stop()
        assertKilledAndFreed(ms, "stop before the first byte")
    }

    @Test
    fun stopWhileFfmpegIsQuietMidStreamKillsItAndFreesItsPermit() {
        val ms = castWithQuietFfmpeg(first = 2000)
        ms.stop()
        assertKilledAndFreed(ms, "stop mid-stream")
    }

    @Test
    fun rebindBeforeTheFirstByteKillsFfmpegAndFreesItsPermit() {
        val ms = castWithQuietFfmpeg(first = 0)
        ms.rebindHost("127.0.0.1")
        assertKilledAndFreed(ms, "rebind before the first byte")
        assertEquals(true, ms.isRunning())
    }

    @Test
    fun rebindWhileFfmpegIsQuietMidStreamKillsItAndFreesItsPermit() {
        val ms = castWithQuietFfmpeg(first = 2000)
        ms.rebindHost("127.0.0.1")
        assertKilledAndFreed(ms, "rebind mid-stream")
        assertEquals(true, ms.isRunning())
    }
}
