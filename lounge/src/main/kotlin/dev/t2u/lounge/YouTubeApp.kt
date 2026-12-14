package dev.t2u.lounge

// Port of yt-cast-receiver 2.1.0 lib/app/YouTubeApp.js (MIT, Copyright (c) Patrick Kan).
// The lounge app: two sessions (YouTube `cl`, YouTube Music `m`), sender messages turned into player calls, player
// state turned into messages to the sender, sender tracking, session switching, mute and autoplay policy.
//
// Protocol-risk constraint: the names and payload keys of the sender's messages are handled here; Message.kt builds the outgoing
// ones. A few names are also matched in Playlist, SessionSendQueue, Session, BindParams and LoungeLog.

import dev.t2u.upnp.EventSink
import dev.t2u.upnp.NoEvents
import dev.t2u.upnp.rethrowIfCancellation
import dev.t2u.upnp.safeEvent
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient

private val SAFE_PID = Regex("^[A-Za-z0-9-]{1,64}$")

/**
 * The one bound on a DIAL launch's pairing code: URL-safe characters, at least [LoungeLog.MIN_SECRET_LENGTH] (6, below
 * which the log scrubber would not hide the value) and at most 40. Real launches from YouTube and YouTube Music carry 36
 * characters. If a real code is ever refused, this line is the one to widen; the launch event's `codeLength` and
 * `codeChars` show the shape.
 */
private val LAUNCH_PAIRING_CODE = Regex("^[A-Za-z0-9_-]{6,40}$")
private const val VOLUME_SEND_KEY = "onVolumeChanged"

/** [YouTubeApp.endCast] kind for a cast whose sender is lost. */
private const val SENDER_LOST = "senderLost"

/** [YouTubeApp.endCast] kind for a cast ended from the phone running DialUP, or by a change at the speaker. */
internal const val USER_DISCONNECT = "userDisconnect"

/** Messages only a sender causes; one of them shows that a sender is bound to the session. */
private val SENDER_COMMANDS = setOf(
    "setPlaylist", "updatePlaylist", "next", "previous", "pause", "stopVideo", "play", "seekTo", "getVolume", "setVolume",
    "setAutoplayMode",
)

/** The `disconnectBehavior` of a sender whose user disconnected to play on the phone; it comes without a `ui` flag. */
private const val DISCONNECTED_TO_PLAY_ON_PHONE = "MDX_SESSION_DISCONNECT_BEHAVIOR_DISCONNECTED_BY_USER_PLAY_ON_PHONE"

/**
 * One cast target's lounge app. [player] is what the sender controls; [scope] runs the sessions and the fire-and-forget
 * sends. Incoming messages are handled one batch at a time; replies to the sender never block the player.
 */
