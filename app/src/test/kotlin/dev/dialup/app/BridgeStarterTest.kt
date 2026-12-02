package dev.dialup.app

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BridgeStarterTest {
    @Test
    fun `a boot start logs its two lines as it always did`() {
        assertEquals("boot: started the bridge service", StartOrigin.BOOT.startedLine())
        assertEquals("boot: the system refused to start the bridge service", StartOrigin.BOOT.refusedLine("java.lang.IllegalStateException", "x"))
    }

    @Test
    fun `an app open logs only a refusal, with the class`() {
        assertNull(StartOrigin.OPEN.startedLine())
        assertEquals(
            "open: the system refused to start the bridge service: java.lang.IllegalStateException",
            StartOrigin.OPEN.refusedLine("java.lang.IllegalStateException", "not allowed"),
        )
    }

    @Test
    fun `the switch logs only a refusal, with the class and the message`() {
        assertNull(StartOrigin.SWITCH.startedLine())
        assertEquals(
            "bridge start refused: java.lang.IllegalStateException: not allowed",
            StartOrigin.SWITCH.refusedLine("java.lang.IllegalStateException", "not allowed"),
        )
    }

    @Test
    fun `a Wi-Fi resume logs both lines`() {
        assertEquals("network resume: started the bridge service", StartOrigin.NETWORK_RESUME.startedLine())
        assertEquals(
            "network resume: the system refused the start: java.lang.IllegalStateException: not allowed",
            StartOrigin.NETWORK_RESUME.refusedLine("java.lang.IllegalStateException", "not allowed"),
        )
    }

    @Test
    fun `only a boot carries the reason extra`() {
        assertEquals(StartReason.BOOT, StartOrigin.BOOT.reason)
        assertNull(StartOrigin.OPEN.reason)
        assertNull(StartOrigin.SWITCH.reason)
        assertNull(StartOrigin.NETWORK_RESUME.reason)
    }

    @Test
    fun `the log tag is the one each call site used`() {
        assertEquals("T2U", StartOrigin.BOOT.tag)
        assertEquals("T2U", StartOrigin.OPEN.tag)
        assertEquals("t2u", StartOrigin.SWITCH.tag)
        assertEquals("t2u", StartOrigin.NETWORK_RESUME.tag)
    }
}
