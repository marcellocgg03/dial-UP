package dev.t2u.media

// How a pipe attempt's input is opened. GPL-3.0-only.

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class OpenInputTest {
    @Test
    fun anInputThatReturnsGivesReadyWithTheSameArgs() = runBlocking {
        val result = PipeAttempt("a", input = { listOf("-i", "x") }).openInput()
        assertIs<InputResult.Ready>(result)
        assertEquals(listOf("-i", "x"), result.args)
    }

    @Test
    fun anInputThatThrowsGivesFailedWithItsMessage() = runBlocking {
        val result = PipeAttempt("a", input = { throw IOException("boom") }).openInput()
        assertIs<InputResult.Failed>(result)
        assertEquals("boom", result.message)
    }

    @Test
    fun anExceptionWithoutAMessageGivesFailedWithItsSimpleClassName() = runBlocking {
        val result = PipeAttempt("a", input = { throw IllegalStateException() }).openInput()
        assertIs<InputResult.Failed>(result)
        assertEquals("IllegalStateException", result.message)
    }

    @Test
    fun cancellationEscapesOpenInput() {
        val cancel = CancellationException("stop")
        val thrown = assertFailsWith<CancellationException> {
            runBlocking { PipeAttempt("a", input = { throw cancel }).openInput() }
        }
        assertEquals("stop", thrown.message)
    }

    @Test
    fun openInputNeverCallsRelease() = runBlocking {
        var released = 0
        PipeAttempt("ok", input = { listOf("-i") }, release = { released++ }).openInput()
        PipeAttempt("bad", input = { throw IOException("boom") }, release = { released++ }).openInput()
        assertEquals(0, released)
    }

    private fun request(attempts: Int): PipeRequest {
        val call = Proxy.newProxyInstance(
            ApplicationCall::class.java.classLoader,
            arrayOf(ApplicationCall::class.java),
        ) { _, _, _ -> error("the call is not used here") } as ApplicationCall
        return PipeRequest(
            call = call,
            entry = StreamEntry(StreamSource.FileSource(File("x")), "adts", "audio/aac", "x"),
            token = "t",
            out = Outcome(),
            attempts = List(attempts) { PipeAttempt("attempt $it", input = { emptyList() }) },
            launcher = PipeLauncher { error("not started here") },
            tail = emptyList(),
        )
    }

    @Test
    fun theFailureLineStartsWithTheNameWhenThereAreTwoAttempts() {
        assertEquals(failureLine("n", "detail", true), request(2).failure("n", "detail"))
        assertEquals("n: detail", request(2).failure("n", "detail"))
    }

    @Test
    fun theFailureLineHasNoNameWithOneAttempt() {
        assertEquals(failureLine("n", "detail", false), request(1).failure("n", "detail"))
        assertEquals("detail", request(1).failure("n", "detail"))
    }
}
