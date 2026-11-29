package com.alipay.pi.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SoloPiCompatibilityCatalogTest {
    @Test
    fun coversEveryPluginArtifactShippedBySoloPiSource() {
        assertEquals(
            setOf("hulu_imageCompare", "hulu_screenRecord", "minicap", "scrcpytouch"),
            SoloPiCompatibilityCatalog.capabilities.map { it.sourcePluginId }.toSet()
        )
        assertEquals(
            setOf(
                "hulu_imageCompare.zip",
                "hulu_imageCompare_v7a.zip",
                "hulu_imageCompare_v8a.zip",
                "hulu_minicap_7.zip",
                "hulu_screenRecord_armeabi.zip",
                "hulu_screenRecord_v7a.zip",
                "hulu_screenRecord_v8a.zip",
                "scrcpytouch.zip"
            ),
            SoloPiCompatibilityCatalog.capabilities.flatMap { it.sourceArtifacts }.toSet()
        )
    }

    @Test
    fun everyLegacyPluginHasAnAuditedCallableReplacement() {
        assertEquals(
            SoloPiCompatibilityCatalog.capabilities.size,
            SoloPiCompatibilityCatalog.capabilities.map { it.sourcePluginId }.distinct().size
        )
        SoloPiCompatibilityCatalog.capabilities.forEach { capability ->
            assertEquals(SoloPiCompatibilityCapability.STATUS_BUILT_IN, capability.status)
            assertTrue(capability.replacement.isNotBlank())
            assertTrue(capability.replacementTools.isNotEmpty())
            assertTrue(capability.replacementTools.all { it.isNotBlank() })
        }
        assertEquals(
            "unsigned_dynamic_code_rejected",
            SoloPiCompatibilityCatalog.DYNAMIC_CODE_POLICY
        )
    }
}
