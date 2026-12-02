// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.upnp

import kotlin.coroutines.cancellation.CancellationException

/**
 * The rule for a broad catch: call this first, so cancellation always goes on and nothing else is thrown.
 * `catch (e: Exception) { e.rethrowIfCancellation(); ... }` acts like a separate `catch (e: CancellationException) { throw e }`
 * arm before it.
 */
fun Throwable.rethrowIfCancellation() {
    if (this is CancellationException) throw this
}
