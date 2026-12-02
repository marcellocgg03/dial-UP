package dev.t2u.upnp

/**
 * Where the pure-JVM modules report what happened. :app maps it onto EvidenceLog.event; tests use
 * [NoEvents] or a list collector. Implementations must not throw (callers still guard against it).
 * Never put signed URLs, tokens or pairing codes into [fields].
 */
fun interface EventSink {
    fun event(kind: String, fields: Map<String, Any?>)
}

/** An [EventSink] that drops everything. */
val NoEvents: EventSink = EventSink { _, _ -> }

/**
 * Reports an event and swallows an exception from the sink, so a failing sink never breaks its caller. It is the catch
 * the call sites write by hand today (`Exception`, not `Throwable`: an Error still goes on). [EventSink.event] is not
 * suspending, so there is no cancellation to pass on.
 */
fun EventSink.safeEvent(kind: String, fields: Map<String, Any?>) {
    try {
        event(kind, fields)
    } catch (_: Exception) {
        // an event sink must not break its caller
    }
}
