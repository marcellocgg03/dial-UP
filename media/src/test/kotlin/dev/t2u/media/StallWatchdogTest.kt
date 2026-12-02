package dev.t2u.media

// The stall rule of the live pipe on its own, on virtual time and a fake nanosecond clock.

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StallWatchdogTest {
    private val timeoutMs = 100L
    private val checkMs = 10L
    private var nowNs = 1_000_000L
    private val fired = AtomicInteger()
    private val watchdog = StallWatchdog(timeoutMs, checkMs) { nowNs }

    private fun ms(n: Long): Long = TimeUnit.MILLISECONDS.toNanos(n)

    private fun TestScope.startWatch(): Job = launch { watchdog.watch { fired.incrementAndGet() } }

    /** One check interval of virtual time, then the checks that came due. */
    private fun TestScope.tick() {
        advanceTimeBy(checkMs)
        runCurrent()
    }

    @Test
    fun `a read in progress past the timeout fires once and ends the watch`() = runTest {
        val job = startWatch()
        runCurrent()
        watchdog.readStarted()
        nowNs += ms(timeoutMs) + 1
        tick()
        assertEquals(1, fired.get())
        assertTrue(job.isCompleted)
        nowNs += ms(1_000)
        tick()
        assertEquals(1, fired.get())
    }

    @Test
    fun `a read at exactly the timeout does not fire`() = runTest {
        val job = startWatch()
        runCurrent()
        watchdog.readStarted()
        nowNs += ms(timeoutMs)
        tick()
        assertEquals(0, fired.get())
        assertTrue(job.isActive)
        nowNs += 1
        tick()
        assertEquals(1, fired.get())
        assertTrue(job.isCompleted)
    }

    @Test
    fun `without a read in progress it never fires`() = runTest {
        val job = startWatch()
        runCurrent()
        nowNs += ms(10_000)
        tick()
        watchdog.readStarted()
        watchdog.readEnded()
        nowNs += ms(10_000)
        tick()
        assertEquals(0, fired.get())
        assertTrue(job.isActive)
        job.cancel()
    }

    @Test
    fun `a new read is measured from its own start`() = runTest {
        val job = startWatch()
        runCurrent()
        watchdog.readStarted()
        nowNs += ms(90)
        tick()
        watchdog.readEnded()
        nowNs += ms(500)
        tick()
        assertEquals(0, fired.get())
        watchdog.readStarted()
        nowNs += ms(90)
        tick()
        assertEquals(0, fired.get())
        assertFalse(job.isCompleted)
        nowNs += ms(11)
        tick()
        assertEquals(1, fired.get())
        assertTrue(job.isCompleted)
    }
}
