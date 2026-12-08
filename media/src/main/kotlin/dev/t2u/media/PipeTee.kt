package dev.t2u.media

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val PIPE_CHUNK = 16 * 1024
private const val FIRST_BYTE_TIMEOUT_MS = 20_000L
private const val STALL_CHECK_MS = 5_000L

/** The cache fill a live GET writes into, or null once it was dropped or finished. Both finally blocks of serve read it. */
private class TeeHolder(var tee: TeeFill?)

/**
 * Detects an ffmpeg that stopped delivering. [readStarted] and [readEnded] bracket each read of its output; [watch] fires
 * once when the read in progress has waited more than [stallTimeoutMs]. Time the speaker takes to accept bytes (a pause)
 * is not counted: only a read that waits on ffmpeg is.
 */
internal class StallWatchdog(
    private val stallTimeoutMs: Long,
    private val checkMs: Long,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    // Nanotime at which the read now in progress began, 0 while none is.
    private val readSince = AtomicLong(0)

    fun readStarted() = readSince.set(nanoTime())

    fun readEnded() = readSince.set(0)

    /** Checks every [checkMs]; calls [onStall] once when the read has stalled, then returns. */
    suspend fun watch(onStall: () -> Unit) {
        while (true) {
            delay(checkMs)
            val since = readSince.get()
            if (since != 0L && nanoTime() - since > TimeUnit.MILLISECONDS.toNanos(stallTimeoutMs)) {
                onStall()
                return
            }
        }
    }
}

/**
 * One attempt's process for a live GET: starts it, waits for the first byte under a watchdog, then pumps stdout to
 * the speaker while teeing the same bytes into the range cache. The process never outlives the call.
 */
