// DIAL receiver HTTP routes ported from peer-dial (@patrickkfkan/peer-dial, a fork of the original).
// Copyright (c) 2015 Louay Bassbouss, Fraunhofer FOKUS, All rights reserved.
// peer-dial is licensed under the GNU Lesser General Public License, version 3.0 or later;
// fork by Patrick Kan; ported to Kotlin for Tube2U[PnP] and conveyed under GPL-3.0-only.
package dev.t2u.dial

import dev.t2u.upnp.parseIpv4Literal
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.httpMethod
import io.ktor.server.request.httpVersion
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.io.readByteArray
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

data class DialConfig(
    val friendlyName: String,
    val uuid: String,
    val bindHost: String,
    val port: Int,
    val manufacturer: String = "Tube2U[PnP]",
    val modelName: String = "UPnP Renderer",
    val prefix: String = "/ytcr",
    val appState: String = "running",
    /** Persisted pid for the run link and the launch LOCATION; null means a random pid per server. */
    val pid: String? = null,
    /** Decides per request, from the remote address string, whether a call is served. */
    val accessPolicy: (String) -> Boolean = { true },
    /**
     * Told the address of every caller before the access decision, so the owner can tell who has been talking to this receiver
     * lately. Must not throw; a throw is dropped.
     */
    val onCaller: (String) -> Unit = {},
)

/**
 * One handled HTTP call, reported after the response was produced (404s included). [uri] and [body] are already redacted (a
 * pairing code is replaced by `<redacted len N>`): log them as they are, never redact them again.
 */
data class DialRequest(
    val method: String,
    val uri: String,
    val httpVersion: String,
    val remoteHost: String,
    val remotePort: Int,
    val status: Int,
    val headers: Map<String, String>,
    val body: String?,
)

/**
 * The host written into every URL the DIAL server returns: the address the connection arrived on ([localAddress]), else the
 * configured [bindHost], else 127.0.0.1. Only an IP literal that is not a wildcard (0.0.0.0, ::) qualifies; a name never does,
 * and no lookup is made. An IPv6 address is written in brackets without its zone.
 */
internal fun dialUrlHost(localAddress: String, bindHost: String): String =
    usableUrlHost(localAddress) ?: usableUrlHost(bindHost) ?: "127.0.0.1"

private fun usableUrlHost(raw: String): String? {
    var text = raw.trim()
    if (text.startsWith("[") && text.endsWith("]")) text = text.substring(1, text.length - 1)
    val zone = text.indexOf('%')
    if (zone >= 0) text = text.substring(0, zone)
    if (text.isEmpty()) return null
    val address: InetAddress = if (text.contains(':')) {
        // a name cannot contain ':', so getByName treats this as a literal and does no lookup
        try {
            InetAddress.getByName(text)
        } catch (_: Exception) {
            return null
        }
    } else {
        parseIpv4Literal(text) ?: return null
    }
    if (address.isAnyLocalAddress) return null
    return if (address is Inet4Address) address.hostAddress else "[$text]"
}

/**
 * DIAL receiver HTTP side, a port of the peer-dial routes under [DialConfig.prefix]. One Ktor CIO
 * server per instance. Application-URL, URLBase and LOCATION carry the address the connection
 * arrived on (the server binds the Wi-Fi address in production, loopback in tests); the Host header is never used, where
 * peer-dial builds them from req.hostname. Content-Length is never set by hand.
 */
