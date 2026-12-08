package dev.t2u.media

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Port of the cache titles of reference/tube2upnp/test/remux.test.js (D-16), against real ffmpeg (from PATH) and
 * ffprobe. The source a track is "downloaded" from is a generated fragmented M4A; no network is involved.
 * Eviction runs inside the build (before `prepare` returns), so no test waits for a background prune.
 */
class MediaServerCacheTest {
    @TempDir lateinit var dir: File

    private val ffmpeg = ToolPaths.ffmpeg
    private val ffprobe = ToolPaths.ffprobe
    private lateinit var buildDir: File
    private lateinit var launcher: PipeLauncher
    private val servers = CopyOnWriteArrayList<MediaServer>()
    private val seen = CopyOnWriteArrayList<MediaRequest>()

    /** The server reports a request after it has answered it, so a client can see the response first. */
    private fun awaitReport(predicate: (MediaRequest) -> Boolean): MediaRequest {
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            seen.lastOrNull(predicate)?.let { return it }
            Thread.sleep(25)
        }
        throw AssertionError("no matching request reported, saw $seen")
    }

    /** Copies a generated source to the requested target, as a real download would leave a file there. */
    private class FakeSourceDownloader(private val src: File) : SourceDownloader {
        val calls = AtomicInteger()

        override suspend fun download(videoId: String, info: ResolvedInfo, target: File) {
            calls.incrementAndGet()
            src.copyTo(target, overwrite = true)
        }
    }

    private class StubResolver : VideoResolver {
        override suspend fun resolve(videoId: String): ResolvedInfo =
            ResolvedInfo("https://stub.invalid/a.m4a", "m4a", "audio/mp4", emptyMap(), "t", "a", "", "", 60.0, 0, "140")

        override fun invalidate(videoId: String) {}
    }

    @BeforeEach
    fun setUp() {
        assumeTrue(File(ffmpeg).canExecute() && File(ffprobe).canExecute(), "needs $ffmpeg and $ffprobe")
        buildDir = File(dir, "build")
        launcher = JvmPipeLauncher(ffmpeg)
    }

    @AfterEach
    fun tearDown() {
        servers.forEach { it.stop() }
    }

    private fun makeSource(name: String, seconds: Int): File {
        val out = File(dir, name)
        val p = ProcessBuilder(
            ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=$seconds",
            "-c:a", "aac", "-b:a", "128k", "-f", "mp4", "-movflags", "frag_keyframe+empty_moov", out.absolutePath,
        ).redirectErrorStream(true).start()
        val log = p.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals(0, p.waitFor(), log)
        return out
    }

    private fun serve(
        downloader: SourceDownloader,
        cacheLimitBytes: Long = 64L * 1_048_576L,
        events: MutableList<Map<String, Any?>>? = null,
    ): MediaServer {
        val builder = FileBuilder(
            dir = buildDir,
            launcher = launcher,
            resolver = StubResolver(),
            downloader = downloader,
            cacheLimitBytes = { cacheLimitBytes },
            retryDelaysMs = listOf(10L, 10L),
            onEvent = { e -> events?.add(e) },
        )
        return MediaServer("127.0.0.1", 0, launcher, { seen.add(it) }, File(dir, "pipe"), StubResolver(), upstream = TestHttpFetcher(), files = builder).also {
            it.start()
            servers.add(it)
        }
    }

    private fun get(ms: MediaServer, path: String) = RawHttp.request(ms.resolvedPort(), "GET", path)

    private fun durationOf(bytes: ByteArray): Double {
        val f = File(dir, "out-${System.nanoTime()}")
        f.writeBytes(bytes)
        val p = ProcessBuilder(ffprobe, "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", f.absolutePath)
            .redirectErrorStream(true).start()
        val text = p.inputStream.readBytes().toString(Charsets.UTF_8).trim()
        p.waitFor()
        return text.toDouble()
    }

    private fun cached(): List<String> = buildDir.listFiles()!!.map { it.name }.filter { it != ".transient" }.sorted()

    @Test
    fun mp4KeepsOnlyRendererReadyFilesAndReusesThem() = runBlocking {
        val source = makeSource("source.m4a", 5)
        val downloader = FakeSourceDownloader(source)
        val limit = source.length() * 2 + 1_000
        val ms = serve(downloader, cacheLimitBytes = limit)
        val a = VideoEntry("aaaaaaaaaaa", "mp4")
        val b = VideoEntry("bbbbbbbbbbb", "mp4")
        val pathA = ms.prepareAndRegister(a)
        assertEquals(200, get(ms, pathA).status)
        ms.release(pathA)
        val pathB = ms.prepareAndRegister(b)
        assertEquals(200, get(ms, pathB).status)
        ms.release(pathB)

        assertEquals(listOf("aaaaaaaaaaa-mp4-0.m4a", "bbbbbbbbbbb-mp4-0.m4a"), cached())
        assertEquals(2, ms.cacheInfo()!!.files)
        assertEquals(0, ms.cacheInfo()!!.temporaryFiles)
        assertTrue(ms.cacheInfo()!!.bytes <= limit)
        ms.prepare(a)
        assertEquals(2, downloader.calls.get(), "replaying a cached MP4 does not download again")
    }

    @Test
    @DisplayName("oversized files play temporarily and are removed after release")
    fun aFileLargerThanTheCapIsStillServedAndOlderFilesAreEvictedFirst() = runBlocking {
        val ms = serve(FakeSourceDownloader(makeSource("src.m4a", 60)), cacheLimitBytes = 1)
        val a = VideoEntry("mmmmmmmmmmm", "mp4")
        val pathA = ms.prepareAndRegister(a)
        val ra = get(ms, pathA)
        assertEquals(200, ra.status)
        assertTrue(durationOf(ra.body) > 59, "complete file served")
        assertEquals(listOf("mmmmmmmmmmm-mp4-0.m4a"), cached(), "only the playback file is still needed")
        assertEquals(0, ms.cacheInfo()!!.files)
        assertTrue(ms.cacheInfo()!!.temporaryBytes > 0)

        // The renderer lets go of a stream when the next track replaces it (D-04); until then its token pins the file.
        ms.release(pathA)
        assertEquals(emptyList(), cached(), "temporary file removed on release")
        val b = VideoEntry("nnnnnnnnnnn", "mp4")
        val pathB = ms.prepareAndRegister(b)
        val rb = get(ms, pathB)
        assertEquals(200, rb.status)
        assertEquals(listOf("nnnnnnnnnnn-mp4-0.m4a"), cached())
        ms.release(pathB)
        assertEquals(emptyList(), cached())
        Unit
    }

    @Test
    fun sourceCanBeEvictedAfterConversionToMakeRoomForOutput() = runBlocking {
        val source = makeSource("single-budget.m4a", 5)
        val limit = source.length() * 3 / 2
        val ms = serve(FakeSourceDownloader(source), cacheLimitBytes = limit)
        val path = ms.prepareAndRegister(VideoEntry("xxxxxxxxxxx", "mp4"))
        assertEquals(200, get(ms, path).status)
        assertTrue(ms.cacheInfo()!!.bytes <= limit)
        assertTrue(builtOf("xxxxxxxxxxx").isFile)
        assertTrue(!File(buildDir, "xxxxxxxxxxx.source").exists())
        ms.release(path)
        assertTrue(builtOf("xxxxxxxxxxx").exists(), "the admitted output stays reusable")
    }

    @Test
    @DisplayName("cache: a file that vanished after it was built is built again")
    fun aFileThatVanishedAfterItWasBuiltIsBuiltAgain() = runBlocking {
        val downloader = FakeSourceDownloader(makeSource("src.m4a", 60))
        val ms = serve(downloader)
        val entry = VideoEntry("ooooooooooo", "mp4")
        ms.prepare(entry)
        get(ms, ms.registerVideo(entry))
        val before = downloader.calls.get()
        buildDir.listFiles()!!.forEach { it.delete() } // e.g. Android reclaiming the cache directory
        ms.prepare(entry)
        val again = get(ms, ms.registerVideo(entry))
        assertEquals(200, again.status)
        assertTrue(durationOf(again.body) > 59)
        assertEquals(1, downloader.calls.get() - before, "source downloaded again")
        Unit
    }

    /** Copies the source like [FakeSourceDownloader] until [failing] is set, then throws "nope". */
    private class SwitchableDownloader(private val src: File) : SourceDownloader {
        val calls = AtomicInteger()

        @Volatile var failing = false

        override suspend fun download(videoId: String, info: ResolvedInfo, target: File) {
            calls.incrementAndGet()
            if (failing) throw IllegalStateException("nope")
            src.copyTo(target, overwrite = true)
        }
    }

    // ----- token pins (D-04): the playing and the prefetched file are never evicted -----------------

    private fun builtOf(id: String) = File(buildDir, "$id-mp4-0.m4a")

    @Test
    fun aFileBehindALiveTokenIsNeverEvictedUntilTheStreamIsReleased() = runBlocking {
        val ms = serve(FakeSourceDownloader(makeSource("src.m4a", 5)), cacheLimitBytes = 0)
        val a = VideoEntry("aaaaaaaaaaa", "mp4")
        ms.prepare(a)
        val pathA = ms.registerVideo(a) // the prefetched case: registered, never fetched
        val b = VideoEntry("bbbbbbbbbbb", "mp4")
        ms.prepare(b)
        ms.registerVideo(b)
        assertTrue(builtOf("aaaaaaaaaaa").isFile, "pinned by its token: survives the prune after B's build")
        ms.release(pathA)
        val c = VideoEntry("ccccccccccc", "mp4")
        ms.prepare(c)
        assertTrue(!builtOf("aaaaaaaaaaa").exists(), "released: the next prune takes it")
        assertTrue(builtOf("bbbbbbbbbbb").isFile || builtOf("ccccccccccc").isFile)
        Unit
    }

    @Test
    fun aTokenPinnedFileSurvivesClearCacheUntilReleased() = runBlocking {
        val ms = serve(FakeSourceDownloader(makeSource("src.m4a", 5)), cacheLimitBytes = 0)
        val a = VideoEntry("aaaaaaaaaaa", "mp4")
        ms.prepare(a)
        val path = ms.registerVideo(a)
        ms.clearCache()
        assertTrue(builtOf("aaaaaaaaaaa").isFile, "pinned file kept")
        ms.release(path)
        ms.release(path) // a second release is harmless
        ms.clearCache()
        assertTrue(!builtOf("aaaaaaaaaaa").exists(), "released file removed")
        Unit
    }

    @Test
    fun evictingAFileTokenAtMaxTokensReleasesItsPin() = runBlocking {
        val ms = serve(FakeSourceDownloader(makeSource("src.m4a", 5)), cacheLimitBytes = 1)
        val a = VideoEntry("aaaaaaaaaaa", "mp4")
        ms.prepare(a)
        val pathA = ms.registerVideo(a)
        repeat(MediaServer.MAX_TOKENS) {
            ms.register(StreamEntry(StreamSource.PipeSource(emptyList()), "adts", "audio/aac", "filler"))
        }
        assertEquals(MediaServer.MAX_TOKENS, ms.tokenCount())
        assertEquals(404, get(ms, pathA).status, "the first token left the table")
        ms.prepare(VideoEntry("ccccccccccc", "mp4"))
        assertTrue(!builtOf("aaaaaaaaaaa").exists(), "its file is no longer pinned")
        Unit
    }

    @Test
    fun stopReleasesEveryTokenPin() = runBlocking {
        val ms = serve(FakeSourceDownloader(makeSource("src.m4a", 5)), cacheLimitBytes = 1)
        val a = VideoEntry("aaaaaaaaaaa", "mp4")
        ms.prepareAndRegister(a)
        ms.stop()
        assertTrue(!builtOf("aaaaaaaaaaa").exists(), "stop removes oversized temporary files")
        ms.start() // same builder, same pin table
        ms.prepare(VideoEntry("ccccccccccc", "mp4"))
        assertTrue(!builtOf("aaaaaaaaaaa").exists(), "the pin did not survive stop")
        Unit
    }

    @Test
    fun aRegisteredFileWhoseSourceVanishedTooIsRebuiltByDownloadingAgain() = runBlocking {
        val downloader = FakeSourceDownloader(makeSource("src.m4a", 60))
        val ms = serve(downloader)
        val entry = VideoEntry("rrrrrrrrrrr", "mp4")
        ms.prepare(entry)
        val path = ms.registerVideo(entry)
        buildDir.listFiles()!!.forEach { it.delete() } // built file and source gone, e.g. Android reclaimed the cache
        val res = get(ms, path)
        assertEquals(200, res.status)
        assertTrue(durationOf(res.body) > 59, "complete file")
        assertEquals(2, downloader.calls.get(), "the source was downloaded once more")
        assertTrue(seen.none { it.status >= 400 }, seen.toString())
        Unit
    }

    @Test
    fun aRebuildThatFailsAnswers502WithAFixedNoteAndKeepsTheToken() = runBlocking {
        val downloader = SwitchableDownloader(makeSource("src.m4a", 5))
        val ms = serve(downloader)
        val entry = VideoEntry("sssssssssss", "mp4")
        ms.prepare(entry)
        val path = ms.registerVideo(entry)
        val tokens = ms.tokenCount()
        buildDir.listFiles()!!.forEach { it.delete() }
        downloader.failing = true
        assertEquals(502, get(ms, path).status)
        val failed = awaitReport { it.status == 502 }
        assertEquals("rebuild failed", failed.note)
        assertTrue(!failed.note!!.contains("http"), "no URL in the note")
        assertEquals(tokens, ms.tokenCount(), "the token table is unchanged")
        // a later request builds it once the cause is gone
        downloader.failing = false
        assertEquals(200, get(ms, path).status)
        Unit
    }

    @Test
    fun aFileTokenWithoutARebuildPathStillAnswers404FileVanished() = runBlocking {
        val ms = serve(FakeSourceDownloader(makeSource("src.m4a", 1)))
        val file = File(buildDir, "plain.m4a").also { it.parentFile.mkdirs(); it.writeBytes(ByteArray(100)) }
        val path = ms.register(StreamEntry(StreamSource.FileSource(file), "mp4", "audio/mp4", "plain"))
        assertEquals(200, get(ms, path).status)
        file.delete()
        assertEquals(404, get(ms, path).status)
        assertEquals(404, RawHttp.request(ms.resolvedPort(), "HEAD", path).status)
        awaitReport { it.status == 404 && it.note == "file vanished" }
        Unit
    }

    @Test
    @DisplayName("cache survives a restart; half-written files are dropped; clear works")
    fun cacheSurvivesARestartHalfWrittenFilesAreDroppedClearWorks() = runBlocking {
        val downloader = FakeSourceDownloader(makeSource("src.m4a", 5))
        val entry = VideoEntry("iiiiiiiiiii", "mp4")
        val first = serve(downloader)
        first.prepare(entry)
        first.stop()
        assertEquals(1, downloader.calls.get())
        // Simulate a crash mid-download of another track.
        File(buildDir, "jjjjjjjjjjj.source.download").writeText("half")

        val second = serve(downloader)
        second.prepare(entry)
        assertEquals(1, downloader.calls.get(), "served from the cache kept on disk, not downloaded again")
        assertTrue(!File(buildDir, "jjjjjjjjjjj.source.download").exists(), "partial file removed")
        assertEquals(1, second.cacheInfo()!!.files)

        assertEquals(1, second.clearCache())
        assertEquals(0, second.cacheInfo()!!.files)
        second.prepare(entry)
        assertEquals(2, downloader.calls.get(), "downloaded again after clearing")
        Unit
    }

    @Test
    fun startKeepsOnlyFinishedCacheFilesAndReportsTheScan() {
        buildDir.mkdirs()
        File(buildDir, "aaaaaaaaaaa-mp4-0.m4a").writeBytes(ByteArray(100))
        File(buildDir, "aaaaaaaaaaa.source").writeBytes(ByteArray(50))
        File(buildDir, "bbbbbbbbbbb-mp4-0.m4a").writeBytes(ByteArray(0))
        File(buildDir, "bbbbbbbbbbb-mp4-0.m4a.part").writeBytes(ByteArray(10))
        File(buildDir, "ccccccccccc.source.download").writeBytes(ByteArray(10))
        File(buildDir, "ccccccccccc.source.download.info.json").writeBytes(ByteArray(10))
        File(buildDir, "ccccccccccc.source.download.ytdl").writeBytes(ByteArray(10))
        File(buildDir, "notes.txt").writeBytes(ByteArray(10))
        val events = CopyOnWriteArrayList<Map<String, Any?>>()
        serve(FakeSourceDownloader(makeSource("src.m4a", 1)), events = events)
        assertEquals(listOf("aaaaaaaaaaa-mp4-0.m4a", "aaaaaaaaaaa.source"), cached())
        val scan = events.filter { it["event"] == "cache-scan" }
        assertEquals(1, scan.size, events.toString())
        assertEquals(2, scan.single()["kept"])
        assertEquals(150L, scan.single()["keptBytes"])
    }

    @Test
    fun stopKeepsFinishedFilesAndDeletesTempFiles() = runBlocking {
        val ms = serve(FakeSourceDownloader(makeSource("src.m4a", 5)))
        ms.prepare(VideoEntry("ddddddddddd", "mp4"))
        File(buildDir, "ddddddddddd-mp4-0.m4a.part").writeText("x")
        File(buildDir, "eeeeeeeeeee.source.download").writeText("x")
        File(buildDir, "eeeeeeeeeee.source.download.info.json").writeText("x")
        ms.stop()
        assertEquals(listOf("ddddddddddd-mp4-0.m4a"), cached())
        Unit
    }

    @Test
    @DisplayName("clearing the cache keeps a file that is being played")
    fun clearingTheCacheKeepsAFileThatIsBeingPlayed() = runBlocking {
        // Bigger than the loopback socket buffers, so the server is still sending when the cache is cleared.
        val ms = serve(FakeSourceDownloader(makeSource("big.m4a", 1800)))
        val entry = VideoEntry("ppppppppppp", "mp4")
        ms.prepare(entry)
        val path = ms.registerVideo(entry)
        // A renderer mid-track: connected, reads the headers and then nothing.
        val socket = Socket("127.0.0.1", ms.resolvedPort())
        try {
            socket.soTimeout = 30_000
            socket.getOutputStream().apply {
                write(RawHttp.requestBytes("GET", path, "HTTP/1.1", emptyMap()))
                flush()
            }
            val (status, _) = RawHttp.readHead(socket.getInputStream().buffered())
            assertEquals(200, status)
            delay(200)
            assertEquals(0, ms.clearCache(), "the playback file is pinned and the source is already gone")
            assertEquals(listOf("ppppppppppp-mp4-0.m4a"), cached())
        } finally {
            socket.close()
        }
        // the response ends with the connection and the renderer releases the stream: both pins are gone and the file can go
        ms.release(path)
        var removed = 0
        val deadline = System.currentTimeMillis() + 10_000
        while (removed == 0 && System.currentTimeMillis() < deadline) {
            removed = ms.clearCache()
            if (removed == 0) delay(50)
        }
        assertEquals(1, removed, "the pin is released once the socket is closed")
        Unit
    }
}
