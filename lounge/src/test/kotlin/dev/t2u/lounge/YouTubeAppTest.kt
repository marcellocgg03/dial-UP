package dev.t2u.lounge

// Tests for YouTubeApp (port of yt-cast-receiver 2.1.0 lib/app/YouTubeApp.js, MIT, Copyright (c) Patrick Kan):
// sender messages in, player calls and sender messages out, against FakeLoungeServer.

import dev.t2u.upnp.EventSink
import dev.t2u.upnp.lanHttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val LOST_GRACE_MS = 600L

class YouTubeAppTest {
    private val fake = FakeLoungeServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = MemoryDataStore()
    private val player = FakePlayer()
    private val events = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
    private val sink = EventSink { kind, fields -> events.add(kind to fields) }
    private val apps = CopyOnWriteArrayList<YouTubeApp>()
    private val aids = AtomicInteger(100)
    private val connects = CopyOnWriteArrayList<String>()
    private val disconnects = CopyOnWriteArrayList<Pair<String, Boolean>>()

    @AfterEach
    fun tearDown() {
        runBlocking {
            for (a in apps) {
                try {
                    withTimeout(5000) { a.stop() }
                } catch (_: Exception) {
                    // best effort
                }
            }
        }
        scope.cancel()
        fake.close()
    }

    private fun <T> run(block: suspend () -> T): T = runBlocking { withTimeout(30_000) { block() } }

    private suspend fun awaitUntil(timeoutMs: Long = 5000, what: String = "condition", cond: () -> Boolean) {
        try {
            withTimeout(timeoutMs) { while (!cond()) delay(10) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("timed out waiting for $what; calls=${player.calls}; sent=${fake.sentNames("cl")}")
        }
    }

    /** The policy that resets the player when the last sender goes, implicitly or not (the default keeps an implicit one playing). */
    private fun resetOptions() =
        AppOptions("T2U test", "T2U", "Test", store, resetPlayerOnDisconnect = ResetPlayerOnDisconnectPolicy.ALL_DISCONNECTED)

    private suspend fun startedApp(
        options: AppOptions = AppOptions("T2U test", "T2U", "Test", store),
    ): YouTubeApp {
        val a = YouTubeApp(player, options, lanHttpClient(), fake.endpoints, sink, scope)
        a.onSenderConnect = { connects.add(it.id) }
        a.onSenderDisconnect = { s, implicit -> disconnects.add(s.id to implicit) }
        apps.add(a)
        a.start()
        return a
    }

    // ---- driving the lounge

    private fun message(name: String, payload: JsonObject?): JsonArray {
        val args = ArrayList<kotlinx.serialization.json.JsonElement>()
        args.add(JsonPrimitive(name))
        if (payload != null) args.add(payload)
        return JsonArray(listOf(JsonPrimitive(aids.incrementAndGet()), JsonArray(args)))
    }

    private fun rpc(theme: String, name: String, payload: JsonObject? = null) {
        fake.enqueueRpc(theme, JsonArray(listOf(message(name, payload))).toString())
    }

    private fun rpcBatch(theme: String, vararg items: Pair<String, JsonObject?>) {
        fake.enqueueRpc(theme, JsonArray(items.map { message(it.first, it.second) }).toString())
    }

    private fun device(id: String, app: String = "android-phone-21.16.256", theme: String = "cl") = buildJsonObject {
        put("app", app)
        put("capabilities", "que,vsp,pas,dsdtr,mvp,atp,mus")
        put("clientName", "android")
        put("type", "REMOTE_CONTROL")
        put("name", "TEST PHONE")
        put("theme", theme)
        put("id", id)
    }

    private fun loungeStatus(devices: List<JsonObject>, deviceId: String, ui: String? = "true", behavior: String? = null) = buildJsonObject {
        put("devices", JsonArray(devices).toString())
        put(
            "connectionEventDetails",
            buildJsonObject {
                if (ui != null) put("ui", ui)
                if (behavior != null) put("disconnectBehavior", behavior)
                put("deviceId", deviceId)
            }.toString(),
        )
    }

    private fun playlist(videoId: String, listId: String = "LIST1") = buildJsonObject {
        put("videoId", videoId)
        put("currentIndex", "0")
        put("listId", listId)
        put("currentTime", "0")
        put("videoIds", videoId)
    }

    private suspend fun connect(theme: String = "cl", id: String = "dev-1", app: String = "android-phone-21.16.256") {
        val before = count(theme, "onStateChange")
        rpc(theme, "loungeStatus", loungeStatus(listOf(device(id, app, theme)), id))
        awaitUntil(what = "sender $id connected") { count(theme, "onStateChange") > before && id in connects }
    }

    private suspend fun castAndPlay(videoId: String, theme: String = "cl") {
        rpc(theme, "setPlaylist", playlist(videoId))
        awaitUntil(what = "$videoId playing") { "play:$videoId" in player.calls && player.status == PlayerStatus.PLAYING }
        awaitUntil(what = "playing state reported") { messages(theme).any { it.first == "onStateChange" && it.second["state"] == "1" } }
    }

    /** Every message the app posted for [theme], in order, as (name, payload fields). */
    private fun messages(theme: String): List<Pair<String, Map<String, String>>> {
        val out = ArrayList<Pair<String, Map<String, String>>>()
        for (form in fake.sent[theme] ?: emptyList<Map<String, String>>()) {
            val indexes = form.keys.mapNotNull { Regex("req(\\d+)__sc").matchEntire(it)?.groupValues?.get(1) }.sortedBy { it.toInt() }
            for (i in indexes) {
                val prefix = "req${i}_"
                val payload = form.filterKeys { it.startsWith(prefix) && it != "${prefix}_sc" }.mapKeys { it.key.removePrefix(prefix) }
                out.add(form.getValue("${prefix}_sc") to payload)
            }
        }
        return out
    }

    private fun count(theme: String, name: String) = messages(theme).count { it.first == name }

    /** Waits until a getNowPlaying sent now has been answered: everything sent before it has been handled. */
    private suspend fun barrier(theme: String) {
        val before = count(theme, "nowPlaying")
        rpc(theme, "getNowPlaying")
        awaitUntil(what = "answer to getNowPlaying on $theme") { count(theme, "nowPlaying") > before }
    }

    // ---- behaviour

    @Test
    fun senderConnectReportsTheSenderAndTheState() = run {
        val a = startedApp()
        connect()
        assertEquals(listOf("dev-1"), a.connectedSenders.map { it.id })
        assertEquals(listOf("dev-1"), connects.toList())
        assertEquals(Client.YT, a.activeClient)
        val names = messages("cl").map { it.first }
        val nav = names.indexOf("onHasPreviousNextChanged")
        assertTrue(nav >= 0 && names.indexOf("nowPlaying") > nav && names.indexOf("onStateChange") > names.indexOf("nowPlaying"), "$names")
        val navPayload = messages("cl").first { it.first == "onHasPreviousNextChanged" }.second
        assertEquals("false", navPayload["hasPrevious"])
        assertEquals("false", navPayload["hasNext"])
    }

    @Test
    fun pauseResumeStopAndSeekReachThePlayer() = run {
        startedApp()
        connect()
        castAndPlay("VID00000001")

        rpc("cl", "seekTo", buildJsonObject { put("newTime", "42") })
        awaitUntil(what = "seek") { "seek:42.0" in player.calls }

        rpc("cl", "pause")
        awaitUntil(what = "pause") { "pause" in player.calls }

        rpc("cl", "play")
        awaitUntil(what = "resume") { "resume" in player.calls }

        rpc("cl", "stopVideo")
        awaitUntil(what = "stop") { "stop" in player.calls }
        assertEquals(PlayerStatus.STOPPED, player.status)
    }

    @Test
    fun aRefusedSeekToLeavesLoadingAtOnce() = run<Unit> {
        startedApp()
        connect()
        castAndPlay("VID00000001")
        player.position = 30.0
        player.seekResult = false

        rpc("cl", "seekTo", buildJsonObject { put("newTime", "42") })
        awaitUntil(what = "the real state after the refused seek") {
            val states = messages("cl").filter { it.first == "onStateChange" }
            val loading = states.indexOfLast { it.second["state"] == "3" && it.second["currentTime"]?.toDouble() == 42.0 }
            loading >= 0 && states.drop(loading + 1).any { it.second["state"] == "1" && it.second["currentTime"]?.toDouble() == 30.0 }
        }
    }

    @Test
    fun aRefusedSeekToWhilePausedLeavesLoadingAtOnce() = run<Unit> {
        startedApp()
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "pause")
        awaitUntil(what = "pause") { "pause" in player.calls && player.status == PlayerStatus.PAUSED }
        player.position = 30.0
        player.seekResult = false

        rpc("cl", "seekTo", buildJsonObject { put("newTime", "42") })
        awaitUntil(what = "the paused state after the refused seek") {
            val states = messages("cl").filter { it.first == "onStateChange" }
            val loading = states.indexOfLast { it.second["state"] == "3" && it.second["currentTime"]?.toDouble() == 42.0 }
            loading >= 0 && states.drop(loading + 1).any { it.second["state"] == "2" && it.second["currentTime"]?.toDouble() == 30.0 }
        }
    }

