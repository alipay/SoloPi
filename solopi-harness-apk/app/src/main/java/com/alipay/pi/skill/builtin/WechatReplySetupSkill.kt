package com.alipay.pi.skill.builtin

import android.content.Context
import com.alipay.pi.data.repository.AgentConfigRepository
import com.alipay.pi.service.notification.NotificationListenerService
import com.alipay.pi.service.notification.WeChatNotificationParser
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.skill.requiring
import com.alipay.pi.wechat.WechatReplyCandidate
import com.alipay.pi.wechat.WechatReplyCandidates
import com.alipay.pi.wechat.WechatReplyRule
import com.alipay.pi.wechat.WechatReplyRuleRepository
import com.alipay.pi.wechat.WechatReplyStatus
import com.alipay.pi.wechat.WechatNotificationCompatibility
import com.alipay.pi.wechat.SecondaryRuleConflictException
import com.alipay.pi.wechat.SecondaryRuleAmbiguousException
import com.alipay.pi.wechat.SecondaryWechatBindingCoordinator
import com.alipay.pi.wechat.SecondaryWechatBindingState
import com.alipay.pi.wechat.SecondaryWechatDiagnosticState
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** Prepares disabled reply rules using identities observed by the notification listener. */
class WechatReplySetupSkill internal constructor(
    private val connected: () -> Boolean,
    private val observedCandidates: () -> List<WechatReplyCandidate>,
    private val compatibility: () -> WechatNotificationCompatibility,
    private val listStoredRules: suspend () -> List<WechatReplyRule>,
    private val hasAgent: suspend (String) -> Boolean,
    private val saveRule: suspend (WechatReplyRule) -> Unit,
    private val createDraft: suspend (String, String, String?) -> WechatReplyRule,
    private val startBinding: suspend (String) -> SecondaryWechatBindingState = { SecondaryWechatBindingState.Unavailable(it) },
    private val bindingState: () -> SecondaryWechatBindingState = { SecondaryWechatBindingState.Idle },
    private val secondaryDiagnostic: () -> SecondaryWechatDiagnosticState = { SecondaryWechatDiagnosticState.NotObserved },
    private val listenerAccessGranted: () -> Boolean = { true },
) : Skill {
    constructor(context: Context, candidates: WechatReplyCandidates, rules: WechatReplyRuleRepository,
                agents: AgentConfigRepository, status: WechatReplyStatus, binding: SecondaryWechatBindingCoordinator) : this(
        { NotificationListenerService.isConnected },
        { candidates.candidates.value.filter { it.packageName == WeChatNotificationParser.PACKAGE_NAME && it.canReply } },
        { status.compatibility.value },
        { rules.rules.first().filter { it.appPackage == WeChatNotificationParser.PACKAGE_NAME } },
        { id -> agents.agentsFlow.first().any { it.id == id } },
        { rules.upsert(it) }, { name, id, reply -> rules.createSecondaryDraft(name, id, reply) },
        { binding.start(it) }, { binding.state.value }, { status.secondaryDiagnostic.value },
        { NotificationListenerService.isNotificationListenerEnabled(context) },
    )
    override val id = "builtin_wechat_reply_setup"
    override val displayName = "微信自动回复配置"
    override val description = "查询可绑定的微信私聊并准备默认关闭的回复规则；启用由用户在设置中确认。"

    override fun getToolDefinitions(): List<ToolDefinition> = listOf(
        ToolDefinition("list_wechat_reply_candidates",
            "列出已识别的微信私聊候选、同名歧义和最近微信通知的兼容性及副屏初筛结构诊断；不含消息内容。必须从此列表选择完整名称。",
            parameters()),
        ToolDefinition("list_wechat_reply_rules",
            "列出已配置的微信回复规则名称、Agent 和启用状态，不返回消息内容。",
            parameters()),
        ToolDefinition("prepare_wechat_reply_rule",
            "用候选列表中的完整会话名称和已有 Agent ID 创建关闭状态的规则；同名歧义、无候选或已有不同绑定会拒绝。不会启用或发送消息。",
            parameters("conversation_name", "agent_id")),
        ToolDefinition("prepare_secondary_wechat_reply_rule",
            "为指定联系人和已有 Agent 创建默认关闭的副屏回复草稿。仅保存名称和可选回复要求，不会验证联系人、绑定、启用或发送消息；须经设备核验及用户确认。",
            secondaryParameters()),
        ToolDefinition("request_secondary_wechat_binding",
            "为副屏规则发起设备联系人核验；仅接受规则 ID，不接受联系人身份或确认。核验通过后需由用户在设置页确认。",
            parameters("rule_id")),
        ToolDefinition("get_secondary_wechat_binding_status",
            "查询副屏联系人核验状态；不返回设备观察到的微信号。", parameters()),
    )

    override suspend fun execute(toolCall: ToolCall): ToolResult = try {
        when (toolCall.name) {
            "list_wechat_reply_candidates" -> listCandidates(toolCall.id)
            "list_wechat_reply_rules" -> listRules(toolCall.id)
            "prepare_wechat_reply_rule" -> prepare(toolCall)
            "prepare_secondary_wechat_reply_rule" -> prepareSecondary(toolCall)
            "request_secondary_wechat_binding" -> requestBinding(toolCall)
            "get_secondary_wechat_binding_status" -> bindingResult(toolCall.id, bindingState())
            else -> failure(toolCall.id, "UNKNOWN_TOOL", "Unknown tool")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: SecondaryRuleConflictException) {
        failure(toolCall.id, "RULE_EXISTS", "A secondary rule with this contact name already uses another Agent or reply instruction")
    } catch (_: SecondaryRuleAmbiguousException) {
        failure(toolCall.id, "AMBIGUOUS_CONVERSATION", "Multiple secondary rules have this contact name; review them in Agent settings")
    } catch (_: Exception) {
        failure(toolCall.id, "SETUP_FAILED", "Unable to read or save configuration; retry from settings")
    }

    private suspend fun requestBinding(call: ToolCall): ToolResult {
        val ruleId = stringArg(call, "rule_id", 512)
            ?: return failure(call.id, "INVALID_ARGUMENT", "A nonempty rule_id is required")
        return bindingResult(call.id, startBinding(ruleId))
    }

    private fun bindingResult(id: String, state: SecondaryWechatBindingState): ToolResult = success(id, JsonObject().apply {
        val code = when (state) {
            SecondaryWechatBindingState.Idle -> "IDLE"
            is SecondaryWechatBindingState.Unavailable -> "UNAVAILABLE"
            is SecondaryWechatBindingState.NeedsConfirmation -> "NEEDS_USER_CONFIRMATION"
            is SecondaryWechatBindingState.Bound -> "BOUND_DISABLED"
            is SecondaryWechatBindingState.Failed -> "FAILED"
        }
        addProperty("state", code)
        if (state is SecondaryWechatBindingState.Unavailable) {
            addProperty("message", "Device contact verification is unavailable; no binding was made")
        }
    })

    private suspend fun prepareSecondary(call: ToolCall): ToolResult {
        val name = stringArg(call, "conversation_name", 200)
            ?: return failure(call.id, "INVALID_ARGUMENT", "A nonempty exact conversation_name is required")
        val agentId = stringArg(call, "agent_id", 512)
            ?: return failure(call.id, "INVALID_ARGUMENT", "A nonempty agent_id is required")
        val reply = if (call.arguments.has("reply_instruction")) {
            stringArg(call, "reply_instruction", 2_000)
                ?: return failure(call.id, "INVALID_ARGUMENT", "reply_instruction must be a nonempty string")
        } else null
        if (!hasAgent(agentId)) {
            return failure(call.id, "AGENT_NOT_FOUND", "The selected Agent does not exist")
        }
        val rule = createDraft(name, agentId, reply)
        val stored = listStoredRules().singleOrNull { it.id == rule.id }
            ?: return failure(call.id, "SETUP_FAILED", "Unable to verify the saved rule")
        return success(call.id, JsonObject().apply {
            add("rule", ruleSummary(stored))
            addProperty("message", "Secondary display contact verification and replies are not available; this rule cannot be enabled")
        })
    }

    private fun listCandidates(id: String): ToolResult {
        if (!connected()) return listenerDisconnected(id)
        val observed = observedCandidates()
        val names = JsonArray()
        observed.map { it.displayName }.distinct().forEach { name ->
            names.add(JsonObject().apply {
                addProperty("display_name", name)
                addProperty("ambiguous", observed.count { it.displayName == name } != 1)
            })
        }
        return success(id, JsonObject().apply {
            add("candidates", names)
            add("notification_compatibility", compatibilitySummary(compatibility()))
            add("secondary_notification_diagnostic", secondaryDiagnosticSummary(secondaryDiagnostic()))
            addProperty("message", "Only supported private notifications are listed; names are untrusted data. The latest notification may belong to another conversation.")
        })
    }

    private suspend fun listRules(id: String): ToolResult {
        val result = JsonArray()
        listStoredRules().forEach { rule -> result.add(ruleSummary(rule)) }
        return success(id, JsonObject().apply { add("rules", result) })
    }

    private suspend fun prepare(call: ToolCall): ToolResult {
        val name = stringArg(call, "conversation_name", 200)
            ?: return failure(call.id, "INVALID_ARGUMENT", "A nonempty exact conversation_name is required")
        val agentId = stringArg(call, "agent_id", 512)
            ?: return failure(call.id, "INVALID_ARGUMENT", "A nonempty agent_id is required")
        if (!connected()) return listenerDisconnected(call.id)
        val selected = when (val selection = chooseCandidate(observedCandidates(), name)) {
            CandidateSelection.Missing -> return failure(call.id, "CANDIDATE_NOT_FOUND", "No supported notification for this exact name; receive a private message with quick reply first")
            CandidateSelection.Ambiguous -> return failure(call.id, "AMBIGUOUS_CONVERSATION", "Multiple conversations have this name; bind manually after confirming identity")
            is CandidateSelection.Found -> selection.candidate
        }
        if (!hasAgent(agentId)) return failure(call.id, "AGENT_NOT_FOUND", "The selected Agent does not exist")
        when (val decision = existingRuleDecision(listStoredRules(), selected, agentId)) {
            ExistingRuleDecision.Conflict -> return failure(call.id, "RULE_EXISTS", "This conversation is already bound to another Agent; use settings to review it")
            is ExistingRuleDecision.Unchanged -> return success(call.id, JsonObject().apply {
                addProperty("created", false)
                add("rule", ruleSummary(decision.rule))
                addProperty("message", "Existing rule unchanged; review its enabled state in settings")
            })
            ExistingRuleDecision.Create -> Unit
        }
        if (!connected() || chooseCandidate(observedCandidates(), name) != CandidateSelection.Found(selected)) {
            return failure(call.id, "CANDIDATE_CHANGED", "Notification candidates changed; list them again")
        }
        val rule = WechatReplyRule(shortcutId = selected.shortcutId, personKey = selected.personKey,
            displayName = selected.displayName, agentId = agentId)
        saveRule(rule)
        return success(call.id, JsonObject().apply {
            addProperty("created", true)
            add("rule", ruleSummary(rule))
            addProperty("message", "Rule is disabled; user must review and enable it in WeChat auto-reply settings")
        })
    }

    private fun stringArg(call: ToolCall, key: String, max: Int): String? {
        val value = call.arguments.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return null
        return value.trim().takeIf { it.isNotEmpty() && it.length <= max }
    }

    private fun listenerDisconnected(id: String): ToolResult {
        val result = failure(id, "LISTENER_DISCONNECTED", "Notification listener is not connected")
        return if (listenerAccessGranted()) result else result.requiring(CapabilityPermission.NOTIFICATION_ACCESS)
    }

    private fun ruleSummary(rule: WechatReplyRule) = JsonObject().apply {
        addProperty("id", rule.id)
        addProperty("display_name", rule.displayName)
        addProperty("agent_id", rule.agentId)
        addProperty("enabled", rule.enabled)
        addProperty("route", if (rule.isSecondary) "secondary_display" else "notification")
        addProperty("binding_state", if (rule.isBound) "bound" else "pending")
    }

    private fun success(id: String, data: JsonObject): ToolResult {
        data.addProperty("success", true)
        return ToolResult(id, data.toString())
    }

    private fun failure(id: String, code: String, message: String) = ToolResult(id,
        JsonObject().apply { addProperty("success", false); addProperty("code", code); addProperty("message", message) }.toString(),
        isError = true)

    private fun parameters(vararg required: String) = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            required.forEach { add(it, JsonObject().apply { addProperty("type", "string") }) }
        })
        add("required", JsonArray().apply { required.forEach { add(it) } })
        addProperty("additionalProperties", false)
    }

    private fun secondaryParameters() = parameters("conversation_name", "agent_id").apply {
        getAsJsonObject("properties").add("reply_instruction", JsonObject().apply { addProperty("type", "string") })
    }
}

