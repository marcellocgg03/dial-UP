// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.dialup.app

import java.io.File

/** One thread of this process and the CPU time it has used since it started, in clock ticks. */
internal data class ThreadTicks(val tid: Int, val name: String, val ticks: Long)

private const val BUSIEST_LISTED = 3

// from this much CPU between two heartbeats (5 % of one core) the code the running threads are in is logged too
private const val HIGH_CPU_MS = 1_500L
private const val STACKS_LISTED = 6
private const val FRAMES_LISTED = 12

// positions of utime and stime among the fields that follow the thread name in /proc/<pid>/task/<tid>/stat
private const val UTIME_AFTER_NAME = 11
private const val STIME_AFTER_NAME = 12

/** Parses one `stat` line, `tid (name) state ...`; the name may hold spaces and brackets. Null when it is not one. */
internal fun parseThreadStat(line: String): ThreadTicks? {
    val open = line.indexOf('(')
    val close = line.lastIndexOf(')')
    if (open < 1 || close < open) return null
    val tid = line.substring(0, open).trim().toIntOrNull() ?: return null
    val rest = line.substring(close + 1).trim().split(' ')
    val user = rest.getOrNull(UTIME_AFTER_NAME)?.toLongOrNull() ?: return null
    val system = rest.getOrNull(STIME_AFTER_NAME)?.toLongOrNull() ?: return null
    return ThreadTicks(tid, line.substring(open + 1, close), user + system)
}

/** The threads under [taskDir]; one that ends while it is read is left out. */
internal fun readThreadTicks(taskDir: File = File("/proc/self/task")): List<ThreadTicks> =
    taskDir.listFiles().orEmpty().mapNotNull { dir -> runCatching { parseThreadStat(File(dir, "stat").readText()) }.getOrNull() }

/** Where the running threads are, innermost call first: not the caller, nor idle Android loopers; DialUP's own code first. */
internal fun runningStacks(all: Map<Thread, Array<StackTraceElement>> = Thread.getAllStackTraces()): String = all.entries
    .filter { (thread, frames) -> thread != Thread.currentThread() && thread.state == Thread.State.RUNNABLE && frames.isNotEmpty() }
    .filter { (_, frames) -> frames.first().methodName != "nativePollOnce" }
    .sortedBy { (_, frames) -> if (frames.any { it.className.startsWith("dev.") }) 0 else 1 }
    .take(STACKS_LISTED)
    .joinToString("; ") { (thread, frames) ->
        thread.name + ": " + frames.take(FRAMES_LISTED).joinToString(" < ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
    }

/**
 * What this process used of the CPU between two heartbeats: the total, and the busiest threads by name, so that a log shows
 * which thread a high load came from. The first sample only sets the starting point.
 */
internal class CpuSampler(private val ticksPerSecond: Long, private val stacks: () -> String = ::runningStacks) {
    private var lastCpuMs: Long? = null
    private var lastTicks: Map<Int, Long> = emptyMap()

    fun sample(processCpuMs: Long, threads: List<ThreadTicks>): Map<String, Any?> {
        val before = lastCpuMs
        val ticksBefore = lastTicks
        lastCpuMs = processCpuMs
        lastTicks = threads.associate { it.tid to it.ticks }
        if (before == null || ticksPerSecond <= 0) return emptyMap()
        val busiest = threads
            .map { it.name to (it.ticks - (ticksBefore[it.tid] ?: 0L)) * 1000 / ticksPerSecond }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(BUSIEST_LISTED)
        val used = processCpuMs - before
        val fields = mapOf("cpuMs" to used, "busyThreads" to busiest.joinToString(", ") { "${it.first}=${it.second}" })
        return if (used < HIGH_CPU_MS) fields else fields + ("stacks" to stacks())
    }
}
