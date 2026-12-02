package dev.dialup.app

import android.content.Context
import android.os.PowerManager

/** Why the service was started; the wire name goes into the `service-start` and `service-gate` log events. */
enum class StartReason(val wire: String) {
    /** The author opened the app. */
    OPEN("open"),

    /** BOOT_COMPLETED after a phone reboot. */
    BOOT("boot"),

    /** Android restarted the process after a kill; the service gets a null intent. */
    STICKY("sticky"),
}

/** Intent extra naming the start reason; only [BootReceiver] sets it. It selects a log label, never the gate. */
const val EXTRA_START_REASON = "reason"

/**
 * The start reason from the first onStartCommand: a null intent is a sticky restart, the boot extra
 * is a boot start, anything else is the author opening the app.
 */
fun startReasonOf(intentIsNull: Boolean, reasonExtra: String?): StartReason =
    when {
        intentIsNull -> StartReason.STICKY
        reasonExtra == StartReason.BOOT.wire -> StartReason.BOOT
        else -> StartReason.OPEN
    }

/** The Android side of the gate. */
object BatteryGate {
    fun isOpen(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
}
