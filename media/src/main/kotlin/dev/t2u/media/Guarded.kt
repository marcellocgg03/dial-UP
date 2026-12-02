// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.media

import kotlin.coroutines.cancellation.CancellationException

/**
 * The rule for a broad catch: call this first, so cancellation always goes on and nothing else is thrown.
 * `catch (e: Exception) { e.rethrowIfCancellation(); ... }` acts like a separate `catch (e: CancellationException) { throw e }`
 * arm before it. :media has no module dependency, so it keeps this copy.
 */
internal fun Throwable.rethrowIfCancellation() {
    if (this is CancellationException) throw this
}

/**
 * Runs [block]; when it throws anything but cancellation, returns [fallback] instead. Cancellation goes on and [fallback]
 * is not called. [fallback] is evaluated only on failure.
 */
internal inline fun <T> guarded(fallback: () -> T, block: () -> T): T = try {
    block()
} catch (t: Throwable) {
    t.rethrowIfCancellation()
    fallback()
}
