package dev.t2u.media

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The slot rules on their own: the two caps, the one-shot release, and the refusal counters. */
class FfmpegSlotsTest {
    private fun FfmpegSlots.grant(token: String): FfmpegSlots.Permit {
        val taken = take(token)
        assertIs<FfmpegSlots.Take.Granted>(taken)
        return taken.permit
    }

    @Test
    fun `the global cap grants up to the limit and then answers busy without the per token reason`() {
        val slots = FfmpegSlots(maxConcurrent = 2, maxPerToken = 4)
        slots.grant("a")
        slots.grant("b")
        val third = slots.take("c")
        assertIs<FfmpegSlots.Take.Busy>(third)
        assertEquals(false, third.perToken)
        assertEquals(2, slots.inUse())
    }

    @Test
    fun `the per token cap refuses a token while global permits are free`() {
        val slots = FfmpegSlots(maxConcurrent = 8, maxPerToken = 2)
        slots.grant("a")
        slots.grant("a")
        val third = slots.take("a")
        assertIs<FfmpegSlots.Take.Busy>(third)
        assertEquals(true, third.perToken)
        assertEquals(2, slots.inUse())
        assertIs<FfmpegSlots.Take.Granted>(slots.take("b"))
    }

    @Test
    fun `the per token cap is checked before the global permit`() {
        val slots = FfmpegSlots(maxConcurrent = 2, maxPerToken = 2)
        slots.grant("a")
        slots.grant("a")
        // Both limits are reached for "a": the answer names the token's own cap.
        val busy = slots.take("a")
        assertIs<FfmpegSlots.Take.Busy>(busy)
        assertEquals(true, busy.perToken)
    }

    @Test
    fun `releasing a permit twice gives the slot back once`() {
        val slots = FfmpegSlots(maxConcurrent = 4, maxPerToken = 4)
        val first = slots.grant("a")
        slots.grant("a")
        assertEquals(2, slots.inUse())
        first.release()
        first.release()
        assertEquals(1, slots.inUse())
    }

    @Test
    fun `the token map empties when every permit of a token is released`() {
        val slots = FfmpegSlots(maxConcurrent = 4, maxPerToken = 4)
        val one = slots.grant("a")
        val two = slots.grant("a")
        val other = slots.grant("b")
        assertEquals(2, slots.tokensTracked())
        one.release()
        two.release()
        assertEquals(1, slots.tokensTracked())
        other.release()
        assertEquals(0, slots.tokensTracked())
        assertEquals(0, slots.inUse())
    }

    @Test
    fun `a refused take counts nothing and refused adds to the counters`() {
        val slots = FfmpegSlots(maxConcurrent = 1, maxPerToken = 1)
        slots.grant("a")
        assertIs<FfmpegSlots.Take.Busy>(slots.take("a"))
        assertIs<FfmpegSlots.Take.Busy>(slots.take("b"))
        assertEquals(0L, slots.rejectedCount())
        assertEquals(0L, slots.rejectedPerTokenCount())
        slots.refused(perToken = true)
        assertEquals(1L, slots.rejectedCount())
        assertEquals(1L, slots.rejectedPerTokenCount())
        slots.refused(perToken = false)
        assertEquals(2L, slots.rejectedCount())
        assertEquals(1L, slots.rejectedPerTokenCount())
    }

    @Test
    fun `a refused take takes nothing`() {
        val slots = FfmpegSlots(maxConcurrent = 1, maxPerToken = 4)
        val held = slots.grant("a")
        assertIs<FfmpegSlots.Take.Busy>(slots.take("b"))
        assertEquals(1, slots.inUse())
        assertEquals(1, slots.tokensTracked())
        held.release()
        assertEquals(0, slots.inUse())
    }
}
