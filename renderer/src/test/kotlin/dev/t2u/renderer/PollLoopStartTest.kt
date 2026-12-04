// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.renderer

// What the polls read before a stop must not count after polling starts again (the idle rule counts across polls).

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

internal class PollLoopStartTest {
    @Test
    @DisplayName("every start of the poll loop calls onStart first, and a stop does not")
    fun onStartRunsOnEachStart() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val starts = AtomicInteger()
            val loop = PollLoop(
                scope = scope,
                interval = { 1_000L },
                mayRun = { true },
                alive = { true },
                tick = {},
                onError = {},
                onStart = { starts.incrementAndGet() },
            )
            loop.start()
            assertEquals(1, starts.get())
            loop.stop()
            assertEquals(1, starts.get())
            loop.start()
            assertEquals(2, starts.get())
            loop.stop()
        } finally {
            scope.cancel()
        }
    }
}
