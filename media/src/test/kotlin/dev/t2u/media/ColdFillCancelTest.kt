package dev.t2u.media

// A cold fill whose request is cancelled gives back its part slot and deletes its part file, wherever the cancel lands:
// as the part file is made, or at the last step that registers the finished file. Fake processes only, no ffmpeg needed.

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ColdFillCancelTest {
    @TempDir lateinit var dir: File

    /** A process that has ended with exit 0; [onExitValue] runs when the fill reads the exit code. */
    private class EndedProcess(private val onExitValue: () -> Unit) : Process() {
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = InputStream.nullInputStream()

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun waitFor(): Int = 0

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true

        override fun exitValue(): Int {
            onExitValue()
            return 0
        }

        override fun destroy() = Unit

        override fun isAlive(): Boolean = false
    }

    private fun request(launcher: PipeLauncher): PipeRequest {
        val call = Proxy.newProxyInstance(
            ApplicationCall::class.java.classLoader,
            arrayOf(ApplicationCall::class.java),
        ) { _, _, _ -> error("the call is not used here") } as ApplicationCall
        return PipeRequest(
            call = call,
            entry = StreamEntry(StreamSource.FileSource(File("x")), "adts", "audio/aac", "x"),
            token = "t",
            out = Outcome(),
            attempts = listOf(PipeAttempt("a", input = { listOf("-i", "in") })),
            launcher = launcher,
            tail = emptyList(),
        )
    }

    private fun assertNothingLeft(cache: PipeRangeCache, parts: File) {
        assertEquals(0, cache.openPartCount(), "a part slot is still held")
        assertEquals(emptyList(), parts.listFiles { f -> f.name.endsWith(".part") }?.toList().orEmpty(), "a part file is left")
    }

    @Test
    @DisplayName("a cancel at the last step, before the finished file is registered, frees the part slot and file")
    fun aCancelAtThePromoteLeavesNothing() {
        val parts = File(dir, "parts")
        val cache = PipeRangeCache(parts, PipeRangeConfig())
        var target: Job? = null
        // The fill reads the exit code just before it registers the file: the cancel lands there. The fill runs on IO, as
        // the IO hops inside it do; a caller on another dispatcher is stopped one step earlier, by the kill's own hop.
        val launcher = PipeLauncher { args ->
            File(args.last()).writeBytes(ByteArray(600) { 1 })
            EndedProcess { target?.cancel() }
        }
        runBlocking {
            val fill = async(Dispatchers.IO) {
                target = coroutineContext[Job]
                ColdFill(FfmpegSlots(2, 2), PipeRangeConfig()).coldFill(request(launcher), cache) {}
            }
            assertFailsWith<CancellationException> { fill.await() }
        }
        assertNotNull(target)
        assertNothingLeft(cache, parts)
        assertEquals(null, cache.lookup("t"), "a cancelled fill registered nothing")
    }

    @Test
    @DisplayName("a cancel as the part file comes back from the IO thread frees the part slot and file")
    fun aCancelAsThePartFileIsMadeLeavesNothing() {
        val parts = object : File(File(dir, "parts").path) {
            @Volatile var target: Job? = null

            // the cache checks its directory while it makes the part file: the cancel lands on that IO thread
            override fun isDirectory(): Boolean = super.isDirectory().also { target?.cancel() }
        }
        parts.mkdirs()
        val cache = PipeRangeCache(parts, PipeRangeConfig())
        val launcher = PipeLauncher { error("no process should start") }
        runBlocking {
            val fill = async(Dispatchers.Default) {
                parts.target = coroutineContext[Job]
                ColdFill(FfmpegSlots(2, 2), PipeRangeConfig()).coldFill(request(launcher), cache) {}
            }
            assertFailsWith<CancellationException> { fill.await() }
        }
        assertTrue(parts.target != null)
        assertNothingLeft(cache, parts)
    }
}
