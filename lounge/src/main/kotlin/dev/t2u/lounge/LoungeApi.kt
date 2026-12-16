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

/** A screen id and its secret; the secret is null when the server answered the old plain-text id. */
internal class ScreenIdentity(val id: String, val secret: String?)

internal class LoungeToken(val token: String, val refreshIntervalMs: Long?)

internal class LoungeApi(
    private val loungeHttp: LoungeHttp,
    private val endpoints: LoungeEndpoints,
    private val bind: BindParams,
    private val log: LoungeLog,
    private val screenName: String,
) {
    /**
     * Asks for a screen id with its secret. Since 2026-12 the server refuses a bind for a screen id without the secret
     * (403 "Invalid or missing screen id secret"); without the flag it still answers the old plain-text id.
     */
    suspend fun generateScreenId(): ScreenIdentity {
        val request = loungeRequest(endpoints.generateScreenId + "?enable_screen_id_secret_generation=true").build()
        val body = loungeHttp.fetchText(request).trim()
        if (body.isEmpty()) throw IOException("generate_screen_id returned an empty body")
        return if (body.startsWith("{")) parseScreenIdentity(body) else ScreenIdentity(body, null)
    }

    private fun parseScreenIdentity(body: String): ScreenIdentity {
        val json = try {
            Json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            throw IOException("generate_screen_id data error")
        }
        val id = (json["screenId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: throw IOException("generate_screen_id data error")
        return ScreenIdentity(id, (json["screenIdSecret"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() })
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

    /** The form fields that carry the screen id secret; none when the screen has no secret. */
    private fun secretFields(): List<Pair<String, String>> = bind.screenIdSecret?.let {
        listOf("screenIdSecret" to it, "enforce_screen_id_secret_validation" to "true")
    }.orEmpty()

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
            ) + secretFields(),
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
            ) + secretFields(),
        )
        val code = loungeHttp.fetchText(request).trim()
        // a captive portal or an error page can answer 200: a code is short and has no markup or spaces
        if (!PAIRING_CODE_SHAPE.matches(code)) throw IOException("get_pairing_code returned something that is not a code")
        log.addSecret(code)
        return code
    }
}

private val PAIRING_CODE_SHAPE = Regex("^[0-9A-Za-z-]{4,32}$")
