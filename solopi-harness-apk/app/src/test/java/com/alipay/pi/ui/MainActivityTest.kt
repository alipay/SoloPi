package com.alipay.pi.ui

import com.alipay.pi.ui.navigation.BottomNavTab
import org.junit.Assert.assertEquals
import org.junit.Test

class MainActivityTest {
    @Test
    fun navigationExtrasMapToTheirDestinations() {
        val destinations = mapOf(
            "chat" to BottomNavTab.CHAT,
            "record" to BottomNavTab.RECORD,
            "performance" to BottomNavTab.PERFORMANCE,
            "scanner" to BottomNavTab.SCANNER,
            "settings" to BottomNavTab.SETTINGS
        )
        destinations.forEach { (value, expected) ->
            assertEquals(value, expected, navTabFromValue(value))
        }
    }

    @Test
    fun missingOrUnknownNavigationExtraOpensChat() {
        assertEquals(BottomNavTab.CHAT, navTabFromValue(null))
        assertEquals(BottomNavTab.CHAT, navTabFromValue(""))
        assertEquals(BottomNavTab.CHAT, navTabFromValue("unknown"))
    }

    @Test
    fun scannerResultBecomesConcreteAgentRequest() {
        assertEquals(
            "请处理以下扫码结果（QR_CODE）：\nsolopi://startaction/replay?caseName=登录",
            buildScannerAgentMessage(
                "solopi://startaction/replay?caseName=登录",
                "QR_CODE"
            )
        )
    }
}