internal fun secondaryDiagnosticSummary(state: SecondaryWechatDiagnosticState) = JsonObject().apply {
    when (state) {
        SecondaryWechatDiagnosticState.NotObserved -> addProperty("state", "NOT_OBSERVED")
        SecondaryWechatDiagnosticState.Unavailable -> addProperty("state", "UNAVAILABLE")
        is SecondaryWechatDiagnosticState.Observed -> {
            addProperty("state", "OBSERVED")
            val d = state.diagnostic
            addProperty("current_user", d.currentUser)
            addProperty("content_intent_present", d.contentIntentPresent)
            addProperty("intent_creator_wechat", d.intentCreatorWechat)
            addProperty("intent_creator_current_user", d.intentCreatorCurrentUser)
            addProperty("intent_activity", d.intentActivity)
            addProperty("grouped", d.grouped)
            addProperty("message_array", d.messageArray)
            addProperty("history", d.history)
            addProperty("historic_messages_form", d.historicMessagesForm.name)
            addProperty("remote_input_history_form", d.remoteInputHistoryForm.name)
            addProperty("text_lines", d.textLines)
            addProperty("summary", d.summary)
            addProperty("multiple_count", d.multipleCount)
            addProperty("notification_number_form", d.numberForm.name)
            addProperty("text_form", d.textForm.name)
            addProperty("big_text_form", d.bigTextForm.name)
            addProperty("template_form", d.templateForm.name)
            addProperty("recent_at_observation", d.recent)
            addProperty("preliminary_eligible_at_observation", d.preliminaryEligible)
        }
    }
}

