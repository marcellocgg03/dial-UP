package dev.dialup.app

import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import dev.dialup.app.model.NetworkLossWatcher
import dev.dialup.app.model.WIFI_REBIND_WINDOW_MS
import dev.dialup.app.model.shouldStartService
import dev.dialup.app.model.startWanted
import dev.t2u.upnp.AtomicWriteOptions
import dev.t2u.upnp.writeTextAtomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.net.Inet4Address

/**
 * The bridge's foreground service (type connectedDevice). Holds a MulticastLock for its whole
 * lifetime and a WifiLock and a timed partial WakeLock while casting ([LockPolicy]), writes a heartbeat every 30 s and a
 * state.json snapshot that `tools/spike.sh dump-state` reads. The event log goes to the app external files dir
 * (`files/logs/`, `tools/pull-logs.sh`); state.json stays in the internal evidence dir.
 *
 * Sticky on purpose: a system kill shows as an exit-info entry followed by
 * `service-start reason=sticky`. The notification Stop action and a denied start return
 * START_NOT_STICKY, so they are not restarted; Stop also persists the switch off. A denied start
 * (no battery exemption, or the switch off) shows as `service-gate denied` and nothing else: no lock, no feature, no socket.
 * The work starts from the first onStartCommand, which knows the start reason ([startReasonOf]).
 */
class BridgeService : Service(), SpikeHost {
    override lateinit var scope: CoroutineScope
        private set
    override lateinit var evidence: EvidenceLog
        private set
    override lateinit var evidenceDir: File
        private set
    override lateinit var spikeDir: File
        private set

    override val context: Context get() = applicationContext

    /** Features started in bootstrap, after the battery gate; read by CommandReceiver to route commands. */
    @Volatile
    var features: List<SpikeFeature> = emptyList()
        private set

    private lateinit var mcastLock: WifiManager.MulticastLock
    private lateinit var wifiLock: WifiManager.WifiLock
    private lateinit var wakeLock: PowerManager.WakeLock
    private var wifiLockMode = ""

    /** The three locks behind one monitor; null until [acquireLocks] has created them (a denied or failed start never does). */
    @Volatile
    private var heldLocks: HeldLocks? = null
    private val playLocks = LockPolicy(clock = SystemClock::elapsedRealtime)
    private val startedAtMs = SystemClock.elapsedRealtime()
    private var bootstrapped = false
    private var startForegroundFailed = false
    private var logDirFact: File? = null

    /** The cast count last seen by [castCountLoop]; the heartbeat carries it so a sleep window shows whether casting was on. */
    @Volatile
    private var casting = 0
    private val notifier = CastNotifier(this) { kind, fields -> evidence.event(kind, fields) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createScope()
        // Channel first, startForeground before anything slow. A refusal is logged
        // and stops the service instead of crashing it.
        val foregroundError = startForegroundCapturingFailure()
        openEvidence()
        scope.launch { removeLegacyLogs() }
        if (foregroundError != null) reportForegroundFailure(foregroundError)
    }

