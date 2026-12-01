package dev.t2u.lounge

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RedactDisconnectBehaviorTest {
    private val named = "MDX_SESSION_DISCONNECT_BEHAVIOR_DISCONNECTED_BY_USER_PLAY_ON_PHONE"

    /** A loungeStatus as it arrives: connectionEventDetails is JSON held in a string. */
    private fun chunk(behavior: String) =
        """[[7,["loungeStatus",{"connectionEventDetails":"{\"disconnectBehavior\":\"$behavior\",\"deviceId\":\"device-secret\"}"}]]]"""

    @Test
    fun aNamedDisconnectBehaviorIsLogged() {
        val out = Redact.text(chunk(named))
        assertTrue(named in out, out)
        assertFalse("device-secret" in out, out)
    }

    @Test
    fun anyOtherValueUnderThatKeyStaysRedacted() {
        val values = listOf(
            "R-token-9",
            "MDX_SESSION_DISCONNECT_BEHAVIOR_",
            "${named}_abc123",
            "abc $named",
        )
        for (value in values) {
            val out = Redact.text(chunk(value))
            assertFalse(value in out, out)
            assertTrue("<redacted len ${value.length}>" in out, out)
        }
    }

    @Test
    fun theNameIsRedactedUnderAnotherSecretKey() {
        val out = Redact.json(Json.parseToJsonElement("""{"ctt":{"disconnectBehavior":"$named"}}""")).toString()
        assertFalse(named in out, out)
    }

    @Test
    fun valuesNestedUnderTheKeyStayRedacted() {
        val out = Redact.json(Json.parseToJsonElement("""{"disconnectBehavior":{"x":"opaque-value"}}""")).toString()
        assertFalse("opaque-value" in out, out)
    }
}
