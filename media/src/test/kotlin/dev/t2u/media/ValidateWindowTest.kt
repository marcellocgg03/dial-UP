package dev.t2u.media

// The read-ahead window check, GPL-3.0-only. A window is served only when upstream's answer is exactly the range that
// was asked for. One accepting answer, then one refusing case per operand of the check, each made true on its own.
// Every test is a block-bodied function: JUnit silently skips a test whose expression body returns a value.

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ValidateWindowTest {
    private val start = 1000L
    private val want = 100L

    /** The accepted answer: starts at [start], 100 bytes, inside a 5000-byte file, reaching the span end of 1050. */
    private fun refused(
        cs: Long? = start,
        ce: Long? = 1099L,
        total: Long? = 5000L,
        spanEnd: Long = 1050L,
        hasBody: Boolean = true,
    ): Boolean = windowRefused(cs, ce, total, start, want, spanEnd, hasBody)

    @Test
    fun `a full answer that reaches the span end is accepted`() {
        assertFalse(refused())
    }

    @Test
    fun `an answer that starts elsewhere is refused`() {
        assertTrue(refused(cs = start - 1))
    }

    @Test
    fun `an answer with no end is refused`() {
        assertTrue(refused(ce = null))
    }

    @Test
    fun `an answer with no total is refused`() {
        assertTrue(refused(total = null))
    }

    @Test
    fun `an answer that ends before the start is refused`() {
        assertTrue(refused(ce = start - 1, spanEnd = start - 100))
    }

    @Test
    fun `an answer longer than asked is refused`() {
        assertTrue(refused(ce = start + want))
    }

    @Test
    fun `an answer that ends at or past the total is refused`() {
        assertTrue(refused(ce = 1099L, total = 1099L))
    }

    @Test
    fun `an answer that stops short of the span end is refused`() {
        assertTrue(refused(ce = 1049L, spanEnd = 1050L))
    }

    @Test
    fun `an answer with no body is refused`() {
        assertTrue(refused(hasBody = false))
    }
}