    /**
     * An exception nobody handles on this scope would end the process; log it instead. The scope
     * exists before the evidence log does, so a failure in that window goes to logcat.
     */
    private fun createScope() {
        scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + loggingExceptionHandler { where, t ->
                if (::evidence.isInitialized) {
                    evidence.event("feature-error", featureErrorFields(where, t))
                } else {
                    android.util.Log.e("t2u", "$where: ${t.javaClass.name}: ${t.message}")
                }
            },
        )
    }

    /** The channel and the first foreground start; the refusal, if any, is returned for [reportForegroundFailure]. */
    private fun startForegroundCapturingFailure(): Throwable? =
        try {
            notifier.startForeground()
            null
        } catch (t: Throwable) {
            t
        }

    /** The evidence directories, the shared event log and its level from config.json. */
    private fun openEvidence() {
        evidenceDir = File(filesDir, "evidence").also { it.mkdirs() }
        spikeDir = File(filesDir, "spike").also { it.mkdirs() }
        // The rotating event log is app-private (filesDir/evidence), one shared writer for the process.
        val logDir = eventLogDir(filesDir)
        logDir.mkdirs()
        evidence = EvidenceLog.shared(logDir)
        // The level from config.json applies from the first event (loadAppConfig never throws, reads at most 64 KiB).
        evidence.setLevel(logLevelOf(loadAppConfig(filesDir).config.logLevel))
        logDirFact = logDir
    }

    private fun reportForegroundFailure(error: Throwable) {
        startForegroundFailed = true
        evidence.event("feature-error", featureErrorFields("startForeground", error))
        stopSelf()
    }

    /**
     * Earlier builds wrote the event log to the shared external files directory (logs/, readable by other apps on Android 8
     * to 10). Removes those files and the directory once per start; best effort, every failure is swallowed.
     */
    private fun removeLegacyLogs() {
        try {
            val dir = File(getExternalFilesDir(null) ?: return, "logs")
            if (!dir.isDirectory) return
            var removed = 0
            dir.listFiles()?.forEach { f ->
                if ((f.name.startsWith("spike-events.jsonl") || f.name.startsWith("dialup-events.jsonl")) && f.delete()) removed++
            }
            dir.delete() // only succeeds when empty
            if (removed > 0) evidence.event("legacy-log-removed", mapOf("count" to removed))
        } catch (t: Throwable) {
            Failures.report("legacy-log-cleanup", t)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (startForegroundFailed) return START_NOT_STICKY
        if (intent?.action == ACTION_STOP) {
            evidence.event("cmd", mapOf("name" to "stop", "source" to "notification"))
            // the author's own Stop: persist off so no start path (reboot, reopen, sticky) turns the bridge back on. The persist, the
            // settings event, the disarm and this service's stop run as one task on the settings writer, which outlives the service
            // scope that onDestroy cancels: the write is not lost and the service stops only after it.
            BridgeControl.setEnabled(this, false, "notification", alsoStop = this)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_DISCONNECT) {
            evidence.event("cmd", mapOf("name" to "disconnect", "source" to "notification"))
            ServiceHub.cast.value?.disconnectCasts()
        }
        if (!bootstrapped) {
            bootstrapped = true
            val reason = startReasonOf(intent == null, intent?.getStringExtra(EXTRA_START_REASON))
            if (!bootstrap(reason)) return START_NOT_STICKY
        }
        return START_STICKY
    }

    /**
     * Everything slow, behind the battery gate (the same gate for open, boot and sticky
     * starts). Returns false when the gate is shut; the service has then asked to stop and holds no lock.
     */
    private fun bootstrap(reason: StartReason): Boolean {
        val exempt = BatteryGate.isOpen(this)
        // The author's switch, persisted; a sticky restart after it went off is denied below
        val enabled = AppSettings.of(this).data.value.bridgeEnabled
        // the switch stays on during a restart or update; the maintenance marker holds the bridge off meanwhile
        val maintenance = MaintenanceMarker.isActive(this)
        if (MaintenanceMarker.takeInterrupted(this)) evidence.event("maintenance-interrupted")
        evidence.event(
            "service-start",
            mapOf(
                "pid" to android.os.Process.myPid(),
                "sdk" to Build.VERSION.SDK_INT,
                "version" to BuildConfigFacts.versionName(this),
                "reason" to reason.wire,
                "exempt" to exempt,
                "enabled" to enabled,
                "maintenance" to maintenance,
            ),
        )
        logDirFact?.let { logDir -> evidence.event("logdir", mapOf("where" to "internal", "path" to logDir.absolutePath)) }
        if (!shouldStartService(startWanted(enabled, maintenance), exempt, running = false)) {
            evidence.event(
                "service-gate",
                mapOf("denied" to true, "reason" to reason.wire, "exempt" to exempt, "enabled" to enabled, "maintenance" to maintenance),
            )
            stopSelf()
            return false
        }
        // The armed flag is a SharedPreferences read: in a fresh process (boot, sticky restart) the first one waits for the file, so
        // it must not run on the main thread. ATOMIC: a stop right after the start cannot cancel it before it has run.
        scope.launch(start = CoroutineStart.ATOMIC) { NetworkResume.disarm(this@BridgeService) }
        acquireLocks()
        // published only now: currentState() and heartbeatFields() read the lateinit locks that acquireLocks() sets
        ServiceHub.service = this
        logExitInfo()
        startFeatures()
        scope.launch { castCountLoop() }
        scope.launch { networkLossLoop() }
        scope.launch { heartbeatLoop() }
        return true
    }

    /**
     * Returns without waiting for the bridge shutdown: [CastFeature.stop] hands it to [BridgeLifecycle.scope] (off the main
     * thread, outliving this service) and every start path waits on [BridgeLifecycle.awaitIdle], so clearing
     * [ServiceHub.service] early is safe.
     */
    override fun onDestroy() {
        evidence.event("service-stop")
        notifier.cancel()
        ServiceHub.cast.value = null
        stopFeatures()
        // the scope goes first: a heartbeat or cast-count tick must not re-acquire a lock the release has just dropped
        scope.cancel()
        releaseLocks()
        ServiceHub.service = null
        evidence.flush()
        super.onDestroy()
    }

    // ----- features ------------------------------------------------------------------------------

    private fun startFeatures() {
        val all = SpikeFeatures.all()
        features = all
        for (feature in all) {
            try {
                feature.start(this)
            } catch (t: Throwable) {
                // a failing feature must not stop the others or the service
                evidence.event("feature-error", featureErrorFields("${feature.name}:start", t))
            }
        }
        ServiceHub.cast.value = all.filterIsInstance<CastFeature>().firstOrNull()
    }

    private fun stopFeatures() {
        for (feature in features.asReversed()) {
            try {
                feature.stop()
            } catch (t: Throwable) {
                evidence.event("feature-error", featureErrorFields("${feature.name}:stop", t))
            }
        }
    }

    /** Blocking; throws IllegalStateException on the main thread (see [NativePayloads.ensure]). */
    override fun payloads(): NativePayloads.Paths = NativePayloads.ensure(applicationContext, evidence)

    // ----- locks ---------------------------------------------------------------------------------

    /**
     * Creates the three locks and acquires only the multicast lock: the Wi-Fi and wake locks
     * follow the cast count through [applyPlayLocks].
     */
    // WifiManager.WIFI_MODE_FULL_HIGH_PERF is deprecated from API 29 but is the only high-performance Wi-Fi lock mode on
    // API 26-28 (minSdk 26); the replacement, WIFI_MODE_FULL_LOW_LATENCY, exists from API 29 and is used there.
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        val power = getSystemService(PowerManager::class.java)

        mcastLock = wifi.createMulticastLock("t2u:mcast").apply { setReferenceCounted(false) }
        val (mode, modeName) =
            if (Build.VERSION.SDK_INT >= 29) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY to "FULL_LOW_LATENCY"
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF to "FULL_HIGH_PERF"
            }
        wifiLockMode = modeName
        wifiLock = wifi.createWifiLock(mode, "t2u:wifi").apply { setReferenceCounted(false) }
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "t2u:cpu").apply { setReferenceCounted(false) }

        mcastLock.acquire()
        evidence.event("lock", mapOf("name" to "t2u:mcast", "mode" to "multicast", "isHeld" to mcastLock.isHeld, "reason" to "service"))
        heldLocks =
            HeldLocks(
                mcast = object : HeldLock {
                    override val name = "t2u:mcast"
                    override val mode = "multicast"
                    override val isHeld get() = mcastLock.isHeld

                    override fun acquire() = mcastLock.acquire()

                    override fun release() = mcastLock.release()
                },
                wifi = object : HeldLock {
                    override val name = "t2u:wifi"
                    override val mode = modeName
                    override val isHeld get() = wifiLock.isHeld

                    override fun acquire() = wifiLock.acquire()

                    override fun release() = wifiLock.release()
                },
                wake = object : HeldLock {
                    override val name = "t2u:cpu"
                    override val mode = "PARTIAL_WAKE_LOCK"
                    override val isHeld get() = wakeLock.isHeld

                    override fun acquire() = wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)

                    override fun release() = wakeLock.release()
                },
            ) { kind, fields -> evidence.event(kind, fields) }
    }

    /**
     * Holds the Wi-Fi lock and the partial wake lock while [hold] (a speaker is casting or the 60 s
     * grace is running) and releases both otherwise. The wake lock always carries
     * [WAKE_LOCK_TIMEOUT_MS] and is re-armed on every call while held (reference counting is off), so
     * a stuck loop cannot keep the CPU awake for ever. Only transitions are logged.
     */
    private fun applyPlayLocks(hold: Boolean, reason: String) {
        // null: a denied or failed start never created the locks
        heldLocks?.apply(hold, reason)
    }

    /** Releases every lock and keeps them released: a later [applyPlayLocks] acquires nothing. Call after the scope is cancelled. */
    private fun releaseLocks() {
        heldLocks?.releaseAll()
    }

    // ----- wifi helpers --------------------------------------------------------------------------

    private fun wifiLinkProperties(): Pair<Inet4Address?, String?> = bindableLink(this)

    override fun wifiIpv4(): Inet4Address? = wifiLinkProperties().first

    override fun wifiInterfaceName(): String? = wifiLinkProperties().second

    // ----- heartbeat and state -------------------------------------------------------------------

    private suspend fun heartbeatLoop() {
        while (scope.isActive) {
            try {
                applyPlayLocks(playLocks.shouldHold(), "tick")
                val link = wifiLinkProperties() // one lookup per tick
                val state = currentState(link)
                evidence.event("heartbeat", heartbeatFields(link))
                writeStateFile(state)
            } catch (t: Throwable) {
                evidence.event("feature-error", featureErrorFields("heartbeat", t))
            }
            delay(HEARTBEAT_MS)
        }
    }

    private fun heartbeatFields(link: Pair<Inet4Address?, String?>): Map<String, Any?> {
        val power = getSystemService(PowerManager::class.java)
        return mapOf(
            "mcast" to mcastLock.isHeld,
            "wifi" to wifiLock.isHeld,
            "wake" to wakeLock.isHeld,
            "wifiIp" to link.first?.hostAddress,
            "iface" to link.second,
            "idle" to power.isDeviceIdleMode,
            "interactive" to power.isInteractive,
            "ignoringBatteryOpt" to power.isIgnoringBatteryOptimizations(packageName),
            "uptimeMs" to (SystemClock.elapsedRealtime() - startedAtMs),
            // absolute clocks: elapsedRealtime counts deep sleep, uptimeMillis does not, so the
            // difference between two heartbeats shows how long the CPU slept
            "elapsedRealtimeMs" to SystemClock.elapsedRealtime(),
            "uptimeMillis" to SystemClock.uptimeMillis(),
            "standbyBucket" to standbyBucket(),
            "casting" to casting,
        ) + memoryHeartbeatFields() + processStateHeartbeatFields(power) + cpuHeartbeatFields()
    }

    /** How the system ranks this process, and the phone's power-saver and charge state; empty when they cannot be read. */
    private fun processStateHeartbeatFields(power: PowerManager): Map<String, Any?> = try {
        val me = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(me)
        val battery = getSystemService(android.os.BatteryManager::class.java)
        processStateFields(
            importance = me.importance,
            powerSave = power.isPowerSaveMode,
            charging = battery?.isCharging,
            batteryPct = battery?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY),
        )
    } catch (_: Throwable) {
        emptyMap()
    }

    private val cpuSampler = CpuSampler(runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(0L))

    private fun cpuHeartbeatFields(): Map<String, Any?> = cpuSampler.sample(Process.getElapsedCpuTime(), readThreadTicks())

    /** What the phone has left and what this process holds; empty when the numbers cannot be read. */
    private fun memoryHeartbeatFields(): Map<String, Any?> = try {
        val info = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        val rt = Runtime.getRuntime()
        memoryFields(
            availBytes = info.availMem,
            totalBytes = info.totalMem,
            thresholdBytes = info.threshold,
            lowMemory = info.lowMemory,
            javaUsedBytes = rt.totalMemory() - rt.freeMemory(),
            javaMaxBytes = rt.maxMemory(),
            nativeBytes = android.os.Debug.getNativeHeapAllocatedSize(),
            pssKb = android.os.Debug.getPss(),
        )
    } catch (_: Throwable) {
        emptyMap()
    }

    /** The system asks the app to give memory back; the level and what the process holds go to the log. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::evidence.isInitialized) {
            evidence.event("trim-memory", mapOf("level" to level, "name" to trimLevelName(level)) + memoryHeartbeatFields())
        }
    }

    /** The app's own standby bucket (API 28+, no permission needed for one's own package), else null. */
    private fun standbyBucket(): Int? {
        if (Build.VERSION.SDK_INT < 28) return null
        return try {
            getSystemService(android.app.usage.UsageStatsManager::class.java)?.appStandbyBucket
        } catch (_: Throwable) {
            null
        }
    }

    /** Live state snapshot; also the content of evidence/state.json and the dump-state reply. */
    fun currentState(link: Pair<Inet4Address?, String?> = wifiLinkProperties()): JsonObject {
        val power = getSystemService(PowerManager::class.java)
        val ip = link.first?.hostAddress
        val iface = link.second
        return buildJsonObject {
            put("mcast", mcastLock.isHeld)
            put("wifi", wifiLock.isHeld)
            put("wake", wakeLock.isHeld)
            put("wifiLockMode", wifiLockMode)
            put("ip", ip?.let { JsonPrimitive(it) } ?: JsonPrimitive(null as String?))
            put("iface", iface?.let { JsonPrimitive(it) } ?: JsonPrimitive(null as String?))
            put("idle", power.isDeviceIdleMode)
            put("interactive", power.isInteractive)
            put("ignoringBatteryOpt", power.isIgnoringBatteryOptimizations(packageName))
            put("uptimeMs", SystemClock.elapsedRealtime() - startedAtMs)
            put("pid", android.os.Process.myPid())
            for (feature in features) {
                val featureState = try {
                    feature.state()
                } catch (t: Throwable) {
                    buildJsonObject { put("error", "${t.javaClass.name}: ${t.message}") }
                }
                put(feature.name, featureState)
            }
        }
    }

    private fun writeStateFile(state: JsonObject) {
        // temp file then atomic replace, so a reader never sees a half-written state.json; a failure is thrown to the
        // heartbeat loop, which logs it as a feature-error
        writeTextAtomic(File(evidenceDir, "state.json"), state.toString(), AtomicWriteOptions.APP)
    }

    // ----- exit info and notification ------------------------------------------------------------

    private fun logExitInfo() {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val am = getSystemService(ActivityManager::class.java)
            for (info in am.getHistoricalProcessExitReasons(packageName, 0, 5)) {
                evidence.event(
                    "exit-info",
                    exitInfoFields(info.reason, info.status, info.timestamp, info.description, info.importance, info.pss, info.rss),
                )
            }
        } catch (t: Throwable) {
            evidence.event("feature-error", featureErrorFields("exit-info", t))
        }
    }

    /**
     * The Wi-Fi-loss decision. A short drop keeps the bridge available for in-place rebind and playback resync.
     * A continuous outage beyond [WIFI_REBIND_WINDOW_MS] stops the bridge/service without sending Stop or Clear to
     * speakers; [NetworkResume] starts it again when Wi-Fi returns.
     */
    private suspend fun networkLossLoop() {
        val sources = features.filterIsInstance<NetworkStateSource>()
        if (sources.isEmpty()) return
        val present: Flow<Boolean> = combine(sources.map { it.wifiPresent }) { all -> all.all { it } }
        val castingNow: Flow<Int> = sumNetworkLossCastCounts(features.filterIsInstance<CastCountSource>()).map { it.casting }
        NetworkLossWatcher(present, castingNow, SystemClock::elapsedRealtime) { action, downMs ->
            if (!AppSettings.of(this).data.value.bridgeEnabled) {
                evidence.event("net-pause", mapOf("skipped" to "switch-off"))
                return@NetworkLossWatcher
            }
            evidence.event(
                "net-pause",
                mapOf("action" to action.wire, "downMs" to downMs, "windowMs" to WIFI_REBIND_WINDOW_MS, "casting" to casting),
            )
            features.filterIsInstance<CastFeature>().firstOrNull()?.onNetworkLossExpired()
            NetworkResume.arm(this)
            stopSelf()
        }.run()
    }

    /**
     * The count is derived from feature state (every [CastCountSource] feature), never from events.
     * The notification is re-posted only when its text differs from the last one posted.
     */
    private suspend fun castCountLoop() {
        val sources = features.filterIsInstance<NetworkStateSource>()
        val noNetwork: Flow<Boolean> =
            if (sources.isEmpty()) {
                flowOf(false)
            } else {
                combine(sources.map { it.networkUp }) { ups -> ups.all { it } }
                    .combine(combine(sources.map { it.wifiPresent }) { present -> present.all { it } }) { up, present -> !up || !present }
                    .distinctUntilChanged()
            }
        var lastCount: CastCount? = null
        combine(sumCastCounts(features.filterIsInstance<CastCountSource>()), noNetwork) { count, unavailable ->
            count to unavailable
        }.collect { (count, unavailable) ->
            if (count != lastCount) {
                lastCount = count
                casting = count.casting
                applyPlayLocks(playLocks.onCasting(count.casting), "casting")
                evidence.event("cast-count", mapOf("casting" to count.casting, "total" to count.total))
            }
            notifier.update(count, wifiAvailable = !unavailable)
        }
    }

    companion object {
        const val ACTION_STOP = "dev.dialup.STOP"
        const val ACTION_DISCONNECT = "dev.dialup.DISCONNECT"
        const val HEARTBEAT_MS = 30_000L
    }
}
