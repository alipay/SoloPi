package com.alipay.pi.ui.chat

import com.alipay.pi.testing.TestOperationGate
import java.text.Normalizer
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Original user input for this one chat execution; model tool arguments cannot alter it. */
internal class SecondaryWechatUserIntent(
    val original: String,
    val sendLease: TestOperationGate.PhoneActionLease? = null
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SecondaryWechatUserIntent>

    val directSend = isDirectWechatSend(original)
}

private const val DIRECT_PREFIX = "(?:请帮我|帮我|麻烦|请|打开微信|进入|使用|通过|用|在|副屏|微信上|微信中|微信|SoloPi)"
private const val POLITE_PREFIX = "(?:(?:请帮我|帮我|麻烦|请)[\\s,，]*)*"
private const val WECHAT_PREFIX = "(?:在|用|通过|使用|打开)?\\s*(?:副屏)?微信(?:上|中)?[\\s,，]*"
private const val SEND_QUANTITY = "(?:一?[条个])?"
private const val SEND_MESSAGE = "发(?:送)?$SEND_QUANTITY(?:微信)?消息"
private const val SEND_WECHAT = "发(?:送)?${SEND_QUANTITY}微信"
private const val RECIPIENT = "[^:：,，。!?！？\\r\\n]{1,200}?"
private const val RECIPIENT_END = "(?=\\s*(?:$|[:：,，。]))"
private val negativeDirective = Regex("不要|别发|不发|禁止|不许|请勿|暂不|无需|取消")
private val directWechatSend = Regex(
    "^(?:$POLITE_PREFIX$WECHAT_PREFIX(?:给\\s*$RECIPIENT\\s*(?:发|说)|$SEND_MESSAGE\\s*给\\s*$RECIPIENT$RECIPIENT_END)" +
        "|${POLITE_PREFIX}给\\s*$RECIPIENT\\s*$SEND_WECHAT(?:消息)?$RECIPIENT_END" +
        "|$POLITE_PREFIX$SEND_WECHAT(?:消息)?\\s*给\\s*$RECIPIENT$RECIPIENT_END)"
)
private val wechatSendWithInlineBody = Regex(
    "${POLITE_PREFIX}给\\s*($RECIPIENT)\\s*$SEND_WECHAT(?:消息)?\\s*说\\s*[:：]?\\s*([^\\s:：].*)"
)
private val standaloneGreetings = listOf("你好呀", "你好", "您好", "哈喽", "早上好", "晚上好", "早安", "晚安")
private val compactGreeting = Regex(
    "^$POLITE_PREFIX$WECHAT_PREFIX$SEND_MESSAGE\\s*给\\s*([\\p{L}\\p{N}·()]{2,80}?)\\s*" +
        "(${standaloneGreetings.joinToString("|")})$"
)

internal fun isDirectWechatSend(original: String): Boolean {
    val input = Normalizer.normalize(original, Normalizer.Form.NFKC).trim()
    return !negativeDirective.containsMatchIn(input) &&
        (directWechatSend.containsMatchIn(input) || wechatSendWithInlineBody.matches(original.trim()))
}

/**
 * Match the exact title or full parenthesized alias. A greeting without a separator also
 * requires the proposed message to equal the original greeting. The caller still verifies the title.
 */
internal fun explicitWechatRecipientMatches(original: String, contact: String, outgoingText: String? = null): Boolean {
    val input = Normalizer.normalize(original, Normalizer.Form.NFKC).trim()
    val name = Normalizer.normalize(contact, Normalizer.Form.NFKC).trim()
    if (name.isBlank() || name.length > 200 || name.any(Char::isISOControl)) return false
    // A negative directive anywhere makes this simple grammar ambiguous.
    if (negativeDirective.containsMatchIn(input)) return false
    val alias = Regex("^.+\\(([^()]+)\\)$").matchEntire(name)?.groupValues?.get(1)
        ?.takeIf { it.length >= 2 && it == it.trim() }
    val targets = listOfNotNull(name, alias).distinct()
    wechatSendWithInlineBody.matchEntire(original.trim())?.let { match ->
        val (recipient, body) = match.destructured
        return Normalizer.normalize(recipient, Normalizer.Form.NFKC).trim() in targets && outgoingText == body
    }
    compactGreeting.matchEntire(input)?.let { match ->
        val (recipient, greeting) = match.destructured
        return recipient in targets && outgoingText == greeting && standaloneGreetings.none { recipient.endsWith(it) }
    }
    return targets.any { target ->
        val exact = Regex.escape(target)
        Regex("^(?:$DIRECT_PREFIX[\\s,，]*)*给\\s*$exact\\s*(?:发|说)").containsMatchIn(input) ||
            Regex("^(?:$DIRECT_PREFIX[\\s,，]*)*$SEND_MESSAGE\\s*给\\s*$exact$RECIPIENT_END").containsMatchIn(input) ||
            Regex("^$POLITE_PREFIX$SEND_WECHAT\\s*给\\s*$exact$RECIPIENT_END").containsMatchIn(input)
    }
}
