package com.alipay.pi.wechat

import com.alipay.pi.ui.chat.ReviewRect
import com.alipay.pi.ui.chat.WechatOcrLine
import com.alipay.pi.ui.chat.wechatContactFromProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SecondaryWechatProfileEvidenceTest {
    private val app = ReviewRect(0, 0, 1080, 2400)
    private val name = WechatOcrLine("联调联系人（测试）", ReviewRect(255, 319, 640, 367), "CHINESE")
    private val id = WechatOcrLine("微信号：wxid_SoloPiTest", ReviewRect(268, 404, 755, 442), "CHINESE")
    private val action = WechatOcrLine("发 消息", ReviewRect(450, 1200, 612, 1257), "CHINESE")
    private val profile = "com.tencent.mm/.plugin.profile.ui.ContactInfoUI"

    @Test fun exactProfileNameAndUniqueIdAreRecognized() {
        val expected = ObservedWechatContact("联调联系人(测试)", "wxid_SoloPiTest")
        assertEquals(expected, wechatContactFromProfile(listOf(name, id, action), app, expected.displayName))
        val label = id.copy(text = "微信号:", bounds = ReviewRect(268, 404, 376, 442))
        val value = WechatOcrLine("wxid_SoloPiTest", ReviewRect(388, 407, 620, 442), "LATIN")
        assertEquals(expected, wechatContactFromProfile(listOf(name, label, value, action), app, expected.displayName))
        val withIcons = listOf(name.copy(text = "联 调联系人 （ 测试）&"), id, action.copy(text = ")发消息"))
        assertEquals(expected, wechatContactFromProfile(withIcons, app, expected.displayName))
        assertEquals(expected, wechatContactFromProfile(listOf(name, id), app, expected.displayName,
            fromPrivateChat = true))
    }

    @Test fun conflictingOcrOrWrongProfileCannotSupplyAnIdentity() {
        val conflictingId = id.copy(text = "微信号:wxid_Different", engine = "LATIN")
        val cases = listOf(
            listOf(name, id),
            listOf(name, id, conflictingId, action),
            listOf(name, id, id.copy(bounds = ReviewRect(268, 450, 755, 482)), action),
            listOf(name, id.copy(text = "微信号:ｗxid_SoloPiTest"), action),
            listOf(name, id.copy(bounds = ReviewRect(268, 700, 755, 743)), action),
            listOf(name.copy(text = "${name.text}不同"), id, action),
            listOf(name, id, action.copy(text = "转发消息")),
        )
        cases.forEach { assertNull(wechatContactFromProfile(it, app, name.text)) }
        assertNull(wechatContactFromProfile(listOf(name, id, action), app, "同名联系人"))
    }

    @Test fun privateChatProfileAllowsTheUserToConfirmAnOcrNameDifference() {
        val variant = name.copy(text = "联测联系人（测试）")
        assertEquals(
            ObservedWechatContact(name.text, "wxid_SoloPiTest", variant.text),
            wechatContactFromProfile(listOf(variant, id), app, name.text, fromPrivateChat = true),
        )
        assertNull(wechatContactFromProfile(listOf(variant, id, action), app, name.text))
        assertNull(wechatContactFromProfile(listOf(variant, id.copy(text = "微信号"), action), app,
            name.text, fromPrivateChat = true))
    }

    @Test fun sameProfileActivityMustMoveToTheOwnedDisplay() {
        val before = """
            Display #0 (activities from top to bottom):
                topResumedActivity=ActivityRecord{99999 u0 com.alipay.pi/.ui.MainActivity t70}
                * Hist  #0: ActivityRecord{99999 u0 com.alipay.pi/.ui.MainActivity t70}
                * Hist  #2: ActivityRecord{abc12 u0 $profile t24}
                * Hist  #1: ActivityRecord{abc11 u0 com.tencent.mm/.ui.SingleChatInfoUI t24}
            Display #23 (activities from top to bottom):
        """.trimIndent()
        val after = """
            Display #0 (activities from top to bottom):
                topResumedActivity=ActivityRecord{99999 u0 com.alipay.pi/.ui.MainActivity t70}
            Display #23 (activities from top to bottom):
                topResumedActivity=ActivityRecord{abc12 u0 $profile t24}
                mResumedActivity: ActivityRecord{abc12 u0 $profile t24}
                * Hist  #2: ActivityRecord{abc12 u0 $profile t24}
                * Hist  #1: ActivityRecord{abc11 u0 com.tencent.mm/.ui.SingleChatInfoUI t24}
              ResumedActivity: ActivityRecord{99999 u0 com.alipay.pi/.ui.MainActivity t70}
        """.trimIndent()
        val selected = WechatProfileActivity("abc12", 24, fromPrivateChat = true)
        assertEquals(selected, selectedWechatProfileActivity(before, 0))
        assertEquals(selected, currentWechatProfileActivity(after, 23, 0))
        assertNull(currentWechatProfileActivity(after, 0, 0))
        assertNull(currentWechatProfileActivity(after, 23, 10))
        assertNull(currentWechatProfileActivity(after.replace("abc12", "abc13")
            .replace("mResumedActivity: ActivityRecord{abc13", "mResumedActivity: ActivityRecord{abc12"), 23, 0))
        assertEquals(selected.copy(fromPrivateChat = false), currentWechatProfileActivity(after.replace(
            "com.tencent.mm/.ui.SingleChatInfoUI t24", "com.tencent.mm/.ui.GroupChatInfoUI t24"), 23, 0))
        assertNull(selectedWechatProfileActivity(before.replace("t70", "t24"), 0))
    }
}