    @Test
    fun setVolumeReachesThePlayerOnlyWhenItDiffersAndGetVolumeAnswers() = run {
        startedApp()
        connect()
        player.volume = Volume(30, false)

        rpc("cl", "setVolume", buildJsonObject { put("volume", "40"); put("muted", "false") })
        awaitUntil(what = "volume 40") { "volume:40:false" in player.calls }
        awaitUntil(what = "volume reported") { messages("cl").any { it.first == "onVolumeChanged" && it.second["volume"] == "40" } }
        val reported = count("cl", "onVolumeChanged")

        // the same volume again: the player is not asked, and getVolume is still answered
        rpc("cl", "setVolume", buildJsonObject { put("volume", "40"); put("muted", "false") })
        rpc("cl", "getVolume")
        awaitUntil(what = "answer to getVolume") { count("cl", "onVolumeChanged") > reported }
        assertEquals(1, player.calls.count { it.startsWith("volume:") })
        val answer = messages("cl").last { it.first == "onVolumeChanged" }.second
        assertEquals("40", answer["volume"])
        assertEquals("false", answer["muted"])
    }

    @Test
    fun anOutOfRangeSenderVolumeReachesThePlayerClamped() = run {
        startedApp()
        connect()
        player.volume = Volume(30, false)

        rpc("cl", "setVolume", buildJsonObject { put("volume", "250"); put("muted", "false") })
        awaitUntil(what = "volume clamped to 100") { "volume:100:false" in player.calls }
        awaitUntil(what = "clamped volume reported") { messages("cl").any { it.first == "onVolumeChanged" && it.second["volume"] == "100" } }

        rpc("cl", "setVolume", buildJsonObject { put("volume", "-5"); put("muted", "false") })
        awaitUntil(what = "volume clamped to 0") { "volume:0:false" in player.calls }

        assertTrue(player.calls.none { it == "volume:250:false" || it == "volume:-5:false" }, "an unclamped level reached the speaker: ${player.calls}")
        assertTrue(
            events.none { (kind, f) -> kind == "lounge-app" && f["type"] == "volumeDirectionConflict" },
            "the clamp must not log a false volumeDirectionConflict",
        )
    }

    @Test
    fun getNowPlayingAnswersTheStateWhenActiveAndAnEmptyOneWhenNot() = run {
        startedApp()
        // nothing is active yet
        barrier("cl")
        val empty = messages("cl").last { it.first == "nowPlaying" }.second
        assertTrue(empty.isEmpty(), "inactive nowPlaying is empty: $empty")

        connect()
        castAndPlay("VID00000001")
        val before = count("cl", "nowPlaying")
        rpc("cl", "getNowPlaying")
        awaitUntil(what = "active nowPlaying") { count("cl", "nowPlaying") > before }
        val active = messages("cl").last { it.first == "nowPlaying" }.second
        assertEquals("VID00000001", active["videoId"])
        assertEquals("1", active["state"])
    }

    @Test
    fun muteSetsLevelZeroForAMobileSenderAndKeepsItForADesktopSender() = run {
        startedApp()
        connect(app = "android-phone-21.16.256")
        rpc("cl", "setVolume", buildJsonObject { put("volume", "40"); put("muted", "true") })
        awaitUntil(what = "muted to zero") { "volume:0:true" in player.calls }
        assertFalse("volume:40:true" in player.calls)
    }

    @Test
    fun muteKeepsTheLevelForADesktopSender() = run {
        startedApp()
        connect(app = "youtube-desktop")
        rpc("cl", "setVolume", buildJsonObject { put("volume", "40"); put("muted", "true") })
        awaitUntil(what = "muted at level") { "volume:40:true" in player.calls }
        assertFalse("volume:0:true" in player.calls)
    }

    @Test
    fun mutePolicyReportsActualVolumeEvenWhenItDoesNotChange() = run {
        startedApp()
        connect(app = "android-phone-21.16.256")
        player.volume = Volume(0, true)
        val before = count("cl", "onVolumeChanged")
        rpc("cl", "setVolume", buildJsonObject { put("volume", "40"); put("muted", "true") })
        awaitUntil(what = "unchanged muted volume reported") { count("cl", "onVolumeChanged") > before }
        val reported = messages("cl").last { it.first == "onVolumeChanged" }.second
        assertEquals("0", reported["volume"])
        assertEquals("true", reported["muted"])
    }

