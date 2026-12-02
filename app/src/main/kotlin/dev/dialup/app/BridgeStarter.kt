// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.dialup.app

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import dev.t2u.upnp.rethrowIfCancellation

/**
 * Who asks Android to start the bridge service. It decides the log tag and the log lines of that one call, so each path
 * keeps the lines it always wrote. Only [BOOT] sets the reason extra.
 */
enum class StartOrigin(val tag: String, val reason: StartReason?) {
    BOOT("T2U", StartReason.BOOT),
    OPEN("T2U", null),
    SWITCH("t2u", null),
    NETWORK_RESUME("t2u", null),
    ;

    /** The line for a start Android accepted, or null for an origin that logs nothing then. */
    fun startedLine(): String? = when (this) {
        BOOT -> "boot: started the bridge service"
        NETWORK_RESUME -> "network resume: started the bridge service"
        OPEN, SWITCH -> null
    }

    /** The line for a start Android refused. [BOOT] names no exception here; its log call carries the throwable. */
    fun refusedLine(exceptionClass: String, message: String?): String = when (this) {
        BOOT -> "boot: the system refused to start the bridge service"
        OPEN -> "open: the system refused to start the bridge service: $exceptionClass"
        SWITCH -> "bridge start refused: $exceptionClass: $message"
        NETWORK_RESUME -> "network resume: the system refused the start: $exceptionClass: $message"
    }
}

/**
 * The one place that asks Android to start [BridgeService]. A start the system refuses (a foreground-service start from the
 * background can be denied on Android 12+) is only logged. True when the request went through.
 */
fun requestServiceStart(context: Context, origin: StartOrigin): Boolean {
    try {
        val intent = Intent(context, BridgeService::class.java)
        origin.reason?.let { intent.putExtra(EXTRA_START_REASON, it.wire) }
        ContextCompat.startForegroundService(context, intent)
    } catch (t: Throwable) {
        t.rethrowIfCancellation()
        val line = origin.refusedLine(t.javaClass.name, t.message)
        if (origin == StartOrigin.BOOT) Log.w(origin.tag, line, t) else Log.w(origin.tag, line)
        return false
    }
    origin.startedLine()?.let { Log.i(origin.tag, it) }
    return true
}
