// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.dialup.app.model

import dev.t2u.media.YtDlpCheck
import dev.t2u.media.YtDlpUpdateOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The yt-dlp Update now flow of the Settings tab: the look-ahead, the prompt while casting, the install. It writes its steps to
 * the presenter's [ui] state; [afterUpdate] runs once an outcome is shown (the presenter re-reads the cache usage and version).
 */
internal class YtDlpUpdateController(
    private val scope: CoroutineScope,
    private val bridge: BridgePort,
    private val ui: MutableStateFlow<SettingsUi>,
    private val afterUpdate: suspend () -> Unit,
) {
    /**
     * Update now, with the bridge on or off, casting or not. It first asks whether a newer yt-dlp is published: when it is not,
     * the result says so and nothing is installed. When it is and nothing is cast to, it installs it. When it is and a renderer
     * is being cast to, [UpdatePrompt] is set and nothing happens until [confirmUpdate]: installing ends the cast. A check that
     * could not read the newest version installs nothing while casting and lets the library decide otherwise. One at a time.
     */
    fun updateNow() {
        var start = false
        ui.update {
            if (it.update != UpdateUi.Running && it.updatePrompt == null) {
                start = true
                it.copy(update = UpdateUi.Running)
            } else {
                it
            }
        }
        if (!start) return
        scope.launch {
            val outcome: YtDlpUpdateOutcome? = try {
                val check = bridge.checkYtdlpUpdate()
                val casting = bridge.casting.value > 0
                val latest = check?.latest
                when {
                    check?.available == false -> upToDate(check)
                    check?.available == true && latest != null && casting -> {
                        ui.update { it.copy(update = UpdateUi.Idle, updatePrompt = UpdatePrompt(check.current, latest)) }
                        null
                    }
                    casting -> failed(CHECK_FAILED_STATUS, "could not check for a newer yt-dlp")
                    else -> runUpdate { bridge.updateNow() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("ERROR", e.javaClass.simpleName)
            }
            if (outcome != null) {
                ui.update { it.copy(update = UpdateUi.Done(outcome)) }
                afterUpdate()
            }
        }
    }

    /** The author agreed to end the cast: stop the bridge, install the update, start the bridge again. */
    fun confirmUpdate() {
        var start = false
        ui.update {
            if (it.updatePrompt != null && it.update != UpdateUi.Running) {
                start = true
                it.copy(updatePrompt = null, update = UpdateUi.Running)
            } else {
                it
            }
        }
        if (!start) return
        scope.launch {
            val outcome = try {
                runUpdate { bridge.updateStoppingBridge() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("ERROR", e.javaClass.simpleName)
            }
            ui.update { it.copy(update = UpdateUi.Done(outcome, restartedBridge = true)) }
            afterUpdate()
        }
    }

    /** The author said no: nothing is stopped or installed. */
    fun dismissUpdatePrompt() {
        ui.update { it.copy(updatePrompt = null) }
    }

    private suspend fun runUpdate(block: suspend () -> YtDlpUpdateOutcome?): YtDlpUpdateOutcome =
        block() ?: YtDlpUpdateOutcome(
            ok = false, trigger = "ui", channel = ui.value.ytdlpChannel, before = null, after = null,
            status = "UNAVAILABLE", ms = 0, error = "yt-dlp is not available",
        )

    // end as a failed outcome so the button is usable again instead of stuck on Running
    private fun failed(status: String, error: String) = YtDlpUpdateOutcome(
        ok = false, trigger = "ui", channel = ui.value.ytdlpChannel, before = null, after = null, status = status, ms = 0, error = error,
    )

    private fun upToDate(check: YtDlpCheck) = YtDlpUpdateOutcome(
        ok = true, trigger = "ui", channel = check.channel, before = check.current, after = check.current,
        status = "ALREADY_UP_TO_DATE", ms = 0,
    )
}