    @Test
    fun explicitDisconnectOfTheLastSenderResetsThePlayer() = run {
        val a = startedApp()
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = "true"))
        awaitUntil(what = "player reset") { player.status == PlayerStatus.IDLE && disconnects.isNotEmpty() }
        assertEquals(listOf("dev-1" to false), disconnects.toList())
        assertTrue(a.connectedSenders.isEmpty())
    }

    @Test
    fun implicitDisconnectIsReportedAsImplicit() = run {
        startedApp(resetOptions())
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = null))
        awaitUntil(what = "implicit disconnect") { disconnects.isNotEmpty() }
        assertEquals(listOf("dev-1" to true), disconnects.toList())
        // the default policy resets the player when every sender is gone
        awaitUntil(what = "player reset") { player.status == PlayerStatus.IDLE }
    }

    @Test
    fun aTokenRefreshDoesNotDropTheConnectedSenderBecauseTheFreshStatusOmitsIt() = run {
        val a = startedApp()
        connect()
        castAndPlay("VID00000001")
        val refreshes = count("cl", "onVolumeChanged")
        // the next post fails once, which refreshes the token; the fresh bind session's status lists no remote controls
        fake.failNextSends.set(1)
        rpc("cl", "setVolume", buildJsonObject { put("volume", "30") })
        awaitUntil(what = "the retry after the refresh") { count("cl", "onVolumeChanged") > refreshes }
        barrier("cl")
        assertTrue(disconnects.isEmpty(), "no implicit disconnect: ${disconnects.toList()}")
        assertEquals(listOf("dev-1"), a.connectedSenders.map { it.id })
        assertEquals(PlayerStatus.PLAYING, player.status)
    }

    @Test
    fun byDefaultAnImplicitDisconnectKeepsThePlayerPlayingAndAnExplicitOneResetsIt() = run {
        startedApp()
        connect()
        castAndPlay("VID00000001")
        // the phone's app is killed: the lounge status no longer lists it, and nothing says it left on purpose
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = null))
        awaitUntil(what = "implicit disconnect") { disconnects.isNotEmpty() }
        barrier("cl")
        assertEquals(listOf("dev-1" to true), disconnects.toList())
        assertEquals(PlayerStatus.PLAYING, player.status)
        assertTrue(events.any { it.first == "lounge-app" && it.second["type"] == "noSendersLeft" && it.second["resetPlayer"] == false })
        // the phone comes back and then leaves on purpose: now the player resets
        connect()
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = "true"))
        awaitUntil(what = "explicit disconnect resets player") { player.status == PlayerStatus.IDLE }
    }

    @Test
    fun aSenderThatLeavesToPlayOnThePhoneResetsThePlayerWithoutAUiFlag() = run {
        startedApp()
        connect()
        castAndPlay("VID00000001")
        val behavior = "MDX_SESSION_DISCONNECT_BEHAVIOR_DISCONNECTED_BY_USER_PLAY_ON_PHONE"
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = null, behavior = behavior))
        awaitUntil(what = "player reset") { player.status == PlayerStatus.IDLE && disconnects.isNotEmpty() }
        assertEquals(listOf("dev-1" to false), disconnects.toList())
    }

    @Test
    fun anyOtherDisconnectBehaviorWithoutAUiFlagKeepsThePlayerPlaying() = run {
        startedApp()
        connect()
        castAndPlay("VID00000001")
        val behavior = "MDX_SESSION_DISCONNECT_BEHAVIOR_UNKNOWN"
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = null, behavior = behavior))
        awaitUntil(what = "implicit disconnect") { disconnects.isNotEmpty() }
        barrier("cl")
        assertEquals(listOf("dev-1" to true), disconnects.toList())
        assertEquals(PlayerStatus.PLAYING, player.status)
    }

    @Test
    fun anImplicitDisconnectKeepsThePlayerWhenOnlyExplicitDisconnectsReset() = run {
        startedApp(AppOptions("T2U test", "T2U", "Test", store, resetPlayerOnDisconnect = ResetPlayerOnDisconnectPolicy.ALL_EXPLICITLY_DISCONNECTED))
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = null))
        awaitUntil(what = "implicit disconnect") { disconnects.isNotEmpty() }
        barrier("cl")
        assertEquals(PlayerStatus.PLAYING, player.status)
    }

    @Test
    fun aSenderMissingFromTheStatusIsDroppedAsImplicitAndKeepsThePlayerPlaying() = run {
        val a = startedApp()
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "unknown", ui = null))
        awaitUntil(what = "unlisted sender disconnected") { disconnects.isNotEmpty() }
        barrier("cl")
        assertEquals(listOf("dev-1" to true), disconnects.toList())
        assertTrue(a.connectedSenders.isEmpty())
        assertEquals(PlayerStatus.PLAYING, player.status)
    }

    @Test
    fun launchOfTheOtherThemeSwitchesTheSessionAndTheOldSessionIsIgnored() = run {
        val a = startedApp()
        connect()
        castAndPlay("VID00000001")

        val pid = a.launch("pairingCode=PAIR12&theme=m")
        assertEquals(store.text(StoreKeys.APP_PID), pid)
        assertEquals(Client.YTMUSIC, a.activeClient)
        assertEquals(PlayerStatus.IDLE, player.status)
        assertTrue(a.connectedSenders.isEmpty())
        awaitUntil(what = "loungeScreenDisconnected on cl") { "loungeScreenDisconnected" in messages("cl").map { it.first } }
        awaitUntil(what = "old sender reported gone") { disconnects == listOf("dev-1" to false) }

        val registration = fake.requests.single { it.path.endsWith("register_pairing_code") }
        assertEquals("PAIR12", registration.form["pairing_code"])
        assertEquals(((store.map["mdxContext.m"] as JsonObject)["screenId"] as JsonPrimitive).content, registration.form["screen_id"])

        // a setPlaylist now arriving on cl is ignored; the barrier proves it was handled before we look
        rpc("cl", "setPlaylist", playlist("VID00000002"))
        barrier("cl")
        assertFalse("play:VID00000002" in player.calls)
        assertEquals(PlayerStatus.IDLE, player.status)
    }

    @Test
    fun aLaunchOfTheOtherThemeTheLoungeRefusesLeavesThePlayingCastAlone() = run<Unit> {
        val a = startedApp()
        connect()
        castAndPlay("VID00000001")
        fake.refusePairing = true

        assertFailsWith<Exception> { a.launch("pairingCode=PAIR12&theme=m") }

        barrier("cl")
        assertEquals(Client.YT, a.activeClient)
        assertEquals(PlayerStatus.PLAYING, player.status)
        assertTrue(a.connectedSenders.isNotEmpty())
        assertTrue(disconnects.isEmpty(), "$disconnects")
        assertTrue("loungeScreenDisconnected" !in messages("cl").map { it.first })
    }

    @Test
    fun pairingCodesAskBothSessionsAndNeverLogTheCode() = run {
        val a = startedApp()
        val codes = a.pairingCodes()
        assertEquals(listOf("YouTube", "YouTube Music"), codes.map { it.app })
        assertEquals(setOf("123456789012"), codes.map { it.code }.toSet())
        val posts = fake.requests.filter { it.path.endsWith("get_pairing_code") }
        assertEquals(2, posts.size, "one request per session")
        assertEquals(2, posts.map { it.form["screen_id"] }.toSet().size, "each session has its own screen")
        assertTrue(posts.all { !it.form["lounge_token"].isNullOrEmpty() && it.form["access_type"] == "permanent" })
        assertTrue(events.none { e -> e.second.values.any { it.toString().contains("123456789012") } }, "the code was logged")
    }

    @Test
    fun pairingCodesAreEmptyWhenTheLoungeGivesNoneOrTheAppIsStopped() = run {
        val a = startedApp()
        fake.pairingCodeText = ""
        assertEquals(emptyList(), a.pairingCodes())
        fake.pairingCodeText = "<html>Sign in to the network</html>"
        assertEquals(emptyList(), a.pairingCodes(), "a 200 page that is not a code is not shown")
        a.stop()
        assertEquals(emptyList(), a.pairingCodes())
    }

    @Test
    fun launchRefusesMissingPairingCodeAndUnknownTheme() = run {
        val a = startedApp()
        assertFailsWith<IllegalArgumentException> { a.launch("theme=cl") }
        assertFailsWith<IllegalArgumentException> { a.launch("pairingCode=ABC123&theme=x") }
        assertTrue(fake.requests.none { it.path.endsWith("register_pairing_code") })
    }

    @Test
    fun launchCodeCharsNamesTheCharacterClasses() = run<Unit> {
        assertEquals("none", launchCodeChars(null))
        assertEquals("none", launchCodeChars(""))
        assertEquals("digit", launchCodeChars("123456789012"))
        assertEquals("digit+lower+dash", launchCodeChars("0f8f-ab"))
        assertEquals("lower+upper+underscore", launchCodeChars("AB_cd"))
        assertEquals("lower+other", launchCodeChars("ab/cd"))
        assertEquals("digit+lower+upper+dash+underscore+other", launchCodeChars("Ab9-_x+"))
        assertEquals("other", launchCodeChars("\u00E9"), "only ASCII letters count as lower or upper")
    }

    @Test
    fun aMalformedPairingCodeIsRefusedBeforeAnythingChanges() = run<Unit> {
        val a = startedApp()
        connect()
        castAndPlay("VID00000001")
        val bad = listOf(
            "ABC12",
            "A".repeat(41),
            "abc%2Fdef12",
            "abc+def12",
            "abc%3Ddef12",
            "%C3%A9abcdef",
        )
        for (code in bad) {
            val e = assertFailsWith<IllegalArgumentException>(code) { a.launch("pairingCode=$code&theme=m") }
            assertTrue("malformed" in e.message.orEmpty(), "${e.message}")
            assertFalse(e.message.orEmpty().contains(code), "the message carries the code")
        }
        barrier("cl")
        assertTrue(fake.requests.none { it.path.endsWith("register_pairing_code") })
        assertEquals(Client.YT, a.activeClient)
        assertEquals(PlayerStatus.PLAYING, player.status)
        assertTrue(a.connectedSenders.isNotEmpty())
        assertTrue(disconnects.isEmpty(), "$disconnects")
        assertTrue("loungeScreenDisconnected" !in messages("cl").map { it.first })
    }

    @Test
    fun aPairingCodeOf6To40UrlSafeCharactersIsAccepted() = run<Unit> {
        val a = startedApp()
        val codes = listOf(
            "PAIR12",
            "0f8fad5b-d9cb-469f-a165-70867728950e",
            "aB3-_".repeat(8),
        )
        assertEquals(40, codes.last().length)
        for (code in codes) {
            val pid = a.launch("pairingCode=$code&theme=cl")
            assertEquals(store.text(StoreKeys.APP_PID), pid)
        }
        assertEquals(codes, fake.requests.filter { it.path.endsWith("register_pairing_code") }.map { it.form["pairing_code"] })
    }

    @Test
    fun theLaunchEventRecordsTheCodeShapeAndNeverTheCode() = run<Unit> {
        val a = startedApp()
        val code = "0f8fad5b-d9cb-469f-a165-70867728950e"
        a.launch("pairingCode=$code&theme=cl")
        val launch = events.single { (kind, f) -> kind == "lounge-app" && f["type"] == "launch" }.second
        assertEquals(36, launch["codeLength"])
        assertEquals("digit+lower+dash", launch["codeChars"])
        assertTrue(events.none { e -> e.second.values.any { it.toString().contains(code) } }, "the code was logged")
    }

    @Test
    fun anUnknownMessageIsLoggedAsNotHandledAndNothingIsSent() = run {
        startedApp()
        connect()
        barrier("cl")
        val posts = fake.sent.getValue("cl").size
        rpc("cl", "frobnicate", buildJsonObject { put("x", "1") })
        awaitUntil(what = "not-handled event") {
            events.any { (kind, f) -> kind == "lounge-app" && f["type"] == "notHandled" && f["name"] == "frobnicate" }
        }
        barrier("cl")
        // the only post since is the answer to the barrier
        assertEquals(posts + 1, fake.sent.getValue("cl").size)
    }

    @Test
    fun successiveVolumeRequestsReportTheLatestVolume() = run {
        startedApp()
        connect()
        player.volume = Volume(30, false)
        val before = count("cl", "onVolumeChanged")
        rpcBatch(
            "cl",
            "setVolume" to buildJsonObject { put("volume", "40") },
            "setVolume" to buildJsonObject { put("volume", "45") },
            "setVolume" to buildJsonObject { put("volume", "50") },
        )
        awaitUntil(what = "three volume calls") { player.calls.count { it.startsWith("volume:") } == 3 }
        awaitUntil(what = "latest volume message") {
            messages("cl").filter { it.first == "onVolumeChanged" }.drop(before).any { it.second["volume"] == "50" }
        }
        assertEquals("50", messages("cl").last { it.first == "onVolumeChanged" }.second["volume"])
    }

    private suspend fun blockSendQueue(): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        fake.sendGate = gate
        val before = count("cl", "nowPlaying")
        rpc("cl", "getNowPlaying")
        awaitUntil(what = "send queue blocked") { count("cl", "nowPlaying") > before }
        return gate
    }

    private fun releaseSendQueue(gate: CompletableDeferred<Unit>) {
        fake.sendGate = null
        gate.complete(Unit)
    }

    private suspend fun incomingBarrier() {
        val before = events.count { (kind, fields) -> kind == "lounge-app" && fields["name"] == "volumeTestBarrier" }
        rpc("cl", "volumeTestBarrier")
        awaitUntil(what = "incoming messages processed") {
            events.count { (kind, fields) -> kind == "lounge-app" && fields["name"] == "volumeTestBarrier" } > before
        }
    }

    @Test
    fun newerVolumeUpRequestCancelsOlderReportBeforeSlowSpeakerRead() = run {
        assertNewVolumeCancelsOlderReport(30, 39, 42, 9, 12)
    }

    @Test
    fun newerVolumeDownRequestCancelsOlderReportBeforeSlowSpeakerRead() = run {
        assertNewVolumeCancelsOlderReport(60, 51, 48, -9, -12)
    }

    private suspend fun assertNewVolumeCancelsOlderReport(start: Int, first: Int, last: Int, firstDelta: Int, lastDelta: Int) {
        startedApp()
        connect()
        player.volume = Volume(start, false)
        val before = count("cl", "onVolumeChanged")
        val sendGate = blockSendQueue()
        val readStarted = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        try {
            rpc("cl", "setVolume", buildJsonObject { put("volume", "$first"); put("delta", "$firstDelta") })
            awaitUntil(what = "first volume applied") { player.volume.level == first }
            incomingBarrier()
            player.beforeGetVolume = {
                readStarted.complete(Unit)
                releaseRead.await()
            }
            rpc("cl", "setVolume", buildJsonObject { put("volume", "$last"); put("delta", "$lastDelta") })
            readStarted.await()
            releaseSendQueue(sendGate)
            delay(100)
            assertEquals(before, count("cl", "onVolumeChanged"), "obsolete $first must not be reported")
        } finally {
            player.beforeGetVolume = {}
            releaseRead.complete(Unit)
            releaseSendQueue(sendGate)
        }
        awaitUntil(what = "volume $last reported") {
            messages("cl").any { it.first == "onVolumeChanged" && it.second["volume"] == "$last" }
        }
        assertEquals(listOf("$last"), messages("cl").filter { it.first == "onVolumeChanged" }.drop(before).map { it.second["volume"] })
        assertEquals(listOf("volume:$first:false", "volume:$last:false"), player.calls.filter { it.startsWith("volume:") })
    }

    @Test
    fun unchangedVolumeRequestStillReplacesOlderReport() = run {
        startedApp()
        connect()
        player.volume = Volume(30, false)
        val before = count("cl", "onVolumeChanged")
        rpcBatch(
            "cl",
            "setVolume" to buildJsonObject { put("volume", "40") },
            "setVolume" to buildJsonObject { put("volume", "40") },
        )
        awaitUntil(what = "volume confirmed") { count("cl", "onVolumeChanged") > before }
        assertTrue(messages("cl").filter { it.first == "onVolumeChanged" }.drop(before).all { it.second["volume"] == "40" })
        assertEquals(1, player.calls.count { it.startsWith("volume:") })
    }

    @Test
    fun repeatedIdenticalButtonRequestsReceiveFeedbackDuringTheHold() = run {
        startedApp()
        connect()
        player.volume = Volume(30, false)
        val before = count("cl", "onVolumeChanged")
        coroutineScope {
            val hold = async {
                repeat(12) {
                    rpc("cl", "setVolume", buildJsonObject { put("volume", "33"); put("delta", "3") })
                    delay(100)
                }
            }
            awaitUntil(timeoutMs = 700, what = "volume feedback during button hold") {
                count("cl", "onVolumeChanged") > before
            }
            assertFalse(hold.isCompleted)
            hold.await()
        }
        assertEquals(1, player.calls.count { it == "volume:33:false" })
    }

    @Test
    fun volumeDownNeverRaisesSpeakerWhenSenderTargetsMoveBackwards() = run {
        startedApp()
        connect()
        player.volume = Volume(50, false)
        val before = count("cl", "onVolumeChanged")
        rpcBatch(
            "cl",
            "setVolume" to buildJsonObject { put("volume", "40"); put("delta", "-6") },
            "setVolume" to buildJsonObject { put("volume", "46"); put("delta", "-9") },
            "setVolume" to buildJsonObject { put("volume", "34"); put("delta", "-6") },
            "setVolume" to buildJsonObject { put("volume", "43"); put("delta", "-3") },
        )
        incomingBarrier()
        awaitUntil(what = "final volume confirmed") {
            messages("cl").filter { it.first == "onVolumeChanged" }.drop(before).lastOrNull()?.second?.get("volume") == "34"
        }
        assertEquals(listOf("volume:40:false", "volume:34:false"), player.calls.filter { it.startsWith("volume:") })
        assertEquals(Volume(34, false), player.volume)
    }

    @Test
    fun volumeUpNeverLowersSpeakerWhenSenderTargetsMoveBackwards() = run {
        startedApp()
        connect()
        player.volume = Volume(20, false)
        rpcBatch(
            "cl",
            "setVolume" to buildJsonObject { put("volume", "26"); put("delta", "9") },
            "setVolume" to buildJsonObject { put("volume", "23"); put("delta", "3") },
            "setVolume" to buildJsonObject { put("volume", "32"); put("delta", "6") },
            "setVolume" to buildJsonObject { put("volume", "29"); put("delta", "6") },
        )
        incomingBarrier()
        assertEquals(listOf("volume:26:false", "volume:32:false"), player.calls.filter { it.startsWith("volume:") })
        assertEquals(Volume(32, false), player.volume)
    }

    @Test
    fun changingButtonDirectionAndUsingSliderRemainResponsive() = run {
        startedApp()
        connect()
        player.volume = Volume(50, false)
        rpcBatch(
            "cl",
            "setVolume" to buildJsonObject { put("volume", "40"); put("delta", "-3") },
            "setVolume" to buildJsonObject { put("volume", "43"); put("delta", "3") },
            "setVolume" to buildJsonObject { put("volume", "25") },
            "setVolume" to buildJsonObject { put("volume", "60"); put("delta", "0") },
            "setVolume" to buildJsonObject { put("volume", "57"); put("delta", -3) },
        )
        incomingBarrier()
        assertEquals(
            listOf("volume:40:false", "volume:43:false", "volume:25:false", "volume:60:false", "volume:57:false"),
            player.calls.filter { it.startsWith("volume:") },
        )
    }

    @Test
    fun directionalRequestUsesCurrentExternalSpeakerVolumeAndReportsItWhenTargetIsStale() = run {
        startedApp()
        connect()
        player.volume = Volume(20, false)
        val before = count("cl", "onVolumeChanged")
        rpc("cl", "setVolume", buildJsonObject { put("volume", "40"); put("delta", "-3") })
        awaitUntil(what = "actual external volume reported") { count("cl", "onVolumeChanged") > before }
        assertEquals("20", messages("cl").last { it.first == "onVolumeChanged" }.second["volume"])
        assertTrue(player.calls.none { it.startsWith("volume:") })
    }

    @Test
    fun directionalRequestPreservesMutePolicyWhenLevelIsStale() = run {
        startedApp()
        connect(app = "youtube-desktop")
        player.volume = Volume(20, false)
        rpc("cl", "setVolume", buildJsonObject { put("volume", "40"); put("delta", "-3"); put("muted", "true") })
        awaitUntil(what = "speaker muted at current level") { "volume:20:true" in player.calls }
        assertEquals(Volume(20, true), player.volume)
    }

    @Test
    fun invalidVolumeDeltaIsLoggedAndNotApplied() = run {
        startedApp()
        connect()
        player.volume = Volume(20, false)
        rpc("cl", "setVolume", buildJsonObject { put("volume", "40"); put("delta", "bad") })
        awaitUntil(what = "malformed delta logged") {
            events.any { (kind, fields) -> kind == "lounge-app" && fields["reason"] == "delta is not a number" }
        }
        assertTrue(player.calls.none { it.startsWith("volume:") })
        assertEquals(Volume(20, false), player.volume)
    }

    @Test
    fun volumeCommandsDoNotWaitForPlaybackPosition() = run {
        startedApp()
        connect()
        player.volume = Volume(30, false)
        val blockedPosition = CompletableDeferred<Unit>()
        player.beforeGetPosition = { blockedPosition.await() }
        val beforeVolume = count("cl", "onVolumeChanged")
        try {
            rpc("cl", "setVolume", buildJsonObject { put("volume", "40") })
            awaitUntil(what = "volume reported without playback position") { count("cl", "onVolumeChanged") > beforeVolume }
            assertEquals("40", messages("cl").last { it.first == "onVolumeChanged" }.second["volume"])
        } finally {
            player.beforeGetPosition = {}
            blockedPosition.complete(Unit)
        }
    }

    @Test
    fun getVolumeCancelsAnOlderQueuedReport() = run {
        startedApp()
        connect()
        player.volume = Volume(30, false)
        val before = count("cl", "onVolumeChanged")
        val gate = blockSendQueue()
        try {
            rpcBatch(
                "cl",
                "setVolume" to buildJsonObject { put("volume", "40") },
                "getVolume" to null,
            )
            awaitUntil(what = "volume read") { player.volume.level == 40 }
            incomingBarrier()
        } finally {
            releaseSendQueue(gate)
        }
        awaitUntil(what = "current volume returned") {
            messages("cl").any { it.first == "onVolumeChanged" && it.second["volume"] == "40" }
        }
        delay(300)
        assertEquals(listOf("40"), messages("cl").filter { it.first == "onVolumeChanged" }.drop(before).map { it.second["volume"] })
    }

    @Test
    fun externalVolumeStateCancelsAnOlderQueuedReport() = run {
        startedApp()
        connect()
        player.volume = Volume(30, false)
        val before = count("cl", "onVolumeChanged")
        val gate = blockSendQueue()
        try {
            rpc("cl", "setVolume", buildJsonObject { put("volume", "40") })
            awaitUntil(what = "first volume applied") { player.volume.level == 40 }
            incomingBarrier()
            player.volume = Volume(45, false)
            player.notifyExternalStateChange(null)
        } finally {
            releaseSendQueue(gate)
        }
        awaitUntil(what = "external volume reported") {
            messages("cl").any { it.first == "onVolumeChanged" && it.second["volume"] == "45" }
        }
        delay(300)
        assertEquals(listOf("45"), messages("cl").filter { it.first == "onVolumeChanged" }.drop(before).map { it.second["volume"] })
    }

    @Test
    fun failedVolumeRequestReportsActualVolume() = run {
        startedApp()
        connect()
        player.volume = Volume(30, false)
        player.volumeResult = false
        val before = count("cl", "onVolumeChanged")
        rpc("cl", "setVolume", buildJsonObject { put("volume", "40") })
        awaitUntil(what = "actual volume after failure") { count("cl", "onVolumeChanged") > before }
        assertEquals("30", messages("cl").last { it.first == "onVolumeChanged" }.second["volume"])
    }

    @Test
    fun stopTellsBothSessionsAndReleasesTheListener() = run<Unit> {
        val a = startedApp()
        connect()
        a.stop()
        assertEquals(AppState.STOPPED, a.state)
        assertTrue("loungeScreenDisconnected" in messages("cl").map { it.first })
        assertTrue("loungeScreenDisconnected" in messages("m").map { it.first })
        assertNotNull(store.text(StoreKeys.APP_PID))
    }

    // ---- a stop runs once per start (D-05)

    private fun stopAgainNotes() = events.count { it.first == "lounge-app" && it.second["type"] == "stopAgain" }

    @Test
    fun aSecondStopWithAnErrorIsANoOp() = run<Unit> {
        val a = startedApp()
        connect()
        val terminated = CopyOnWriteArrayList<Throwable>()
        a.onTerminate = { terminated += it }

        a.stop(IllegalStateException("first"))
        a.stop(IllegalStateException("second"))
        a.stop(IllegalStateException("third"))

        assertEquals(1, terminated.size, "onTerminate exactly once")
        assertEquals("first", terminated.single().message)
        assertEquals(1, clearCount(), "the player is reset once")
        assertEquals(1, disconnects.size, "the sender is reported disconnected once")
        assertEquals(1, stopAgainNotes(), "the repeat is noted once")
        assertEquals(AppState.STOPPED, a.state)
    }

    @Test
    fun concurrentStopsWithAnErrorRunTheShutdownOnce() = run<Unit> {
        val a = startedApp()
        connect()
        val terminated = CopyOnWriteArrayList<Throwable>()
        a.onTerminate = { terminated += it }

        coroutineScope {
            List(4) { i -> async(Dispatchers.Default) { a.stop(IllegalStateException("stop $i")) } }.forEach { it.await() }
        }

        assertEquals(1, terminated.size, "onTerminate exactly once")
        assertEquals(1, clearCount(), "the player is reset once")
        assertEquals(1, stopAgainNotes(), "the repeats are noted once")
    }

    @Test
    fun aStopAfterARestartWorksAgain() = run<Unit> {
        val a = startedApp()
        val terminated = CopyOnWriteArrayList<Throwable>()
        a.onTerminate = { terminated += it }

        a.stop(IllegalStateException("first run"))
        a.start()
        assertEquals(AppState.RUNNING, a.state)
        a.stop(IllegalStateException("second run"))

        assertEquals(listOf("first run", "second run"), terminated.map { it.message })
        assertEquals(0, stopAgainNotes(), "a stop in a new run is not a repeat")
    }

    // ---- playback failure ends the cast visibly (quick 261028-ago)

    @Test
    fun aPlaybackFailureTellsStateFourThenDisconnectsAndResets() = run<Unit> {
        val a = startedApp()
        connect()
        castAndPlay("VID00000001")

        player.reportPlaybackFailure("the speaker never started playing")

        awaitUntil(what = "screen disconnected") { count("cl", "loungeScreenDisconnected") == 1 && disconnects.isNotEmpty() }
        val names = messages("cl")
        val four = names.indexOfLast { it.first == "onStateChange" && it.second["state"] == "4" }
        val gone = names.indexOfFirst { it.first == "loungeScreenDisconnected" }
        assertTrue(four >= 0 && four < gone, "state 4 comes before the disconnect: $names")
        assertTrue(a.connectedSenders.isEmpty())
        assertEquals(listOf("dev-1" to false), disconnects.toList())
        assertEquals(PlayerStatus.IDLE, player.status)
        assertEquals(1, clearCount())
        assertTrue(
            names.drop(gone + 1).none { it.first == "onStateChange" },
            "the reset's IDLE is not sent after the disconnect: ${names.map { it.first + ":" + it.second["state"] }}",
        )
    }

    @Test
    fun endingTheCastTellsTheSenderDisconnectsAndResetsWithoutStateFour() = run<Unit> {
        val a = startedApp()
        connect()
        castAndPlay("VID00000001")

        a.endCast("paused for 30 min", "idleDisconnect")

        awaitUntil(what = "screen disconnected") { count("cl", "loungeScreenDisconnected") == 1 && disconnects.isNotEmpty() }
        assertTrue(messages("cl").none { it.first == "onStateChange" && it.second["state"] == "4" }, "an idle end is not a failure")
        assertTrue(a.connectedSenders.isEmpty())
        assertEquals(listOf("dev-1" to false), disconnects.toList())
        assertEquals(PlayerStatus.IDLE, player.status)
        assertEquals(1, clearCount())
    }

    @Test
    fun endingTheCastWithoutASenderPostsNothing() = run<Unit> {
        val a = startedApp()
        a.endCast("paused for 30 min", "idleDisconnect")
        barrier("cl")
        assertEquals(0, count("cl", "loungeScreenDisconnected"))
        assertEquals(0, clearCount())
    }

    @Test
    fun anIdleEndOfAPausedCastWhoseSenderVanishedResetsThePlayer() = run<Unit> {
        val a = startedApp(AppOptions("T2U test", "T2U", "Test", store, resetPlayerOnDisconnect = ResetPlayerOnDisconnectPolicy.ALL_EXPLICITLY_DISCONNECTED))
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "pause")
        awaitUntil(what = "paused") { player.status == PlayerStatus.PAUSED }
        // the phone's app goes away without saying so: the default policy keeps the cast, now paused with no sender
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = null))
        awaitUntil(what = "implicit disconnect") { disconnects.isNotEmpty() }
        barrier("cl")
        assertEquals(PlayerStatus.PAUSED, player.status)
        assertTrue(a.connectedSenders.isEmpty())
        val screenGone = count("cl", "loungeScreenDisconnected")

        a.endCast("paused for 30 min", "idleDisconnect")

        assertEquals(PlayerStatus.IDLE, player.status)
        assertEquals(1, clearCount())
        assertEquals(screenGone, count("cl", "loungeScreenDisconnected"), "there is no sender to tell")
    }

    @Test
    fun aCommandFromADroppedSenderConnectsItAgainAndTellsItTheState() = run<Unit> {
        val a = startedApp(AppOptions("T2U test", "T2U", "Test", store, resetPlayerOnDisconnect = ResetPlayerOnDisconnectPolicy.ALL_EXPLICITLY_DISCONNECTED))
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = null))
        awaitUntil(what = "implicit disconnect") { disconnects.isNotEmpty() }
        barrier("cl")
        assertTrue(a.connectedSenders.isEmpty())
        val before = count("cl", "onStateChange")

        // the phone is back on the session and pauses, with no remoteConnected
        rpc("cl", "pause")
        awaitUntil(what = "paused") { player.status == PlayerStatus.PAUSED }
        barrier("cl")

        assertEquals(1, a.connectedSenders.size)
        assertTrue(count("cl", "onStateChange") > before, "the phone is told the state")
    }

    @Test
    fun aPlaybackFailureWithNoSenderLeftDoesNotResetAPausedCast() = run<Unit> {
        val a = startedApp(AppOptions("T2U test", "T2U", "Test", store, resetPlayerOnDisconnect = ResetPlayerOnDisconnectPolicy.ALL_EXPLICITLY_DISCONNECTED))
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "pause")
        awaitUntil(what = "paused") { player.status == PlayerStatus.PAUSED }
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = null))
        awaitUntil(what = "implicit disconnect") { disconnects.isNotEmpty() }
        barrier("cl")

        a.endCast("the speaker never started playing", "playbackFailed")

        assertEquals(PlayerStatus.PAUSED, player.status)
        assertEquals(0, clearCount())
    }

    @Test
    fun aPlaybackFailureAfterTheSenderVanishedResetsTheStoppedPlayer() = run<Unit> {
        val a = startedApp(AppOptions("T2U test", "T2U", "Test", store, resetPlayerOnDisconnect = ResetPlayerOnDisconnectPolicy.ALL_EXPLICITLY_DISCONNECTED))
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "pause")
        awaitUntil(what = "paused") { player.status == PlayerStatus.PAUSED }
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = null))
        awaitUntil(what = "implicit disconnect") { disconnects.isNotEmpty() }
        barrier("cl")
        val screenGone = count("cl", "loungeScreenDisconnected")

        // another source takes the speaker: the cast is over, although there is nobody left to tell
        player.reportPlaybackFailure("the speaker was taken over by another source")

        awaitUntil(what = "player reset") { player.status == PlayerStatus.IDLE }
        assertEquals(1, clearCount())
        assertEquals(screenGone, count("cl", "loungeScreenDisconnected"), "there is no sender to tell")
    }

    @Test
    fun aPlaybackFailureWithoutASenderPostsNothing() = run<Unit> {
        startedApp()
        player.reportPlaybackFailure("the speaker never started playing")
        barrier("cl")
        assertEquals(0, count("cl", "loungeScreenDisconnected"))
        assertEquals(0, clearCount())
    }

    @Test
    fun theSameSenderCanCastAgainAfterAFailure() = run<Unit> {
        startedApp()
        connect()
        castAndPlay("VID00000001")
        player.reportPlaybackFailure("the speaker never started playing")
        awaitUntil(what = "first disconnect") { disconnects.isNotEmpty() && player.status == PlayerStatus.IDLE }

        connect()
        val before = messages("cl").count { it.first == "onStateChange" && it.second["state"] == "1" }
        rpc("cl", "setPlaylist", playlist("VID00000002", "LIST2"))
        awaitUntil(what = "second video playing") { "play:VID00000002" in player.calls && player.status == PlayerStatus.PLAYING }
        awaitUntil(what = "second playing state") {
            messages("cl").count { it.first == "onStateChange" && it.second["state"] == "1" } > before
        }
        assertEquals(1, count("cl", "loungeScreenDisconnected"))
    }

    // ---- previous/next availability follows the queue (plan 03-04)

    private fun vid(id: String, index: Int? = null) =
        Video(id, Client.YT, if (index != null) VideoContext("LIST1", index) else null)

    /** First -> autoplay second -> autoplay third: the scripted chain the hop tests walk. */
    private fun installChain() {
        player.queue.requestHandler = ScriptedHandler(
            mapOf(
                "VID00000001" to PreviousNextVideos(null, vid("VID00000002")),
                "VID00000002" to PreviousNextVideos(vid("VID00000001", 0), vid("VID00000003")),
                "VID00000003" to PreviousNextVideos(vid("VID00000002"), null),
            ),
        )
    }

    private fun navMessages(): List<Map<String, String>> = messages("cl").filter { it.first == "onHasPreviousNextChanged" }.map { it.second }

    @Test
    fun anAutoplayHopTellsTheSenderThatPreviousAndNextAreNowAvailable() = run {
        installChain()
        startedApp()
        connect()
        castAndPlay("VID00000001")
        // one-song list with autoplay on: next is available through autoplay, previous is not
        assertEquals("true", navMessages().last()["hasNext"])
        assertEquals("false", navMessages().last()["hasPrevious"])

        rpc("cl", "next")
        awaitUntil(what = "hop to the autoplay video") { "play:VID00000002" in player.calls && player.status == PlayerStatus.PLAYING }
        awaitUntil(what = "previous reported after the hop refresh") { navMessages().any { it["hasPrevious"] == "true" } }
        assertTrue(messages("cl").any { it.first == "nowPlaying" && it.second["videoId"] == "VID00000002" })
        assertEquals("true", navMessages().last()["hasNext"], "the next autoplay video exists")
        awaitUntil(what = "autoplayUpNext for the new autoplay video") {
            messages("cl").any { it.first == "autoplayUpNext" && it.second["videoId"] == "VID00000003" }
        }
    }

    @Test
    fun aStateEventThatChangesNoAvailabilitySendsNoExtraNavMessage() = run {
        installChain()
        startedApp()
        connect()
        castAndPlay("VID00000001")
        barrier("cl")
        val before = navMessages().size

        // (a seek or a resume re-reports now playing and availability by the existing rules; pause and volume do not)
        rpc("cl", "setVolume", buildJsonObject { put("volume", "33"); put("muted", "false") })
        awaitUntil(what = "volume") { "volume:33:false" in player.calls }
        rpc("cl", "pause")
        awaitUntil(what = "pause") { "pause" in player.calls }
        barrier("cl")

        assertEquals(before, navMessages().size, "same availability as the last one sent: nothing new")
    }

    @Test
    fun theAvailabilitySentAtConnectIsRememberedSoLaterIdenticalStatesAddNoMessage() = run {
        startedApp()
        connect()
        assertEquals("false", navMessages().last()["hasPrevious"])
        // the first state event ever has no previous state and re-reports everything by the existing rules
        player.notifyExternalStateChange(null)
        barrier("cl")
        val afterConnect = navMessages().size
        player.position = 12.0
        player.notifyExternalStateChange(null)
        player.position = 13.0
        player.notifyExternalStateChange(null)
        barrier("cl")
        assertEquals(afterConnect, navMessages().size, "same availability as at connect: no new message")
    }

    @Test
    fun anInactiveSessionStatusMessageNeverOverwritesTheRememberedAvailability() = run {
        installChain()
        startedApp()
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "next")
        awaitUntil(what = "previous reported") { navMessages().any { it["hasPrevious"] == "true" } }
        barrier("cl")
        val before = navMessages().size

        // an unrelated loungeStatus on the inactive theme answers with a null availability
        rpc("m", "loungeStatus", loungeStatus(emptyList(), "nobody"))
        awaitUntil(what = "inactive answer") { messages("m").any { it.first == "onHasPreviousNextChanged" } }
        assertEquals("false", messages("m").first { it.first == "onHasPreviousNextChanged" }.second["hasPrevious"])

        player.position = 5.0
        player.notifyExternalStateChange(null)
        barrier("cl")
        assertEquals(before, navMessages().size, "the inactive branch did not touch the remembered availability")
    }

    /** D-11: after the app reset the player, the phone that connects next is told of no old autoplay video and no Previous or Next. */
    @Test
    fun aPhoneConnectingAfterAResetIsOfferedNoStaleQueue() = run {
        installChain()
        startedApp()
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "next")
        awaitUntil(what = "hop to the autoplay video") { "play:VID00000002" in player.calls && player.status == PlayerStatus.PLAYING }
        awaitUntil(what = "previous and autoplay of the hop") {
            navMessages().any { it["hasPrevious"] == "true" } &&
                messages("cl").any { it.first == "autoplayUpNext" && it.second["videoId"] == "VID00000003" }
        }
        assertEquals("VID00000003", player.queue.autoplay?.id, "setup: the cast has an autoplay video")

        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = "true"))
        awaitUntil(what = "player reset") { player.status == PlayerStatus.IDLE && disconnects.isNotEmpty() }
        barrier("cl")
        assertNull(player.queue.autoplay, "the reset queue has no autoplay video")
        val sentBefore = messages("cl").size

        connect()
        barrier("cl")

        val after = messages("cl").drop(sentBefore)
        assertTrue(
            after.none { it.first == "autoplayUpNext" && it.second["videoId"] in setOf("VID00000002", "VID00000003") },
            "no autoplayUpNext names an old cast video: $after",
        )
        val nav = after.last { it.first == "onHasPreviousNextChanged" }.second
        assertEquals("false", nav["hasPrevious"])
        assertEquals("false", nav["hasNext"])
    }

    // ---- clear on disconnect, second phone, session switch (plan 03-04, CAST-06)

    private fun clearCount() = player.calls.count { it == "clear" }

    @Test
    fun withTwoSendersOneLeavingChangesNothingAndTheLastOneClearsTheSpeaker() = run {
        startedApp(resetOptions())
        connect(id = "dev-1")
        castAndPlay("VID00000001")
        connect(id = "dev-2")

        rpc("cl", "loungeStatus", loungeStatus(listOf(device("dev-2")), "dev-1", ui = "true"))
        awaitUntil(what = "first sender gone") { disconnects.any { it.first == "dev-1" } }
        barrier("cl")
        assertEquals(PlayerStatus.PLAYING, player.status)
        assertEquals(0, clearCount())

        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-2", ui = "true"))
        awaitUntil(what = "player reset") { player.status == PlayerStatus.IDLE && disconnects.any { it.first == "dev-2" } }
        assertEquals(1, clearCount())
        assertEquals(listOf("play:VID00000001", "stop", "clear"), player.calls.toList())
    }

    @Test
    fun theLastSenderLeavingClearsTheSpeakerEvenWhenItWasAlreadyStopped() = run {
        startedApp()
        connect()
        castAndPlay("VID00000001")
        rpc("cl", "stopVideo")
        awaitUntil(what = "stop") { player.status == PlayerStatus.STOPPED }

        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = "true"))
        awaitUntil(what = "player reset") { player.status == PlayerStatus.IDLE }
        assertEquals(1, clearCount(), "stop() was a no-op, the clear hook still ran")
    }

    @Test
    fun switchingBetweenYouTubeAndYouTubeMusicResetsWithoutClearing() = run {
        val a = startedApp()
        connect()
        castAndPlay("VID00000001")

        a.launch("pairingCode=PAIR12&theme=m")

        assertEquals(PlayerStatus.IDLE, player.status)
        assertEquals(0, clearCount(), "the new session starts playing at once, so the speaker is not cleared")
    }

    @Test
    fun theAppsOwnStopResetsWithClear() = run {
        val a = startedApp()
        connect()
        castAndPlay("VID00000001")

        a.stop()

        assertEquals(1, clearCount())
        assertEquals(PlayerStatus.IDLE, player.status)
    }

    @Test
    fun aSecondPhoneJoiningDoesNotDisturbPlaybackAndGetsTheCurrentState() = run {
        startedApp()
        connect(id = "dev-1")
        castAndPlay("VID00000001")
        val playsBefore = player.calls.toList()

        connect(id = "dev-2")
        barrier("cl")

        assertEquals(playsBefore, player.calls.toList(), "no stop, restart or clear")
        assertEquals(PlayerStatus.PLAYING, player.status)
        val joined = messages("cl").last { it.first == "nowPlaying" }.second
        assertEquals("VID00000001", joined["videoId"])
        assertEquals("1", joined["state"])
        assertTrue(messages("cl").any { it.first == "onStateChange" && it.second["state"] == "1" })
    }

    // ---- a sender that left without an event (plan 03-19, device session C 2026-10-22)

    /** A YouTube Music like sender: no `atp` capability, so autoplay is unsupported while it is connected. */
    private fun musicDevice(id: String, theme: String = "cl") = buildJsonObject {
        put("app", "android.m-phone-9.20.53")
        put("capabilities", "que,pas,dsdtr,rpe,mlm,scn")
        put("clientName", "android")
        put("type", "REMOTE_CONTROL")
        put("name", "TEST PHONE")
        put("theme", theme)
        put("id", id)
    }

    private suspend fun connectMusic(id: String = "music-1") {
        val before = count("cl", "onStateChange")
        rpc("cl", "loungeStatus", loungeStatus(listOf(musicDevice(id)), id))
        awaitUntil(what = "music sender $id connected") { count("cl", "onStateChange") > before && id in connects }
    }

    /** A second sender joins while Music stays: the server lists both. */
    private suspend fun connectAppBesideMusic(id: String) {
        rpc("cl", "loungeStatus", loungeStatus(listOf(musicDevice("music-1"), device(id)), id))
        awaitUntil(what = "app sender $id connected") { id in connects }
    }

    /** The log of 2026-10-22: Music connected, then the YouTube app connected and the status lists only the app. */
    private suspend fun musicThenYouTubeAppWhoseStatusListsOnlyTheApp() {
        connectMusic()
        assertEquals(AutoplayMode.UNSUPPORTED, player.autoplayMode, "Music has no atp")
        connect(id = "app-1")
        barrier("cl")
    }

    // ---- a sender that is lost

    private fun lostOptions() = AppOptions("T2U test", "T2U", "Test", store, lostSenderGraceMs = LOST_GRACE_MS)

    /** A playing cast whose session is re-bound, as after an HTTP 410; the fake's fresh session lists no sender. */
    private suspend fun playingThenReBound(): YouTubeApp {
        val a = startedApp(lostOptions())
        connect()
        castAndPlay("VID00000001")
        assertTrue(a.refreshSessionNow("cl"))
        assertEquals(listOf("dev-1"), a.connectedSenders.map { it.id }, "the sender is given time to come back")
        return a
    }

    @Test
    fun aSenderThatDoesNotComeBackAfterAReBindIsDroppedAndTheSpeakerPlaysOn() = run {
        val a = playingThenReBound()

        awaitUntil(what = "sender dropped") { a.connectedSenders.isEmpty() }
        delay(LOST_GRACE_MS * 2)

        assertEquals(listOf("dev-1" to true), disconnects.toList())
        assertEquals(PlayerStatus.PLAYING, player.status)
        assertTrue("abandon" !in player.calls, "${player.calls}")
    }

    @Test
    fun withTheClearSettingAPlayingCastWithoutItsSenderIsEnded() = run {
        val a = startedApp(lostOptions().copy(clearOnCastEnd = { true }))
        connect()
        castAndPlay("VID00000001")
        assertTrue(a.refreshSessionNow("cl"))

        awaitUntil(what = "cast ended") { player.status == PlayerStatus.IDLE }

        assertEquals(listOf("dev-1" to true), disconnects.toList())
        assertTrue("abandon" in player.calls, "${player.calls}")
    }

    @Test
    fun aDisconnectEndsAPlayingCastWithoutItsSender() = run {
        val a = playingThenReBound()
        awaitUntil(what = "sender dropped") { a.connectedSenders.isEmpty() }

        a.endCast("disconnected from the notification", USER_DISCONNECT)

        assertEquals(PlayerStatus.IDLE, player.status)
        assertTrue("abandon" !in player.calls, "the clear setting decides: ${player.calls}")
    }

    @Test
    fun aCastWithoutItsSenderIsEndedOncePaused() = run {
        val a = playingThenReBound()
        awaitUntil(what = "sender dropped") { a.connectedSenders.isEmpty() }

        player.pause()

        awaitUntil(what = "cast ended") { player.status == PlayerStatus.IDLE }
        assertTrue("abandon" in player.calls, "${player.calls}")
    }

    @Test
    fun aCastAlreadyPausedWhenTheSenderIsLostIsEnded() = run {
        val a = startedApp(lostOptions())
        connect()
        castAndPlay("VID00000001")
        player.pause()
        assertTrue(a.refreshSessionNow("cl"))

        awaitUntil(what = "cast ended") { player.status == PlayerStatus.IDLE }

        assertTrue("abandon" in player.calls, "${player.calls}")
    }

    @Test
    fun aSenderHeardFromAfterAReBindStays() = run {
        val a = playingThenReBound()

        rpc("cl", "pause")
        awaitUntil(what = "paused") { player.status == PlayerStatus.PAUSED }
        delay(LOST_GRACE_MS * 3)

        assertEquals(listOf("dev-1"), a.connectedSenders.map { it.id })
        assertEquals(PlayerStatus.PAUSED, player.status)
    }

    @Test
    fun aSenderThatReturnsKeepsItsPausedCast() = run {
        val a = playingThenReBound()
        awaitUntil(what = "sender dropped") { a.connectedSenders.isEmpty() }
        player.pause()

        connect()
        delay(LOST_GRACE_MS * 3)

        assertEquals(PlayerStatus.PAUSED, player.status)
        assertTrue("abandon" !in player.calls, "${player.calls}")
    }

    @Test
    fun aSenderThatLeftWithoutAnEventStopsBlockingAutoplay() = run {
        val a = startedApp()
        musicThenYouTubeAppWhoseStatusListsOnlyTheApp()

        assertEquals(listOf("music-1" to true), disconnects.toList(), "the ghost is reported as an implicit disconnect")
        assertEquals(listOf("app-1"), a.connectedSenders.map { it.id })
        assertEquals(AutoplayMode.ENABLED, player.autoplayMode)
        assertEquals("ENABLED", messages("cl").last { it.first == "onAutoplayModeChanged" }.second["autoplayMode"])
    }

    @Test
    fun theEndOfTheQueueAsksForTheAutoplayVideoAfterTheGhostIsGone() = run {
        player.queue.requestHandler = ScriptedHandler(mapOf("VID00000001" to PreviousNextVideos(null, vid("VID00000002"))))
        startedApp()
        musicThenYouTubeAppWhoseStatusListsOnlyTheApp()
        castAndPlay("VID00000001")

        rpc("cl", "next")
        barrier("cl")

        assertTrue("play:VID00000002" in player.calls, "the autoplay video is played, not 'autoplay is not enabled': ${player.calls}")
    }

    @Test
    fun aStatusThatListsEverySenderChangesNothing() = run {
        val a = startedApp()
        connectMusic()
        rpc("cl", "loungeStatus", loungeStatus(listOf(musicDevice("music-1"), device("app-1")), "app-1"))
        awaitUntil(what = "app sender connected") { "app-1" in connects }
        rpc("cl", "loungeStatus", loungeStatus(listOf(musicDevice("music-1"), device("app-1")), "app-1", ui = null))
        barrier("cl")

        assertEquals(listOf("music-1", "app-1"), a.connectedSenders.map { it.id })
        assertTrue(disconnects.isEmpty(), "${disconnects.toList()}")
        assertEquals(AutoplayMode.UNSUPPORTED, player.autoplayMode, "Music is still connected")
    }

    @Test
    fun aStatusWithoutADevicesListDropsNobody() = run {
        val a = startedApp()
        connectMusic()
        connectAppBesideMusic("app-2")

        rpc("cl", "loungeStatus", buildJsonObject { })
        rpc("cl", "loungeStatus", buildJsonObject { put("devices", "this is not json") })
        rpc("cl", "loungeStatus", buildJsonObject { put("devices", "{\"not\":\"an array\"}") })
        barrier("cl")

        assertEquals(listOf("music-1", "app-2"), a.connectedSenders.map { it.id })
        assertTrue(disconnects.isEmpty(), "${disconnects.toList()}")
    }

    @Test
    fun anInactiveSessionsStatusDoesNotDropTheActiveSessionsSenders() = run {
        val a = startedApp()
        connectMusic()
        connectAppBesideMusic("app-3")

        // the other theme's session is not the active one; its status lists nobody
        rpc("m", "loungeStatus", loungeStatus(emptyList(), "nobody"))
        barrier("m")
        barrier("cl")

        assertEquals(listOf("music-1", "app-3"), a.connectedSenders.map { it.id })
        assertTrue(disconnects.isEmpty(), "${disconnects.toList()}")
        assertEquals(Client.YT, a.activeClient)
    }

    // ---- a cancelled start rolls back (P16-10, D-05)

    /** A store whose reads or writes of chosen keys wait for [gate]; [blocked] counts the calls that are waiting. */
    private class GateStore(private val inner: MemoryDataStore) : DataStore {
        @Volatile var gate: CompletableDeferred<Unit>? = null

        @Volatile var blockGet: (String) -> Boolean = { false }

        @Volatile var blockSet: (String) -> Boolean = { false }

        val blocked = AtomicInteger(0)

        override suspend fun get(key: String): JsonElement? {
            val g = gate
            if (g != null && blockGet(key)) {
                blocked.incrementAndGet()
                g.await()
            }
            return inner.get(key)
        }

        override suspend fun set(key: String, value: JsonElement?) {
            val g = gate
            if (g != null && blockSet(key)) {
                blocked.incrementAndGet()
                g.await()
            }
            inner.set(key, value)
        }
    }

    private fun gatedOptions(gated: GateStore) = AppOptions("T2U test", "T2U", "Test", gated)

    private fun newApp(
        options: AppOptions,
        endpoints: LoungeEndpoints = fake.endpoints,
    ): YouTubeApp {
        val a = YouTubeApp(player, options, lanHttpClient(), endpoints, sink, scope)
        a.onSenderConnect = { connects.add(it.id) }
        a.onSenderDisconnect = { s, implicit -> disconnects.add(s.id to implicit) }
        apps.add(a)
        return a
    }

    private fun playerListeners(): Int {
        fun size(name: String): Int {
            val f = Player::class.java.getDeclaredField(name)
            f.isAccessible = true
            return (f.get(player) as List<*>).size
        }
        return size("listeners") + size("failureListeners")
    }

    private fun tokenRequests() = fake.requests.count { it.path.endsWith("get_lounge_token_batch") }

    /** Starts [a] in its own job, waits until [blockedCalls] of the gate's calls are waiting, cancels the job and joins it. */
    private suspend fun cancelStartAt(a: YouTubeApp, gated: GateStore, blockedCalls: Int): kotlinx.coroutines.Job {
        val job = scope.launch { a.start() }
        awaitUntil(what = "the start to wait at the gate") { gated.blocked.get() >= blockedCalls }
        job.cancel()
        job.join()
        return job
    }

    private suspend fun assertRolledBack(a: YouTubeApp, job: kotlinx.coroutines.Job) {
        assertTrue(job.isCancelled, "the start ends as cancelled")
        assertEquals(AppState.STOPPED, a.state)
        assertEquals(0, playerListeners(), "the listeners the start added are gone")
        assertTrue(a.connectedSenders.isEmpty())
        assertTrue(connects.isEmpty() && disconnects.isEmpty(), "no sender was told anything: ${connects.toList()} ${disconnects.toList()}")
    }

    @Test
    fun aCancelledStartRollsBack() = run<Unit> {
        val gated = GateStore(store)
        gated.gate = CompletableDeferred()
        gated.blockGet = { it.startsWith("mdxContext.") }
        val a = newApp(gatedOptions(gated))

        val job = cancelStartAt(a, gated, 2)

        assertRolledBack(a, job)
        assertTrue(fake.sent.values.all { it.isEmpty() }, "nothing reached the lounge: ${fake.sent}")
    }

    @Test
    fun aStartAfterACancelledStartRuns() = run<Unit> {
        val gated = GateStore(store)
        gated.gate = CompletableDeferred()
        gated.blockGet = { it.startsWith("mdxContext.") }
        val a = newApp(gatedOptions(gated))
        cancelStartAt(a, gated, 2)

        gated.gate = null
        a.start()

        assertEquals(AppState.RUNNING, a.state, "the second start is not a no-op")
        assertEquals(2, playerListeners(), "one state and one failure listener")
        a.stop()
        assertEquals(AppState.STOPPED, a.state)
        assertEquals(0, playerListeners())
        assertTrue("loungeScreenDisconnected" in messages("cl").map { it.first }, "stop ended the session it began")
    }

    @Test
    fun stopAfterACancelledStartIsHarmless() = run<Unit> {
        val gated = GateStore(store)
        gated.gate = CompletableDeferred()
        gated.blockGet = { it.startsWith("mdxContext.") }
        val a = newApp(gatedOptions(gated))
        val terminated = CopyOnWriteArrayList<Throwable>()
        a.onTerminate = { terminated += it }
        cancelStartAt(a, gated, 2)

        a.stop()

        assertEquals(AppState.STOPPED, a.state)
        assertEquals(0, playerListeners())
        assertTrue(terminated.isEmpty())
        assertEquals(0, clearCount(), "a stop of an app that never ran does not reset the player")
    }

    @Test
    fun aStartCancelledWhileLoadingThePidLeavesTheAppStopped() = run<Unit> {
        val gated = GateStore(store)
        gated.gate = CompletableDeferred()
        gated.blockGet = { it == StoreKeys.APP_PID }
        val a = newApp(gatedOptions(gated))

        val job = cancelStartAt(a, gated, 1)

        assertRolledBack(a, job)
        gated.gate = null
        a.start()
        assertEquals(AppState.RUNNING, a.state)
    }

    @Test
    fun aStartCancelledAfterTheSessionBeganRollsBack() = run<Unit> {
        // the lounge connect answered and its reader is open; the start waits at the store write that ends the connect
        fake.refreshIntervalInMillis = 300
        val gated = GateStore(store)
        gated.gate = CompletableDeferred()
        gated.blockSet = { it.startsWith("mdxContext.") }
        val a = newApp(gatedOptions(gated))

        val job = cancelStartAt(a, gated, 2)

        assertRolledBack(a, job)
        for (theme in listOf("cl", "m")) {
            assertTrue(messages(theme).all { it.first == "loungeScreenDisconnected" }, "only the farewell went out on $theme: ${messages(theme).map { it.first }}")
        }
        val tokens = tokenRequests()
        delay(1000)
        assertEquals(tokens, tokenRequests(), "no refresh timer survived the rollback")

        // nobody reads the lounge any more: a sender that shows up now reaches nothing
        rpc("cl", "loungeStatus", loungeStatus(listOf(device("late-1")), "late-1"))
        delay(500)
        assertTrue(a.connectedSenders.isEmpty() && connects.isEmpty(), "${a.connectedSenders} ${connects.toList()}")

        gated.gate = null
        a.start()
        assertEquals(AppState.RUNNING, a.state)
        a.stop()
        assertEquals(AppState.STOPPED, a.state)
        assertEquals(0, playerListeners())
    }

    @Test
    fun aStartCancelledDuringTheNetworkConnectRollsBack() = run<Unit> {
        // a lounge that accepts the connection and never answers: the connect hangs, which is when a stop is most likely
        java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress()).use { silent ->
            val a = newApp(AppOptions("T2U test", "T2U", "Test", store), LoungeEndpoints("http://127.0.0.1:${silent.localPort}"))
            val job = scope.launch { a.start() }
            awaitUntil(what = "the start to begin") { a.state == AppState.STARTING }
            delay(400)
            assertTrue(job.isActive, "the connect is still waiting")
            job.cancel()
            job.join()

            assertTrue(job.isCancelled)
            assertEquals(AppState.STOPPED, a.state)
            assertEquals(0, playerListeners())
            assertTrue(a.connectedSenders.isEmpty())
        }
    }

    // ---- a slow load must not hold the commands that follow (lounge WR-01)

    @Test
    fun aStopWhileASlowLoadRunsIsAppliedAtOnce() = run<Unit> {
        val gate = CompletableDeferred<Unit>()
        player.beforePlay = { gate.await() }
        startedApp()
        connect()
        rpc("cl", "setPlaylist", playlist("VID00000001"))
        awaitUntil(what = "the load started") { "play:VID00000001" in player.calls }

        rpc("cl", "stopVideo")
        try {
            awaitUntil(1500, "the stop reaching the player while the load is still open") { "stop" in player.calls }
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun aLoadThatWaitsBehindASlowLoadNeverStartsAfterAStop() = run<Unit> {
        val gate = CompletableDeferred<Unit>()
        player.beforePlay = { gate.await() }
        startedApp()
        connect()
        rpc("cl", "setPlaylist", playlist("VID00000001", "LIST1"))
        awaitUntil(what = "the load started") { "play:VID00000001" in player.calls }
        rpc("cl", "next")
        rpc("cl", "stopVideo")
        awaitUntil(what = "the stop") { "stop" in player.calls }
        gate.complete(Unit)
        delay(500)
        assertEquals(listOf("play:VID00000001"), player.calls.filter { it.startsWith("play:") })
    }

    @Test
    fun aPauseAndASeekDuringASlowLoadApplyWhenTheLoadEnds() = run<Unit> {
        val gate = CompletableDeferred<Unit>()
        player.beforePlay = { gate.await() }
        startedApp()
        connect()
        rpc("cl", "setPlaylist", playlist("VID00000001"))
        awaitUntil(what = "the load started") { "play:VID00000001" in player.calls }

        rpc("cl", "pause")
        rpc("cl", "seekTo", buildJsonObject { put("newTime", "30") })
        barrier("cl")
        assertEquals(listOf("play:VID00000001"), player.calls.toList(), "nothing is applied before the load ends")

        gate.complete(Unit)
        awaitUntil(what = "the pause and the seek after the load") { "pause" in player.calls && "seek:30.0" in player.calls }
        assertTrue(player.calls.indexOf("pause") > player.calls.indexOf("play:VID00000001"))
    }

    private fun listAt(index: Int, vararg ids: String) = buildJsonObject {
        put("videoId", ids[index])
        put("currentIndex", index.toString())
        put("listId", "LIST1")
        put("currentTime", "0")
        put("videoIds", ids.joinToString(","))
    }

    @Test
    fun aNewPlaylistChoiceReplacesTheLoadsStillWaiting() = run<Unit> {
        val gate = CompletableDeferred<Unit>()
        player.beforePlay = { gate.await() }
        startedApp()
        connect()
        val ids = arrayOf("VID00000001", "VID00000002", "VID00000003", "VID00000004")
        rpc("cl", "setPlaylist", listAt(0, *ids))
        awaitUntil(what = "the first load started") { "play:VID00000001" in player.calls }
        rpc("cl", "setPlaylist", listAt(1, *ids))
        rpc("cl", "setPlaylist", listAt(2, *ids))
        rpc("cl", "setPlaylist", listAt(3, *ids))
        barrier("cl")
        gate.complete(Unit)
        awaitUntil(what = "the newest choice played") { "play:VID00000004" in player.calls }
        delay(300)
        assertEquals(
            listOf("play:VID00000001", "play:VID00000004"),
            player.calls.filter { it.startsWith("play:") },
            "the choices in between never play",
        )
    }

    @Test
    fun aDisconnectDuringASlowLoadDropsTheLoadsThatWait() = run<Unit> {
        val gate = CompletableDeferred<Unit>()
        player.beforePlay = { gate.await() }
        startedApp()
        connect()
        rpc("cl", "setPlaylist", listAt(0, "VID00000001", "VID00000002"))
        awaitUntil(what = "the load started") { "play:VID00000001" in player.calls }
        rpc("cl", "next")
        rpc("cl", "loungeStatus", loungeStatus(emptyList(), "dev-1", ui = "true"))
        awaitUntil(what = "the disconnect handled while the load is open") { disconnects.isNotEmpty() }
        gate.complete(Unit)
        delay(500)
        assertEquals(listOf("play:VID00000001"), player.calls.filter { it.startsWith("play:") })
    }
}
