// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.dialup.app.model

import dev.t2u.media.YtDlpCheck
import dev.t2u.media.YtDlpUpdateOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class YtDlpUpdateControllerTest {
    private class Rig(val bridge: FakeBridgePort, val ui: MutableStateFlow<SettingsUi>, val controller: YtDlpUpdateController) {
        var afterCalls = 0
    }

    private fun TestScope.rig(bridge: FakeBridgePort): Rig {
        val ui = MutableStateFlow(SettingsUi())
        lateinit var rig: Rig
        val controller = YtDlpUpdateController(backgroundScope, bridge, ui) { rig.afterCalls++ }
        rig = Rig(bridge, ui, controller)
        return rig
    }

    private fun outcome() = YtDlpUpdateOutcome(true, "ui", "stable", "2026.08.19", "2026.10.20", "DONE", 10, null)

    private fun newer() = YtDlpCheck(current = "2026.08.19", latest = "2026.10.20", channel = "stable", available = true)

    @Test
    fun `a second update while one runs does not call the bridge again`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val r = rig(FakeBridgePort().also { it.gate = gate; it.outcome = outcome() })
        r.controller.updateNow()
        runCurrent()
        r.controller.updateNow()
        runCurrent()
        assertEquals(1, r.bridge.updateCalls)
        assertEquals(UpdateUi.Running, r.ui.value.update)

        gate.complete(Unit)
        runCurrent()
        assertEquals(UpdateUi.Done(outcome()), r.ui.value.update)
        assertEquals(1, r.afterCalls)
    }

    @Test
    fun `while casting a newer version sets the prompt and installs nothing, confirm installs once`() = runTest {
        val bridge = FakeBridgePort().also {
            it.check = newer(); it.castingFlow.value = 1; it.stoppingOutcome = outcome()
        }
        val r = rig(bridge)
        r.controller.updateNow()
        runCurrent()
        assertEquals(UpdatePrompt("2026.08.19", "2026.10.20"), r.ui.value.updatePrompt)
        assertEquals(UpdateUi.Idle, r.ui.value.update)
        assertEquals(0, bridge.updateCalls)
        assertEquals(0, bridge.stoppingCalls)

        r.controller.confirmUpdate()
        runCurrent()
        assertEquals(1, bridge.stoppingCalls)
        assertEquals(0, bridge.updateCalls)
        assertNull(r.ui.value.updatePrompt)
        assertEquals(UpdateUi.Done(outcome(), restartedBridge = true), r.ui.value.update)
        assertEquals(1, r.afterCalls)
    }

    @Test
    fun `dismissing the prompt clears it and installs nothing`() = runTest {
        val bridge = FakeBridgePort().also { it.check = newer(); it.castingFlow.value = 1 }
        val r = rig(bridge)
        r.controller.updateNow()
        runCurrent()
        r.controller.dismissUpdatePrompt()
        runCurrent()
        assertNull(r.ui.value.updatePrompt)
        assertEquals(UpdateUi.Idle, r.ui.value.update)
        assertEquals(0, bridge.updateCalls)
        assertEquals(0, bridge.stoppingCalls)
        assertEquals(0, r.afterCalls)
    }
}
