package com.alipay.pi.cli

import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CliProtocolTest {
    @Test
    fun successUsesStableEnvelope() {
        val data = JsonObject().apply { addProperty("value", "中文") }
        val response = CliProtocol.success("r1", "completed", data)

        assertEquals("1.0", response["protocolVersion"].asString)
        assertTrue(response["ok"].asBoolean)
        assertEquals("r1", response["requestId"].asString)
        assertEquals("r1", response["request_id"].asString)
        assertEquals("中文", response["data"].asJsonObject["value"].asString)
    }

    @Test
    fun errorUsesCodeAndMessage() {
        val response = CliProtocol.error("r2", "NOT_FOUND", "missing")

        assertFalse(response["ok"].asBoolean)
        assertEquals("r2", response["requestId"].asString)
        assertEquals("failed", response["status"].asString)
        assertEquals("NOT_FOUND", response["error"].asJsonObject["code"].asString)
        assertEquals("missing", response["error"].asJsonObject["message"].asString)
    }

    @Test
    fun onlyCurrentOrAbsentVersionIsSupported() {
        assertTrue(CliProtocol.isSupported(null))
        assertTrue(CliProtocol.isSupported("1.0"))
        assertFalse(CliProtocol.isSupported("2.0"))
    }

    @Test
    fun explicitToolErrorIsFailure() {
        assertTrue(CliProtocol.isToolFailure(ToolResult("id", "failed", isError = true)))
    }

    @Test
    fun legacyJsonSuccessFalseIsFailure() {
        assertTrue(
            CliProtocol.isToolFailure(
                ToolResult("id", """{"success":false,"message":"not found"}""")
            )
        )
    }

    @Test
    fun successfulOrUnstructuredContentRemainsSuccessful() {
        assertFalse(CliProtocol.isToolFailure(ToolResult("id", """{"success":true}""")))
        assertFalse(CliProtocol.isToolFailure(ToolResult("id", "plain result")))
    }
}
