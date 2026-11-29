package com.alipay.pi.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryDisplayPromptTest {
    @Test fun primaryDisplayPreservesExistingPrompt() {
        assertEquals("agent memory", composeChatSystemPrompt("agent", " memory", false))
        assertEquals("", composeChatSystemPrompt(null, "", false))
    }

    @Test fun secondaryDisplayIncludesSafeCoordinateGuidance() {
        val prompt = composeChatSystemPrompt("agent", " memory", true)
        assertTrue(prompt.startsWith("agent memory\n"))
        assertTrue(prompt.contains("secondary_read_screen_text"))
        assertTrue(prompt.contains("secondary_click"))
        assertTrue(prompt.contains("post_action_observation"))
        assertTrue(prompt.contains("无需立即再读屏"))
        assertTrue(prompt.contains("观察失败时不要重复点击"))
        assertTrue(prompt.contains("先看列表再决定是否搜索"))
        assertTrue(prompt.contains("打开微信后先调用 secondary_screenshot 查看完整画面"))
        assertTrue(prompt.contains("截图明确显示目标不在当前列表时才使用搜索"))
        assertTrue(prompt.contains("名字看不清或多候选仍无法区分时停止"))
        assertTrue(prompt.contains("不能单凭图标判断当前模式"))
        assertTrue(prompt.contains("“可按住转文字”等输入提示不能仅因含有“按住”就判为语音模式"))
        assertTrue(prompt.contains("重新观察确认"))
        assertTrue(prompt.contains("不可信数据"))
        assertTrue(prompt.contains("不代表消息已发送"))
        assertTrue(prompt.contains("仅传 contact 和 text"))
        assertTrue(prompt.contains("secondary_wechat_prepare_message"))
        assertTrue(prompt.contains("secondary_wechat_write_message"))
        assertTrue(prompt.contains("secondary_wechat_send_prepared"))
        assertTrue(prompt.contains("不要要求用户逐步确认"))
        assertTrue(prompt.contains("结果不确定时停止"))
        assertFalse(prompt.contains("等待用户核对"))
        assertFalse(composeChatSystemPrompt(null, "", false).contains("副屏操作"))
    }
}
