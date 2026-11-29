package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayAttemptTraceTest {
    @Test fun capturesCancellationAndBoundsMetadataWithoutArguments() {
        val trace = ReplayAttemptTrace()
        val step = TestStep(id = "s", toolName = "phone_wait", arguments = mapOf("text" to "private-fixture"))
        repeat(260) { index ->
            val event = trace.begin(step, index + 1)
            trace.finish(event, if (index == 0) "cancelled" else "failed", if (index == 1) false else null)
        }
        val raw = trace.json()
        val json = JsonParser.parseString(raw).asJsonObject
        assertFalse(raw.contains("private-fixture"))
        assertTrue(json.get("truncated").asBoolean)
        val attempts = json.getAsJsonArray("attempts")
        assertTrue(attempts.size() in 2..256)
        assertEquals("cancelled", attempts[0].asJsonObject.get("status").asString)
        assertFalse(attempts[1].asJsonObject.get("retryable").asBoolean)
    }
}
