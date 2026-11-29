package com.alipay.pi.workflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SoloPiWorkflowUriTest {

    @Test
    fun parsesAllLegacyActions() {
        val actions = listOf("record", "replay", "performance", "config", "status", "stress", "screen-record", "history", "video-analysis", "scan", "plugin", "harness", "agent")

        actions.forEach { action ->
            assertEquals(action, SoloPiWorkflowUri.parse("solopi://startaction/$action").action.wireName)
        }
    }

    @Test
    fun percentDecodesParameters() {
        val request = SoloPiWorkflowUri.parse(
            "solopi://startaction/replay?replayMode=normal&caseName=Login%20smoke%20%E4%B8%AD%E6%96%87"
        )

        assertEquals("normal", request.parameters["replayMode"])
        assertEquals("Login smoke 中文", request.parameters["caseName"])
    }

    @Test
    fun rejectsDuplicateParameters() {
        assertThrows(IllegalArgumentException::class.java) {
            SoloPiWorkflowUri.parse("solopi://startaction/status?type=status&type=page")
        }
    }

    @Test
    fun rejectsWrongSchemeOrHost() {
        assertThrows(IllegalArgumentException::class.java) {
            SoloPiWorkflowUri.parse("https://startaction/status?type=status")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SoloPiWorkflowUri.parse("solopi://other/status?type=status")
        }
    }

    @Test
    fun rejectsExtraPathSegments() {
        assertThrows(IllegalArgumentException::class.java) {
            SoloPiWorkflowUri.parse("solopi://startaction/status/extra?type=status")
        }
    }

    @Test
    fun rejectsMalformedPercentEncoding() {
        assertThrows(IllegalArgumentException::class.java) {
            SoloPiWorkflowUri.parse("solopi://startaction/replay?caseName=%ZZ")
        }
    }

    @Test
    fun rejectsOversizedParameterValue() {
        assertThrows(IllegalArgumentException::class.java) {
            SoloPiWorkflowUri.parse("solopi://startaction/config?key=value&value=${"x".repeat(10_001)}")
        }
    }

    @Test
    fun rejectsAuthorityOrFragmentSmuggling() {
        assertThrows(IllegalArgumentException::class.java) {
            SoloPiWorkflowUri.parse("solopi://user@startaction/status?type=status")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SoloPiWorkflowUri.parse("solopi://startaction:123/status?type=status")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SoloPiWorkflowUri.parse("solopi://startaction/status?type=status#fragment")
        }
    }
}
