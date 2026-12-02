package dev.t2u.upnp

// Original Kotlin tests, GPL-3.0-only: the contract of the shared cancellation rule (Cancellation.kt).

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CancellationTest {
    @Test
    fun `a cancellation exception is thrown again as the same instance`() {
        val original = CancellationException("stop")
        val thrown = assertFailsWith<CancellationException> { original.rethrowIfCancellation() }
        assertSame(original, thrown)
    }

    @Test
    fun `a subclass of cancellation such as the timeout one is thrown again`() {
        val timeout = runBlocking {
            try {
                withTimeout(1) { CompletableDeferred<Unit>().await() }
                null
            } catch (e: TimeoutCancellationException) {
                e
            }
        }
        val caught = timeout ?: error("withTimeout did not time out")
        val thrown = assertFailsWith<TimeoutCancellationException> { caught.rethrowIfCancellation() }
        assertSame(caught, thrown)
    }

    @Test
    fun `an io exception and an error are not thrown`() {
        IOException("boom").rethrowIfCancellation()
        AssertionError("boom").rethrowIfCancellation()
        RuntimeException("boom").rethrowIfCancellation()
    }

    @Test
    fun `a cancelled coroutine ends cancelled and the rest of the catch body never runs`() = runBlocking {
        var restRan = false
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            try {
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                restRan = true
            }
        }
        entered.await()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(!restRan)
    }
}
