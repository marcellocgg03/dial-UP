package dev.t2u.media

// The cold fill keeps to one time budget: its inputs, its restarts and a download all count, and the entry is told the
// stream is recovering while the fill runs. Fake processes and resolvers only, so none of these needs ffmpeg.

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ColdFillBudgetTest {
    @TempDir lateinit var dir: File

    private var server: MediaServer? = null
    private var builder: FileBuilder? = null
    private val seen = CopyOnWriteArrayList<MediaRequest>()
    private val id = "dQw4w9WgXcQ"
    private val range = mapOf("Range" to "bytes=100-")

    @AfterEach
    fun tearDown() {
        server?.stop()
        builder?.close()
    }

    // ----- fakes -------------------------------------------------------------------------------------------------

    /**
     * A process that ends [lifeMs] after it was made, with [exit]. A timed wait sleeps at most until then; a destroy ends
     * it at once. A [lifeMs] of 0 has ended already.
     */
    private class TimedProcess(
        private val lifeMs: Long,
        private val exit: Int = 0,
        private val stdout: InputStream = ByteArrayInputStream(ByteArray(0)),
    ) : Process() {
        private val endNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lifeMs)

        @Volatile private var destroyed = false

        private fun over() = destroyed || System.nanoTime() >= endNanos

        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = stdout

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun waitFor(): Int = exit

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            val left = endNanos - System.nanoTime()
            if (!destroyed && left > 0) Thread.sleep(TimeUnit.NANOSECONDS.toMillis(minOf(left, unit.toNanos(timeout))).coerceAtLeast(1))
            return over()
        }

        override fun exitValue(): Int = exit

        override fun destroy() {
            destroyForcibly()
        }

        override fun destroyForcibly(): Process {
            destroyed = true
            return this
        }

        override fun isAlive(): Boolean = !over()
    }

    private class ScriptedLauncher(private val script: (List<String>) -> Process) : PipeLauncher {
        val starts = CopyOnWriteArrayList<List<String>>()

        override fun start(args: List<String>): Process {
            starts.add(args)
            return script(args)
        }

        fun fills() = starts.count { it.first() == "-y" }
    }

    private class ScriptedResolver(private val onResolve: suspend (call: Int) -> ResolvedInfo) : VideoResolver {
        val resolves = AtomicInteger()
        val invalidations = AtomicInteger()

        override suspend fun resolve(videoId: String): ResolvedInfo = onResolve(resolves.getAndIncrement())

        override fun invalidate(videoId: String) {
            invalidations.incrementAndGet()
        }
    }

    private class CountingDownloader : SourceDownloader {
        val calls = AtomicInteger()

        override suspend fun download(videoId: String, info: ResolvedInfo, target: File) {
            calls.incrementAndGet()
            target.writeBytes(ByteArray(100) { 3 })
        }
    }

    private fun info(n: Int = 0) = ResolvedInfo(
        "https://rr1.googlevideo.com/videoplayback?id=$id&n=$n&sig=SECRET", "m4a", "audio/mp4", emptyMap(),
        "t", "a", "", "", 60.0, 0, "140",
    )

    private val live = ByteArray(3000) { (it % 251).toByte() }

    /**
     * A fill ("-y" first, part file last) writes 600 bytes and lives [fillLifeMs]; [exits] gives each fill's exit code.
     * A live run prints [live].
     */
    private fun launcher(fillLifeMs: Long = 0, exits: (Int) -> Int = { 0 }): ScriptedLauncher {
        val fillsMade = AtomicInteger()
        return ScriptedLauncher { args ->
            if (args.first() == "-y") {
                File(args.last()).writeBytes(ByteArray(600) { 1 })
                TimedProcess(fillLifeMs, exits(fillsMade.getAndIncrement()))
            } else {
                TimedProcess(0, stdout = ByteArrayInputStream(live))
            }
        }
    }

    private fun serve(launcher: PipeLauncher, resolver: VideoResolver, budgetMs: Long, files: FileBuilder? = null): MediaServer =
        MediaServer(
            "127.0.0.1", 0, launcher, { seen.add(it) }, File(dir, "buffer"), resolver,
            PipeRangeConfig(coldFillTimeoutMs = budgetMs), TestHttpFetcher(), files = files,
        ).also {
            it.start()
            server = it
        }

    private fun fileBuilder(launcher: PipeLauncher, downloader: SourceDownloader): FileBuilder = FileBuilder(
        dir = File(dir, "build"),
        launcher = launcher,
        resolver = ScriptedResolver { info(it) },
        downloader = downloader,
        retryDelaysMs = listOf(10L, 10L),
    ).also { builder = it }

    private fun awaitReport(): MediaRequest {
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            seen.firstOrNull()?.let { return it }
            Thread.sleep(25)
        }
        throw AssertionError("no request reported, saw $seen")
    }

    // ----- the budget --------------------------------------------------------------------------------------------

    @Test
    @DisplayName("a resolve slower than the budget ends the fill, and the live path answers 200")
    fun aSlowResolveEndsTheFill() {
        val launcher = launcher()
        val resolver = ScriptedResolver { call ->
            if (call == 0) delay(5000)
            info(call)
        }
        val ms = serve(launcher, resolver, budgetMs = 500)
        val r = RawHttp.request(ms.resolvedPort(), "GET", ms.registerVideo(VideoEntry(id, "adts")), range)
        assertEquals(200, r.status, "reported: $seen")
        assertTrue(live.contentEquals(r.body))
        assertEquals("range fill passed the 500 ms budget", awaitReport().note)
        assertEquals(0, launcher.fills(), "no fill process was started")
    }

    @Test
    @DisplayName("restarts of the fill share one budget")
    fun restartsShareOneBudget() {
        // each fill ends 2 s after it started: the first with an error, the second well, but 2 s + 2 s is over the 3 s budget
        val launcher = launcher(fillLifeMs = 2000, exits = { if (it == 0) 1 else 0 })
        val ms = serve(launcher, ScriptedResolver { info(it) }, budgetMs = 3000)
        val r = RawHttp.request(ms.resolvedPort(), "GET", ms.registerVideo(VideoEntry(id, "adts")), range)
        assertEquals(200, r.status, "reported: $seen")
        assertTrue(live.contentEquals(r.body))
        assertEquals("range fill passed the 3000 ms budget", awaitReport().note)
        assertEquals(2, launcher.fills(), "the second fill was started and cut at the budget")
    }

    // ----- no download inside the fill ---------------------------------------------------------------------------

    @Test
    @DisplayName("the fill does not download the track; the live path does")
    fun theFillDoesNotDownload() {
        val launcher = launcher()
        val downloader = CountingDownloader()
        val files = fileBuilder(launcher, downloader)
        val ms = serve(launcher, ScriptedResolver { throw ResolveException("no url") }, budgetMs = 5000, files = files)
        val r = RawHttp.request(ms.resolvedPort(), "GET", ms.registerVideo(VideoEntry(id, "adts")), range)
        assertEquals(200, r.status, "reported: $seen")
        assertTrue(live.contentEquals(r.body))
        assertEquals(0, launcher.fills(), "the fill started nothing")
        assertEquals(1, downloader.calls.get(), "the download ran once, in the live path")
    }

    @Test
    @DisplayName("a finished source is still used by the fill")
    fun aFinishedSourceIsStillUsed() {
        val launcher = launcher()
        val downloader = CountingDownloader()
        val files = fileBuilder(launcher, downloader)
        val resolver = ScriptedResolver { throw ResolveException("no url") }
        val ms = serve(launcher, resolver, budgetMs = 5000, files = files)
        runBlocking { files.sourceFile(id) }
        val r = RawHttp.request(ms.resolvedPort(), "GET", ms.registerVideo(VideoEntry(id, "adts")), range)
        assertEquals(206, r.status, "reported: $seen")
        assertEquals("range-fill", awaitReport().pipeMode)
        assertEquals(1, downloader.calls.get(), "the downloader did not run again")
        assertEquals(0, resolver.resolves.get(), "the YouTube attempts were not asked")
    }

    // ----- recovering --------------------------------------------------------------------------------------------

    @Test
    @DisplayName("a good fill tells the entry it is recovering, then that it is over")
    fun aGoodFillReportsRecoveringOnce() {
        val events = CopyOnWriteArrayList<Boolean>()
        val ms = serve(launcher(), ScriptedResolver { info(it) }, budgetMs = 5000)
        val path = ms.registerVideo(VideoEntry(id, "adts", onRecovering = { events += it }))
        assertEquals(206, RawHttp.request(ms.resolvedPort(), "GET", path, range).status, "reported: $seen")
        assertEquals(listOf(true, false), events.toList())
    }

    @Test
    @DisplayName("a fill that passes its budget, then the live 200, tells the entry recovering once and then over")
    fun aFillOverItsBudgetReportsRecoveringOnce() {
        val events = CopyOnWriteArrayList<Boolean>()
        val ms = serve(launcher(fillLifeMs = 60_000), ScriptedResolver { info(it) }, budgetMs = 300)
        val path = ms.registerVideo(VideoEntry(id, "adts", onRecovering = { events += it }))
        assertEquals(200, RawHttp.request(ms.resolvedPort(), "GET", path, range).status, "reported: $seen")
        assertEquals(listOf(true, false), events.toList())
    }
}
