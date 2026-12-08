package dev.t2u.media

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A run whose input broke off is never kept as a complete run (the range cache), a run whose input only had to reconnect
 * still is, and only runs whose cache write was accepted before ffmpeg starts get `-xerror`. The real-ffmpeg cases use an
 * upstream that cuts its first answer in half; the others use a fake launcher and read the arguments of each start.
 */
class CutInputTest {
    @TempDir lateinit var dir: File

    private var server: MediaServer? = null
    private var upstream: CutUpstream? = null
    private val seen = CopyOnWriteArrayList<MediaRequest>()
    private val cacheDir get() = File(dir, "buffer/range-cache")

    @AfterEach
    fun tearDown() {
        server?.stop()
        upstream?.close()
    }

    // ----- fakes -------------------------------------------------------------------------------------------------

    /** A process that never ran: [stdout] is what ffmpeg would print, every timed wait answers at once. */
    private class FakeProcess(
        private val stdout: InputStream = ByteArrayInputStream(ByteArray(0)),
        private val onDestroy: () -> Unit = {},
    ) : Process() {
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = stdout

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun waitFor(): Int = 0

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true

        override fun exitValue(): Int = 0

        override fun destroy() {
            destroyForcibly()
        }

        override fun destroyForcibly(): Process {
            onDestroy()
            return this
        }

        override fun isAlive(): Boolean = false
    }

    private class ScriptedLauncher(private val script: (List<String>) -> Process) : PipeLauncher {
        val starts = CopyOnWriteArrayList<List<String>>()

        override fun start(args: List<String>): Process {
            starts.add(args)
            return script(args)
        }

        override fun stderrTail(process: Process): String = ""
    }

