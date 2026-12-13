package dev.t2u.renderer

// Reusable fake-speaker rig for the renderer tests of Phase 3 (plans 03-06, 03-08, 03-09), GPL-3.0-only.
// RendererTest keeps its own private Harness; this one is for tests that need the media seam to be
// observable (what was prepared, what was registered, in what order) and failable.

import dev.t2u.lounge.CastReceiver
import dev.t2u.lounge.PlaylistRequestHandler
import dev.t2u.lounge.ReceiverFactory
import dev.t2u.lounge.ReceiverOptions
import dev.t2u.lounge.Sender
import dev.t2u.media.MediaRegistrar
import dev.t2u.media.ResolvedInfo
import dev.t2u.media.VideoEntry
import dev.t2u.media.VideoResolver
import dev.t2u.media.extensionOf
import dev.t2u.upnp.EventSink
import dev.t2u.upnp.FakeRenderer
import dev.t2u.upnp.lanHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

internal class HarnessReceiver : CastReceiver {
    @Volatile override var status: String = "stopped"

    @Volatile var autoplayOnConnect: Boolean? = null

    /** The reasons the renderer ended the cast with, in order. */
    val endedCasts = CopyOnWriteArrayList<String>()

    /** When set, [endCast] records the call and then waits here, like a receiver that is slow to end the cast. */
    @Volatile var endGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** What ending the cast does to the player; nothing by default, like a receiver that found no session. */
    @Volatile var onEndCast: suspend () -> Unit = {}

    override suspend fun endCast(reason: String) {
        endedCasts.add(reason)
        endGate?.await()
        onEndCast()
    }

    override suspend fun disconnect(reason: String) = endCast(reason)

    override suspend fun start() {
        status = "running"
    }

    override suspend fun stop() {
        status = "stopped"
    }

    override fun connectedSenders(): List<Sender> = emptyList()

    override fun enableAutoplayOnConnect(value: Boolean) {
        autoplayOnConnect = value
    }
}

/**
 * One [Renderer] wired to a [FakeRenderer], a [HarnessReceiver], a stub resolver and a recording media
 * registrar. [prepareFailure] may return a throwable for an entry about to be prepared; [prepareDelayMs]
 * makes every prepare slow; [directDelegate] serves `direct` entries from a real media server; [duration] is the
 * length the stub resolver reports (0 means unknown); [clock] is the renderer's epoch-millisecond clock (a test can
 * move it by hand, see SeekPositionTest).
 * [resolveFailure] may return a throwable for a video id about to be resolved (the id is recorded in [resolves] first,
 * as Node's test resolver does); [prepareDelayFor] adds a delay to the prepare of a chosen entry on top of
 * [prepareDelayMs] (plan 04-02, the gapless tests).
 * The default config has `prefetch = false`: Node's test setup() omits PREFETCH, and the Config default (true) would
 * otherwise make every renderer that has a next video prepare it behind the test's back.
 * [close] destroys the renderer.
 */
