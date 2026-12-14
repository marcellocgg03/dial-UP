package dev.t2u.lounge

// The HTTP plumbing every lounge call shares: the User-Agent, the form POST, the http log line and the body read.
// Split out of Session.kt; Session and LoungeApi build their calls on it.

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A request to [url] with the lounge User-Agent, the one place it is set for lounge requests. */
internal fun loungeRequest(url: String): Request.Builder = Request.Builder().url(url).header("User-Agent", LoungeConstants.USER_AGENT)

internal class LoungeHttp(private val http: OkHttpClient, private val log: LoungeLog) {
    val formType = "application/x-www-form-urlencoded;charset=UTF-8".toMediaType()

    /** A POST of [pairs] as a form body. */
    fun postForm(url: String, pairs: List<Pair<String, String>>): Request =
        loungeRequest(url).post(formEncode(pairs).toRequestBody(formType)).build()

    /** Runs [request] through [http] and reports method, path (no query), status and time. */
    suspend fun execute(request: Request): Response {
        val started = System.nanoTime()
        try {
            val response = http.newCall(request).await()
            val ms = (System.nanoTime() - started) / 1_000_000
            val error = if (response.isSuccessful) null else errorBody(response)
            log.http(request.method, request.url.encodedPath, response.code, ms, error)
            return response
        } catch (e: IOException) {
            log.http(request.method, request.url.encodedPath, -1, (System.nanoTime() - started) / 1_000_000, errorText(e))
            throw e
        }
    }

    /** Runs [request], throws [LoungeHttpException] for a non-2xx answer and returns the body as UTF-8 text. */
    suspend fun fetchText(request: Request): String = execute(request).use { r ->
        checkOk(r, request)
        withContext(Dispatchers.IO) { String(r.body.bytes(), Charsets.UTF_8) }
    }
}

private val OWN_ADDRESS = Regex(""" from /\S+( \(port \d+\))?""")

// enough for the reason an error answer gives, without a whole error page in the log
private const val ERROR_BODY_BYTES = 200L

/** The start of an error answer's body; the body stays readable. Null when it is empty or cannot be read. */
internal suspend fun errorBody(response: Response): String? = withContext(Dispatchers.IO) {
    try {
        response.peekBody(ERROR_BODY_BYTES).string().trim().ifEmpty { null }
    } catch (_: IOException) {
        null
    }
}

/**
 * What a failed request threw, with its causes: the class names say whether it was DNS, a timeout or a closed connection.
 * Coroutines can wrap an exception in a copy of itself, so a repeat is written once. A failed connect names the phone's own
 * address, which can be a public one: the log is shared, so it is left out.
 */
internal fun errorText(e: IOException): String =
    generateSequence<Throwable>(e) { it.cause }.take(3)
        .map { "${it::class.simpleName}: ${OWN_ADDRESS.replace(it.message.orEmpty(), "")}" }
        .distinct()
        .joinToString(" < ")

internal fun checkOk(response: Response, request: Request) {
    if (!response.isSuccessful) throw LoungeHttpException(response.code, request.url.encodedPath)
}

/**
 * True when the token service refused the screen id: an HTTP 4xx answer other than 408 and 429.
 * Refusing the id is the only reason to give up a screen id phones paired with. A timeout, a connection reset,
 * a 5xx, 408 Request Timeout, 429 Too Many Requests or a 200 answer with no screens are not a refusal.
 */
internal fun refusesStoredScreen(e: IOException): Boolean =
    e is LoungeHttpException && e.status in 400..499 && e.status != 408 && e.status != 429

/** Awaits an OkHttp call; cancelling the coroutine cancels the call. */
internal suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        },
    )
}
