package dev.t2u.lounge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The queue that runs track loads one at a time, in order, beside the message handling. */
class LoadQueueTest {
    private val failures = mutableListOf<Exception>()
    private val ran = mutableListOf<String>()

    private fun TestScope.settle() = repeat(10) { runCurrent() }

    private fun TestScope.queue(scope: CoroutineScope = backgroundScope) = LoadQueue(scope) { failures += it }

    @Test
    fun threeSubmittedLoadsRunOneAtATimeInOrder() = runTest {
        val q = queue()
        val gate = CompletableDeferred<Unit>()
        q.submit { ran += "a-start"; gate.await(); ran += "a-end" }
        q.submit { ran += "b" }
        q.submit { ran += "c" }
        runCurrent()
        assertEquals(listOf("a-start"), ran, "b and c wait for a")
        gate.complete(Unit)
        settle()
        assertEquals(listOf("a-start", "a-end", "b", "c"), ran)
        assertFalse(q.busy)
    }

    @Test
    fun replacePendingDropsTheWaitingLoadsButNotTheRunningOne() = runTest {
        val q = queue()
        val gate = CompletableDeferred<Unit>()
        q.submit { ran += "a-start"; gate.await(); ran += "a-end" }
        q.submit { ran += "b" }
        q.submit { ran += "c" }
        runCurrent()
        q.replacePending { ran += "d" }
        gate.complete(Unit)
        settle()
        assertEquals(listOf("a-start", "a-end", "d"), ran)
    }

    @Test
    fun dropPendingLeavesTheRunningLoadAlone() = runTest {
        val q = queue()
        val gate = CompletableDeferred<Unit>()
        q.submit { ran += "a-start"; gate.await(); ran += "a-end" }
        q.submit { ran += "b" }
        runCurrent()
        q.dropPending()
        assertTrue(q.busy, "a is still running")
        gate.complete(Unit)
        settle()
        assertEquals(listOf("a-start", "a-end"), ran)
        assertFalse(q.busy)
    }

    @Test
    fun aFailingLoadIsReportedAndTheNextOneStillRuns() = runTest {
        val q = queue()
        q.submit { error("boom") }
        q.submit { ran += "b" }
        settle()
        assertEquals(listOf("boom"), failures.map { it.message })
        assertEquals(listOf("b"), ran)
        assertFalse(q.busy)
    }

    @Test
    fun afterLoadsRunsOnlyWhenThereIsALoadAndKeepsTheOrder() = runTest {
        val q = queue()
        assertFalse(q.afterLoads { ran += "pause" }, "idle: the caller runs the command itself")
        val gate = CompletableDeferred<Unit>()
        q.submit { gate.await(); ran += "next" }
        assertTrue(q.afterLoads { ran += "pause" })
        gate.complete(Unit)
        settle()
        assertEquals(listOf("next", "pause"), ran)
    }

    @Test
    fun cancellingTheScopeClearsTheQueue() = runTest {
        val job = Job()
        val q = queue(CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        val gate = CompletableDeferred<Unit>()
        q.submit { gate.await() }
        q.submit { ran += "b" }
        runCurrent()
        assertTrue(q.busy)
        job.cancelAndJoin()
        assertFalse(q.busy)
        assertTrue(ran.isEmpty())
        assertTrue(failures.isEmpty(), "a cancellation is not a failure")
    }
}