internal class PipeTee(
    private val launcher: PipeLauncher,
    private val stallTimeoutMs: Long = STALL_TIMEOUT_MS,
    private val stallCheckMs: Long = STALL_CHECK_MS,
) {
    /**
     * Runs [args] and answers [call] from its stdout. Returns null when the answer was written (the call is done,
     * whether the speaker stayed to the end or hung up), else the failure detail of this attempt with nothing sent yet.
     * An ffmpeg that cannot be started is a failed attempt like any other: the detail is [ffmpegStartFailure].
     */
    suspend fun serve(
        call: ApplicationCall,
        entry: StreamEntry,
        out: Outcome,
        cache: PipeRangeCache?,
        token: String,
        args: List<String>,
        onFirstByte: () -> Unit = {},
    ): String? {
        // The cache decides before the start whether it takes this run (enabled, token not too big, not cached yet, a free
        // part slot, a part file made). Only a run it took passes -xerror, so a run that broke off is never registered.
        // The slot is held from here to the end of the run, through the first-byte wait. The open makes a file, so it runs
        // on the IO dispatcher and not on the Ktor event loop.
        val holder = TeeHolder(cache?.let { withContext(Dispatchers.IO) { it.openTee(token) } })
        try {
            val proc = try {
                launcher.startOwned(if (holder.tee != null) stopOnError(args) else args)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                return ffmpegStartFailure(e)
            }
            try {
                return serveRun(call, entry, out, proc, holder, onFirstByte)
            } finally {
                killAndWait(proc)
            }
        } finally {
            // the part slot and part file go on every way out: a failed start, no first byte, a hang-up, a stall, a cancel
            holder.tee?.abort()
        }
    }

    private suspend fun serveRun(
        call: ApplicationCall,
        entry: StreamEntry,
        out: Outcome,
        proc: Process,
        holder: TeeHolder,
        onFirstByte: () -> Unit,
    ): String? {
        val stdout = proc.inputStream
        val buf = ByteArray(PIPE_CHUNK)
        // Wait for the first audio byte; headers go out only after it, so a dead start is a 502, not an empty 200.
        val (firstLen, watchdogNote) = awaitFirstByte(proc, stdout, buf)
        if (firstLen <= 0) return startFailure(proc, watchdogNote)
        runCatching { onFirstByte() }
        val first = buf.copyOf(firstLen)
        // The tee copies exactly what the client is sent, so a complete run is the byte total a later Range can use.
        val firstTee = holder.tee
        if (firstTee != null && !withContext(Dispatchers.IO) { firstTee.write(first, 0, first.size) }) holder.tee = null
        dlnaHeaders(call, entry)
        out.status = 200
        try {
            call.respondBytesWriter(contentType = ContentType.parse(entry.mime), status = HttpStatusCode.OK) {
                try {
                    writeFully(first, 0, first.size)
                    out.bytes += first.size
                    flush()
                    pumpAndTee(this, proc, stdout, buf, holder, out)
                } catch (e: Throwable) {
                    e.rethrowIfCancellation()
                    // a write failure is the client hanging up; the finally below kills ffmpeg
                    // a stall note stands: on Android the stall's kill also ends up here
                    out.note = out.note ?: "client closed: ${e.javaClass.simpleName}"
                } finally {
                    holder.tee?.abort()
                    killAndWait(proc)
                }
            }
        } finally {
            holder.tee?.abort()
        }
        return null
    }

    /**
     * Copies [stdout] to [channel] until it ends, teeing the same bytes into [holder]'s cache fill, with the stall
     * watchdog running beside the read. A stall kills [proc], which ends the read.
     */
    private suspend fun pumpAndTee(
        channel: ByteWriteChannel,
        proc: Process,
        stdout: InputStream,
        buf: ByteArray,
        holder: TeeHolder,
        out: Outcome,
    ) {
        val stall = StallWatchdog(stallTimeoutMs, stallCheckMs)
        coroutineScope {
            val watchdog = launch {
                stall.watch {
                    out.note = "ffmpeg stalled for $stallTimeoutMs ms"
                    proc.destroyForcibly() // the read below ends, the answer closes, the speaker sees the end
                }
            }
            // one killer for the whole pump: a stop or rebind cancels the read, which cannot end by itself
            killOnCancel(proc) {
                while (true) {
                    // file writes stay on the IO dispatcher, never on the Ktor event loop
                    val n = withContext(Dispatchers.IO) {
                        stall.readStarted()
                        val k = try {
                            stdout.read(buf)
                        } finally {
                            stall.readEnded()
                        }
                        val t = holder.tee
                        if (t != null) {
                            if (k > 0) {
                                if (!t.write(buf, 0, k)) holder.tee = null
                            } else if (k < 0) {
                                // End of stream: register the complete run BEFORE the body ends, so a Range
                                // that follows the last byte already finds it. Only a clean exit counts.
                                val clean = runCatching { proc.waitFor(2, TimeUnit.SECONDS) && proc.exitValue() == 0 }
                                    .getOrDefault(false)
                                if (clean) t.complete() else t.abort()
                                holder.tee = null
                            }
                        }
                        k
                    }
                    if (n < 0) break
                    channel.writeFully(buf, 0, n)
                    out.bytes += n
                    channel.flush()
                }
            }
            watchdog.cancel()
        }
    }

    /** The first read of [stdout] into [buf] (its length, 0 or less when nothing came) and the watchdog's note if it fired. */
    private suspend fun awaitFirstByte(proc: Process, stdout: InputStream, buf: ByteArray): Pair<Int, String?> {
        var watchdogNote: String? = null
        val firstLen = coroutineScope {
            val watchdog = launch {
                delay(FIRST_BYTE_TIMEOUT_MS)
                watchdogNote = "no first byte after ${FIRST_BYTE_TIMEOUT_MS / 1000} s"
                proc.destroyForcibly()
            }
            try {
                killOnCancel(proc) { withContext(Dispatchers.IO) { readOrEnd(stdout, buf) } }
            } finally {
                watchdog.cancel()
            }
        }
        return firstLen to watchdogNote
    }

    /**
     * On Android a kill closes the process's streams, and a read in progress then throws instead of returning the end. Before
     * the first byte that is a failed attempt like any other, so the next one runs.
     */
    private fun readOrEnd(stdout: InputStream, buf: ByteArray): Int = try {
        stdout.read(buf)
    } catch (_: IOException) {
        -1
    }

    private suspend fun startFailure(proc: Process, watchdogNote: String?): String {
        withContext(Dispatchers.IO) { runCatching { proc.waitFor(2, TimeUnit.SECONDS) } }
        val err = withContext(Dispatchers.IO) { launcher.stderrTail(proc) }
        return listOfNotNull(watchdogNote, err.takeIf { it.isNotEmpty() }).joinToString(" | ")
            .ifEmpty { "ffmpeg produced no output" }
    }
}