class YouTubeApp(
    private val player: Player,
    private val options: AppOptions,
    http: OkHttpClient,
    endpoints: LoungeEndpoints,
    private val sink: EventSink,
    private val scope: CoroutineScope,
) {
    @Volatile
    var state: AppState = AppState.STOPPED
        private set

    /** The DIAL app pid (stored, or generated at [start]). */
    @Volatile
    var pid: String? = null
        private set

    val connectedSenders: List<Sender> get() = connected.toList()

    /** The client whose session the senders are connected through, or null before the first connect. */
    val activeClient: Client? get() = activeSession?.client

    var onSenderConnect: (Sender) -> Unit = {}

    /** The second argument is true when the sender vanished without saying goodbye. */
    var onSenderDisconnect: (Sender, Boolean) -> Unit = { _, _ -> }

    /** Called when the app stopped because a session failed for good. */
    var onTerminate: (Throwable) -> Unit = {}

    private val sessions: Map<Client, Session> = Client.entries.associateWith { client ->
        Session(client, options.screenName, options.brand, options.model, options.dataStore, http, endpoints, sink, scope)
    }

    @Volatile
    private var activeSession: Session? = null

    /**
     * Diagnostic: refreshes the lounge token of the session for [theme] now, the call a failed re-bind (HTTP 410) makes.
     * Returns false when there is no such session or it is not running.
     */
    suspend fun refreshSessionNow(theme: String): Boolean {
        val session = Client.fromTheme(theme)?.let { sessions[it] } ?: return false
        if (session.status != SessionStatus.RUNNING) return false
        session.refreshLoungeToken()
        return true
    }

    /** The previous/next availability last sent to the senders; null when nothing was sent since a start or a session switch. */
    @Volatile
    private var lastNav: NavInfo? = null

    /** Set by the first [stop] of a run, cleared by [start]: a later stop of the same run does nothing. */
    private val stopClaimed = AtomicBoolean(false)

    /** Set when a repeated stop has been noted, so the note is written once per run. */
    private val stopAgainNoted = AtomicBoolean(false)

    private val connected = CopyOnWriteArrayList<Sender>()
    private val implicitlyDisconnected = CopyOnWriteArrayList<Sender>()

    /** Monotonic time of the last message that shows a phone is there (a command or onUserActivity); 0 before any. */
    @Volatile
    private var lastSenderSignalNs = 0L

    /** Minutes since [lastSenderSignalNs], or -1 when no phone has signalled. For the evidence log only. */
    private fun silentMin(): Long =
        if (lastSenderSignalNs == 0L) -1 else (System.nanoTime() - lastSenderSignalNs) / 60_000_000_000L

    /** Connected senders that a re-bind did not list and that have not been heard of since. */
    private val unconfirmed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Runs while a cast is paused or stopped and every sender of it is lost, see [watchLostSenders]. */
    private var lostWatch: Job? = null
    private val lostLock = Any()

    @Volatile
    private var autoplayOnConnect: AutoplayMode = AutoplayMode.ENABLED

    private val resetPolicy: ResetPlayerOnDisconnectPolicy = options.resetPlayerOnDisconnect

    private var autoplayBeforeUnsupported: AutoplayMode? = null

    /** One message batch at a time, whichever session it came from. */
    private val messageLock = Mutex()

    /** Loads of a track run here, beside the message handling (see [LoadQueue]). */
    private val loads = LoadQueue(scope) { problem("load", it) }

    /** Guards the choice of the active session; a DIAL launch takes only this one. */
    private val switchLock = Mutex()

    private val stateListener = object : PlayerStateListener {
        override suspend fun onState(event: PlayerStateEvent) {
            handlePlayerStateEvent(event)
        }
    }

    private val failureListener = object : PlaybackFailureListener {
        override suspend fun onPlaybackFailure(reason: String) {
            handlePlaybackFailure(reason)
        }
    }

    init {
        if (player.events === NoEvents) player.events = sink
    }

    fun enableAutoplayOnConnect(value: Boolean) {
        autoplayOnConnect = if (value) AutoplayMode.ENABLED else AutoplayMode.DISABLED
    }

    /**
     * Restores or creates the pid, then begins both sessions at once. On failure both are ended and the error is rethrown.
     * A start cancelled while it waits (the lounge connect hangs and a stop or a Wi-Fi rebind cancels it) is rolled back the
     * same way and the cancellation is rethrown, so the app is STOPPED and startable again (P16-10).
     */
    suspend fun start() {
        if (state != AppState.STOPPED) return
        stopClaimed.set(false)
        stopAgainNoted.set(false)
        loadPid()
        note("starting")
        state = AppState.STARTING
        player.addStateListener(stateListener)
        player.addFailureListener(failureListener)
        val failures = try {
            coroutineScope {
                sessions.values.map { session ->
                    session.onMessages = { batch, from -> handleBatch(batch, from) }
                    session.onTerminate = { error -> terminate(error) }
                    async {
                        try {
                            session.begin()
                            null
                        } catch (e: Exception) {
                            e.rethrowIfCancellation()
                            e
                        }
                    }
                }.awaitAll()
            }
        } catch (e: CancellationException) {
            rollBackStart()
            throw e
        }
        val failure = failures.firstOrNull { it != null }
        if (failure != null) {
            rollBackStart()
            throw AppException("Failed to start YouTubeApp", failure)
        }
        state = AppState.RUNNING
    }

    /**
     * Undoes what [start] added, whether it failed or was cancelled: the player listeners go, each session is ended (its
     * timer and RPC stream stop; the farewell is the same one [stop] sends, and no sender is told anything because none
     * was reported as connected yet), the senders a session took over are forgotten, and the state is STOPPED. Runs under
     * NonCancellable, takes no lock, and a step that throws is noted by class and does not stop the rest.
     */
    private suspend fun rollBackStart() {
        withContext(NonCancellable) {
            player.removeStateListener(stateListener)
            player.removeFailureListener(failureListener)
            for (session in sessions.values) {
                session.onMessages = { _, _ -> }
                session.onTerminate = {}
                try {
                    session.end()
                } catch (e: Exception) {
                    problem("startRollback", e)
                }
            }
            connected.clear()
            implicitlyDisconnected.clear()
            activeSession = null
            lastNav = null
            state = AppState.STOPPED
        }
    }

    /**
     * The sender's DIAL launch (`pairingCode=...&theme=cl|m`): registers the pairing code with that theme's session and
     * switches to that session only once the lounge accepted it, then returns the pid for the LOCATION header. A code the
     * lounge refuses therefore leaves the player, the senders and the active session alone (yt-cast-receiver's
     * YouTubeApp.js switches first). Never logs the code.
     */
    suspend fun launch(data: String): String {
        val form = parseForm(data)
        val code = form["pairingCode"]
        val theme = form["theme"]
        val client = Client.fromTheme(theme)
        note(
            "launch",
            "theme" to theme?.take(16),
            "hasPairingCode" to !code.isNullOrEmpty(),
            "codeLength" to (code?.length ?: 0),
            "codeChars" to launchCodeChars(code),
        )
        if (code.isNullOrEmpty()) throw IllegalArgumentException("Invalid launch data: pairingCode is missing")
        if (client == null) throw IllegalArgumentException("Invalid launch data: unknown theme")
        if (!LAUNCH_PAIRING_CODE.matches(code)) throw IllegalArgumentException("Invalid launch data: pairingCode is malformed")
        check(state == AppState.RUNNING) { "YouTubeApp is not running" }
        val session = sessions.getValue(client)
        note("connectingSender", "client" to client.displayName)
        session.registerPairingCode(code)
        checkAndSwitchActiveSession(session)
        return checkNotNull(pid) { "no pid" }
    }

    /**
     * Manual pairing: a TV code from each session, so a code typed in either YouTube app finds this speaker. A session that
     * cannot give one (no token yet, lounge down) is left out; the codes themselves are never logged.
     */
    suspend fun pairingCodes(): List<PairingCode> {
        if (state != AppState.RUNNING) return emptyList()
        val out = ArrayList<PairingCode>()
        for ((client, session) in sessions) {
            try {
                out.add(PairingCode(client.displayName, session.requestPairingCode()))
                note("pairingCode", "client" to client.displayName, "result" to "ok")
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                note("pairingCode", "client" to client.displayName, "result" to (e::class.simpleName ?: "Throwable"))
            }
        }
        return out
    }

    /**
     * Resets the player, ends both sessions (the senders are told) and reports the senders as disconnected.
     * With [error] the app stopped because of it and [onTerminate] is called.
     * A stop runs once per [start]: another call during or after it does nothing but a note (yt-cast-receiver emits terminate
     * on each call), so [onTerminate] fires once per run.
     */
    suspend fun stop(error: Throwable? = null) {
        if (state != AppState.RUNNING && error == null) return
        if (!stopClaimed.compareAndSet(false, true)) {
            if (stopAgainNoted.compareAndSet(false, true)) note("stopAgain", "error" to (error?.let { it::class.simpleName }))
            return
        }
        note("stopping")
        state = AppState.STOPPING
        val senders = connected.toList()
        connected.clear()
        implicitlyDisconnected.clear()
        player.removeStateListener(stateListener)
        player.removeFailureListener(failureListener)
        lastNav = null
        try {
            loads.dropPending()
            player.reset()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            problem("reset", e)
        }
        for (session in sessions.values) {
            session.onMessages = { _, _ -> }
            session.onTerminate = {}
        }
        coroutineScope {
            sessions.values.map { session ->
                async {
                    try {
                        session.end()
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        problem("end", e)
                    }
                }
            }.awaitAll()
        }
        activeSession = null
        state = AppState.STOPPED
        for (sender in senders) safely { onSenderDisconnect(sender, false) }
        if (error != null) safely { onTerminate(error) }
    }

    private fun terminate(error: Throwable) {
        // a separate coroutine: the session that failed is still unwinding
        scope.launch {
            try {
                stop(error)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                problem("terminate", e)
            }
        }
    }

    private suspend fun loadPid() {
        val store = options.dataStore
        if (store == null) {
            pid = UUID.randomUUID().toString()
            return
        }
        val stored = (store.get(StoreKeys.APP_PID) as? JsonPrimitive)?.contentOrNull
        if (stored != null && SAFE_PID.matches(stored)) {
            note("pidRestored")
            pid = stored
        } else {
            val fresh = UUID.randomUUID().toString()
            note("pidCreated")
            store.set(StoreKeys.APP_PID, JsonPrimitive(fresh))
            pid = fresh
        }
    }

    // ---- active session

    private suspend fun checkAndSwitchActiveSession(target: Session) {
        switchLock.withLock {
            val active = activeSession
            if (active?.client == target.client) return
            if (active == null) {
                activeSession = target
            } else {
                active.cancelDeferredSend(VOLUME_SEND_KEY)
                // Only one client can be connected at a time: the senders of the old session are dropped.
                note("switching", "from" to active.client.displayName, "to" to target.client.displayName)
                // The new session starts playing at once, so the speaker is reset but not cleared.
                loads.dropPending()
                player.reset(clear = false)
                lastNav = null
                val dropped = connected.toList()
                connected.clear()
                implicitlyDisconnected.clear()
                activeSession = target
                post(active, listOf(OutgoingMessage.loungeScreenDisconnected()))
                // yt-cast-receiver clears the list before it walks it, so it never reports these; here they are reported
                for (sender in dropped) safely { onSenderDisconnect(sender, false) }
            }
            note("activeSession", "client" to target.client.displayName)
        }
    }

    /**
     * The speaker cannot play what the sender cast (the player already told the senders state 4): ends the cast, see [endCast].
     */
    private suspend fun handlePlaybackFailure(reason: String) = endCast(reason, "playbackFailed")

    /**
     * Ends the cast from the receiver's side: tells the sender the screen is gone, drops the senders and resets the player,
     * which also clears the speaker when the clear-when-cast-ends setting is on. The reset policy is not consulted: no sender of
     * this receiver is served any more. With no sender left, see [endUnattended].
     * [kind] names the evidence event.
     */
    suspend fun endCast(reason: String, kind: String = "castEnded") {
        switchLock.withLock {
            val session = activeSession
            if (state != AppState.RUNNING || session == null) return
            if (kind == SENDER_LOST && connected.isNotEmpty()) return
            if (connected.isEmpty()) {
                note(kind, "reason" to reason, "senders" to 0)
                endUnattended(kind)
                return
            }
            val dropped = connected.toList()
            note(kind, "reason" to reason, "senders" to dropped.size)
            connected.clear()
            implicitlyDisconnected.clear()
            lastNav = null
            // Before the reset: the speaker clear can take its whole budget, the phone is told at once.
            post(session, listOf(OutgoingMessage.loungeScreenDisconnected()))
            try {
                loads.dropPending()
                player.reset()
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                problem("reset", e)
            }
            for (sender in dropped) safely { onSenderDisconnect(sender, false) }
        }
    }

    /**
     * A cast that outlived its phone (the sender vanished and the default policy kept it playing) can sit paused or stopped
     * with nobody to tell. The idle limit, a playback failure or the lost-sender watch still ends it, or the player keeps the
     * cast and the speaker counts as casting for good.
     */
    private suspend fun endUnattended(kind: String) {
        val status = player.status
        val applies = when (kind) {
            SENDER_LOST -> lostCastEnds(status)
            "idleDisconnect" -> status == PlayerStatus.PAUSED
            "playbackFailed" -> status == PlayerStatus.STOPPED
            USER_DISCONNECT -> status != PlayerStatus.IDLE
            else -> false
        }
        if (!applies) return
        implicitlyDisconnected.clear()
        lastNav = null
        try {
            loads.dropPending()
            player.reset(abandoned = kind == SENDER_LOST)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            problem("reset", e)
        }
    }

    // ---- autoplay and mute

    private suspend fun setAutoplayMode(aid: Int?, value: AutoplayMode) {
        val session = activeSession ?: return
        val before = player.queue.getState()
        player.queue.setAutoplayMode(value)
        val after = player.queue.getState()
        val messages = arrayListOf(OutgoingMessage.onAutoplayModeChanged(aid, value))
        if (before.autoplay?.id != after.autoplay?.id) messages.add(OutgoingMessage.autoplayUpNext(aid, after.autoplay?.id))
        post(session, messages)
    }

    private suspend fun setAutoplayModeBySenderCapabilities(aid: Int?) {
        val senders = connected.toList()
        if (senders.isEmpty()) return
        val mode: AutoplayMode
        if (!senders.all { it.supportsAutoplay() }) {
            note("autoplay", "support" to "some senders do not support autoplay")
            if (player.autoplayMode != AutoplayMode.UNSUPPORTED) autoplayBeforeUnsupported = player.autoplayMode
            mode = AutoplayMode.UNSUPPORTED
        } else {
            mode = if (player.autoplayMode != AutoplayMode.UNSUPPORTED) {
                player.autoplayMode
            } else {
                autoplayBeforeUnsupported ?: autoplayOnConnect
            }
            note("autoplay", "support" to "all senders support autoplay", "mode" to mode.name)
            autoplayBeforeUnsupported = null
        }
        setAutoplayMode(aid, mode)
    }

    private suspend fun enforceMutePolicy(aid: Int?) {
        val senders = connected.toList()
        if (senders.isEmpty()) return
        val zeroOnMute = when (options.mutePolicy) {
            MutePolicy.ZERO_VOLUME_LEVEL -> true
            MutePolicy.PRESERVE_VOLUME_LEVEL -> false
            MutePolicy.AUTO -> !senders.all { it.supportsMute() }
        }
        note("mutePolicy", "policy" to options.mutePolicy.wire, "zeroVolumeLevelOnMute" to zeroOnMute)
        player.setZeroVolumeLevelOnMute(zeroOnMute, aid)
    }

    // ---- incoming messages

    private suspend fun handleBatch(batch: List<IncomingMessage>, session: Session) {
        messageLock.withLock {
            for (message in batch) {
                try {
                    handleIncomingMessage(message, session)
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    // one bad message must not cost the rest of its batch
                    problem("message:${message.name.take(40)}", e)
                }
            }
        }
    }

    /**
     * Hands a message to the function of its family and posts the replies it returns, once. A family that has nothing
     * to answer returns no replies; a message ignored on an inactive session answers nothing.
     */
    private suspend fun handleIncomingMessage(message: IncomingMessage, session: Session) {
        val aid = message.aid
        val payload = message.payload as? JsonObject
        val isActive = session === activeSession
        val client = session.client
        if (isActive) noteSenderSignal(message.name, session, aid)
        val replies = when (message.name) {
            "getNowPlaying", "loungeStatus" -> handleStatusMessage(message.name, aid, payload, session, isActive)
            "setPlaylist", "updatePlaylist" -> handlePlaylistRequest(message.name, aid, payload, session, isActive, client)
            "next", "previous", "pause", "stopVideo", "play" -> handleTransportMessage(message.name, aid, isActive)
            "seekTo" -> handleSeekMessage(message.name, payload, isActive)
            "getVolume" -> handleGetVolume(aid, session)
            "setVolume" -> handleSetVolume(message.name, aid, payload, session, isActive)
            "setAutoplayMode" -> handleAutoplayMessage(message.name, aid, payload, isActive)
            else -> unhandledMessage(message.name, aid, client)
        }
        if (replies.isNotEmpty()) post(session, replies)
    }

    /** A message that shows a phone is there: a command also confirms the senders and brings back dropped ones. */
    private suspend fun noteSenderSignal(name: String, session: Session, aid: Int) {
        if (name == "onUserActivity") lastSenderSignalNs = System.nanoTime()
        if (name !in SENDER_COMMANDS) return
        lastSenderSignalNs = System.nanoTime()
        unconfirmed.clear()
        val back = reattachLostSenders(session, aid)
        if (back.isNotEmpty()) post(session, back)
    }

    private suspend fun handleStatusMessage(
        name: String,
        aid: Int,
        payload: JsonObject?,
        session: Session,
        isActive: Boolean,
    ): List<OutgoingMessage> =
        if (name == "loungeStatus") {
            handleLoungeStatus(aid, payload, session, isActive)
        } else {
            listOf(OutgoingMessage.nowPlaying(aid, if (isActive) player.getState() else null))
        }

    private suspend fun handlePlaylistRequest(
        name: String,
        aid: Int,
        payload: JsonObject?,
        session: Session,
        isActive: Boolean,
        client: Client,
    ): List<OutgoingMessage> {
        if (!isActive) return emptyList()
        if (payload == null) {
            note("malformed", "name" to name, "reason" to "payload is not an object")
            return emptyList()
        }
        return handlePlaylistMessage(name, aid, payload, session, client)
    }

    private suspend fun handleTransportMessage(name: String, aid: Int, isActive: Boolean): List<OutgoingMessage> {
        if (!isActive) return emptyList()
        when (name) {
            "next" -> loads.submit { player.next(aid) }
            "previous" -> loads.submit { player.previous(aid) }
            "pause" -> if (!loads.afterLoads { player.pause(aid) }) player.pause(aid)
            "stopVideo" -> {
                loads.dropPending()
                player.stopVideo(aid)
            }
            "play" -> loads.submit { player.resume(aid) }
        }
        return emptyList()
    }

    private suspend fun handleSeekMessage(name: String, payload: JsonObject?, isActive: Boolean): List<OutgoingMessage> {
        if (!isActive) return emptyList()
        val target = jsParseInt(payload.text("newTime"))
        if (target == null) {
            note("malformed", "name" to name, "reason" to "newTime is not a number")
            return emptyList()
        }
        if (!loads.afterLoads { player.seek(target.toDouble()) }) player.seek(target.toDouble())
        return emptyList()
    }

    /** Answered on an inactive session too, as yt-cast-receiver does. */
    private suspend fun handleGetVolume(aid: Int, session: Session): List<OutgoingMessage> {
        session.cancelDeferredSend(VOLUME_SEND_KEY)
        postVolume(session, aid, player.getVolume(), defer = false)
        return emptyList()
    }

    private suspend fun handleSetVolume(
        name: String,
        aid: Int,
        payload: JsonObject?,
        session: Session,
        isActive: Boolean,
    ): List<OutgoingMessage> {
        if (!isActive) return emptyList()
        val level = jsParseInt(payload.text("volume"))
        if (level == null) {
            note("malformed", "name" to name, "reason" to "volume is not a number")
            return emptyList()
        }
        val delta = if (payload?.containsKey("delta") == true) {
            jsParseInt(payload.text("delta")) ?: run {
                note("malformed", "name" to name, "reason" to "delta is not a number")
                return emptyList()
            }
        } else {
            null
        }
        session.cancelDeferredSend(VOLUME_SEND_KEY)
        val current = player.getVolume()
        val directed = directVolume(level, delta, current?.level)
        if (directed.conflicted) {
            note("volumeDirectionConflict", "requested" to level, "current" to current?.level, "delta" to delta)
        }
        val wanted = Volume(directed.level, requestedMute(payload))
        if (wanted == current) {
            postVolume(session, aid, current, defer = false)
        } else {
            player.applyVolume(wanted)
            postVolume(session, aid, player.getVolume(), defer = false)
        }
        return emptyList()
    }

    /** The `muted` flag of a setVolume payload: a boolean, or the text "true"; anything else is not muted. */
    private fun requestedMute(payload: JsonObject?): Boolean = when (val m = payload?.get("muted")) {
        is JsonPrimitive -> if (m.isString) m.content.lowercase().trim() == "true" else m.booleanOrNull == true
        else -> false
    }

    private suspend fun handleAutoplayMessage(name: String, aid: Int, payload: JsonObject?, isActive: Boolean): List<OutgoingMessage> {
        if (!isActive) return emptyList()
        val mode = AutoplayMode.entries.firstOrNull { it.name == payload.text("autoplayMode") }
        if (mode == null) {
            note("malformed", "name" to name, "reason" to "unknown autoplayMode")
            return emptyList()
        }
        setAutoplayMode(aid, mode)
        return emptyList()
    }

    private fun unhandledMessage(name: String, aid: Int, client: Client): List<OutgoingMessage> {
        note("notHandled", "theme" to client.theme, "aid" to aid, "name" to name.take(64))
        return emptyList()
    }

    private suspend fun handleLoungeStatus(aid: Int, payload: JsonObject?, session: Session, isActive: Boolean): List<OutgoingMessage> {
        val devices = parseLoungeDevices(payload, session.client)
        val senders = parseRemoteControls(devices ?: emptyList())
        if (state == AppState.STARTING) return takeOverSenders(senders, session, aid)

        val out = ArrayList<OutgoingMessage>()
        if (!applyConnectionEvent(payload, senders, session, aid, out)) {
            // The inactive session is answered with a null availability and does not touch lastNav.
            val nav = if (isActive) player.getNavInfo() else null
            out.add(if (nav != null) navMessage(aid, nav) else OutgoingMessage.onHasPreviousNextChanged(aid, null))
            out.add(OutgoingMessage.onAutoplayModeChanged(aid, nav?.autoplayMode))
        }
        if (devices != null && session === activeSession) {
            val listedIds = remoteControls(devices).mapNotNull { it.text("id") }.toSet()
            note(
                "statusList", "listed" to listedIds.size, "connected" to connected.size,
                "connectedListed" to connected.count { it.id in listedIds }, "init" to session.deliveringInitStatus,
                "silentMin" to silentMin(),
            )
            // The status of a fresh bind session (after a 410 refresh) may not list a sender that is about to bind to it,
            // so such a sender is given time instead of being dropped.
            if (session.deliveringInitStatus) {
                awaitUnlistedSenders(listedIds, session, aid)
            } else {
                unconfirmed.clear()
                dropSendersNotListed(listedIds, session, aid)
            }
        }
        return out
    }

    private fun awaitUnlistedSenders(listedIds: Set<String>, session: Session, aid: Int) {
        val missing = connected.map { it.id }.filter { it !in listedIds }
        unconfirmed.clear()
        if (missing.isEmpty()) return
        unconfirmed.addAll(missing)
        note("senderAwaited", "client" to session.client.displayName, "count" to missing.size)
        scope.launch {
            delay(options.lostSenderGraceMs)
            messageLock.withLock {
                if (session !== activeSession) return@withLock
                for (sender in connected.filter { it.id in unconfirmed }) {
                    note("senderNotBack", "client" to session.client.displayName, "name" to sender.name)
                    handleSenderDisconnected(sender, session, true, aid)
                }
                unconfirmed.clear()
            }
        }
    }

    /** A cast that is paused or stopped always ends once its senders are lost; a playing one only with the clear setting on. */
    private fun lostCastEnds(status: PlayerStatus): Boolean =
        status == PlayerStatus.PAUSED || status == PlayerStatus.STOPPED ||
            (status != PlayerStatus.IDLE && options.clearOnCastEnd())

    /**
     * A cast that lost every sender without a goodbye is ended after the grace time and the speaker emptied, when
     * [lostCastEnds] says so: nobody is expected to take it up again. Called on every change of the sender list or of the
     * player's [status].
     */
    private fun watchLostSenders(status: PlayerStatus) = synchronized(lostLock) {
        val ending = state == AppState.RUNNING && connected.isEmpty() && implicitlyDisconnected.isNotEmpty() &&
            lostCastEnds(status)
        if (!ending) {
            lostWatch?.cancel()
            lostWatch = null
        } else if (lostWatch?.isActive != true) {
            lostWatch = scope.launch {
                delay(options.lostSenderGraceMs)
                // the reset reports a new status, which cancels the watch: let go of it first so it does not cancel this run
                synchronized(lostLock) { lostWatch = null }
                endCast("the sender did not come back", SENDER_LOST)
            }
        }
    }

    /** The `devices` list of a loungeStatus, or null (after a note) when it is not a JSON array. */
    private fun parseLoungeDevices(payload: JsonObject?, client: Client): List<JsonElement>? = try {
        (Json.parseToJsonElement(payload.text("devices") ?: "") as JsonArray).toList()
    } catch (e: Exception) {
        note("malformed", "name" to "loungeStatus", "reason" to "devices is not a JSON array", "theme" to client.theme)
        null
    }

    private fun remoteControls(devices: List<JsonElement>): List<JsonObject> =
        devices.mapNotNull { it as? JsonObject }.filter { it.text("type") == "REMOTE_CONTROL" }

    private fun parseRemoteControls(devices: List<JsonElement>): List<Sender> = remoteControls(devices).mapNotNull { data ->
        try {
            Sender.parse(data)
        } catch (e: Exception) {
            problem("sender", e)
            null
        }
    }

    /** The session was just opened: senders already connected to this screen are taken over. */
    private suspend fun takeOverSenders(senders: List<Sender>, session: Session, aid: Int): List<OutgoingMessage> {
        val out = ArrayList<OutgoingMessage>()
        if (senders.isNotEmpty()) {
            connected.clear()
            connected.addAll(senders)
            note("sendersRestored", "count" to senders.size, "theme" to session.client.theme)
            activeSession = session
            setAutoplayModeBySenderCapabilities(aid)
            enforceMutePolicy(aid)
            out.add(navMessage(aid))
            out.add(OutgoingMessage.nowPlaying(aid, null))
        }
        return out
    }

    /** Handles the sender that connected or disconnected, if the status names one; true when it did. */
    private suspend fun applyConnectionEvent(
        payload: JsonObject?,
        senders: List<Sender>,
        session: Session,
        aid: Int,
        out: MutableList<OutgoingMessage>,
    ): Boolean {
        val details: JsonObject? = payload.text("connectionEventDetails")?.let {
            try {
                Json.parseToJsonElement(it) as? JsonObject
            } catch (e: Exception) {
                problem("connectionEventDetails", e)
                null
            }
        }
        var handled = false
        val deviceId = details.text("deviceId")
        if (!deviceId.isNullOrEmpty()) {
            val connecting = senders.find { it.id == deviceId }
            val disconnecting = if (connecting == null) connected.find { it.id == deviceId } else null
            if (connecting != null) {
                out.addAll(handleSenderConnected(connecting, session, aid))
                handled = true
            }
            if (disconnecting != null) {
                val onPurpose = details.text("ui") == "true" || details.text("disconnectBehavior") == DISCONNECTED_TO_PLAY_ON_PHONE
                out.addAll(handleSenderDisconnected(disconnecting, session, !onPurpose, aid))
                handled = true
            }
        }
        return handled
    }

    /**
     * Adaptation 26: the server's list of remote controls is the truth. A sender that is connected here but no
     * longer listed left without telling anybody (force-stopping an app sends no disconnect), so it is dropped as
     * an implicit disconnect and the autoplay support is worked out again from the senders that remain.
     * yt-cast-receiver changes the connected senders only on connection events.
     */
    private suspend fun dropSendersNotListed(listedIds: Set<String>, session: Session, aid: Int) {
        val ghosts = connected.filter { it.id !in listedIds }
        for (ghost in ghosts) {
            note("senderNotListed", "client" to session.client.displayName, "name" to ghost.name)
            handleSenderDisconnected(ghost, session, true, aid)
        }
    }

    private suspend fun handlePlaylistMessage(
        name: String,
        aid: Int,
        payload: JsonObject,
        session: Session,
        client: Client,
    ): List<OutgoingMessage> {
        val out = ArrayList<OutgoingMessage>()
        // Dismiss the autoplay video first when the queue's last video is about to change.
        val payloadLast = payload.text("videoIds")?.split(',')?.last()
        var autoplayDismissed = false
        if (player.queue.videoIds.lastOrNull() != payloadLast) {
            post(session, listOf(OutgoingMessage.autoplayUpNext(aid, null)))
            autoplayDismissed = true
        }
        var before = player.queue.getState()
        if (autoplayDismissed) before = before.copy(autoplay = null)
        val navBefore = player.getNavInfo()
        player.queue.updateByMessage(name, payload, client)
        val after = player.queue.getState()
        val navAfter = player.getNavInfo()

        if (before.autoplay?.id != after.autoplay?.id) out.add(OutgoingMessage.autoplayUpNext(aid, after.autoplay?.id))

        if (name == "setPlaylist" &&
            (before.current?.id != after.current?.id || before.current?.context?.index != after.current?.context?.index)
        ) {
            loads.dropPending()
            if (player.status != PlayerStatus.STOPPED) player.stop(aid)
            val video = after.current
            if (video != null) {
                val position = (jsParseInt(payload.text("currentTime")) ?: 0).toDouble()
                val pick = player.queue.picks
                loads.replacePending { player.play(video, position, aid, pick) }
            }
        } else if (name == "updatePlaylist" && after.current == null) {
            loads.dropPending()
            player.stop(aid)
        } else {
            out.add(OutgoingMessage.nowPlaying(aid, player.getState()))
            if (navBefore.hasNext != navAfter.hasNext || navBefore.hasPrevious != navAfter.hasPrevious) {
                out.add(navMessage(aid, navAfter))
            }
        }
        return out
    }

    /**
     * A command from a phone whose sender was dropped without a goodbye shows that the phone is back on this session, though
     * it sent no remoteConnected. Without the sender, the player state never reaches it and YouTube shows no cast while the
     * speaker plays on. The dropped senders are connected again and told the state.
     */
    private suspend fun reattachLostSenders(session: Session, aid: Int): List<OutgoingMessage> {
        if (connected.isNotEmpty() || implicitlyDisconnected.isEmpty()) return emptyList()
        val out = ArrayList<OutgoingMessage>()
        for (sender in implicitlyDisconnected.toList()) {
            note("senderBack", "client" to session.client.displayName, "name" to sender.name)
            out.addAll(handleSenderConnected(sender, session, aid))
        }
        return out
    }

    private suspend fun handleSenderConnected(sender: Sender, session: Session, aid: Int): List<OutgoingMessage> {
        checkAndSwitchActiveSession(session)
        val out = ArrayList<OutgoingMessage>()
        if (connected.none { it.id == sender.id }) {
            note("senderConnected", "client" to session.client.displayName, "app" to sender.app, "name" to sender.name)
            implicitlyDisconnected.removeAll { it.id == sender.id }
            connected.add(sender)
            watchLostSenders(player.status)
            setAutoplayModeBySenderCapabilities(aid)
            enforceMutePolicy(aid)
            val nav = player.getNavInfo()
            val playerState = player.getState()
            out.add(navMessage(aid, nav))
            out.add(OutgoingMessage.nowPlaying(aid, playerState))
            out.add(OutgoingMessage.onStateChange(aid, playerState))
            safely { onSenderConnect(sender) }
        } else {
            note("senderAlreadyConnected", "client" to session.client.displayName)
        }
        return out
    }

    private suspend fun handleSenderDisconnected(sender: Sender, session: Session, implicit: Boolean, aid: Int): List<OutgoingMessage> {
        if (session !== activeSession) return emptyList()
        val index = connected.indexOfFirst { it.id == sender.id }
        if (index < 0) {
            note("anomaly", "what" to "disconnected sender is not among the connected senders")
            return emptyList()
        }
        connected.removeAt(index)
        note(
            "senderDisconnected", "client" to session.client.displayName, "implicit" to implicit, "name" to sender.name,
            "silentMin" to silentMin(),
        )
        if (implicit && implicitlyDisconnected.none { it.id == sender.id }) implicitlyDisconnected.add(sender)

        if (connected.isEmpty()) {
            session.cancelDeferredSend(VOLUME_SEND_KEY)
            val reset = when (resetPolicy) {
                ResetPlayerOnDisconnectPolicy.ALL_DISCONNECTED -> true
                ResetPlayerOnDisconnectPolicy.ALL_EXPLICITLY_DISCONNECTED -> implicitlyDisconnected.isEmpty()
            }
            note("noSendersLeft", "policy" to resetPolicy.wire, "resetPlayer" to reset)
            if (reset) {
                // reset() also clears the speaker (Player.doClear), even when playback had already stopped.
                loads.dropPending()
                player.reset()
            }
        } else if (player.autoplayMode == AutoplayMode.UNSUPPORTED) {
            setAutoplayModeBySenderCapabilities(aid)
        }
        watchLostSenders(player.status)
        if (connected.isNotEmpty()) enforceMutePolicy(aid)
        safely { onSenderDisconnect(sender, implicit) }
        return emptyList()
    }

    // ---- player state to the sender

    private fun handlePlayerStateEvent(event: PlayerStateEvent) {
        watchLostSenders(event.current.status)
        val session = activeSession ?: return
        if (connected.isEmpty()) {
            note("stateIgnored", "reason" to "no connected sender")
            return
        }
        val current = event.current
        val previous = event.previous
        val aid = event.aid
        var statusChanged = true
        var positionChanged = true
        var volumeChanged = true
        var nowPlayingChanged = true
        var autoplayChanged = true
        if (previous != null) {
            statusChanged = previous.senderCode != current.senderCode
            positionChanged = previous.position != current.position
            volumeChanged = previous.volume != current.volume
            nowPlayingChanged = previous.queue.current?.id != current.queue.current?.id ||
                previous.queue.id != current.queue.id ||
                previous.queue.current?.context?.index != current.queue.current?.context?.index
            autoplayChanged = previous.queue.autoplay?.id != current.queue.autoplay?.id
        }
        val messages = ArrayList<OutgoingMessage>()
        if (statusChanged || positionChanged) messages.add(OutgoingMessage.onStateChange(aid, current))
        if (nowPlayingChanged || (statusChanged && (previous == null || previous.senderCode != PlayerStatus.PLAYING.code))) {
            messages.add(OutgoingMessage.nowPlaying(aid, current))
            messages.add(navMessage(aid))
        }
        if (volumeChanged || event.fromVolumeChange) {
            postVolume(session, aid, current.volume, defer = event.fromVolumeChange && aid != null)
        }
        if (autoplayChanged) messages.add(OutgoingMessage.autoplayUpNext(aid, current.queue.autoplay?.id))
        // Previous/next can change without a now-playing change (the refresh after an autoplay hop): tell the sender.
        if (messages.none { it.name == "onHasPreviousNextChanged" }) {
            val nav = player.getNavInfo()
            val last = lastNav
            if (last == null || last.hasPrevious != nav.hasPrevious || last.hasNext != nav.hasNext) {
                messages.add(navMessage(aid, nav))
            }
        }
        if (messages.isEmpty()) return
        post(session, messages)
    }

    // ---- helpers

    /** The previous/next message for the active session; remembers what was sent in [lastNav]. */
    private fun navMessage(aid: Int?, nav: NavInfo = player.getNavInfo()): OutgoingMessage {
        lastNav = nav
        return OutgoingMessage.onHasPreviousNextChanged(aid, nav)
    }

    /** Reports [volume] to the sender; nothing when it is null (the speaker's volume could not be read). */
    private fun postVolume(session: Session, aid: Int?, volume: Volume?, defer: Boolean = true) {
        if (volume == null) return
        post(
            session,
            listOf(OutgoingMessage.onVolumeChanged(aid, volume)),
            VOLUME_SEND_KEY,
            if (defer) LoungeConstants.VOLUME_DEFER_MS else 0,
        )
    }

    /**
     * Sends without waiting for the lounge. The send is queued before this returns (the coroutine starts undispatched
     * and Session.sendMessage queues before it suspends), so messages leave in the order they were posted.
     */
    private fun post(
        session: Session,
        messages: List<OutgoingMessage>,
        deferKey: String? = null,
        deferMs: Long = LoungeConstants.VOLUME_DEFER_MS,
    ) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                session.sendMessage(messages, deferKey, deferMs)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                problem("send", e)
            }
        }
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            problem("callback", e)
        }
    }

    private fun note(type: String, vararg fields: Pair<String, Any?>) {
        // an event sink must not break the app
        sink.safeEvent("lounge-app", mapOf<String, Any?>("type" to type) + fields)
    }

    private fun problem(where: String, e: Throwable) {
        note(
            "error",
            "where" to where,
            "error" to (e::class.simpleName ?: "Throwable"),
            "message" to Redact.text(e.message ?: "").take(300),
        )
    }
}

