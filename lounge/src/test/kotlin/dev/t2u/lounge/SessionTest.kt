package dev.t2u.lounge

// Tests for the lounge Session (port of yt-cast-receiver 2.1.0 lib/app/Session.js and RPCConnection.js,
// MIT, Copyright (c) Patrick Kan) against FakeLoungeServer, which replays the traffic recorded from the Node receiver.

import dev.t2u.upnp.EventSink
import dev.t2u.upnp.lanHttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionTest {
    private class MemoryStore : DataStore {
        val map = ConcurrentHashMap<String, JsonElement>()

        override suspend fun get(key: String): JsonElement? = map[key]

        override suspend fun set(key: String, value: JsonElement?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private val fake = FakeLoungeServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val events = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
    private val sink = EventSink { kind, fields -> events.add(kind to fields) }
    private val sessions = CopyOnWriteArrayList<Session>()

    @AfterEach
    fun tearDown() {
        scope.cancel()
        fake.close()
    }

    private fun session(
        store: DataStore? = MemoryStore(),
        client: Client = Client.YT,
        http: OkHttpClient = lanHttpClient(),
        outage: Pair<Long, List<Long>>? = null,
        sink: EventSink = this.sink,
    ): Session {
        val s = Session(
            client = client,
            screenName = "T2U test",
            brand = "T2U",
            model = "Test",
            dataStore = store,
            http = http,
            endpoints = fake.endpoints,
            sink = sink,
            scope = scope,
            rpcRetryDelayMs = 20,
            rpcOutageBudgetMs = outage?.first ?: 120_000,
            rpcOutageWaitsMs = outage?.second ?: listOf(2_000, 4_000, 8_000, 16_000, 30_000),
        )
        sessions.add(s)
        return s
    }

    private suspend fun awaitUntil(timeoutMs: Long = 5000, what: String = "condition", cond: () -> Boolean) {
        withTimeout(timeoutMs) { while (!cond()) delay(15) }
    }

    private fun <T> run(block: suspend () -> T): T = runBlocking { withTimeout(20_000) { block() } }

    /** Names of the messages in a recorded fixture, decoded by the production decoder. */
    private fun recordedNames(file: String): List<String> {
        val text = SessionTest::class.java.getResourceAsStream("/fixtures/$file")!!.use { String(it.readBytes(), Charsets.UTF_8) }
        val names = ArrayList<String>()
        lateinit var decoder: ChunkDecoder
        decoder = ChunkDecoder(onPayload = { p -> decoder.parseMessages(p).forEach { names.add(it.name) } })
        decoder.feed(text)
        return names
    }

    @Test
    fun tracerHandshakeThenRecordedSenderMessagesInOrder() = run {
        val store = MemoryStore()
        val s = session(store)
        val received = CopyOnWriteArrayList<IncomingMessage>()
        s.onMessages = { msgs, _ -> received.addAll(msgs) }
        s.begin()

        val paths = fake.requests.map { it.method + " " + it.path.substringAfter("/api/lounge/") }
        assertEquals(
            listOf("GET pairing/generate_screen_id", "POST pairing/get_lounge_token_batch", "POST bc/bind", "GET bc/bind"),
            paths,
        )
        val token = fake.requests[1]
        assertEquals(s.screenId, token.form["screen_ids"])

        val init = fake.requests[2]
        val keys = init.rawQuery.split('&').map { it.substringBefore('=') }
        assertEquals(keys.sorted(), keys, "query keys sorted")
        assertEquals("LOUNGE_SCREEN", init.query["device"])
        assertTrue("capabilities=dsp%2Cmic%2Cdpa%2Cntb" in init.rawQuery, init.rawQuery)
        assertEquals("cl", init.query["theme"])
        assertEquals("8", init.query["VER"])
        assertEquals("1", init.query["CVER"])
        assertEquals("0", init.form["count"])

        val rpc = fake.requests[3]
        assertEquals("rpc", rpc.query["RID"])
        assertTrue(rpc.query["SID"]!!.startsWith("SECRETsid"))
        assertTrue(rpc.query["gsessionid"]!!.startsWith("SECRETgsession"))
        assertTrue(rpc.query.getValue("AID").toInt() >= 3)
        assertEquals("xmlhttp", rpc.query["TYPE"])

        assertTrue(store.map.containsKey("mdxContext.cl"), "mdxContext stored")

        fake.replayRecorded("cl")
        val expected = listOf("loungeStatus") + recordedNames("rpc-cl.txt")
        awaitUntil { received.size >= expected.size }
        assertEquals(expected, received.map { it.name })
        assertTrue(fake.requests.all { it.userAgent == "node" }, "every request carries User-Agent node")
    }

    private fun volume(level: Int, aid: Int? = null) = OutgoingMessage.onVolumeChanged(aid, Volume(level, false))

    @Test
    fun messagesArePostedInQueueOrderWithGrowingOfs() = run {
        val s = session()
        s.begin()
        assertTrue(s.sendMessage(listOf(volume(30))))
        assertTrue(s.sendMessage(listOf(OutgoingMessage.autoplayUpNext(null, null), volume(31))))
        val sent = fake.sent.getValue("cl")
        assertEquals(2, sent.size)
        assertEquals(mapOf("count" to "1", "ofs" to "0", "req0__sc" to "onVolumeChanged", "req0_volume" to "30", "req0_muted" to "false"), sent[0])
        assertEquals("2", sent[1]["count"])
        assertEquals("1", sent[1]["ofs"])
        assertEquals(listOf("count", "ofs", "req0__sc", "req1__sc", "req1_volume", "req1_muted"), sent[1].keys.toList())
        val post = fake.requests.last { it.method == "POST" && it.form["count"] == "2" }
        assertEquals("SECRET", post.query.getValue("SID").take(6))
        assertTrue(post.query.containsKey("AID") && post.query.containsKey("gsessionid"))
    }

    @Test
    fun deferredVolumeMessagesCollapseToTheLastOne() = run {
        val s = session()
        s.begin()
        val results = kotlinx.coroutines.coroutineScope {
            listOf(10, 20, 30).map { level ->
                val r = async { s.sendMessage(listOf(volume(level)), deferKey = "volume") }
                delay(15)
                r
            }.awaitAll()
        }
        assertEquals(listOf(false, false, true), results)
        val sent = fake.sent.getValue("cl")
        assertEquals(1, sent.size)
        assertEquals("30", sent[0]["req0_volume"])
    }

    @Test
    fun cancelledDeferredMessageIsNotSentAfterItsTimerExpiresWhileQueueIsBlocked() = run {
        val s = session()
        s.begin()
        val gate = CompletableDeferred<Unit>()
        fake.sendGate = gate
        try {
            kotlinx.coroutines.coroutineScope {
                val first = async { s.sendMessage(listOf(volume(10))) }
                awaitUntil { fake.sent["cl"]?.size == 1 }
                val stale = async(start = CoroutineStart.UNDISPATCHED) { s.sendMessage(listOf(volume(20)), deferKey = "volume", deferMs = 30) }
                delay(100)
                s.cancelDeferredSend("volume")
                assertFalse(stale.await())
                fake.sendGate = null
                gate.complete(Unit)
                assertTrue(first.await())
                assertTrue(s.sendMessage(listOf(volume(30))))
                assertEquals(listOf("10", "30"), fake.sent.getValue("cl").map { it["req0_volume"] })
            }
        } finally {
            gate.complete(Unit)
            fake.sendGate = null
        }
    }

    @Test
    fun immediateKeyedMessageCanAlsoBeSupersededWhileQueueIsBlocked() = run {
        val s = session()
        s.begin()
        val gate = CompletableDeferred<Unit>()
        fake.sendGate = gate
        try {
            kotlinx.coroutines.coroutineScope {
                val first = async { s.sendMessage(listOf(volume(10))) }
                awaitUntil { fake.sent["cl"]?.size == 1 }
                val stale = async(start = CoroutineStart.UNDISPATCHED) { s.sendMessage(listOf(volume(20)), deferKey = "volume", deferMs = 0) }
                delay(50)
                s.cancelDeferredSend("volume")
                assertFalse(stale.await())
                fake.sendGate = null
                gate.complete(Unit)
                assertTrue(first.await())
                assertTrue(s.sendMessage(listOf(volume(30))))
                assertEquals(listOf("10", "30"), fake.sent.getValue("cl").map { it["req0_volume"] })
            }
        } finally {
            gate.complete(Unit)
            fake.sendGate = null
        }
    }

    @Test
    fun aFailedPostIsRetriedOnceAfterRefreshingTheToken() = run {
        val s = session()
        s.begin()
        fake.failNextSends.set(1)
        val tokens = fake.requests.count { it.path.endsWith("get_lounge_token_batch") }
        assertTrue(s.sendMessage(listOf(volume(12))))
        assertEquals(tokens + 1, fake.requests.count { it.path.endsWith("get_lounge_token_batch") })
        val sent = fake.sent.getValue("cl")
        assertEquals(1, sent.size)
        assertEquals("0", sent[0]["ofs"], "a refreshed session counts from zero again")
        assertEquals(SessionStatus.RUNNING, s.status)
    }

    @Test
    fun aDeferredPostIsRetriedOnceAfterRefreshingTheToken() = run {
        val s = session()
        s.begin()
        fake.failNextSends.set(1)
        assertTrue(s.sendMessage(listOf(volume(12)), deferKey = "volume", deferMs = 1))
        assertEquals("12", fake.sent.getValue("cl").single()["req0_volume"])
        assertEquals(SessionStatus.RUNNING, s.status)
    }

    @Test
    fun aSecondFailureEndsTheSessionWithThatError() = run {
        val s = session()
        val terminated = CopyOnWriteArrayList<Throwable>()
        s.onTerminate = { terminated.add(it) }
        s.begin()
        fake.failNextSends.set(2)
        assertEquals(false, s.sendMessage(listOf(volume(12))))
        awaitUntil { s.status == SessionStatus.STOPPED && terminated.isNotEmpty() }
    }

    // ---- the start (STARTING): replies, a failing send, an end during begin, drops

    private fun sessionEvents(what: String) = events.filter { it.first == "lounge-session" && it.second["what"] == what }

    /** Waits up to [timeoutMs] for [cond] and returns whether it held; never throws, so a gate inside onMessages cannot hide the assertion that follows. */
    private suspend fun holdsWithin(timeoutMs: Long, cond: () -> Boolean): Boolean = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
        while (!cond()) delay(15)
        true
    } ?: false

    @Test
    fun aReplyBuiltWhileStartingIsSent() = run<Unit> {
        val s = session()
        val reply = CompletableDeferred<Boolean>()
        val launched = AtomicBoolean(false)
        // fire-and-forget, as YouTubeApp.post does: awaiting the reply inside the init delivery would block establish
        s.onMessages = { msgs, session ->
            if (msgs.any { it.name == "loungeStatus" } && launched.compareAndSet(false, true)) {
                scope.launch { reply.complete(session.sendMessage(listOf(volume(30)))) }
            }
        }
        s.begin()
        assertTrue(holdsWithin(3000) { reply.isCompleted }, "the reply was answered")
        assertTrue(reply.await(), "a reply built while the session starts is sent")
        val sent = fake.sent.getValue("cl")
        assertEquals(1, sent.size)
        assertEquals("30", sent[0]["req0_volume"])
        assertEquals(SessionStatus.RUNNING, s.status)
    }

    @Test
    fun aFailedSendWhileStartingDoesNotEndTheStartingSession() = run<Unit> {
        val s = session()
        val terminated = CopyOnWriteArrayList<Throwable>()
        s.onTerminate = { terminated.add(it) }
        val reply = CompletableDeferred<Boolean>()
        val launched = AtomicBoolean(false)
        fake.failNextSends.set(2)
        s.onMessages = { msgs, session ->
            if (msgs.any { it.name == "loungeStatus" } && launched.compareAndSet(false, true)) {
                scope.launch { reply.complete(session.sendMessage(listOf(volume(30)))) }
                // begin stays STARTING through both failures: the reply answered and the failure was logged
                holdsWithin(3000) { reply.isCompleted }
                holdsWithin(3000) { sessionEvents("failed-while-starting").isNotEmpty() }
            }
        }
        s.begin()
        assertTrue(reply.isCompleted && !reply.await(), "the reply that failed twice answers false")
        val failed = sessionEvents("failed-while-starting")
        assertEquals(1, failed.size, "the failure is logged, once")
        assertEquals("send", failed.single().second["from"])
        assertEquals(SessionStatus.RUNNING, s.status, "begin finishes the start")
        assertTrue(terminated.isEmpty(), "the start was not ended by the failing send")
        assertTrue(sessionEvents("end").isEmpty(), "the session was not ended")
        awaitUntil { fake.rpcOpen("cl") == 1 }
    }

    @Test
    fun anEndDuringBeginLeavesTheSessionStopped() = run<Unit> {
        val s = session()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        s.onMessages = { msgs, _ ->
            if (msgs.any { it.name == "loungeStatus" }) {
                entered.complete(Unit)
                gate.await()
            }
        }
        val beginning = scope.async { s.begin() }
        entered.await()
        s.end()
        gate.complete(Unit)
        assertFailsWith<SessionException>("begin must not report a session that was ended meanwhile") { beginning.await() }
        assertEquals(SessionStatus.STOPPED, s.status)
        assertFalse(s.rpcOpen())
        assertEquals(0, fake.rpcOpen("cl"), "no RPC stream is opened for a stopped session")
        assertEquals(0, count("bc/bind", "GET"), "no RPC GET was made")
    }

    /** A store whose first write waits for [gate]: the session is still STARTING then, with its reader already open. */
    private class GatedStore(val entered: CompletableDeferred<Unit>, val gate: CompletableDeferred<Unit>) : DataStore {
        override suspend fun get(key: String): JsonElement? = null

        override suspend fun set(key: String, value: JsonElement?) {
            entered.complete(Unit)
            gate.await()
        }
    }

    @Test
    fun anEndWhileTheStoreIsWrittenLeavesTheSessionStopped() = run<Unit> {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val s = session(store = GatedStore(entered, gate))
        val beginning = scope.async { s.begin() }
        entered.await()
        assertEquals(SessionStatus.STARTING, s.status)
        s.end()
        gate.complete(Unit)
        assertFailsWith<SessionException>("begin must not write RUNNING over a session that was ended meanwhile") { beginning.await() }
        assertEquals(SessionStatus.STOPPED, s.status)
        awaitUntil { !s.rpcOpen() }
    }

    @Test
    fun aDroppedSendIsLoggedOnce() = run<Unit> {
        val s = session()
        s.begin()
        s.end()
        assertFalse(s.sendMessage(listOf(volume(5))))
        assertFalse(s.sendMessage(listOf(volume(6))))
        val dropped = sessionEvents("send-dropped")
        assertEquals(1, dropped.size, "one line for a stretch of refusals")
        assertEquals(listOf("onVolumeChanged"), dropped.single().second["messages"])
    }

    // ---- a dying reader (D-04)

    /** A response body whose source fails on the first read: the reader is killed by an unexpected Throwable, not an IOException. */
    private class DyingBody(private val real: ResponseBody) : ResponseBody() {
        override fun contentType() = real.contentType()

        override fun contentLength() = -1L

        override fun source(): BufferedSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long = throw IllegalStateException("reader killed by the test")

            override fun timeout() = Timeout.NONE

            override fun close() = real.close()
        }.buffer()
    }

    /** A client that wraps the body of each successful RPC GET (up to [limit] of them) in a [DyingBody] while [armed] is set. */
    private class DyingReaderNet(armed: Boolean, private val limit: Int = Int.MAX_VALUE) {
        val armed = AtomicBoolean(armed)
        val wrapped = AtomicInteger()
        val http: OkHttpClient = lanHttpClient().newBuilder().addInterceptor { chain ->
            val req = chain.request()
            val resp = chain.proceed(req)
            val isRpc = req.method == "GET" && req.url.queryParameter("RID") == "rpc"
            if (isRpc && resp.isSuccessful && this.armed.get() && wrapped.getAndIncrement() < limit) {
                resp.newBuilder().body(DyingBody(resp.body)).build()
            } else {
                resp
            }
        }.build()
    }

    /** A store whose first write waits (bounded) until [readerOpen] turns false: the reader gave up while the session is still STARTING. */
    private class ReaderGoneStore(private val readerOpen: () -> Boolean) : DataStore {
        override suspend fun get(key: String): JsonElement? = null

        override suspend fun set(key: String, value: JsonElement?) {
            kotlinx.coroutines.withTimeoutOrNull(5000) { while (readerOpen()) delay(15) }
        }
    }

    private fun rpcGets() = fake.requests.count { it.method == "GET" && it.query["RID"] == "rpc" }

    @Test
    fun aListenerErrorDoesNotKillTheReader() = run<Unit> {
        val s = session()
        val received = CopyOnWriteArrayList<IncomingMessage>()
        val thrown = AtomicBoolean(false)
        s.onMessages = { m, _ ->
            if (m.any { it.name == "pause" } && thrown.compareAndSet(false, true)) throw StackOverflowError()
            received.addAll(m)
        }
        s.begin()
        fake.enqueueRpc("cl", "[[40,[\"pause\"]]]")
        assertTrue(holdsWithin(3000) { thrown.get() }, "the listener was called with the first batch")
        fake.enqueueRpc("cl", "[[41,[\"play\"]]]")
        assertTrue(holdsWithin(3000) { received.any { it.name == "play" } }, "a later batch on the same stream is delivered")
        val problems = events.filter { it.first == "lounge-error" && it.second["where"] == "deliver" }
        assertEquals(1, problems.size, "one problem line names the delivery")
        assertFalse(flatten(problems.single().second).any { "pause" in it }, "the payload is not logged")
        assertTrue(sessionEvents("rpc-reconnect").isEmpty(), "no reconnect was needed")
        assertEquals(1, rpcGets())
        assertEquals(SessionStatus.RUNNING, s.status)
    }

    @Test
    fun aLogSinkErrorDoesNotKillTheReader() = run<Unit> {
        val armed = AtomicBoolean(false)
        val throwingSink = EventSink { kind, fields ->
            if (kind == "lounge-raw" && armed.compareAndSet(true, false)) throw StackOverflowError()
            events.add(kind to fields)
        }
        val s = session(sink = throwingSink)
        val received = CopyOnWriteArrayList<IncomingMessage>()
        s.onMessages = { m, _ -> received.addAll(m) }
        s.begin()
        armed.set(true)
        fake.enqueueRpc("cl", "[[40,[\"pause\"]]]")
        assertTrue(holdsWithin(3000) { !armed.get() }, "the sink threw for the raw event")
        fake.enqueueRpc("cl", "[[41,[\"play\"]]]")
        assertTrue(holdsWithin(3000) { received.any { it.name == "play" } }, "a later message is delivered")
        assertTrue(sessionEvents("rpc-reader-died").isEmpty(), "the reader did not die")
        val problems = events.filter { it.first == "lounge-error" && it.second["where"] == "raw" }
        assertEquals(1, problems.size, "one problem line says the payload was not logged")
        assertFalse(flatten(problems.single().second).any { "pause" in it }, "the payload is not logged in clear")
        assertEquals(1, rpcGets())
    }

    @Test
    fun aReaderKilledByAnUnexpectedThrowableIsReopened() = run<Unit> {
        val net = DyingReaderNet(armed = false, limit = 1)
        val s = session(http = net.http)
        val received = CopyOnWriteArrayList<IncomingMessage>()
        s.onMessages = { m, _ -> received.addAll(m) }
        s.begin()
        net.armed.set(true)
        fake.closeRpc("cl")
        assertTrue(holdsWithin(3000) { sessionEvents("rpc-reader-died").isNotEmpty() }, "the death is logged")
        val died = sessionEvents("rpc-reader-died").first().second
        assertEquals("IllegalStateException", died["error"], "the class only, never the text")
        assertTrue(holdsWithin(3000) { fake.rpcOpen("cl") == 1 && rpcGets() >= 3 }, "the stream is reopened")
        assertTrue(sessionEvents("rpc-reconnect").isNotEmpty())
        fake.enqueueRpc("cl", "[[40,[\"pause\"]]]")
        assertTrue(holdsWithin(3000) { received.any { it.name == "pause" } }, "a message on the new stream is delivered")
        assertEquals(SessionStatus.RUNNING, s.status)
        assertEquals(1, count("get_lounge_token_batch"), "one death needs no refresh")
    }

    @Test
    fun aReaderThatKeepsDyingEndsTheSessionVisibly() = run<Unit> {
        val net = DyingReaderNet(armed = false)
        val s = session(http = net.http)
        val terminated = CopyOnWriteArrayList<Throwable>()
        s.onTerminate = { terminated.add(it) }
        s.begin()
        val tokens = count("get_lounge_token_batch")
        net.armed.set(true)
        fake.closeRpc("cl")
        assertTrue(holdsWithin(8000) { s.status == SessionStatus.STOPPED && terminated.isNotEmpty() }, "the session ended")
        assertEquals(1, terminated.size, "onTerminate exactly once")
        assertTrue(terminated.single() is SessionException, terminated.single().toString())
        assertEquals(tokens + 1, count("get_lounge_token_batch"), "one refresh after the cap, none after the second")
        assertTrue(sessionEvents("rpc-reader-died").size >= 6, "every death is logged")
        assertTrue(holdsWithin(3000) { !s.rpcOpen() })
    }

    @Test
    fun aReaderThatGivesUpWhileStartingFailsTheStart() = run<Unit> {
        val net = DyingReaderNet(armed = true)
        lateinit var s: Session
        s = session(store = ReaderGoneStore { s.rpcOpen() }, http = net.http)
        val terminated = CopyOnWriteArrayList<Throwable>()
        s.onTerminate = { terminated.add(it) }
        assertFailsWith<SessionException> { s.begin() }
        val failed = sessionEvents("failed-while-starting")
        assertEquals(1, failed.size)
        assertEquals("reader", failed.single().second["from"])
        assertEquals(1, count("get_lounge_token_batch"), "no token refresh is attempted while starting")
        assertEquals(SessionStatus.STOPPED, s.status)
        assertFalse(s.rpcOpen())
        assertTrue(terminated.isEmpty(), "a failed start is reported by begin, not by onTerminate")
    }

    // ---- lifecycle

    private fun count(suffix: String, method: String? = null) =
        fake.requests.count { it.path.endsWith(suffix) && (method == null || it.method == method) }

    @Test
    fun aSecondSessionOnTheSameStoreReusesScreenAndDeviceId() = run {
        val store = MemoryStore()
        val first = session(store)
        first.begin()
        val screen = first.screenId
        val device = first.deviceId
        first.end()
        fake.requests.clear()

        val second = session(store)
        second.begin()
        assertEquals(0, count("generate_screen_id"))
        assertEquals(screen, second.screenId)
        assertEquals(device, second.deviceId)
        assertEquals(screen, fake.requests.first { it.path.endsWith("get_lounge_token_batch") }.form["screen_ids"])
    }

    @Test
    fun everyBindCarriesTheScreenIdSecret() = run {
        val s = session(MemoryStore())
        s.begin()
        val binds = fake.requests.filter { it.path.endsWith("bc/bind") }
        assertTrue(binds.isNotEmpty())
        val secret = fake.secretFor(checkNotNull(s.screenId))
        for (bind in binds) {
            assertEquals(secret, bind.query["screenIdSecret"], "${bind.method} bind has no secret")
            assertEquals("true", bind.query["enforce_screen_id_secret_validation"])
        }
        assertEquals("true", fake.requests.first { it.path.endsWith("generate_screen_id") }.query["enable_screen_id_secret_generation"])
    }

    @Test
    fun theScreenIdSecretIsStoredWithTheScreenId() = run {
        val store = MemoryStore()
        val s = session(store)
        s.begin()
        val stored = store.get(StoreKeys.mdxContext("cl")) as JsonObject
        assertEquals(fake.secretFor(checkNotNull(s.screenId)), (stored["screenIdSecret"] as JsonPrimitive).content)
    }

    @Test
    fun aStoredScreenIdWithoutASecretIsReplacedBeforeAnyBind() = run {
        val store = MemoryStore()
        val old = "STOREDSCREEN00000000004"
        store.set(StoreKeys.mdxContext("cl"), JsonObject(mapOf("deviceId" to JsonPrimitive("dev-x"), "screenId" to JsonPrimitive(old))))
        val s = session(store)
        s.begin()
        assertEquals(1, count("generate_screen_id"))
        assertEquals(0, count("get_lounge_token_batch").let { n -> fake.requests.count { it.form["screen_ids"] == old } })
        assertTrue(s.screenId != old)
        assertEquals("dev-x", s.deviceId)
        assertEquals(SessionStatus.RUNNING, s.status)
    }

    @Test
    fun aStoredScreenIdTheTokenServiceRefusesIsReplacedOnce() = run {
        val store = MemoryStore()
        val refused = "STOREDSCREEN00000000001"
        store.set(StoreKeys.mdxContext("cl"), JsonObject(mapOf("deviceId" to JsonPrimitive("dev-x"), "screenId" to JsonPrimitive(refused), "screenIdSecret" to JsonPrimitive(fake.secretFor(refused)))))
        fake.refuseTokenFor.add(refused)
        val s = session(store)
        s.begin()
        assertEquals(1, count("generate_screen_id"))
        assertEquals(2, count("get_lounge_token_batch"))
        assertTrue(s.screenId != refused)
        assertEquals(SessionStatus.RUNNING, s.status)
    }

    @Test
    fun aStoredScreenIdTheBindRefusesIsReplacedOnce() = run {
        val store = MemoryStore()
        val refused = "STOREDSCREEN00000000003"
        store.set(StoreKeys.mdxContext("cl"), JsonObject(mapOf("deviceId" to JsonPrimitive("dev-x"), "screenId" to JsonPrimitive(refused), "screenIdSecret" to JsonPrimitive(fake.secretFor(refused)))))
        fake.refuseBindFor.add(refused)
        val s = session(store)
        s.begin()
        assertEquals(1, count("generate_screen_id"))
        assertEquals(2, count("get_lounge_token_batch"))
        assertTrue(s.screenId != refused)
        assertEquals(SessionStatus.RUNNING, s.status)
        assertEquals(s.screenId, (store.get(StoreKeys.mdxContext("cl")) as JsonObject)["screenId"]?.let { (it as JsonPrimitive).content })
    }

    @Test
    fun aFreshScreenIdTheBindRefusesEndsTheSession() = run<Unit> {
        fake.refuseAllBinds = true
        val s = session(MemoryStore())
        assertFailsWith<SessionException> { s.begin() }
        assertEquals(1, count("generate_screen_id"))
    }

    @Test
    fun aTokenTimeoutKeepsTheStoredScreenId() = run<Unit> {
        val stored = "STOREDSCREEN00000000002"
        val seeded = JsonObject(mapOf("deviceId" to JsonPrimitive("dev-x"), "screenId" to JsonPrimitive(stored), "screenIdSecret" to JsonPrimitive(fake.secretFor(stored))))
        val store = MemoryStore()
        store.set(StoreKeys.mdxContext("cl"), seeded)
        val http = lanHttpClient().newBuilder().addInterceptor { chain ->
            if (chain.request().url.encodedPath.endsWith("get_lounge_token_batch")) throw java.net.SocketTimeoutException("timeout")
            chain.proceed(chain.request())
        }.build()
        val s = session(store, http = http)
        assertFailsWith<SessionException> { s.begin() }
        assertEquals(0, count("generate_screen_id"), "the stored screen id was replaced after a timeout")
        assertEquals(stored, s.screenId)
        assertEquals(seeded, store.map[StoreKeys.mdxContext("cl")])
    }

    private val storedScreenId = "STOREDSCREEN00000000002"

    private fun seededStore(screenId: String = storedScreenId): MemoryStore {
        val store = MemoryStore()
        store.map[StoreKeys.mdxContext("cl")] =
            JsonObject(mapOf("deviceId" to JsonPrimitive("dev-x"), "screenId" to JsonPrimitive(screenId), "screenIdSecret" to JsonPrimitive(fake.secretFor(screenId))))
        return store
    }

    /**
     * A client whose token request for [storedScreenId] is answered by the interceptor with [status] and [body], or fails with [fail];
     * every other request, a token request for another screen id included, reaches the fake server.
     */
    private fun tokenAnswer(status: Int, body: String = "{}", fail: IOException? = null): OkHttpClient =
        lanHttpClient().newBuilder().addInterceptor { chain ->
            val req = chain.request()
            val sent = Buffer().also { req.body?.writeTo(it) }.readUtf8()
            if (!req.url.encodedPath.endsWith("get_lounge_token_batch") || storedScreenId !in sent) return@addInterceptor chain.proceed(req)
            if (fail != null) throw fail
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("test")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()

    /** Begins a session on a store holding [storedScreenId] against [http]; the failure of begin, if any, is returned. */
    private suspend fun beginWithStored(store: MemoryStore, http: OkHttpClient): Pair<Session, SessionException?> {
        fake.requests.clear()
        val s = session(store, http = http)
        val failure = try {
            s.begin()
            null
        } catch (e: SessionException) {
            e
        }
        return s to failure
    }

    private fun assertStoredIdKept(store: MemoryStore, s: Session, failure: SessionException?, what: String) {
        assertTrue(failure != null, "$what: begin must fail")
        assertEquals(0, count("generate_screen_id"), "$what: a screen id was generated")
        assertEquals(storedScreenId, s.screenId, what)
        assertEquals(seededStore().map[StoreKeys.mdxContext("cl")], store.map[StoreKeys.mdxContext("cl")], "$what: the store changed")
    }

    @Test
    fun refusesStoredScreenOnlyForA4xxOtherThan408And429() = run<Unit> {
        for (status in listOf(400, 401, 403, 404, 410, 499)) {
            assertTrue(refusesStoredScreen(LoungeHttpException(status, "/p")), "$status refuses")
        }
        for (status in listOf(408, 429, 500, 502, 503, 599, 200)) {
            assertFalse(refusesStoredScreen(LoungeHttpException(status, "/p")), "$status does not refuse")
        }
        assertFalse(refusesStoredScreen(IOException("lounge token data error")))
        assertFalse(refusesStoredScreen(java.net.SocketTimeoutException("timeout")))
    }

    @Test
    fun aServerErrorOrResetKeepsTheStoredScreenId() = run<Unit> {
        val cases = listOf(
            "503" to tokenAnswer(503),
            "500" to tokenAnswer(500),
            "connection reset" to tokenAnswer(0, fail = IOException("connection reset")),
        )
        for ((what, http) in cases) {
            val store = seededStore()
            val (s, failure) = beginWithStored(store, http)
            assertStoredIdKept(store, s, failure, what)
        }
    }

    @Test
    fun aRequestTimeoutOrTooManyRequestsKeepsTheStoredScreenId() = run<Unit> {
        for (status in listOf(408, 429)) {
            val store = seededStore()
            val (s, failure) = beginWithStored(store, tokenAnswer(status))
            assertStoredIdKept(store, s, failure, status.toString())
        }
    }

    @Test
    fun aTokenAnswerWithNoScreensKeepsTheStoredScreenId() = run<Unit> {
        val store = seededStore()
        val (s, failure) = beginWithStored(store, tokenAnswer(200, "{}"))
        assertStoredIdKept(store, s, failure, "200 without screens")
    }

    @Test
    fun aForbiddenOrNotFoundStoredScreenIdIsReplacedOnce() = run<Unit> {
        for (status in listOf(403, 404)) {
            val store = seededStore()
            val (s, failure) = beginWithStored(store, tokenAnswer(status))
            assertEquals(null, failure, "$status: begin must succeed with a fresh id")
            assertEquals(1, count("generate_screen_id"), "$status")
            // the interceptor answered the request for the stored id; the fake server saw the one for the fresh id
            assertEquals(1, count("get_lounge_token_batch"), "$status")
            assertTrue(s.screenId != storedScreenId, "$status: the stored id was kept")
            assertEquals(SessionStatus.RUNNING, s.status)
            val persisted = store.map[StoreKeys.mdxContext("cl")] as JsonObject
            assertEquals(s.screenId, (persisted["screenId"] as JsonPrimitive).content, "$status")
            s.end()
        }
    }

    @Test
    fun aStreamThatEndsIsReopened() = run {
        val s = session()
        s.begin()
        assertEquals(1, fake.requests.count { it.method == "GET" && it.query["RID"] == "rpc" })
        fake.closeRpc("cl")
        awaitUntil { fake.requests.count { it.method == "GET" && it.query["RID"] == "rpc" } >= 2 }
        awaitUntil { fake.rpcOpen("cl") == 1 }
        // messages arriving on the new stream are delivered
        val received = CopyOnWriteArrayList<IncomingMessage>()
        s.onMessages = { m, _ -> received.addAll(m) }
        fake.enqueueRpc("cl", "[[40,[\"pause\"]]]")
        awaitUntil { received.any { it.name == "pause" } }
    }

    /** A client whose RPC GETs fail with an IOException while [failing] is set; asking for a token batch ends the outage. */
    private class OutageNet(val failing: AtomicBoolean = AtomicBoolean(false), val failedRpcGets: AtomicInteger = AtomicInteger()) {
        val http: OkHttpClient = lanHttpClient().newBuilder().addInterceptor { chain ->
            val req = chain.request()
            // the refresh path starts with a token batch POST: from there the network is back
            if (req.url.encodedPath.endsWith("get_lounge_token_batch")) failing.set(false)
            if (failing.get() && req.method == "GET" && req.url.queryParameter("RID") == "rpc") {
                failedRpcGets.incrementAndGet()
                throw IOException("network unreachable")
            }
            chain.proceed(req)
        }.build()
    }

    private fun waitEvents() = events.filter { it.first == "lounge-session" && it.second["what"] == "rpc-wait" }

    /**
     * A client whose message POSTs (bind with a count above zero; never the init POST, the RPC GET or the token batch)
     * fail with an IOException while [failing] is set. With [lostAnswer] the first failed POST still reaches the server
     * (the fake records it) and only its answer is lost.
     */
    private class SendNet(
        val failing: AtomicBoolean = AtomicBoolean(false),
        val lostAnswer: Boolean = false,
        val failedPosts: AtomicInteger = AtomicInteger(),
    ) {
        val http: OkHttpClient = lanHttpClient().newBuilder().addInterceptor { chain ->
            val req = chain.request()
            val isMessagePost = req.method == "POST" && req.url.encodedPath.endsWith("bc/bind") &&
                req.body?.let { b -> Buffer().also { b.writeTo(it) }.readUtf8() }?.contains("count=0") == false
            if (isMessagePost && failing.get()) {
                // the first failed POST reaches the server when the answer is the lost part
                if (lostAnswer && failedPosts.get() == 0) chain.proceed(req).close()
                failedPosts.incrementAndGet()
                throw IOException("network unreachable")
            }
            chain.proceed(req)
        }.build()
    }

    private fun sendWaitEvents() = events.filter { it.first == "lounge-session" && it.second["what"] == "send-wait" }

    @Test
    fun anInternetOutageOnASendIsRiddenOutInPlace() = run<Unit> {
        val net = SendNet()
        val s = session(http = net.http, outage = 2_000L to listOf(60L, 120L))
        s.begin()
        val tokens = count("get_lounge_token_batch")
        net.failing.set(true)
        val send = scope.async { s.sendMessage(listOf(volume(12))) }
        awaitUntil { net.failedPosts.get() >= 2 }
        net.failing.set(false)
        assertTrue(send.await(), "the send goes through once the network is back")
        val sent = fake.sent.getValue("cl")
        assertEquals(1, sent.size)
        assertEquals("12", sent[0]["req0_volume"])
        assertEquals("0", sent[0]["ofs"])
        assertEquals(SessionStatus.RUNNING, s.status)
        assertEquals(tokens, count("get_lounge_token_batch"), "no token refresh during an internet-only outage")
        assertTrue(sendWaitEvents().isNotEmpty(), "send-wait events count the attempts")
        assertEquals(1, sendWaitEvents().first().second["attempt"])
    }

    @Test
    fun aLostAnswerIsSentAgainWithTheSameOffset() = run<Unit> {
        val net = SendNet(lostAnswer = true)
        val s = session(http = net.http, outage = 2_000L to listOf(60L, 120L))
        s.begin()
        val tokens = count("get_lounge_token_batch")
        net.failing.set(true)
        val send = scope.async { s.sendMessage(listOf(volume(12))) }
        awaitUntil { net.failedPosts.get() >= 1 }
        net.failing.set(false)
        assertTrue(send.await())
        val sent = fake.sent.getValue("cl")
        assertEquals(2, sent.size, "the server saw the POST whose answer was lost, and its retry")
        assertEquals(sent[0]["ofs"], sent[1]["ofs"], "the same offset twice, never a skipped one")
        assertEquals(tokens, count("get_lounge_token_batch"), "no token refresh")
        assertTrue(s.sendMessage(listOf(volume(13))))
        val first = sent[0].getValue("ofs").toInt()
        assertEquals((first + 1).toString(), fake.sent.getValue("cl").last()["ofs"], "the next message carries ofs plus the message count")
    }

    @Test
    fun anOutageOfNetworkErrorsIsRiddenOutOnTheSameToken() = run {
        val net = OutageNet()
        val s = session(http = net.http, outage = 2_000L to listOf(60L, 120L))
        val received = CopyOnWriteArrayList<IncomingMessage>()
        s.onMessages = { m, _ -> received.addAll(m) }
        s.begin()
        net.failing.set(true)
        fake.closeRpc("cl")
        awaitUntil { net.failedRpcGets.get() >= 3 }
        delay(300)
        net.failing.set(false)
        awaitUntil { fake.rpcOpen("cl") == 1 }
        assertEquals(SessionStatus.RUNNING, s.status)
        assertEquals(1, count("get_lounge_token_batch"), "the token is never asked for again")
        assertTrue(waitEvents().isNotEmpty(), "rpc-wait events count the attempts")
        assertEquals(1, waitEvents().first().second["attempt"])
        fake.enqueueRpc("cl", "[[40,[\"pause\"]]]")
        awaitUntil { received.any { it.name == "pause" } }
        assertEquals(SessionStatus.RUNNING, s.status)
    }

    @Test
    fun anOutageThatOutlastsTheBudgetTakesTheRefreshPath() = run {
        val net = OutageNet()
        val s = session(http = net.http, outage = 200L to listOf(50L))
        s.begin()
        net.failing.set(true)
        fake.closeRpc("cl")
        // the budget runs out, the refresh path asks for a new token (which also ends the simulated outage)
        awaitUntil { count("get_lounge_token_batch") >= 2 && fake.rpcOpen("cl") == 1 && s.status == SessionStatus.RUNNING }
        assertEquals(2, count("get_lounge_token_batch"))
        assertTrue(waitEvents().isNotEmpty())
    }

    @Test
    fun threeRefusedConnectsRefreshTheTokenAndBeginAgain() = run {
        val s = session()
        s.begin()
        fake.refuseNextRpc.set(3)
        fake.closeRpc("cl")
        awaitUntil { count("get_lounge_token_batch") >= 2 && fake.rpcOpen("cl") == 1 && s.status == SessionStatus.RUNNING }
        assertEquals(2, count("bc/bind", "POST"), "a new bind init")
        assertEquals(5, fake.requests.count { it.method == "GET" && it.query["RID"] == "rpc" })
        assertEquals(SessionStatus.RUNNING, s.status)
    }

    @Test
    fun theTokenIsRefreshedWhenItsIntervalElapses() = run {
        fake.refreshIntervalInMillis = 500
        val s = session()
        s.begin()
        awaitUntil(2000) { count("get_lounge_token_batch") >= 2 }
        awaitUntil(2000) { s.status == SessionStatus.RUNNING && fake.rpcOpen("cl") == 1 }
    }

    @Test
    fun endSaysGoodbyeClosesTheStreamAndIsIdempotent() = run {
        val s = session()
        s.begin()
        s.end()
        assertEquals(SessionStatus.STOPPED, s.status)
        val bye = fake.sent.getValue("cl").single()
        assertEquals("loungeScreenDisconnected", bye["req0__sc"])
        awaitUntil { !s.rpcOpen() }
        val before = fake.requests.size
        s.end()
        assertEquals(before, fake.requests.size)
        assertFalse(s.sendMessage(listOf(volume(5))), "a stopped session sends nothing")
    }

    @Test
    fun registerPairingCodePostsTheRecordedFields() = run<Unit> {
        val s = session()
        s.begin()
        s.registerPairingCode("ABC123")
        val post = fake.requests.last { it.path.endsWith("register_pairing_code") }
        assertEquals(
            listOf("access_type" to "permanent", "app" to "ytcr", "pairing_code" to "ABC123", "screen_id" to s.screenId!!, "screen_name" to "T2U test", "device_id" to s.deviceId, "screenIdSecret" to fake.secretFor(s.screenId!!), "enforce_screen_id_secret_validation" to "true"),
            post.form.toList(),
        )
        fake.refusePairing = true
        assertFailsWith<LoungeHttpException> { s.registerPairingCode("ZZZ999") }
    }

    @Test
    fun requestPairingCodePostsTheTokenAndScreenAndReturnsTheCode() = run<Unit> {
        val s = session()
        assertFailsWith<IncompleteLoungeDataException> { s.requestPairingCode() }
        s.begin()
        assertEquals("123456789012", s.requestPairingCode())
        val post = fake.requests.last { it.path.endsWith("get_pairing_code") }
        assertEquals("pair", post.query["ctx"])
        assertEquals(
            listOf("access_type", "app", "lounge_token", "screen_id", "screen_name", "device_id", "screenIdSecret", "enforce_screen_id_secret_validation"),
            post.form.keys.toList(),
        )
        assertEquals(s.screenId, post.form["screen_id"])
        assertEquals(s.deviceId, post.form["device_id"])
        assertTrue(!post.form["lounge_token"].isNullOrEmpty())
    }

    @Test
    fun requestPairingCodeRefusesWhatIsNotACodeAndNeverLogsIt() = run<Unit> {
        val s = session()
        s.begin()
        fake.pairingCodeText = "<html>Sign in</html>"
        assertFailsWith<java.io.IOException> { s.requestPairingCode() }
        fake.pairingCodeText = ""
        assertFailsWith<LoungeHttpException> { s.requestPairingCode() }
        fake.pairingCodeText = "123456789012"
        s.requestPairingCode()
        s.end()
        assertTrue(events.none { flatten(it.second).joinToString(" ").contains("123456789012") }, "the code was logged")
    }

    // ---- logging (CAST-08, T-02-30)

    private fun flatten(v: Any?): List<String> = when (v) {
        null -> emptyList()
        is Map<*, *> -> v.entries.flatMap { flatten(it.key) + flatten(it.value) }
        is Iterable<*> -> v.flatMap { flatten(it) }
        else -> listOf(v.toString())
    }

    @Test
    fun everyMessageIsLoggedAndNoSecretEverReachesALog() = run {
        val s = session()
        val received = CopyOnWriteArrayList<IncomingMessage>()
        s.onMessages = { m, _ -> received.addAll(m) }
        s.begin()
        fake.replayRecorded("cl")
        awaitUntil { received.size >= 1 + recordedNames("rpc-cl.txt").size }
        assertTrue(received.any { it.name == "setPlaylist" })
        val sentOk = s.sendMessage(listOf(volume(30), OutgoingMessage.autoplayUpNext(null, "VID12345678")))
        assertTrue(sentOk)
        s.registerPairingCode("ABC123")
        s.end()

        val all = events.toList()
        assertTrue(all.isNotEmpty())
        for ((kind, fields) in all) {
            val text = flatten(fields).joinToString(" ")
            for (secret in fake.secrets) assertFalse(secret in text, "$kind leaked a fake secret")
            assertFalse("ABC123" in text, "$kind leaked the pairing code")
            assertFalse(s.screenId!! in text)
            assertFalse(s.deviceId in text)
        }
        val rx = all.filter { it.first == "lounge" && it.second["dir"] == "rx" }
        // the init response is logged whole, although only c, S and loungeStatus are acted on
        assertEquals(
            listOf("c", "S", "loungeStatus", "getNowPlaying", "getDiscoveryDeviceId") + received.drop(1).map { it.name },
            rx.map { it.second["name"] },
        )
        assertTrue(rx.all { it.second["theme"] == "cl" && it.second["aid"] is Int })
        val tx = all.filter { it.first == "lounge" && it.second["dir"] == "tx" }
        assertEquals(listOf("onVolumeChanged", "autoplayUpNext", "loungeScreenDisconnected"), tx.map { it.second["name"] })
    }

    @Test
    fun rawChunksAreLoggedRedactedInPiecesOfAtMost1800Characters() = run {
        val s = session()
        val received = CopyOnWriteArrayList<IncomingMessage>()
        s.onMessages = { m, _ -> received.addAll(m) }
        s.begin()
        val big = "[[60,[\"setPlaylist\",{\"listId\":\"L\",\"videoIds\":\"" + "a".repeat(4500) + "\"}]]]"
        fake.replayRecorded("cl")
        fake.enqueueRpc("cl", big)
        awaitUntil { received.any { it.aid == 60 } }
        val raw = events.filter { it.first == "lounge-raw" }.map { it.second }
        assertTrue(raw.isNotEmpty())
        for (e in raw) {
            assertEquals("cl", e["theme"])
            assertTrue((e["data"] as String).length <= 1800)
            assertTrue(e["seq"] is Int && e["part"] is Int && e["parts"] is Int)
        }
        val bySeq = raw.groupBy { it["seq"] as Int }.mapValues { (_, parts) ->
            parts.sortedBy { it["part"] as Int }.also { assertEquals(it.size, it[0]["parts"]) }.joinToString("") { it["data"] as String }
        }
        // every RPC payload the fake served shows up, redacted, once its pieces are joined
        for (served in fake.served.getValue("cl")) {
            assertTrue(Redact.text(served) in bySeq.values, "a served chunk is missing from lounge-raw")
        }
        assertTrue(raw.any { (it["parts"] as Int) >= 3 }, "the 4500 character chunk is split")
    }
}
