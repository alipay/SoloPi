package com.alipay.pi.skill.builtin

import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PermissionAlertRetryTest {
    private fun result(content: String, error: Boolean = false) = ToolResult("test", content, error)
    private val stale = result("""{"success":false,"code":"stale_element"}""")

    @Test fun freshScanAfterStaleCanSucceed() = runBlocking {
        var scans = 0
        var pauses = 0
        val actual = retryPermissionAlertBeforeDispatch("test", { pauses++ }) {
            if (++scans == 1) stale else result("""{"success":true,"clicked":true}""")
        }
        assertEquals(2, scans)
        assertEquals(1, pauses)
        assertEquals(true, JsonParser.parseString(actual.content).asJsonObject.get("clicked").asBoolean)
    }

    @Test fun repeatedStaleStopsAndDisablesOuterRetry() = runBlocking {
        var scans = 0
        val actual = retryPermissionAlertBeforeDispatch("test", {}) { scans++; stale }
        assertEquals(3, scans)
        val json = JsonParser.parseString(actual.content).asJsonObject
        assertFalse(json.get("success").asBoolean)
        assertFalse(json.get("retryable").asBoolean)
    }

    @Test fun uncertainOrOtherFailureIsNeverRepeated() = runBlocking {
        val outcomes = listOf(
            result("""{"success":false,"retryable":false}"""),
            result("""{"success":false,"code":"ambiguous"}"""),
            result("""{"success":false,"code":"stale_element"}""", error = true),
            result("""{"success":true,"clicked":true}""")
        )
        for (outcome in outcomes) {
            var scans = 0
            val actual = retryPermissionAlertBeforeDispatch("test", { error("unexpected pause") }) {
                scans++; outcome
            }
            assertEquals(1, scans)
            assertEquals(outcome, actual)
        }
    }
}
