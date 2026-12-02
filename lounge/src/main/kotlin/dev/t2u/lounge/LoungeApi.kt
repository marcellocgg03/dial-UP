package dev.t2u.lounge

// The lounge API calls of one session: generate_screen_id, get_lounge_token_batch, the bind init POST, register_pairing_code
// and get_pairing_code (PairingCodeRequestService.js). Split out of Session.kt; Session keeps the lifecycle.

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.io.IOException

internal class LoungeToken(val token: String, val refreshIntervalMs: Long?)

internal class LoungeApi(
    private val loungeHttp: LoungeHttp,
    private val endpoints: LoungeEndpoints,
    private val bind: BindParams,
    private val log: LoungeLog,
    private val screenName: String,
) {
    suspend fun generateScreenId(): String {
        val id = loungeHttp.fetchText(loungeRequest(endpoints.generateScreenId).build()).trim()
        if (id.isEmpty()) throw IOException("generate_screen_id returned an empty body")
        return id
    }

    suspend fun getLoungeToken(screenId: String?): LoungeToken {
        val id = checkNotNull(screenId) { "getLoungeToken called before a screen id exists" }
        val text = loungeHttp.fetchText(loungeHttp.postForm(endpoints.getLoungeTokenBatch, listOf("screen_ids" to id)))
        val screen = try {
            checkNotNull(Json.parseToJsonElement(text).jsonObject["screens"]) { "no screens key" }.jsonArray[0].jsonObject
        } catch (e: Exception) {
            throw IOException("lounge token data error")
        }
        val token = (screen["loungeToken"] as? JsonPrimitive)?.contentOrNull
        if (token.isNullOrEmpty()) throw IOException("lounge token data error")
        val interval = (screen["refreshIntervalInMillis"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
        return LoungeToken(token, interval)
    }

    suspend fun getInitSessionMessages(): List<IncomingMessage> {
        val url = endpoints.bind + "?" + bind.toQueryString(BindType.INIT_SESSION)
        val text = loungeHttp.fetchText(loungeHttp.postForm(url, listOf("count" to "0")))
        val messages = ArrayList<IncomingMessage>()
        lateinit var decoder: ChunkDecoder
        decoder = ChunkDecoder(
            onPayload = {
                log.raw(it)
                messages.addAll(decoder.parseMessages(it))
            },
            onGarbage = { log.problem("decode", it) },
        )
        decoder.feed(text)
        log.rx(messages)
        return messages
    }

    /** Registers a TV pairing code with the screen [screenId] (Session.js registerPairingCode). Never logs the code. */
    suspend fun registerPairingCode(screenId: String?, code: String) {
        val screen = screenId ?: throw IncompleteLoungeDataException("Missing data required to register pairing code", listOf("screenId"))
        log.addSecret(code)
        val request = loungeHttp.postForm(
            endpoints.registerPairingCode,
            listOf(
                "access_type" to "permanent",
                "app" to LoungeConstants.SCREEN_APP,
                "pairing_code" to code,
                "screen_id" to screen,
                "screen_name" to screenName,
                "device_id" to bind.id,
            ),
        )
        loungeHttp.execute(request).use { checkOk(it, request) }
    }

    /**
     * Asks the lounge for the TV code that pairs a sender with the screen [screenId] (the Link with TV code screen of the YouTube apps;
     * PairingCodeRequestService.js). The code is a secret until typed: it is registered with the log's scrubber and never
     * logged. Throws [IncompleteLoungeDataException] before the screen id or lounge token exists.
     */
    suspend fun requestPairingCode(screenId: String?): String {
        val screen = screenId ?: throw IncompleteLoungeDataException("Missing data required to request a pairing code", listOf("screenId"))
        val token = bind.loungeToken()
            ?: throw IncompleteLoungeDataException("Missing data required to request a pairing code", listOf("loungeIdToken"))
        val request = loungeHttp.postForm(
            endpoints.getPairingCode,
            listOf(
                "access_type" to "permanent",
                "app" to LoungeConstants.SCREEN_APP,
                "lounge_token" to token,
                "screen_id" to screen,
                "screen_name" to screenName,
                "device_id" to bind.id,
            ),
        )
        val code = loungeHttp.fetchText(request).trim()
        // a captive portal or an error page can answer 200: a code is short and has no markup or spaces
        if (!PAIRING_CODE_SHAPE.matches(code)) throw IOException("get_pairing_code returned something that is not a code")
        log.addSecret(code)
        return code
    }
}

private val PAIRING_CODE_SHAPE = Regex("^[0-9A-Za-z-]{4,32}$")
