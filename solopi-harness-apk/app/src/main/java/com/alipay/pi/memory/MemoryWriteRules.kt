package com.alipay.pi.memory

import com.alipay.pi.data.db.MemoryEntity
import java.text.Normalizer

internal object MemoryWriteRules {
    const val MAX_USER_TEXT = 2_000
    const val MAX_CONTENT = 200
    val kinds = setOf("fact", "preference", "procedure")
    private val spaces = Regex("\\s+")
    private val temporary = Regex("这次|这一次|这回|今天先|仅本次|this time|for today|just this once", RegexOption.IGNORE_CASE)
    private val durable = Regex("以后|从今|长期|平时|每次|一直|默认|今后|always|from now on|usually", RegexOption.IGNORE_CASE)
    private val remember = Regex("记住|记下|记一下|记下来|别忘|记得|记到|记录|保存.*偏好|remember|make a note|save.*(?:memory|preference)", RegexOption.IGNORE_CASE)
    private val forget = Regex("忘掉|忘记|别记|不要记|不用记|删掉|删除|forget|remove|delete|don't remember|do not remember", RegexOption.IGNORE_CASE)
    private val bulk = Regex("全部|所有|全都|everything|all (?:my |the )?memor", RegexOption.IGNORE_CASE)
    private val negatedDelete = Regex("不要删(?:除|掉)|暂不删(?:除|掉)|别删|不要忘记|别忘|(?:do not|don't|never) (?:forget|remove|delete)", RegexOption.IGNORE_CASE)
    private val saveOptOut = Regex("别记|不用记|不要记|无需记录|不用保存|不要保存|不必记|do not (?:remember|save|record)|don.t (?:remember|save|record)|never (?:remember|save|record)", RegexOption.IGNORE_CASE)
    private val workflow = Regex("(?:先.{1,90}(?:再|然后|接着|之后)|步骤|流程|first.{1,90}(?:then|afterwards)|workflow|steps)", RegexOption.IGNORE_CASE)
    private val quoted = Regex("[「『“\"]([^」』”\"\\n]+)[」』”\"]")
    private val numbers = Regex("[0-9]+")
    private val latin = Regex("[a-zA-Z][a-zA-Z0-9._/-]{2,}")
    private val places = Regex("[\\p{IsHan}]{2}(?:小区|大厦|公寓|单元|路|街|巷|栋|室)")
    private val labeledCredentials = Regex(
        "(?:支付密码|密码|口令|验证码|校验码|动态码|安全码|身份证(?:号)?|证件号|银行卡号|信用卡号|密钥|" +
            "\\b(?:password|passphrase|passcode|passwd|otp|pin|cvv|cvc|(?:verification|security) code|api[ _-]?key|access[ _-]?token)\\b)" +
            "(?:\\s*[:=：]|\\s+(?:is|was)\\b|\\s*(?:就是|是|为))?\\s*[\\\"']?[A-Za-z0-9!@#$%^&*_.-]{3,}",
        RegexOption.IGNORE_CASE
    )
    private val labeledCheck = Regex("(?:验证码|动态码|校验码|安全码|支付密码|口令|密码)[:：=是为]?[0-9]{3,}")
    private val apiToken = Regex("(?:\\b(?:sk-|sk_|gh[pousr]_|github_pat_|xox[baprs]-|AIza|AKIA|Bearer\\s+)[A-Za-z0-9_-]{10,}|-----BEGIN [A-Z ]*PRIVATE KEY-----)", RegexOption.IGNORE_CASE)
    private val digits = Regex("(?<![0-9])[0-9](?:[ -]?[0-9]){12,18}[Xx]?(?![0-9])")
    private val chinaId = Regex("[1-9][0-9]{5}(?:19|20)[0-9]{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12][0-9]|3[01])[0-9]{3}[0-9Xx]")

    fun sensitive(text: String): Boolean {
        val value = normalize(text)
        return labeledCredentials.containsMatchIn(value) || labeledCheck.containsMatchIn(spaces.replace(value, "")) ||
            apiToken.containsMatchIn(value) || digits.findAll(value).any { match ->
                val compact = match.value.filter { it.isLetterOrDigit() }
                chinaId.matches(compact) || luhn(compact)
            }
    }

    fun providedQuote(text: String, quote: String): String? {
        if (text.length > MAX_USER_TEXT || quote.length > 500) return null
        val clean = normalize(quote)
        return clean.takeIf { it.length >= 2 && normalize(text).contains(it) && !sensitive(it) }
    }

    fun allowsExplicitSave(quote: String): Boolean = !forget.containsMatchIn(quote) &&
        (remember.containsMatchIn(quote) || durable.containsMatchIn(quote))

