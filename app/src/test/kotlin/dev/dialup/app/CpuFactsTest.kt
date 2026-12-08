// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.dialup.app

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CpuFactsTest {
    @Test
    fun aStatLineGivesTheNameAndUserPlusSystemTicks() {
        val line = "412 (Binder (x) 1) S 1 2 3 4 5 6 7 8 9 10 250 50 0 0 20 0"

        assertEquals(ThreadTicks(412, "Binder (x) 1", 300), parseThreadStat(line))
        assertNull(parseThreadStat("garbage"))
    }

    @Test
    fun runningStacksLeaveOutIdleLoopersAndPutOurCodeFirst() {
        fun frames(vararg calls: Pair<String, String>) = calls.map { StackTraceElement(it.first, it.second, null, 1) }.toTypedArray()
        fun running(name: String) = object : Thread(name) {
            override fun getState() = State.RUNNABLE
        }
        val all = linkedMapOf<Thread, Array<StackTraceElement>>(
            running("looper") to frames("android.os.MessageQueue" to "nativePollOnce"),
            running("other") to frames("libcore.io.Linux" to "read"),
            running("ours") to frames("libcore.io.Linux" to "poll", "dev.t2u.upnp.SsdpResponder" to "receiveLoop"),
        )

        assertEquals(
            "ours: libcore.io.Linux.poll:1 < dev.t2u.upnp.SsdpResponder.receiveLoop:1; other: libcore.io.Linux.read:1",
            runningStacks(all),
        )
    }

    @Test
    fun aSampleReportsWhatWasUsedSinceTheLastOneBusiestFirst() {
        val sampler = CpuSampler(ticksPerSecond = 100) { "where" }
        assertTrue(sampler.sample(1_000, listOf(ThreadTicks(1, "main", 100), ThreadTicks(2, "spin", 100))).isEmpty())

        val later = listOf(ThreadTicks(1, "main", 105), ThreadTicks(2, "spin", 3_100), ThreadTicks(3, "idle", 0))

        assertEquals(
            mapOf("cpuMs" to 30_100L, "busyThreads" to "spin=30000, main=50", "stacks" to "where"),
            sampler.sample(31_100, later),
        )
        assertEquals(mapOf("cpuMs" to 100L, "busyThreads" to ""), sampler.sample(31_200, later), "no stacks for a low load")
    }
}