/** A non-null string or number value of [key] as text; JavaScript would read `payload.key`. */
private fun JsonObject?.text(key: String): String? =
    (this?.get(key) as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

/** JavaScript `parseInt(text, 10)`: the leading integer of the text, or null (NaN). */
internal fun jsParseInt(text: String?): Int? =
    if (text == null) null else Regex("^\\s*([+-]?\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()

/**
 * The character classes a launch's pairing code uses, never the code itself: `none` for a missing or empty code, else
 * the classes present in the fixed order digit, lower, upper, dash, underscore, other joined with `+`. Only ASCII
 * letters count as lower or upper.
 */
internal fun launchCodeChars(code: String?): String {
    if (code.isNullOrEmpty()) return "none"
    val classes = LinkedHashSet<String>()
    for (c in code) {
        classes.add(
            when (c) {
                in '0'..'9' -> "digit"
                in 'a'..'z' -> "lower"
                in 'A'..'Z' -> "upper"
                '-' -> "dash"
                '_' -> "underscore"
                else -> "other"
            },
        )
    }
    return listOf("digit", "lower", "upper", "dash", "underscore", "other").filter { it in classes }.joinToString("+")
}

/** `application/x-www-form-urlencoded` body to a map; the first value of a repeated key wins. */
private fun parseForm(data: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    if (data.isEmpty()) return out
    for (pair in data.split('&')) {
        if (pair.isEmpty()) continue
        val key = decode(pair.substringBefore('='))
        val value = decode(pair.substringAfter('=', ""))
        if (key !in out) out[key] = value
    }
    return out
}

private fun decode(s: String): String = try {
    URLDecoder.decode(s, "UTF-8")
} catch (_: IllegalArgumentException) {
    s
}