    fun blocksSave(text: String): Boolean = saveOptOut.containsMatchIn(text)

    fun kind(requested: String, quote: String, content: String): String =
        if (requested == "procedure" || workflow.containsMatchIn(quote) || workflow.containsMatchIn(content)) "procedure" else requested

    fun isTemporary(quote: String): Boolean = temporary.containsMatchIn(quote) && !durable.containsMatchIn(quote)

    fun forgets(quote: String): Boolean = forget.containsMatchIn(quote) && !bulk.containsMatchIn(quote) &&
        !negatedDelete.containsMatchIn(quote)

    fun permitsWrite(topic: String, content: String, keywords: String, quote: String): Boolean {
        if (topic.length !in 1..90 || content.length !in 1..MAX_CONTENT || keywords.length > 240) return false
        if (isTemporary(quote) || forgets(quote) || listOf(topic, content, keywords, quote).any(::sensitive)) return false
        val reference = normalize(quote)
        val summary = normalize(content)
        val concrete = quoted.findAll(summary).map { it.groupValues[1] } + numbers.findAll(summary).map { it.value } +
            latin.findAll(summary).map { it.value }.filterNot { it.lowercase() in SUMMARY_WORDS } + places.findAll(summary).map { it.value }
        if (concrete.any { !reference.contains(it, ignoreCase = true) }) return false
        val compact = neutralWording.replace(summary, "").replace(summaryPunctuation, "")
        val evidence = normalize(quote).replace(summaryPunctuation, "")
        if (compact.length < 2) return false
        return evidence.contains(compact, ignoreCase = true) || isGroundedSummary(summary, reference)
    }

    fun identifies(memory: MemoryEntity, quote: String): Boolean {
        val target = forget.replace(normalize(quote), " ").trim(' ', '。', '，', '.', '!', '！', ':', '：')
        if (target.length < 2) return false
        return memory.topic.length >= 2 && target.contains(memory.topic, ignoreCase = true) || sharesContent(memory.content, target)
    }

    fun normalize(text: String): String = spaces.replace(Normalizer.normalize(text, Normalizer.Form.NFKC).trim(), " ")

    private fun isGroundedSummary(summary: String, evidence: String): Boolean {
        val candidate = neutralWording.replace(summary, " ")
        val meaning = summaryWords.split(candidate).filter { it.isNotBlank() }
        return meaning.isNotEmpty() && meaning.all { term ->
            val anchor = term.takeIf { it.any { ch -> ch.code in 0x3400..0x9fff } }?.windowed(2).orEmpty()
                .filterNot { it in GENERIC_HAN }
            if (anchor.isEmpty()) evidence.contains(term, ignoreCase = true)
            else anchor.all { evidence.contains(it) }
        }
    }

    private fun sharesContent(first: String, second: String): Boolean {
        val a = summaryWords.split(normalize(first).lowercase()).filter { it.isNotBlank() }
        val b = summaryWords.split(normalize(second).lowercase()).filter { it.isNotBlank() }
        return a.any { left -> b.any { right ->
            if (left.any { it.code in 0x3400..0x9fff }) {
                left.windowed(2).any { token -> token !in GENERIC_HAN && right.contains(token) }
            } else {
                left.length >= 3 && left == right && left !in SUMMARY_WORDS
            }
        } }
    }

    private fun luhn(value: String): Boolean {
        if (value.length !in 13..19 || value.any { !it.isDigit() }) return false
        val sum = value.reversed().mapIndexed { index, digit ->
            val n = digit.digitToInt() * if (index % 2 == 0) 1 else 2
            if (n > 9) n - 9 else n
        }.sum()
        return sum % 10 == 0
    }

    private val SUMMARY_WORDS = setOf("user", "prefers", "likes", "always", "uses", "does", "not", "the", "with", "wants", "should")
    private val GENERIC_HAN = setOf("用户", "以后", "之前", "那个", "这个", "记忆", "偏好", "使用", "喜欢", "不要", "经常", "默认", "起来", "长期", "名字")
    private val neutralWording = Regex("用户的?|我的?|本人|偏好[：:]|习惯[：:]|(?:the )?user (?:prefers|likes|uses|wants)(?: to)?\\b", RegexOption.IGNORE_CASE)
    private val summaryPunctuation = Regex("[\\p{Punct}\\p{P}\\s]+")
    private val summaryWords = Regex("[^\\p{IsHan}a-zA-Z0-9]+|用户的?|我的?|请把|请将|帮我|那条", RegexOption.IGNORE_CASE)
}
