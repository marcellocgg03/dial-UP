package dev.t2u.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// ----------------------------------------------------------------------------------- caching resolver

private const val MAX_CACHE_MS = 60L * 60 * 1000
private const val EXPIRY_MARGIN_MS = 5L * 60 * 1000
private const val MAX_CACHE_ENTRIES = 100
private const val MAX_INVALIDATIONS = 1024

/** How long one yt-dlp lookup may run before every caller waiting on it gets a ResolveException. A normal one takes a few seconds. */
private const val LOOKUP_TIMEOUT_MS = 90_000L

/**
 * resolver.js urlExpiry: a googlevideo URL is good until its `expire` query value minus 5 minutes, but never
 * longer than 1 hour from [now]; a URL without a positive `expire` is kept for 1 hour.
 */
fun urlExpiry(url: String, now: Long = System.currentTimeMillis()): Long {
    val exp = urlExpire(url)
    if (exp != null && exp > 0) return minOf(exp * 1000 - EXPIRY_MARGIN_MS, now + MAX_CACHE_MS)
    return now + MAX_CACHE_MS
}

/** A lookup that did not produce a playable URL. The message never carries a full signed URL. */
class ResolveException(message: String) : Exception(message)

/** What the media server needs from a resolver: a video's stream info, and a way to drop a refused one. */
interface VideoResolver {
    /** @throws IllegalArgumentException for an ID that is not 11 characters of `[A-Za-z0-9_-]` (no process starts). */
    suspend fun resolve(videoId: String): ResolvedInfo

    fun invalidate(videoId: String)
}

/**
 * resolver.js `resolve`/`invalidate`: the ID is checked before anything else, a result is
 * cached until [urlExpiry] with at most 100 entries (oldest first), concurrent lookups for one ID share a single
 * yt-dlp run, and a failed lookup is never cached. The blocking [YtDlpGateway] runs on [Dispatchers.IO] in a
 * private scope, so one caller giving up does not cancel the lookup the others wait for.
 *
 * [onEvent] gets `{id, result: hit|miss|coalesced|fail, ms, urlHost, expire}` and never the URL itself.
 * [verbose] adds yt-dlp's `-v` to every lookup; it is the `ytdlpVerbose` config switch (the app passes it from its config).
 *
 * A lookup has its own deadline, [lookupTimeoutMs]: when it fires the yt-dlp thread is interrupted and every caller that
 * shares the lookup gets a [ResolveException]; the in-flight entry is dropped on any completion.
 */
class CachingResolver(
    private val gateway: YtDlpGateway,
    private val cacheDir: String?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onEvent: (Map<String, Any?>) -> Unit = {},
    private val verbose: Boolean = false,
    private val lookupTimeoutMs: Long = LOOKUP_TIMEOUT_MS,
) : VideoResolver {
    private class Cached(val info: ResolvedInfo, val expires: Long)

    private val lock = Any()
    private val cache = LinkedHashMap<String, Cached>()
    private val inflight = HashMap<String, Deferred<ResolvedInfo>>()

    /** Lookups that are running now, shared ones counted once; an invalidated lookup still counts until it ends. */
    private var activeLookups = 0

    /** Increases with every lookup start and every invalidation, so "invalidated after this lookup began" is a comparison. */
    private var seq = 0L
    private val invalidatedAt = LinkedHashMap<String, Long>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun resolve(videoId: String): ResolvedInfo {
        requireVideoId(videoId)
        val started = System.nanoTime()

        var coalesced = false
        val pending = synchronized(lock) {
            val hit = cache[videoId]
            if (hit != null && hit.expires > clock()) return@synchronized hit.info to null
            val running = inflight[videoId]
            if (running != null) {
                coalesced = true
                return@synchronized null to running
            }
            val startSeq = ++seq
            val fresh = scope.async { lookup(videoId, startSeq) }
            inflight[videoId] = fresh
            activeLookups++
            fresh.invokeOnCompletion {
                synchronized(lock) {
                    activeLookups--
                    inflight.remove(videoId, fresh)
                }
            }
            null to fresh
        }
        pending.first?.let {
            emit(videoId, "hit", started, it)
            return it
        }
        val deferred = checkNotNull(pending.second) { "a cache miss always carries a running lookup" }
        val info = try {
            deferred.await()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            emit(videoId, "fail", started, null)
            throw e
        }
        emit(videoId, if (coalesced) "coalesced" else "miss", started, info)
        return info
    }

    /**
     * Drops the cached answer for [videoId] and detaches a lookup that is running for it: its callers still get its answer,
     * but it is not cached, and the next [resolve] starts a lookup of its own instead of joining it.
     */
    override fun invalidate(videoId: String) {
        synchronized(lock) {
            cache.remove(videoId)
            inflight.remove(videoId)
            invalidatedAt.remove(videoId)
            invalidatedAt[videoId] = ++seq
            while (invalidatedAt.size > MAX_INVALIDATIONS) invalidatedAt.remove(invalidatedAt.keys.first())
        }
    }

    /** How many yt-dlp lookups run now (callers of one ID share one). The yt-dlp updater waits while it is above 0. */
    fun inFlightCount(): Int = synchronized(lock) { activeLookups }

    private suspend fun lookup(id: String, startSeq: Long): ResolvedInfo = withContext(Dispatchers.IO) {
        val result = try {
            // withTimeoutOrNull, never a catch of TimeoutCancellationException: only this lookup's own deadline becomes an
            // error, a cancellation from outside still propagates as one.
            withTimeoutOrNull(lookupTimeoutMs) {
                runInterruptible(Dispatchers.IO) { gateway.run(dumpJsonCall(id, cacheDir, verbose)) }
            } ?: throw ResolveException("yt-dlp timed out after ${lookupTimeoutMs / 1000} s for $id")
        } catch (e: CancellationException) {
            throw e
        } catch (e: ResolveException) {
            throw e
        } catch (e: Exception) {
            throw ResolveException("yt-dlp failed for $id: ${Resolver.redactUrls(e.message ?: e.javaClass.simpleName).take(300)}")
        }
        if (result.exitCode != 0) throw ResolveException("yt-dlp failed for $id: ${Resolver.errorTail(result.stderrTail)}")
        val parsed = try {
            parseInfo(result.stdout, id)
        } catch (e: Exception) {
            // a JSON parse message can quote the input, which holds signed URLs: reduce them to scheme and host
            throw ResolveException(Resolver.redactUrls(e.message ?: e.javaClass.simpleName).take(300))
        }
        val info = parsed.copy(steps = Resolver.stepLines(result, id))
        synchronized(lock) {
            // invalidated while this lookup ran: the URL may be the revoked one, so it is handed to its callers but not kept
            if ((invalidatedAt[id] ?: 0L) < startSeq) {
                cache[id] = Cached(info, urlExpiry(info.url, clock()))
                while (cache.size > MAX_CACHE_ENTRIES) cache.remove(cache.keys.first())
            }
        }
        info
    }

    private fun emit(id: String, result: String, startedNanos: Long, info: ResolvedInfo?) {
        try {
            onEvent(
                mapOf(
                    "id" to id,
                    "result" to result,
                    "ms" to (System.nanoTime() - startedNanos) / 1_000_000,
                    "urlHost" to info?.let { urlHost(it.url) },
                    "expire" to info?.let { urlExpire(it.url) },
                ) + (info?.let { urlDiagnostics(it.url, it.formatId) } ?: emptyMap()) +
                    if (result == "miss" && info != null && info.steps.isNotEmpty()) mapOf("steps" to info.steps) else emptyMap(),
            )
        } catch (_: Throwable) {
            // logging must never break a lookup
        }
    }
}
