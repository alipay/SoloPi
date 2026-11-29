package com.alipay.pi.ui.chat

import com.alipay.pi.data.model.SoloPiSettings
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryWechatUserIntentTest {
    @Test fun acceptsOnlyExplicitFullRecipientInDirectSendInstruction() {
        assertTrue(explicitWechatRecipientMatches("请通过副屏微信给林星（青禾）发送一次消息", "林星(青禾)"))
        assertTrue(explicitWechatRecipientMatches("用微信给林星发消息，稍后联系", "林星"))
        assertTrue(explicitWechatRecipientMatches("帮我给林星说一声", "林星"))
        assertTrue(explicitWechatRecipientMatches("打开微信，进入给青禾发消息，说你好", "林星（青禾）"))
    }

    @Test fun ocrMisreadOrModelInventedFullNameCannotProveUserTarget() {
        assertFalse(explicitWechatRecipientMatches("用微信给青禾发消息", "林星(青木)"))
        assertFalse(explicitWechatRecipientMatches("给林星（青禾）发消息", "林星(青木)"))
        assertFalse(explicitWechatRecipientMatches("给青发消息", "林星(青禾)"))
        assertFalse(explicitWechatRecipientMatches("给 A B 发消息", "AB"))
    }

    @Test fun routesExplicitWechatSendsAndRequiresTheWholeRecipient() {
        val requests = listOf("在微信给太玄发：你好", "给太玄发微信：你好", "微信发送消息给太玄：你好",
            "请发一条微信消息给太玄，晚上见", "发微信给太玄：你好")
        for (request in requests) {
            assertTrue(request, isDirectWechatSend(request))
            assertTrue(request, explicitWechatRecipientMatches(request, "太玄"))
            assertFalse(request, explicitWechatRecipientMatches(request, "太"))
        }
        assertFalse(isDirectWechatSend("怎么在微信给太玄发消息？"))
        assertFalse(isDirectWechatSend("不要在微信给太玄发消息"))
        assertFalse(isDirectWechatSend("给太玄发邮件：微信用不了"))
        assertFalse(explicitWechatRecipientMatches("微信发送消息给太玄哥：你好", "太玄"))
    }

    @Test fun routesColloquialSendAndMatchesExplicitlySeparatedRecipient() {
        for (request in listOf("打开微信发条消息给太玄：会议改到明天",
            "请用微信发个消息给太玄，会议改到明天", "微信发一个消息给太玄：会见时间不变")) {
            assertTrue(request, isDirectWechatSend(request))
            assertTrue(request, explicitWechatRecipientMatches(request, "林星（太玄）"))
            assertFalse(request, explicitWechatRecipientMatches(request, "太玄哥"))
        }
    }

    @Test fun inlineBodyEnablesWechatFocusAndBindsTheOriginalRecipientAndText() {
        val body = "你好，明天见！"
        for (request in listOf("给青禾发个微信说$body", "请给青禾发一条微信消息说：$body")) {
            val directSend = isDirectWechatSend(request)
            assertTrue(request, directSend)
            assertEquals(
                SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS,
                chatSecondaryDisplayFocusMode(SoloPiSettings(), directSend),
            )
            assertTrue(explicitWechatRecipientMatches(request, "林星（青禾）", body))
            assertFalse(explicitWechatRecipientMatches(request, "林星（青木）", body))
            assertFalse(explicitWechatRecipientMatches(request, "青禾", "你好,明天见!"))
            assertFalse(explicitWechatRecipientMatches(request, "青禾"))
        }
        assertFalse(isDirectWechatSend("给青禾发个消息说$body"))
        assertFalse(isDirectWechatSend("给青禾发个钉钉消息说$body"))
        assertFalse(isDirectWechatSend("给青禾发个微信说："))
        assertFalse(isDirectWechatSend("不要给青禾发个微信说$body"))
    }

    @Test fun compactGreetingBindsBothRecipientAndOriginalText() {
        val request = "打开微信发条消息给太玄你好"
        assertTrue(isDirectWechatSend(request))
        assertTrue(explicitWechatRecipientMatches(request, "太玄", "你好"))
        assertTrue(explicitWechatRecipientMatches(request, "林星（太玄）", "你好"))
        assertTrue(explicitWechatRecipientMatches("微信发个消息给太玄 早上好", "太玄", "早上好"))
        assertFalse(explicitWechatRecipientMatches(request, "太玄", "您好"))
        assertFalse(explicitWechatRecipientMatches(request, "太玄", "你好！"))
        assertFalse(explicitWechatRecipientMatches(request, "太玄"))
        assertFalse(explicitWechatRecipientMatches(request, "太玄你好", "您好"))
        assertFalse(explicitWechatRecipientMatches(request, "太玄（客服）", "你好"))
    }

    @Test fun compactGreetingKeepsTheWholeColloquialMessage() {
        val request = "打开微信发条消息给太玄你好呀"
        assertTrue(isDirectWechatSend(request))
        assertTrue(explicitWechatRecipientMatches(request, "林星（太玄）", "你好呀"))
        assertFalse(explicitWechatRecipientMatches(request, "林星（太玄）", "你好"))
        assertFalse(explicitWechatRecipientMatches(request, "太玄你好", "呀"))
    }

    @Test fun compactGreetingRejectsAmbiguousOrUnrelatedSend() {
        assertFalse(explicitWechatRecipientMatches("打开微信发条消息给太玄哥你好", "太玄", "你好"))
        assertFalse(explicitWechatRecipientMatches("打开微信发条消息给太玄你好你好", "太玄你好", "你好"))
        assertFalse(explicitWechatRecipientMatches("打开微信发条消息给太玄明天见", "太玄", "明天见"))
        assertFalse(explicitWechatRecipientMatches("打开微信发条消息给太玄和林星你好", "太玄", "你好"))
        assertFalse(explicitWechatRecipientMatches("不要打开微信发条消息给太玄你好", "太玄", "你好"))
        assertFalse(isDirectWechatSend("怎么在微信发条消息给太玄你好"))
    }

    @Test fun ambiguousOrNegativePhrasingFailsClosed() {
        assertFalse(explicitWechatRecipientMatches("不要给林星发消息", "林星"))
        assertFalse(explicitWechatRecipientMatches("给林星发消息，不要发送", "林星"))
        assertFalse(explicitWechatRecipientMatches("先咨询林星，再给林星发消息", "林星"))
        assertFalse(explicitWechatRecipientMatches("只观察林星", "林星"))
        assertFalse(explicitWechatRecipientMatches("", "林星"))
        assertFalse(explicitWechatRecipientMatches("给林星发消息", ""))
    }
}
