package dev.t2u.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Starts the ffmpeg process for a pipe or buffered entry. The JVM side ([JvmPipeLauncher]) uses a binary on
 * PATH-like absolute location; the Android side (`FfmpegRunner` in :app) adds the library environment.
 * [args] never contain the binary name and are passed as a list, never through a shell.
 */
fun interface PipeLauncher {
    fun start(args: List<String>): Process

    /** The last bytes ffmpeg wrote to stderr for [process], or empty when the launcher does not capture it. */
    fun stderrTail(process: Process): String = ""
}

/** One finished ffmpeg run, for the exit log. [args] are exactly what was passed to [JvmPipeLauncher.start]. */
data class ProcessExit(val args: List<String>, val exitCode: Int, val millis: Long, val stderrTail: String)

/**
 * [PipeLauncher] over [ProcessBuilder]. Runs [binary] with [args] as a list (no shell), closes stdin at once,
 * drains stderr on a daemon thread into a 4 KiB tail, tracks live processes for [liveCount] and reports each
 * exit through [onExit]. [environment] is added to the child's environment (the Android runner uses it for
 * LD_LIBRARY_PATH and SSL_CERT_FILE).
 */
class JvmPipeLauncher(
    private val binary: String,
    private val environment: Map<String, String> = emptyMap(),
    private val onExit: ((ProcessExit) -> Unit)? = null,
) : PipeLauncher {
    private class Watched(val thread: Thread, val tail: StringBuilder)

    private val live: MutableSet<Process> = ConcurrentHashMap.newKeySet()
    private val watched = object : LinkedHashMap<Process, Watched>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Process, Watched>): Boolean = size > MAX_WATCHED
    }

    override fun start(args: List<String>): Process {
        val pb = ProcessBuilder(listOf(binary) + args)
        pb.environment().putAll(environment)
        val started = System.nanoTime()
        val process = pb.start()
        runCatching { process.outputStream.close() }
        live.add(process)
        val tail = StringBuilder()
        val thread = Thread({
            try {
                val buf = ByteArray(1024)
                process.errorStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        synchronized(tail) {
                            tail.append(String(buf, 0, n, Charsets.UTF_8))
                            if (tail.length > TAIL_BYTES) tail.delete(0, tail.length - TAIL_BYTES)
                        }
                    }
                }
            } catch (_: IOException) {
                // stream closed by destroy
            }
            val code = try {
                process.waitFor()
            } catch (_: InterruptedException) {
                -1
            }
            live.remove(process)
            val text = synchronized(tail) { tail.toString() }
            runCatching { onExit?.invoke(ProcessExit(args, code, (System.nanoTime() - started) / 1_000_000, text.trim())) }
        }, "ffmpeg-stderr").also {
            it.isDaemon = true
            it.start()
        }
        synchronized(watched) { watched[process] = Watched(thread, tail) }
        return process
    }

    override fun stderrTail(process: Process): String {
        val w = synchronized(watched) { watched.remove(process) } ?: return ""
        w.thread.join(1000)
        return synchronized(w.tail) { w.tail.toString() }.trim()
    }

    /** Processes started by this launcher that have not exited yet. */
    fun liveCount(): Int = live.count { it.isAlive }

    private companion object {
        const val TAIL_BYTES = 4096
        const val MAX_WATCHED = 64
    }
}

/** How long one read of ffmpeg's output may wait for bytes after the first one before the stream counts as stalled. */
internal const val STALL_TIMEOUT_MS = 60_000L

/** Kills [proc] and waits up to 2 s for it to be gone (Node `res.on('close', kill)`). */
internal suspend fun killAndWait(proc: Process) {
    withContext(NonCancellable + Dispatchers.IO) {
        proc.destroyForcibly()
        runCatching { proc.waitFor(2, TimeUnit.SECONDS) }
    }
}

/**
 * Runs [block], a read of [proc]'s output, and kills [proc] if the block ends by cancellation or failure. A blocked read
 * of a process's output cannot be interrupted by cancellation, so the kill is what ends it. The killer is a child that
 * waits for the cancellation, so this works without the watchdog timers. A block that returns leaves [proc] alone, and
 * the cancellation goes on.
 */
internal suspend fun <T> killOnCancel(proc: Process, block: suspend () -> T): T = coroutineScope {
    val done = AtomicBoolean(false)
    // UNDISPATCHED: the killer waits before the block starts. It resumes on IO, whatever the caller's dispatcher is doing.
    val killer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!done.get()) proc.destroyForcibly()
        }
    }
    try {
        block().also { done.set(true) }
    } finally {
        killer.cancel()
    }
}

/**
 * Starts [args] and hands the process to the caller, or kills it when the caller is cancelled on the way. `withContext`
 * discards its result when the caller is cancelled as it resumes (even if the block itself cannot be cancelled), so a
 * process returned from it would have no owner. The block therefore leaves the process in a holder, and a cancellation that
 * arrives with the process already started kills it before it continues.
 */
internal suspend fun PipeLauncher.startOwned(args: List<String>): Process {
    val holder = AtomicReference<Process?>()
    try {
        withContext(Dispatchers.IO) { holder.set(start(args)) }
    } catch (e: CancellationException) {
        holder.get()?.let { killAndWait(it) }
        throw e
    }
    return checkNotNull(holder.get()) { "the launcher returned no process" }
}

/**
 * The failure detail of an attempt whose ffmpeg could not be started. Fixed text and the exception's class only: the
 * message of the IOException ProcessBuilder throws holds the binary's path, and the text must not
 * match [isUpstreamRefusal], so a launch failure never ends the cast as a refusal. PARITY adaptation 105.
 */
internal fun ffmpegStartFailure(e: IOException): String = "ffmpeg could not be started (${e.javaClass.simpleName})"
