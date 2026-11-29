package com.alipay.pi.service.accessibility

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.alipay.pi.ui.MainActivity
import android.util.Log
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.alipay.pi.testing.TestOperationGate
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * BroadcastReceiver for ADB-triggered chat messages.
 *
 * Receives a broadcast with action [ACTION_SEND_CHAT] and forwards the message
 * to MainActivity via `am start --es message`, which then feeds it into the
 * ChatViewModel for LLM processing and tool execution.
 *
 * Usage via ADB:
 * ```
 * # Simple message (goes through LLM for tool calling):
 * adb shell am broadcast -a com.alipay.pi.SEND_CHAT_MESSAGE --es message "打开支付宝，然后进入蚂蚁森林"
 *
 * # Batch mode (direct tool execution, no LLM):
 * adb shell am broadcast -a com.alipay.pi.SEND_CHAT_MESSAGE \
 *   --es batch '[{"action":"phone_open_app","package_name":"com.eg.android.AlipayGphone"},{"action":"phone_wait","seconds":3},{"action":"phone_click_element","text":"蚂蚁森林"}]'
 * ```
 */
@AndroidEntryPoint
class ChatBroadcastReceiver : BroadcastReceiver() {
    @Inject lateinit var operationGate: TestOperationGate

    companion object {
        private const val TAG = "ChatBroadcastReceiver"
        const val ACTION_SEND_CHAT = "com.alipay.pi.SEND_CHAT_MESSAGE"
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_BATCH = "batch"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()

        Log.d(TAG, "Received broadcast: action=${intent.action}")

        val message = intent.getStringExtra(EXTRA_MESSAGE)?.trim()
        val batch = intent.getStringExtra(EXTRA_BATCH)?.trim()

        when {
            // Batch mode: direct tool execution (no LLM)
            !batch.isNullOrBlank() -> {
                Log.i(TAG, "Batch mode: executing tools directly")
                executeBatchTools(context, batch, pendingResult)
                return // goAsync handles completion
            }

            // Simple message: forward to MainActivity for LLM processing
            !message.isNullOrBlank() -> {
                Log.i(TAG, "Forwarding message to MainActivity")
                forwardToMainActivity(context, message)
                pendingResult.finish()
            }

            else -> {
                Log.w(TAG, "No message or batch provided in broadcast")
                pendingResult.finish()
            }
        }
    }

    /**
     * Forward message to MainActivity which will feed it into ChatViewModel.
     * Uses FLAG_ACTIVITY_NEW_TASK (required from BroadcastReceiver) and
     * FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP to ensure onNewIntent
     * is called even if MainActivity is already running but not on top.
     */
    private fun forwardToMainActivity(context: Context, message: String) {
        try {
            context.startActivity(MainActivity.chatIntent(context, message))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch MainActivity", e)
        }
    }

    /**
     * Execute a batch of tool calls directly without going through LLM.
     * Each item in the batch JSON array should have an "action" field (tool name)
     * and any additional parameters.
     */
    private fun executeBatchTools(context: Context, batchJson: String, pendingResult: PendingResult) {
        GlobalScope.launch(Dispatchers.IO) {
            try {
                val jsonArray = JsonParser.parseString(batchJson).asJsonArray
                val skill = PhoneAutomationSkill(context.applicationContext, operationGate = operationGate)

                val results = mutableListOf<String>()

                for (element in jsonArray) {
                    val obj = element.asJsonObject
                    val actionName = obj.get("action")?.asString ?: continue

                    // Map common aliases to actual tool names
                    val toolName = mapActionToToolName(actionName)

                    // Build arguments JsonObject from the batch item (excluding "action" key)
                    val arguments = JsonObject()
                    for ((key, value) in obj.entrySet()) {
                        if (key != "action") {
                            arguments.add(key, value)
                        }
                    }

                    val toolCall = ToolCall(
                        id = "batch_${System.currentTimeMillis()}_$toolName",
                        name = toolName,
                        arguments = arguments
                    )

                    // execute is a suspend function, safe to call from coroutine
                    val result = skill.execute(toolCall)
                    results.add("[$toolName] ${result.content.take(500)}")
                    Log.i(TAG, "Batch tool $toolName result: ${result.content.take(200)}")
                }

                Log.i(TAG, "Batch execution complete: ${results.size} tools executed")
            } catch (e: Exception) {
                Log.e(TAG, "Batch execution failed", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun mapActionToToolName(action: String): String {
        return when {
            action.startsWith("phone_") -> action
            action == "open_app" -> "phone_open_app"
            action == "click_element" -> "phone_click_element"
            action == "click" -> "phone_click"
            action == "screenshot" -> "phone_screenshot"
            action == "wait" -> "phone_wait"
            action == "swipe" -> "phone_swipe"
            action == "scroll" -> "phone_scroll"
            action == "press_back" -> "phone_press_back"
            action == "press_home" -> "phone_press_home"
            action == "input_text" -> "phone_input_text"
            action == "long_click" -> "phone_long_click"
            action == "list_apps" -> "phone_list_apps"
            action == "get_ui_tree" -> "phone_get_ui_tree"
            action == "shell" -> "phone_shell"
            else -> action
        }
    }
}
