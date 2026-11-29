package com.alipay.pi.skill.builtin

import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.testing.TestOperationGate
import com.google.gson.JsonElement
import kotlin.coroutines.coroutineContext

/** Distinct, session-scoped entry point; the delegate still enforces display routing. */
class SecondaryDisplaySkill(private val delegate: Skill, private val operationGate: TestOperationGate) : Skill {
    override val id = "builtin_secondary_display"
    override val displayName = "副屏手机操控"
    override val description = "在聊天任务的独立副屏中打开应用、读屏及定向操作。"

    override fun getToolDefinitions(): List<ToolDefinition> = delegate.getToolDefinitions().mapNotNull { definition ->
        val alias = SecondaryDisplayTools.aliasFor(definition.name) ?: return@mapNotNull null
        val parameters = definition.parameters.deepCopy()
        SecondaryDisplayTools.rewriteSchemaDescriptions(parameters)
        definition.copy(name = alias, description = SecondaryDisplayTools.rewriteDescription(definition.description), parameters = parameters)
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        val original = SecondaryDisplayTools.originalFor(toolCall.name)
            ?: return ToolResult(toolCall.id, "Unsupported secondary display tool", isError = true)
        // Code security: aliases are never allowed to invoke the delegate without a scoped display.
        if (coroutineContext[DisplayControlContext] == null) {
            return ToolResult(toolCall.id, "An active secondary display task is required", isError = true)
        }
        val lease = operationGate.tryStartPhoneAction()
            ?: return ToolResult(toolCall.id, "Secondary display unavailable while an Agent session or live control is active", isError = true)
        return try { delegate.execute(toolCall.copy(name = original)) } finally { lease.close() }
    }
}

internal object SecondaryDisplayTools {
    private val originals = setOf(
        "phone_click", "phone_long_click", "phone_swipe", "phone_multi_click", "phone_gesture", "phone_pinch",
        "phone_click_element", "phone_click_if_exists", "phone_wait_for_element", "phone_handle_alert",
        "phone_input_text", "phone_input_text_at", "phone_scroll", "phone_get_ui_tree", "phone_get_element", "phone_focus_element",
        "phone_screenshot", "phone_read_screen_text", "phone_find_image", "phone_assert_image", "phone_click_image",
        "phone_open_app", "phone_open_scheme", "phone_press_enter", "phone_press_back", "phone_hide_keyboard",
        "phone_list_apps", "phone_wait"
    )
    private val aliases = originals.associateWith { "secondary_" + it.removePrefix("phone_") }
    private val byAlias = aliases.entries.associate { it.value to it.key }

    fun aliasFor(original: String): String? = aliases[original]
    fun originalFor(alias: String): String? = byAlias[alias]
    fun isAlias(name: String): Boolean = name in byAlias
    fun rewriteDescription(description: String): String = aliases.entries
        .sortedByDescending { it.key.length }
        .fold(description) { text, (original, alias) -> text.replace(original, alias) }

    fun rewriteSchemaDescriptions(element: JsonElement) {
        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                obj.get("description")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.let {
                    obj.addProperty("description", rewriteDescription(it.asString))
                }
                obj.entrySet().forEach { rewriteSchemaDescriptions(it.value) }
            }
            element.isJsonArray -> element.asJsonArray.forEach(::rewriteSchemaDescriptions)
        }
    }
}