internal class RendererHarness(
    val fake: FakeRenderer,
    config: (File) -> Config = { Config(dataDir = it, pollIntervalMs = 50, startTimeoutMs = 200, prefetch = false, clearOnCastEnd = true) },
    val dataDir: File = Files.createTempDirectory("renderer-").toFile().also { it.deleteOnExit() },
    private val prepareDelayMs: Long = 0,
    @Volatile var prepareFailure: (VideoEntry) -> Throwable? = { null },
    @Volatile var resolveFailure: (String) -> Throwable? = { null },
    @Volatile var prepareDelayFor: (VideoEntry) -> Long = { 0L },
    private val directDelegate: MediaRegistrar? = null,
    playlistRequestHandlerFactory: (() -> PlaylistRequestHandler)? = null,
    private val duration: Double = 210.0,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val idleDisconnectMs: () -> Long = { 0L },
) : AutoCloseable {
    /** Formats the fake media server reports as already cached, for any video. */
    @Volatile var cachedFormats: List<String> = emptyList()
    val registered = CopyOnWriteArrayList<VideoEntry>()
    val prepared = CopyOnWriteArrayList<VideoEntry>()
    val resolves = CopyOnWriteArrayList<String>()

    /** The video ids the renderer asked the resolver to forget (a fresh lookup before a retry, plan 04-07). */
    val invalidated = CopyOnWriteArrayList<String>()

    /** The stream paths the renderer told the media seam it no longer needs (plan 03-20). */
    val released = CopyOnWriteArrayList<String>()

    /** "prepare:<format>" and "register:<format>" in the order the media seam saw them. */
    val order = CopyOnWriteArrayList<String>()
    val receiver = HarnessReceiver()
    val events = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()

    @Volatile var receiverCreated = 0
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val resolver = object : VideoResolver {
        override suspend fun resolve(videoId: String): ResolvedInfo {
            resolves.add(videoId)
            resolveFailure(videoId)?.let { throw it }
            return ResolvedInfo(
                url = "https://example/v",
                ext = "m4a",
                mime = "audio/mp4",
                headers = emptyMap(),
                title = "Song $videoId",
                artist = "Band",
                album = "",
                thumbnail = "https://i/x.jpg",
                duration = duration,
                filesize = 0,
                formatId = null,
            )
        }

        override fun invalidate(videoId: String) {
            invalidated.add(videoId)
        }
    }

    private val media = object : MediaRegistrar {
        override suspend fun prepare(entry: VideoEntry) {
            order.add("prepare:${entry.format}")
            prepared.add(entry)
            if (prepareDelayMs > 0) delay(prepareDelayMs)
            prepareDelayFor(entry).takeIf { it > 0 }?.let { delay(it) }
            prepareFailure(entry)?.let { throw it }
            directDelegate?.takeIf { entry.format == "direct" }?.prepare(entry)
        }

        override fun cachedFormats(videoId: String): List<String> = this@RendererHarness.cachedFormats

        override fun release(path: String) {
            released.add(path)
        }

        override fun registerVideo(entry: VideoEntry): String {
            order.add("register:${entry.format}")
            registered.add(entry)
            if (entry.format == "direct" && directDelegate != null) return directDelegate.registerVideo(entry)
            val ext = if (entry.format == "direct") checkNotNull(entry.ext) else extensionOf(entry.format)
            return "/stream/" + registered.size.toString().padStart(32, '0') + "." + ext
        }
    }

    val renderer = Renderer(
        udn = "fake-renderer",
        location = fake.location,
        address = "127.0.0.1",
        maxAge = 1800,
        port = 3000,
        deps = RendererDeps(
            config = config(dataDir),
            resolver = resolver,
            media = media,
            http = lanHttpClient(),
            createReceiver = ReceiverFactory { _, _: ReceiverOptions ->
                receiverCreated++
                receiver
            },
            scope = scope,
            events = EventSink { kind, fields -> events.add(kind to fields) },
            playlistRequestHandlerFactory = playlistRequestHandlerFactory,
            clock = clock,
            pause = pause,
            idleDisconnectMs = idleDisconnectMs,
            allowLoopbackSpeakers = true,
        ),
    )

    /** The renderer events whose message starts with [prefix]. */
    fun notes(prefix: String): List<Map<String, Any?>> =
        events.filter { it.first == "renderer" && (it.second["message"] as? String)?.startsWith(prefix) == true }.map { it.second }

    /** The formats registered so far, in order. */
    fun formats(): List<String> = registered.map { it.format }

    override fun close() {
        runBlocking { renderer.destroy() }
        scope.cancel()
    }
}

/** Polls [cond] until it holds; fails at the wait itself (not at a later assertion) after [timeoutMs]. */
internal suspend fun waitUntil(timeoutMs: Long = 5000, what: String = "a condition", cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (!cond()) {
        if (System.currentTimeMillis() >= end) throw AssertionError("timed out after $timeoutMs ms waiting for $what")
        delay(20)
    }
}