    /** Unbounded output at a gentle pace; ends once [stopped] says so. */
    private class EndlessStream(private val stopped: () -> Boolean) : InputStream() {
        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (stopped()) return -1
            Thread.sleep(5)
            val n = minOf(len, 4096)
            java.util.Arrays.fill(b, off, off + n, 7)
            return n
        }
    }

    /** Resolves every id to a googlevideo URL that holds the id, so a start can be told apart by its input. */
    private class IdResolver : VideoResolver {
        override suspend fun resolve(videoId: String): ResolvedInfo = ResolvedInfo(
            "https://rr1.googlevideo.com/videoplayback?id=$videoId&sig=SECRET", "m4a", "audio/mp4", emptyMap(),
            "t", "a", "", "", 60.0, 0, "140",
        )

        override fun invalidate(videoId: String) = Unit
    }

    /**
     * What a loopback upstream answers to ffmpeg. A path starting with `/healthy` is served whole. `/reconnect` and `/cut`
     * cut their first answer after half of its bytes; later requests to `/reconnect` are served normally, later ones to
     * `/cut` get 502 (what the feed relay answers when YouTube fails). One request per connection.
     */
    private class CutUpstream(private val file: ByteArray) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val requests = ConcurrentHashMap<String, AtomicInteger>()
        val base = "http://127.0.0.1:${socket.localPort}"

        init {
            thread(isDaemon = true, name = "cut-upstream") {
                while (true) {
                    val s = try {
                        socket.accept()
                    } catch (_: IOException) {
                        return@thread
                    }
                    thread(isDaemon = true, name = "cut-upstream-conn") { runCatching { s.use { answer(it) } } }
                }
            }
        }

        private fun answer(s: Socket) {
            val input = s.getInputStream().buffered()
            val path = RawHttp.readLine(input)?.split(' ')?.getOrNull(1) ?: return
            var range = ""
            while (true) {
                val line = RawHttp.readLine(input) ?: return
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
            }
            val first = requests.computeIfAbsent(path) { AtomicInteger() }.getAndIncrement() == 0
            val out = s.getOutputStream()
            if (path.startsWith("/cut") && !first) {
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val broken = first && (path.startsWith("/cut") || path.startsWith("/reconnect"))
            send(out, range, broken)
        }

        /** The bytes [range] asks for (all when empty), or only the first half of them when [broken]; the connection then closes. */
        private fun send(out: OutputStream, range: String, broken: Boolean) {
            val m = Regex("bytes=(\\d+)-(\\d*)").find(range)
            val a = m?.groupValues?.get(1)?.toInt() ?: 0
            val b = m?.groupValues?.get(2)?.toIntOrNull() ?: (file.size - 1)
            val head = StringBuilder(if (m != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            head.append("Accept-Ranges: bytes\r\nContent-Type: audio/mp4\r\nConnection: close\r\n")
            if (m != null) head.append("Content-Range: bytes $a-$b/${file.size}\r\n")
            head.append("Content-Length: ${b - a + 1}\r\n\r\n")
            out.write(head.toString().toByteArray())
            out.write(file, a, if (broken) (b - a + 1) / 2 else b - a + 1)
            out.flush()
        }

        override fun close() {
            socket.close()
        }
    }

    // ----- helpers -----------------------------------------------------------------------------------------------

    private fun payload(n: Int) = ByteArray(n) { (it % 251).toByte() }

    private fun assumeFfmpeg() = assumeTrue(File(ToolPaths.ffmpeg).canExecute(), "needs ${ToolPaths.ffmpeg}")

    /** A generated 60 s AAC m4a, the kind of file YouTube serves, behind a [CutUpstream]. */
    private fun startUpstream(): CutUpstream {
        val src = File(dir, "src.m4a")
        val p = ProcessBuilder(
            ToolPaths.ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=60",
            "-c:a", "aac", "-b:a", "128k", "-f", "mp4", "-movflags", "frag_keyframe+empty_moov", src.absolutePath,
        ).redirectErrorStream(true).start()
        val log = p.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals(0, p.waitFor(), log)
        return CutUpstream(src.readBytes()).also { upstream = it }
    }

    /** A resolver that sends every video to [url]. */
    private fun resolverTo(url: String) = object : VideoResolver {
        override suspend fun resolve(videoId: String): ResolvedInfo =
            ResolvedInfo(url, "m4a", "audio/mp4", emptyMap(), "t", "a", "", "", 60.0, 0, "140")

        override fun invalidate(videoId: String) = Unit
    }

    private fun serveReal(resolver: VideoResolver): MediaServer = MediaServer(
        "127.0.0.1", 0, JvmPipeLauncher(ToolPaths.ffmpeg), { seen.add(it) }, File(dir, "buffer"), resolver,
        PipeRangeConfig(enabled = true, coldFillTimeoutMs = 30_000), upstream = TestHttpFetcher(),
    ).also {
        it.start()
        server = it
    }

    private fun serveFake(
        launcher: PipeLauncher,
        resolver: VideoResolver? = IdResolver(),
        config: PipeRangeConfig = PipeRangeConfig(enabled = true),
    ): MediaServer = MediaServer("127.0.0.1", 0, launcher, { seen.add(it) }, File(dir, "buffer"), resolver, config, TestHttpFetcher()).also {
        it.start()
        server = it
    }

    private fun get(ms: MediaServer, path: String, headers: Map<String, String> = emptyMap(), version: String = "HTTP/1.1") =
        RawHttp.request(ms.resolvedPort(), "GET", path, headers, version)

    private fun cacheFiles(): List<String> = cacheDir.listFiles()?.map { it.name }?.sorted().orEmpty()

    private fun awaitReport(predicate: (MediaRequest) -> Boolean): MediaRequest {
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            seen.firstOrNull(predicate)?.let { return it }
            Thread.sleep(25)
        }
        throw AssertionError("no matching request reported, saw $seen")
    }

    private fun List<String>.stopsOnError() = "-xerror" in this

    // ----- real ffmpeg, an upstream that breaks off ------------------------------------------------------------

    @Test
    @DisplayName("a live run whose input broke off and cannot reconnect leaves no complete run in the range cache")
    fun aCutLiveRunIsNotCached() {
        assumeFfmpeg()
        val up = startUpstream()
        val ms = serveReal(resolverTo("${up.base}/cut.m4a"))
        val path = ms.registerVideo(VideoEntry("ccccccccccc", "adts"))
        val first = get(ms, path)
        assertEquals(200, first.status, "reported: $seen")
        assertTrue(first.body.isNotEmpty())
        assertEquals(emptyList(), cacheFiles(), "no finished run and no part file")
        // a later Range must not be answered from half a track
        get(ms, path, mapOf("Range" to "bytes=100-"))
        assertNotEquals("cached-range", awaitReport { it.uri == path && it.range != null }.pipeMode)
        assertEquals(emptyList(), cacheFiles().filter { it.endsWith(".bin") })
    }

    @Test
    @DisplayName("a cold fill whose input broke off is not answered as a range fill and leaves no cached file")
    fun aCutColdFillIsNotCached() {
        assumeFfmpeg()
        val up = startUpstream()
        val ms = serveReal(resolverTo("${up.base}/cut.m4a"))
        val path = ms.registerVideo(VideoEntry("ddddddddddd", "adts"))
        get(ms, path, mapOf("Range" to "bytes=100-"))
        val rep = awaitReport { it.uri == path }
        assertNotEquals("range-fill", rep.pipeMode, "reported: $rep")
        assertEquals(emptyList(), cacheFiles().filter { it.endsWith(".bin") })
    }

    @Test
    @DisplayName("a run with one reconnect that works is cached with the same total as a healthy run")
    fun aRunWithOneWorkingReconnectIsStillCached() {
        assumeFfmpeg()
        val up = startUpstream()
        val ms = serveReal(object : VideoResolver {
            override suspend fun resolve(videoId: String): ResolvedInfo = ResolvedInfo(
                "${up.base}/${if (videoId == "hhhhhhhhhhh") "healthy" else "reconnect"}.m4a", "m4a", "audio/mp4", emptyMap(),
                "t", "a", "", "", 60.0, 0, "140",
            )

            override fun invalidate(videoId: String) = Unit
        })
        val healthy = get(ms, ms.registerVideo(VideoEntry("hhhhhhhhhhh", "adts")))
        assertEquals(200, healthy.status, "reported: $seen")
        val total = healthy.body.size
        assertTrue(total > 100_000, "body $total")

        val path = ms.registerVideo(VideoEntry("rrrrrrrrrrr", "adts"))
        val first = get(ms, path)
        assertEquals(200, first.status, "reported: $seen")
        assertEquals(total, first.body.size, "the reconnect run is as long as the healthy run")
        val r = get(ms, path, mapOf("Range" to "bytes=100-"))
        assertEquals(206, r.status, "reported: $seen")
        assertEquals("bytes 100-${total - 1}/$total", r.header("Content-Range"))
        assertEquals("cached-range", awaitReport { it.uri == path && it.status == 206 }.pipeMode)
    }

    // ----- fake launcher: which runs get -xerror ----------------------------------------------------------------

    /** A launcher whose file runs ("-y" first, output path last) write [fileBytes] and whose pipe runs print [live]. */
    private fun fileOrPipe(fileBytes: Int = 500, live: ByteArray = payload(3000)) = ScriptedLauncher { args ->
        if (args.first() == "-y") {
            File(args.last()).writeBytes(ByteArray(fileBytes) { 1 })
            FakeProcess()
        } else {
            FakeProcess(stdout = ByteArrayInputStream(live))
        }
    }

    @Test
    @DisplayName("the cold fill's ffmpeg gets -xerror and keeps -y first")
    fun theColdFillStopsOnError() {
        val launcher = fileOrPipe()
        val ms = serveFake(launcher)
        val path = ms.registerVideo(VideoEntry("aaaaaaaaaaa", "adts"))
        assertEquals(206, get(ms, path, mapOf("Range" to "bytes=100-")).status, "reported: $seen")
        val fill = launcher.starts.single { it.first() == "-y" }
        assertTrue(fill.stopsOnError(), "$fill")
    }

    @Test
    @DisplayName("a live run of a video token on a server with the range cache gets -xerror")
    fun aLiveVideoRunStopsOnError() {
        val launcher = fileOrPipe()
        val ms = serveFake(launcher)
        assertEquals(200, get(ms, ms.registerVideo(VideoEntry("aaaaaaaaaaa", "adts"))).status)
        assertTrue(launcher.starts.single().stopsOnError(), "${launcher.starts}")
    }

    @Test
    @DisplayName("a live run of a token whose run is already cached keeps ffmpeg's tolerance")
    fun aLiveRunOfACachedTokenHasNoXerror() {
        val launcher = fileOrPipe()
        val ms = serveFake(launcher)
        val path = ms.registerVideo(VideoEntry("aaaaaaaaaaa", "adts"))
        assertEquals(200, get(ms, path).status)
        assertEquals(200, get(ms, path).status)
        assertEquals(2, launcher.starts.size)
        assertTrue(launcher.starts[0].stopsOnError(), "the first run feeds the cache")
        assertFalse(launcher.starts[1].stopsOnError(), "the second run feeds nothing: ${launcher.starts[1]}")
    }

    @Test
    @DisplayName("a plain pipe token, and a video token on a server without the range cache, keep ffmpeg's tolerance")
    fun runsThatCannotFeedTheCacheHaveNoXerror() {
        val plain = fileOrPipe()
        val withCache = serveFake(plain)
        val plainPath = withCache.register(StreamEntry(StreamSource.PipeSource(listOf("-i", "x", "-vn")), "adts", "audio/aac", "unit"))
        assertEquals(200, get(withCache, plainPath).status)
        assertFalse(plain.starts.single().stopsOnError(), "${plain.starts}")
        withCache.stop()

        val bare = fileOrPipe()
        val withoutCache = serveFake(bare, config = PipeRangeConfig(enabled = false))
        assertEquals(200, get(withoutCache, withoutCache.registerVideo(VideoEntry("aaaaaaaaaaa", "adts"))).status)
        assertFalse(bare.starts.single().stopsOnError(), "${bare.starts}")
    }

    @Test
    @DisplayName("the HTTP/1.0 run, which feeds no cache, keeps ffmpeg's tolerance")
    fun theBufferedRunHasNoXerror() {
        val launcher = fileOrPipe()
        val ms = serveFake(launcher)
        val r = get(ms, ms.registerVideo(VideoEntry("aaaaaaaaaaa", "adts")), version = "HTTP/1.0")
        assertEquals(200, r.status, "reported: $seen")
        assertFalse(launcher.starts.single().stopsOnError(), "${launcher.starts}")
    }

    @Test
    @DisplayName("a live run that finds every part slot taken has no -xerror")
    fun aLiveRunWithNoFreePartSlotHasNoXerror() {
        val aStopped = AtomicBoolean()
        // ffmpeg's input is a feed token, so the two runs are told apart by their order: A starts first
        val first = AtomicBoolean(true)
        val launcher = ScriptedLauncher { _ ->
            if (first.getAndSet(false)) {
                FakeProcess(stdout = EndlessStream { aStopped.get() }, onDestroy = { aStopped.set(true) })
            } else {
                FakeProcess(stdout = ByteArrayInputStream(payload(3000)))
            }
        }
        val ms = serveFake(launcher, config = PipeRangeConfig(enabled = true, maxConcurrentParts = 1))
        val pathA = ms.registerVideo(VideoEntry("aaaaaaaaaaa", "adts"))
        val pathB = ms.registerVideo(VideoEntry("bbbbbbbbbbb", "adts"))
        Socket("127.0.0.1", ms.resolvedPort()).use { s ->
            s.soTimeout = 10_000
            s.getOutputStream().apply {
                write(RawHttp.requestBytes("GET", pathA, "HTTP/1.1", emptyMap()))
                flush()
            }
            val input = s.getInputStream().buffered()
            RawHttp.readHead(input)
            assertEquals(2000, input.readNBytes(2000).size) // A is streaming and holds the only part slot
            assertEquals(200, get(ms, pathB).status, "reported: $seen")
        }
        assertEquals(2, launcher.starts.size, "${launcher.starts}")
        val (a, b) = launcher.starts.toList()
        assertTrue(a.stopsOnError(), "A got the part slot: $a")
        assertFalse(b.stopsOnError(), "B's cache write was refused before the start: $b")
    }

    @Test
    @DisplayName("starts that fail leave no part slot and no part file behind")
    fun failedStartsLeaveNoPartSlotOrFile() {
        val failing = AtomicBoolean(true)
        val launcher = ScriptedLauncher { _ ->
            if (failing.get()) throw IOException("Cannot run program \"/nowhere/ffmpeg\": error=2")
            FakeProcess(stdout = ByteArrayInputStream(payload(3000)))
        }
        val ms = serveFake(launcher, config = PipeRangeConfig(enabled = true, maxConcurrentParts = 1))
        assertEquals(502, get(ms, ms.registerVideo(VideoEntry("aaaaaaaaaaa", "adts"))).status, "reported: $seen")
        assertEquals(emptyList(), cacheFiles().filter { it.endsWith(".part") })
        failing.set(false)
        assertEquals(200, get(ms, ms.registerVideo(VideoEntry("bbbbbbbbbbb", "adts"))).status, "reported: $seen")
        val b = launcher.starts.last()
        assertTrue(b.stopsOnError(), "B gets the only part slot: $b")
    }
}