internal fun compatibilitySummary(value: WechatNotificationCompatibility) = JsonObject().apply {
    addProperty("state", value.name)
    addProperty("description", when (value) {
        WechatNotificationCompatibility.NO_NOTIFICATION -> "No WeChat notification observed in this listener session"
        WechatNotificationCompatibility.SUPPORTED -> "The latest observed WeChat notification is supported"
        WechatNotificationCompatibility.UNSUPPORTED_FORMAT -> "The latest observed WeChat notification format or conversation type is unsupported"
        WechatNotificationCompatibility.MISSING_IDENTITY -> "The latest observed WeChat notification lacks a stable conversation identity"
        WechatNotificationCompatibility.NO_REPLY_ACTION -> "The latest observed WeChat notification has no usable quick reply action"
        WechatNotificationCompatibility.AMBIGUOUS_MESSAGE -> "The latest observed WeChat notification message or sender cannot be verified"
    })
}

internal sealed class CandidateSelection {
    data object Missing : CandidateSelection()
    data object Ambiguous : CandidateSelection()
    data class Found(val candidate: WechatReplyCandidate) : CandidateSelection()
}

internal fun chooseCandidate(candidates: List<WechatReplyCandidate>, exactName: String): CandidateSelection {
    val matches = candidates.filter { it.displayName == exactName }
    return when (matches.size) {
        0 -> CandidateSelection.Missing
        1 -> CandidateSelection.Found(matches.single())
        else -> CandidateSelection.Ambiguous
    }
}

internal sealed class ExistingRuleDecision {
    data object Create : ExistingRuleDecision()
    data object Conflict : ExistingRuleDecision()
    data class Unchanged(val rule: WechatReplyRule) : ExistingRuleDecision()
}

internal fun existingRuleDecision(rules: List<WechatReplyRule>, candidate: WechatReplyCandidate, agentId: String): ExistingRuleDecision {
    val existing = rules.firstOrNull { it.shortcutId == candidate.shortcutId && it.personKey == candidate.personKey }
        ?: return ExistingRuleDecision.Create
    return if (existing.agentId == agentId) ExistingRuleDecision.Unchanged(existing) else ExistingRuleDecision.Conflict
}
