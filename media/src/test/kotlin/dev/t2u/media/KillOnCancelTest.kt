package dev.t2u.media

// killOnCancel: a cancelled read kills its process and the cancellation goes on; a finished read leaves the process
// alone. The fake process blocks its reader until it is destroyed. GPL-3.0-only.

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KillOnCancelTest {
    /** A process whose stdout blocks until it is destroyed. */
    private class BlockingProcess : Process() {
        val destroyed = AtomicBoolean(false)
        private val gone = CountDownLatch(1)

        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = object : InputStream() {
            override fun read(): Int {
                gone.await()
                return -1
            }
        }

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun waitFor(): Int {
            gone.await()
            return 137
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = gone.await(timeout, unit)

        override fun exitValue(): Int = if (gone.count == 0L) 137 else throw IllegalThreadStateException()

        override fun destroy() {
            destroyForcibly()
        }

        override fun destroyForcibly(): Process {
            destroyed.set(true)
            gone.countDown()
            return this
        }

        override fun isAlive(): Boolean = gone.count > 0
    }

    @Test
    fun aCancelledReadKillsTheProcessAndTheCancellationGoesOn() = runBlocking<Unit> {
        val proc = BlockingProcess()
        val reading = CountDownLatch(1)
        val job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            killOnCancel(proc) {
                withContext(Dispatchers.IO) {
                    reading.countDown()
                    proc.inputStream.read()
                }
            }
        }
        job.start()
        assertTrue(reading.await(10, TimeUnit.SECONDS), "the read never started")
        job.cancel()
        withTimeout(10_000) { job.join() }
        assertTrue(proc.destroyed.get(), "the process of a cancelled read was left running")
        assertTrue(job.isCancelled, "the cancellation was swallowed")
    }

    @Test
    fun aReadThatReturnsByItselfLeavesTheProcessAlone() = runBlocking<Unit> {
        val proc = BlockingProcess()
        val n = killOnCancel(proc) { withContext(Dispatchers.IO) { 42 } }
        assertEquals(42, n)
        assertFalse(proc.destroyed.get(), "a finished read must not kill the process")
        proc.destroyForcibly()
    }
}
