package com.alipay.pi.testing

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class LegacySourceMetadataTest {
    @Test fun `preserves source fields and normalizes object settings`() {
        val input = JsonParser.parseString("""{"targetAppLabel":"Target","recordMode":"ide_record","advanceSettings":{"params":[]},"priority":1}""").asJsonObject
        val stored = requireNotNull(LegacySourceMetadata.fromImport(input))
        assertEquals("Target", stored.get("targetAppLabel").asString)
        assertEquals("ide_record", stored.get("recordMode").asString)
        assertEquals(JsonParser.parseString("""{"params":[]}"""), JsonParser.parseString(stored.get("advanceSettings").asString))
        assertEquals(1, stored.get("priority").asInt)
        assertEquals(stored, LegacySourceMetadata.parseStored(stored.toString()))
    }

    @Test fun `defaults missing fields and refuses invalid source or stored values`() {
        val defaults = requireNotNull(LegacySourceMetadata.fromImport(JsonParser.parseString("{}").asJsonObject))
        assertTrue(defaults.get("targetAppLabel").isJsonNull)
        assertEquals(2, defaults.get("priority").asInt)
        assertEquals(defaults, LegacySourceMetadata.parseStored(defaults.toString()))
        for (input in listOf("""{"priority":3}""", """{"priority":1.5}""", """{"recordMode":false}""", """{"advanceSettings":[]}""")) {
            assertNull(LegacySourceMetadata.fromImport(JsonParser.parseString(input).asJsonObject))
        }
        assertNull(LegacySourceMetadata.parseStored("{}"))
        assertNull(LegacySourceMetadata.parseStored("not json"))
    }
}
