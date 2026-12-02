package dev.dialup.app

import dev.dialup.app.model.shouldStartService
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BatteryGateTest {
    @Test
    fun `a null intent is a sticky restart`() {
        assertEquals(StartReason.STICKY, startReasonOf(intentIsNull = true, reasonExtra = null))
    }

    @Test
    fun `the boot extra is a boot start`() {
        assertEquals(StartReason.BOOT, startReasonOf(intentIsNull = false, reasonExtra = "boot"))
    }

    @Test
    fun `a missing or unknown extra on a real intent is an open`() {
        assertEquals(StartReason.OPEN, startReasonOf(intentIsNull = false, reasonExtra = null))
        assertEquals(StartReason.OPEN, startReasonOf(intentIsNull = false, reasonExtra = "whatever"))
    }

    @Test
    fun `the wire names are sticky, boot and open`() {
        assertEquals("sticky", StartReason.STICKY.wire)
        assertEquals("boot", StartReason.BOOT.wire)
        assertEquals("open", StartReason.OPEN.wire)
    }

    @Test
    fun `the gate is open for every reason when the app is exempt and enabled`() {
        for (reason in StartReason.entries) assertTrue(shouldStartService(enabled = true, exempt = true, running = false), reason.name)
    }

    @Test
    fun `the gate is shut for every reason when the app is not exempt`() {
        for (reason in StartReason.entries) {
            assertFalse(shouldStartService(enabled = true, exempt = false, running = false), reason.name)
            assertFalse(shouldStartService(enabled = false, exempt = false, running = false), reason.name)
        }
    }

    @Test
    fun `the gate is shut for every reason when the switch is off even with the exemption`() {
        for (reason in StartReason.entries) assertFalse(shouldStartService(enabled = false, exempt = true, running = false), reason.name)
    }

    @Test
    fun `a boot starts the bridge only when the switch is on and the exemption is held`() {
        assertTrue(shouldStartService(enabled = true, exempt = true, running = false))
        assertFalse(shouldStartService(enabled = false, exempt = true, running = false))
        assertFalse(shouldStartService(enabled = true, exempt = false, running = false))
        assertFalse(shouldStartService(enabled = false, exempt = false, running = false))
    }
}
