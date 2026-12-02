package dev.t2u.media

// The cancellation rule and the guarded helper. GPL-3.0-only.

import org.junit.jupiter.api.Test
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class GuardedTest {
    @Test
    fun guardedReturnsTheBlocksValueWhenItDoesNotThrow() {
        var fallbackCalls = 0
        val value = guarded({ fallbackCalls++; "fallback" }) { "value" }
        assertEquals("value", value)
        assertEquals(0, fallbackCalls, "the fallback is evaluated only on failure")
    }

    @Test
    fun guardedReturnsTheFallbackWhenTheBlockThrowsAnExceptionOrAnError() {
        assertEquals("fallback", guarded({ "fallback" }) { throw IllegalStateException("boom") })
        assertEquals("fallback", guarded({ "fallback" }) { throw AssertionError("boom") })
    }

    @Test
    fun guardedRethrowsCancellationAndDoesNotCallTheFallback() {
        var fallbackCalls = 0
        val cancel = CancellationException("stop")
        val thrown = assertFailsWith<CancellationException> {
            guarded({ fallbackCalls++; "fallback" }) { throw cancel }
        }
        assertSame(cancel, thrown)
        assertEquals(0, fallbackCalls)
    }

    @Test
    fun rethrowIfCancellationThrowsOnlyForCancellation() {
        IllegalStateException("not a cancellation").rethrowIfCancellation()
        val cancel = CancellationException("stop")
        assertSame(cancel, assertFailsWith<CancellationException> { cancel.rethrowIfCancellation() })
    }
}
