package dev.t2u.upnp

// Original Kotlin tests, GPL-3.0-only: the contract of the event-sink guard (EventSink.safeEvent).

import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EventSinkTest {
    @Test
    fun `kind and fields reach the sink unchanged`() {
        val seen = mutableListOf<Pair<String, Map<String, Any?>>>()
        val sink = EventSink { kind, fields -> seen += kind to fields }
        val fields = mapOf<String, Any?>("a" to 1, "b" to null)
        sink.safeEvent("some-kind", fields)
        assertEquals(1, seen.size)
        assertEquals("some-kind", seen[0].first)
        assertEquals(fields, seen[0].second)
    }

    @Test
    fun `a sink that throws an exception does not reach the caller`() {
        EventSink { _, _ -> throw RuntimeException("boom") }.safeEvent("k", emptyMap())
        EventSink { _, _ -> throw IllegalStateException("boom") }.safeEvent("k", emptyMap())
        EventSink { _, _ -> throw CancellationException("boom") }.safeEvent("k", emptyMap())
    }

    @Test
    fun `a sink that throws an error still reaches the caller`() {
        val sink = EventSink { _, _ -> throw AssertionError("boom") }
        assertFailsWith<AssertionError> { sink.safeEvent("k", emptyMap()) }
    }
}
