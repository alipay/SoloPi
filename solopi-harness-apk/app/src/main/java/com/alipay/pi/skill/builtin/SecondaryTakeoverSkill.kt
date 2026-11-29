package com.alipay.pi.skill.builtin

import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.ui.chat.SecondaryTakeover
import com.alipay.pi.ui.chat.TakeoverReason
import com.alipay.pi.ui.chat.TakeoverResult
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.coroutines.coroutineContext

internal class SecondaryTakeoverSkill : Skill {
    override val id = "builtin_secondary_takeover"
    override val displayName = "副屏人工接管"
    override val isEditable = false
    override val isDeletable = false

    override fun getToolDefinitions() = listOf(ToolDefinition(
        NAME,
        "Pause the current Android secondary-display task so the user can perform a required login, verification or decision. " +
            "Do not ask for credentials in chat. Call alone, and re-observe the full secondary display after handback.",
        JsonParser.parseString("""{"type":"object","properties":{"reason":{"type":"string","enum":["login","verification","decision","other"]}},"required":["reason"],"additionalProperties":false}""").asJsonObject,
    ))

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        val reason = toolCall.arguments.get("reason")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString?.let { value -> TakeoverReason.entries.firstOrNull { it.name.lowercase() == value } }
        val coordinator = coroutineContext[SecondaryTakeover]
        if (toolCall.name != NAME || toolCall.arguments.size() != 1 || reason == null || coordinator == null) {
            return result(toolCall.id, TakeoverResult.UNAVAILABLE)
        }
        return result(toolCall.id, coordinator.request(reason))
    }

    private fun result(id: String, outcome: TakeoverResult): ToolResult {
        val ok = outcome == TakeoverResult.RESUMED || outcome == TakeoverResult.USER_FINISHED
        return ToolResult(id, JsonObject().apply {
            addProperty("success", ok)
            addProperty("status", outcome.name.lowercase())
            addProperty("message", when (outcome) {
                TakeoverResult.RESUMED -> "The user returned control. Start with a new full screenshot, then continue the original task from the current page."
                TakeoverResult.USER_FINISHED -> "The user completed the task. Take a new full screenshot for read-only verification, then finish. Do not repeat any action."
                TakeoverResult.SKIPPED -> "The user skipped this request; the blocked step was not performed. Do not attempt to bypass it or request the same takeover again."
                TakeoverResult.UNAVAILABLE -> "The current task could not be offered for takeover. Do not attempt the blocked step."
                TakeoverResult.TIMED_OUT, TakeoverResult.TRANSFER_UNCONFIRMED -> "Control was not confirmed returned. The task must stop."
            })
        }.toString(), !ok)
    }

    companion object { const val NAME = "secondary_request_takeover" }
}