class DialServer(
    private val config: DialConfig,
    private val onRequest: (DialRequest) -> Unit,
    /**
     * Called for POST /apps/YouTube with the app name and the capped body (pairing code included).
     * The returned pid becomes the LOCATION; null or empty sends no LOCATION; an exception answers 503.
     * Null (the original behaviour) answers with the server's own pid.
     */
    private val onLaunch: (suspend (appName: String, body: String) -> String?)?,
) {
    /** Without a launch callback; keeps `DialServer(config) { request -> ... }` working. */
    constructor(config: DialConfig, onRequest: (DialRequest) -> Unit) : this(config, onRequest, null)

    @Volatile private var server: EmbeddedServer<*, *>? = null

    /** The first failure the engine reported on its coroutine context; reset by each [startSuspending]. */
    private val asyncFailure = AtomicReference<Throwable?>(null)

    /**
     * The engine's exception handler: a safety net for the race between the pre-bind check and the real bind, and for
     * an accept job that dies after the start. The failure is recorded, never thrown on a thread.
     */
    internal val failureHandler = CoroutineExceptionHandler { _, e -> asyncFailure.compareAndSet(null, e) }

    /** How [startSuspending] reads the bound port once the engine is started; a seam so a test can hold the start there. */
    internal var resolveBoundPort: suspend (EmbeddedServer<*, *>) -> Int = { it.engine.resolvedConnectors().first().port }

    /** How [stop] stops the engine; a seam so a test can make Ktor's stop throw. */
    internal var engineStop: (EmbeddedServer<*, *>) -> Unit = { it.stop(200, 1000) }

    /**
     * A failure the engine reported after [startSuspending] returned (its accept job died). The server may still look
     * bound but no longer accepts; the owner should rebuild it. Null while the engine is healthy; a new
     * [startSuspending] clears it.
     */
    fun failure(): Throwable? = asyncFailure.get()

    /** The friendlyName the device description carries; starts as [DialConfig.friendlyName] and changes with [rename]. */
    @Volatile private var friendlyName: String = config.friendlyName

    /**
     * GUI rename (261101-dcg): the next device-desc.xml answer carries [name] as its friendlyName, XML-escaped by [DialXml].
     * The caller validates the text (length, no control characters).
     */
    fun rename(name: String) {
        friendlyName = name
    }

    @Volatile private var boundPort: Int = config.port

    /** Pid handed out in the run link and in the POST LOCATION header; fixed for this server's lifetime. */
    private val pid: String = config.pid ?: UUID.randomUUID().toString()

    /**
     * Binds and starts the engine. A port another listener still holds (the old bridge during a restart)
     * throws [BindException] to the caller and leaves this instance startable again; Ktor's accept job
     * must never throw it on a thread whose uncaught handler ends the process.
     */
    suspend fun startSuspending() {
        check(server == null) { "already started" }
        // Pre-bind check: Ktor CIO binds inside its accept job, where a failure is uncaught. reuseAddress
        // keeps TIME_WAIT from failing it, as for the real bind below.
        if (config.port != 0) requireBindable(config.bindHost, config.port)
        // A fresh start forgets an old failure; the race between the check and the bind is recorded by failureHandler.
        asyncFailure.set(null)
        // reuseAddress: a restart (variant change, Wi-Fi rebind) must not hit EADDRINUSE from TIME_WAIT
        val s = embeddedServer(CIO, serverConfig {
            parentCoroutineContext = SupervisorJob() + failureHandler
            module { configure(this) }
        }) {
            reuseAddress = true
            connectors.add(
                EngineConnectorBuilder().apply {
                    host = config.bindHost
                    port = config.port
                },
            )
        }
        try {
            s.start(wait = false)
            boundPort = resolveBoundPort(s)
        } catch (e: Throwable) {
            runCatching { s.stop(0, 0) }
            // A cancelled start is not a bind failure: the engine is stopped above, the cancellation goes on as is. A failed
            // bind also arrives as a CancellationException (the engine's own job was cancelled), so the caller's own state
            // decides.
            if (e is CancellationException) currentCoroutineContext().ensureActive()
            val cause = asyncFailure.get() ?: e
            throw cause as? BindException
                ?: BindException("DIAL server cannot bind ${config.bindHost}:${config.port}: ${cause.message}").also { it.initCause(cause) }
        }
        server = s
    }

    /**
     * Blocking form of [startSuspending], for tests and callers that are not in a coroutine. Production calls
     * [startSuspending]: a blocking start inside a coroutine would hold its dispatcher thread through the bind.
     */
    fun start() {
        runBlocking { startSuspending() }
    }

    private fun requireBindable(host: String, port: Int) {
        ServerSocket().use { probe ->
            probe.reuseAddress = true
            try {
                probe.bind(InetSocketAddress(host, port))
            } catch (e: BindException) {
                throw BindException("DIAL port $host:$port is busy: ${e.message}").also { it.initCause(e) }
            }
        }
    }

    /**
     * Stops the engine and forgets it even when Ktor's stop throws, so the same instance can start again and no
     * caller keeps a reference to a dead engine. The exception still reaches the caller.
     */
    fun stop() {
        val s = server
        try {
            if (s != null) engineStop(s)
        } finally {
            server = null
        }
    }

    fun resolvedPort(): Int = boundPort

    /** Installs the routes into [app]; used by [start] and by testApplication tests. */
    fun configure(app: Application) {
        val prefix = config.prefix
        val state = config.appState

        app.intercept(ApplicationCallPipeline.Monitoring) {
            try {
                proceed()
            } finally {
                report(call)
            }
        }

        // Plugins runs before routing: a refused call never reads its body and never reaches onLaunch.
        app.intercept(ApplicationCallPipeline.Plugins) {
            try {
                config.onCaller(call.request.local.remoteAddress)
            } catch (_: Exception) {
                // a note about the caller never changes the answer
            }
            if (!config.accessPolicy(call.request.local.remoteAddress) || !originAllowed(call.request.headers[HttpHeaders.Origin])) {
                sendStatus(call, HttpStatusCode.Forbidden)
                finish()
            }
        }

        app.routing {
            route(prefix) {
                get("/ssdp/device-desc.xml") {
                    val base = baseUrl(call)
                    val xml = DialXml.deviceDesc(base, friendlyName, config.manufacturer, config.modelName, config.uuid)
                    call.response.header("Application-URL", "$base/apps")
                    call.respondText(xml, XML_UTF8)
                }
                get("/ssdp/notfound") { sendStatus(call, HttpStatusCode.NotFound) }

                route("/apps") {
                    get { call.respond(HttpStatusCode.NoContent) }
                    get("/{appName}") {
                        val name = call.parameters["appName"]
                        if (name != APP) {
                            sendStatus(call, HttpStatusCode.NotFound)
                            return@get
                        }
                        val xml = DialXml.appDesc(name, state, allowStop = false, runHref = if (state == "running") pid else null)
                        call.respondText(xml, XML_UTF8)
                    }
                    post("/{appName}") {
                        val name = call.parameters["appName"]
                        if (name != APP) {
                            sendStatus(call, HttpStatusCode.NotFound)
                            return@post
                        }
                        val body = readBodyCapped(call)
                        if (body == null) {
                            sendStatus(call, HttpStatusCode.PayloadTooLarge)
                            return@post
                        }
                        // the pairing code must never reach the request report
                        redactLaunchBody(body)?.let { call.attributes.put(BODY_KEY, it) }
                        val launch = onLaunch
                        val locationPid: String? = if (launch == null) {
                            pid
                        } else {
                            try {
                                launch(name, body)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                sendStatus(call, HttpStatusCode.ServiceUnavailable)
                                return@post
                            }
                        }
                        if (!locationPid.isNullOrEmpty()) call.response.header("LOCATION", "${baseUrl(call)}/apps/$APP/$locationPid")
                        sendStatus(call, if (state == "stopped") HttpStatusCode.Created else HttpStatusCode.OK)
                    }
                    post("/{appName}/dial_data") {
                        val name = call.parameters["appName"]
                        if (name != APP) {
                            sendStatus(call, HttpStatusCode.NotFound)
                            return@post
                        }
                        val body = readBodyCapped(call)
                        if (body == null) {
                            sendStatus(call, HttpStatusCode.PayloadTooLarge)
                            return@post
                        }
                        redactLaunchBody(body)?.let { call.attributes.put(BODY_KEY, it) }
                        sendStatus(call, HttpStatusCode.NotImplemented)
                    }
                    delete("/{appName}/{pid}") {
                        val name = call.parameters["appName"]
                        // allowStop is false, so a known app answers 405 (peer-dial)
                        sendStatus(call, if (name == APP) HttpStatusCode.MethodNotAllowed else HttpStatusCode.NotFound)
                    }
                }
            }
        }
    }

    /** DIAL asks a receiver to refuse browsers: a request with an Origin is served only for an app origin (`package:...`). */
    private fun originAllowed(origin: String?): Boolean = origin == null || origin.startsWith("package:")

    private fun baseUrl(call: ApplicationCall): String = "http://${dialUrlHost(call.request.local.localAddress, config.bindHost)}:$boundPort${config.prefix}"

    /** peer-dial's rsp.sendStatus: the status description as a text/plain body. */
    private suspend fun sendStatus(call: ApplicationCall, status: HttpStatusCode) {
        call.respondText(status.description, ContentType.Text.Plain, status)
    }

    /**
     * Reads the POST body with a [MAX_BODY] cap (peer-dial maxContentLength). Returns null when the
     * declared Content-Length or the bytes actually arriving exceed the cap, without reading further.
     */
    private suspend fun readBodyCapped(call: ApplicationCall): String? {
        val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && declared > MAX_BODY) return null
        val bytes = call.receiveChannel().readBuffer((MAX_BODY + 1).toLong()).readByteArray()
        if (bytes.size > MAX_BODY) return null
        return String(bytes, Charsets.UTF_8)
    }

    private fun report(call: ApplicationCall) {
        try {
            val req = call.request
            val headers = LinkedHashMap<String, String>()
            for (name in LOGGED_HEADERS) req.headers[name]?.let { headers[name] = it }
            val origin = req.local
            onRequest(
                DialRequest(
                    method = req.httpMethod.value,
                    uri = redactLaunchUri(req.uri),
                    httpVersion = req.httpVersion,
                    remoteHost = origin.remoteAddress,
                    remotePort = origin.remotePort,
                    status = call.response.status()?.value ?: 0,
                    headers = headers,
                    body = call.attributes.getOrNull(BODY_KEY),
                ),
            )
        } catch (_: Throwable) {
            // reporting must never break request handling
        }
    }

    companion object {
        const val MAX_BODY = 4096
        private const val APP = "YouTube"
        private val XML_UTF8 = ContentType.parse("application/xml; charset=utf-8")
        private val BODY_KEY = AttributeKey<String>("dial-body")
        private val LOGGED_HEADERS = listOf(
            HttpHeaders.UserAgent,
            HttpHeaders.Host,
            HttpHeaders.Origin,
            HttpHeaders.ContentType,
            HttpHeaders.ContentLength,
        )
    }
}
