// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.dialup.app

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class AfterSettingsWritesTest {
    @Test
    @DisplayName("work that follows a settings change sees the write and runs off the calling thread")
    fun seesTheWriteAndLeavesTheCallingThread() = runBlocking<Unit> {
        val written = AtomicBoolean(false)
        SettingsWriter.post {
            Thread.sleep(150)
            written.set(true)
        }
        val caller = Thread.currentThread()

        afterSettingsWrites {
            assertTrue(written.get(), "ran before the write posted ahead of it")
            assertNotSame(caller, Thread.currentThread(), "ran on the calling thread, which is the main thread in the app")
        }
    }
}
