package com.alipay.pi.cli

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HarnessEvidenceSanitizerTest {
    @Test
    fun redactsCredentialsAndDeviceIdentifiersInLogText() {
        val sanitized = HarnessEvidenceSanitizer.redactText(
            "Authorization: Basic dXNlcjpwYXNz\ntoken=secret123 serial_number=ABC123 message=ok"
        )

        assertFalse(sanitized.contains("dXNlcjpwYXNz"))
        assertFalse(sanitized.contains("secret123"))
        assertFalse(sanitized.contains("ABC123"))
        assertTrue(sanitized.contains("message=ok"))
    }

    @Test
    fun recursivelyRedactsSensitiveJsonKeysWithoutDroppingEvidence() {
        val sanitized = HarnessEvidenceSanitizer.sanitizeTextEvidence(
            """{"token":"t1","authToken":"a2","sessionToken":"s2","idToken":"i2","clientSecret":"c2","nested":{"androidId":"a1","deviceSerial":"s1","realSn":"r1","message":"Bearer xyz"},"count":2}"""
        )
        val json = JsonParser.parseString(sanitized).asJsonObject

        assertEquals("[REDACTED]", json["token"].asString)
        assertEquals("[REDACTED]", json["authToken"].asString)
        assertEquals("[REDACTED]", json["sessionToken"].asString)
        assertEquals("[REDACTED]", json["idToken"].asString)
        assertEquals("[REDACTED]", json["clientSecret"].asString)
        assertEquals("[REDACTED]", json["nested"].asJsonObject["androidId"].asString)
        assertEquals("[REDACTED]", json["nested"].asJsonObject["deviceSerial"].asString)
        assertEquals("[REDACTED]", json["nested"].asJsonObject["realSn"].asString)
        assertEquals("Bearer [REDACTED]", json["nested"].asJsonObject["message"].asString)
        assertEquals(2, json["count"].asInt)
    }

    @Test
    fun redactsSpacedStableIdentifierLabels() {
        val sanitized = HarnessEvidenceSanitizer.redactText(
            "Device ID: device-value\nAndroid ID = android-value\nSerial Number: serial-value"
        )

        assertFalse(sanitized.contains("device-value"))
        assertFalse(sanitized.contains("android-value"))
        assertFalse(sanitized.contains("serial-value"))
        assertEquals(3, Regex("\\[REDACTED]").findAll(sanitized).count())
    }
}
