package com.alipay.pi.cli

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.alipay.pi.ui.MainActivity
import android.os.Build
import android.util.Base64
import android.util.Log
import com.alipay.pi.BuildConfig
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.skill.ToolCall
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.WeakHashMap
import javax.inject.Inject

/**
 * Unified CLI interface for external LLM access to all app capabilities.
 *
 * Exposes the full [SkillRegistry] tool surface via ADB broadcast:
 * ```
 * # List all available tools (discovery for LLMs)
 * adb shell am broadcast -a com.alipay.pi.CLI --es command '{"op":"list_tools"}'
 *
 * # Execute a tool by name with JSON arguments
 * adb shell am broadcast -a com.alipay.pi.CLI --es command '{"op":"tool_call","name":"phone_click","arguments":{"x":540,"y":960}}'
 *
 * # Base64-encoded command (avoids shell escaping issues with Chinese/special chars)
 * adb shell am broadcast -a com.alipay.pi.CLI --es command_b64 '<base64>'
 *
 * # Poll status of an async tool execution
 * adb shell am broadcast -a com.alipay.pi.CLI --es command '{"op":"cli_status","request_id":"r1"}'
 *
 * # Send a natural-language message to the agent loop
 * adb shell am broadcast -a com.alipay.pi.CLI --es command '{"op":"chat","message":"打开支付宝"}'
 * ```
 *
 * Results are returned via `setResult()` so they appear on `adb shell am broadcast` stdout,
 * and also logged to logcat under TAG [TAG].
 *
 * Tools that may exceed the goAsync() ~10s window are offloaded to [CliExecutionService];
 * the caller receives an immediate `pending` response and can poll `cli_status`.
 */
@AndroidEntryPoint
class CliReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.alipay.pi.CLI"
        const val EXTRA_COMMAND = "command"
        const val EXTRA_COMMAND_B64 = "command_b64"
        private const val TAG = "CliReceiver"
        private const val MAX_COMMAND_BYTES = 256 * 1024
        private const val MAX_ENCODED_COMMAND_BYTES = ((MAX_COMMAND_BYTES + 2) / 3) * 4

        /** Tools known to potentially exceed goAsync's window; offloaded to foreground service. */
        private val LONG_RUNNING_TOOLS = setOf(
            "run_test_case", "run_all_test_cases", "run_test_plan",
            "chat_with_agent",
            "execute_python", "execute_python_file", "setup_python_environment",
            "install_python_package", "uninstall_python_package",
            "execute_javascript", "setup_nodejs_environment",
            "run_npm_command", "install_node_package",
            "run_tool_batch",
            "assert_screenshot", // involves LLM call
            "phone_screenshot", "phone_get_ui_tree", "phone_assert_toast",
            "phone_wait", "phone_wait_for_element", "phone_reveal_and_wait_for_element", "phone_wait_for_image", "phone_shell",
            "phone_click", "phone_long_click", "phone_swipe", "phone_multi_click", "phone_gesture", "phone_pinch", "phone_scroll",
            "phone_click_element", "phone_click_if_exists", "phone_input_text_at", "phone_read_screen_text",
            "phone_find_image", "phone_assert_image", "phone_click_image",
            "start_performance_session", "stop_performance_session",
            "get_performance_session", "export_performance_session", "upload_performance_session",
            "start_performance_stress", "stop_performance_stress",
            "stop_screen_recording", "analyze_screen_recording", "export_screen_recording",
            "upload_screen_recording_analysis", "execute_solopi_scheme",
            "start_network_restriction", "stop_network_restriction"
        )
    }

    @Inject lateinit var skillRegistry: SkillRegistry
    @Inject lateinit var cliResultStore: CliResultStore
    @Inject lateinit var artifactStore: HarnessArtifactStore

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val completedResults = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<PendingResult, Boolean>())
    )

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()

        try {
            dispatch(context, intent, pending)
        } catch (e: Exception) {
            Log.e(TAG, "Unhandled CLI command failure")
            setResultError(
                pending,
                "CLI command failed: ${e.message ?: e.javaClass.simpleName}",
                code = "INVALID_ARGUMENT"
            )
        }
    }

    private fun dispatch(context: Context, intent: Intent, pending: PendingResult) {

        // Periodic cleanup
        cliResultStore.cleanup()

        // Parse command from intent extras (raw JSON or base64-encoded)
        val commandJson = try { parseCommand(intent) } catch (_: CommandTooLarge) {
            setResultError(pending, "CLI command exceeds the size limit", code = "COMMAND_TOO_LARGE")
            return
        } ?: run {
            setResultError(pending, "Missing 'command' or 'command_b64' extra")
            return
        }

        val command = parseCommandJson(commandJson) ?: run {
            setResultError(pending, "Invalid command JSON")
            return
        }

        val op = command.get("op")?.asString ?: run {
            setResultError(pending, "Missing 'op' field in command")
            return
        }

        val requestId = command.get("requestId")?.takeIf { it.isJsonPrimitive }?.asString
            ?: command.get("request_id")?.takeIf { it.isJsonPrimitive }?.asString
            ?: "cli_${System.currentTimeMillis()}"

        val protocolVersion = command.get("protocolVersion")?.takeIf { it.isJsonPrimitive }?.asString
        if (!CliProtocol.isSupported(protocolVersion)) {
            setResultError(
                pending,
                "Unsupported protocolVersion '$protocolVersion'; supported: ${CliProtocol.VERSION}",
                requestId,
                "UNSUPPORTED_PROTOCOL"
            )
            return
        }

        Log.i(TAG, "CLI command received")

        when (op) {
            "list_tools" -> handleListTools(command, requestId, pending)
            "tool_call" -> handleToolCall(context, command, requestId, pending)
            "cli_status" -> handleCliStatus(requestId, command, pending)
            "chat" -> handleChat(context, command, requestId, pending)
            "health" -> handleHealth(context, requestId, pending)
            "import_cases" -> handleImportCases(context, command, requestId, pending)
            "stage_harness_import" -> handleHarnessImportStaging(context, command, requestId, pending)
            "export_run" -> handleExportRun(context, command, requestId, pending)
            "cleanup_exports" -> handleCleanupExports(context, command, requestId, pending)
            else -> setResultError(pending, "Unknown op: $op", requestId, "UNKNOWN_OPERATION")
        }
    }

    // ========================================================================
    // op=list_tools — Return all tool definitions for LLM discovery
    // ========================================================================

    private fun handleListTools(command: JsonObject, requestId: String, pending: PendingResult) {
        val filter = command.get("filter")?.asString
        val toolDefs = skillRegistry.getAllToolDefinitions()

        val toolsArray = com.google.gson.JsonArray()
        for (td in toolDefs) {
            if (filter != null && !td.name.contains(filter, ignoreCase = true)) continue
            val obj = JsonObject()
            obj.addProperty("name", td.name)
            obj.addProperty("description", td.description)
            obj.add("parameters", td.parameters)
            toolsArray.add(obj)
        }

        val response = JsonObject()
        response.addProperty("ok", true)
        response.addProperty("request_id", requestId)
        response.addProperty("count", toolsArray.size())
        response.add("tools", toolsArray)

        setResultOk(pending, response.toString(), requestId)
    }

    // ========================================================================
    // op=tool_call — Execute a tool via SkillRegistry
    // ========================================================================

    private fun handleToolCall(
        context: Context,
        command: JsonObject,
        requestId: String,
        pending: PendingResult
    ) {
        val toolName = command.get("name")?.asString ?: run {
            setResultError(pending, "Missing 'name' field for tool_call", requestId, "INVALID_ARGUMENT")
            return
        }

        val arguments = command.get("arguments")?.asJsonObject ?: JsonObject()

        // Check if tool exists
        val skill = skillRegistry.getSkillForTool(toolName)
        if (skill == null) {
            setResultError(
                pending,
                "Tool not found: $toolName. Use op=list_tools to see available tools.",
                requestId,
                "TOOL_NOT_FOUND"
            )
            return
        }

        val isLongRunning = LONG_RUNNING_TOOLS.contains(toolName)

        if (isLongRunning) {
            // Offload to foreground service; return pending immediately
            cliResultStore.markPending(requestId, toolName)
            CliExecutionService.startToolExecution(context, requestId, toolName, arguments.toString())

            val response = JsonObject()
            response.addProperty("ok", true)
            response.addProperty("request_id", requestId)
            response.addProperty("status", "pending")
            response.addProperty("tool", toolName)
            response.addProperty("message", "Long-running tool '$toolName' started. Poll with op=cli_status.")
            setResultOk(pending, response.toString(), requestId)
        } else {
            // Execute synchronously within goAsync window
            scope.launch {
                try {
                    val toolCall = ToolCall(requestId, toolName, arguments)
                    val startMs = System.currentTimeMillis()
                    val result = skillRegistry.executeTool(toolCall)
                    val elapsed = System.currentTimeMillis() - startMs
                    val failed = CliProtocol.isToolFailure(result)

                    val response = JsonObject()
                    response.addProperty("ok", !failed)
                    response.addProperty("request_id", requestId)
                    response.addProperty("tool", toolName)
                    response.addProperty("elapsed_ms", elapsed)

                    response.add(
                        "result",
                        if (failed) artifactStore.sanitizeError(requestId, result.content)
                        else artifactStore.externalize(toolName, requestId, result.content)
                    )

                    if (failed) {
                        response.addProperty("error", artifactStore.errorSummary(result.content))
                        response.add("error_details", artifactStore.sanitizeError(requestId, result.content))
                    }

                    setResultOk(pending, response.toString(), requestId)
                } catch (e: Exception) {
                    setResultError(pending, "Tool execution failed: ${e.message}", requestId, "TOOL_EXECUTION_FAILED")
                }
            }
        }
    }

    // ========================================================================
    // op=cli_status — Poll async execution result
    // ========================================================================

    private fun handleCliStatus(requestId: String, command: JsonObject, pending: PendingResult) {
        val queryId = command.get("queryRequestId")?.takeIf { it.isJsonPrimitive }?.asString
            ?: command.get("query_request_id")?.takeIf { it.isJsonPrimitive }?.asString
            ?: command.get("request_id")?.asString
            ?: run {
                setResultError(pending, "Missing 'request_id' for cli_status", requestId)
                return
            }

        val asyncResult = cliResultStore.get(queryId)
        if (asyncResult == null) {
            setResultError(pending, "No result found for request_id: $queryId", requestId, "REQUEST_NOT_FOUND")
            return
        }

        val response = JsonObject()
        response.addProperty("ok", asyncResult.status != "failed")
        response.addProperty("request_id", requestId)
        response.addProperty("query_request_id", queryId)
        response.addProperty("status", asyncResult.status)
        response.addProperty("tool", asyncResult.toolName ?: "")

        when (asyncResult.status) {
            "completed" -> {
                try {
                    response.add("result", JsonParser.parseString(asyncResult.result ?: ""))
                } catch (_: Exception) {
                    response.addProperty("result", asyncResult.result ?: "")
                }
            }
            "failed" -> {
                response.addProperty("error_code", "ASYNC_OPERATION_FAILED")
                response.addProperty("error", asyncResult.error ?: "Unknown error")
                asyncResult.errorDetails?.let { details ->
                    response.add("error_details", runCatching { JsonParser.parseString(details) }.getOrElse {
                        com.google.gson.JsonPrimitive(details)
                    })
                }
            }
        }

        setResultOk(pending, response.toString(), requestId)
    }

    // ========================================================================
    // op=chat — Forward a natural-language message to the agent loop
    // ========================================================================

    private fun handleChat(context: Context, command: JsonObject, requestId: String, pending: PendingResult) {
        val message = command.get("message")?.asString ?: run {
            setResultError(pending, "Missing 'message' field for chat", requestId, "INVALID_ARGUMENT")
            return
        }

        // Forward to MainActivity via am start (same pattern as ChatBroadcastReceiver)
        try {
            context.startActivity(MainActivity.chatIntent(context, message))

            val response = JsonObject()
            response.addProperty("ok", true)
            response.addProperty("request_id", requestId)
            response.addProperty("status", "delivered")
            response.addProperty("message", "Chat message forwarded to agent loop: $message")
            setResultOk(pending, response.toString(), requestId)
        } catch (e: Exception) {
            setResultError(pending, "Failed to forward chat: ${e.message}", requestId, "CHAT_DELIVERY_FAILED")
        }
    }

    // ========================================================================
    // op=health — Basic connectivity check
    // ========================================================================

    private fun handleHealth(context: Context, requestId: String, pending: PendingResult) {
        val response = JsonObject()
        response.addProperty("ok", true)
        response.addProperty("request_id", requestId)
        response.addProperty("status", "alive")
        response.addProperty("tools_available", skillRegistry.getAllToolDefinitions().size)
        response.addProperty("package", context.packageName)
        response.addProperty("protocolVersion", CliProtocol.VERSION)
        response.addProperty("buildType", BuildConfig.BUILD_TYPE)
        val packageInfo = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        response.addProperty("versionName", packageInfo?.versionName ?: "unknown")
        val versionCode = when {
            packageInfo == null -> 0L
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> packageInfo.longVersionCode
            else -> @Suppress("DEPRECATION") packageInfo.versionCode.toLong()
        }
        response.addProperty("versionCode", versionCode)
        response.addProperty("timestamp", System.currentTimeMillis())
        setResultOk(pending, response.toString(), requestId)
    }

    // ========================================================================
    // op=import_cases / export_run — Harness test lifecycle
    // ========================================================================

    private fun handleImportCases(
        context: Context,
        command: JsonObject,
        requestId: String,
        pending: PendingResult
    ) {
        val casesJson = when {
            command.has("cases_json") -> command.get("cases_json")?.takeIf { it.isJsonPrimitive }?.asString
            command.has("cases") -> command.get("cases")?.toString()
            else -> null
        }
        if (casesJson.isNullOrBlank()) {
            setResultError(pending, "Missing 'cases' or 'cases_json' for import_cases", requestId, "INVALID_ARGUMENT")
            return
        }
        cliResultStore.markPending(requestId, "import_cases")
        CliExecutionService.startCaseImport(context, requestId, casesJson)
        setResultOk(pending, JsonObject().apply {
            addProperty("ok", true)
            addProperty("request_id", requestId)
            addProperty("status", "pending")
            addProperty("operation", "import_cases")
        }.toString(), requestId)
    }

    private fun handleHarnessImportStaging(context: Context, command: JsonObject, requestId: String, pending: PendingResult) {
        val action = command.get("action")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        if (action !in setOf("begin", "append", "commit", "abort")) {
            setResultError(pending, "Invalid staging action", requestId, "INVALID_ARGUMENT")
            return
        }
        val payload = command.deepCopy().apply { remove("op"); remove("requestId"); remove("request_id"); remove("protocolVersion") }
        cliResultStore.markPending(requestId, "stage_harness_import")
        CliExecutionService.startHarnessImportStaging(context, requestId, payload.toString())
        setResultOk(pending, JsonObject().apply {
            addProperty("ok", true); addProperty("request_id", requestId)
            addProperty("status", "pending"); addProperty("operation", "stage_harness_import")
        }.toString(), requestId)
    }

    private fun handleExportRun(context: Context, command: JsonObject, requestId: String, pending: PendingResult) {
        val runId = command.get("run_id")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
        if (runId.isNullOrBlank()) {
            setResultError(pending, "Missing 'run_id' for export_run", requestId, "INVALID_ARGUMENT")
            return
        }
        cliResultStore.markPending(requestId, "export_run")
        CliExecutionService.startEvidenceExport(context = context, requestId = requestId, runId = runId)
        val response = JsonObject().apply {
            addProperty("ok", true)
            addProperty("request_id", requestId)
            addProperty("status", "pending")
            addProperty("operation", "export_run")
        }
        setResultOk(pending, response.toString(), requestId)
    }

    private fun handleCleanupExports(
        context: Context,
        command: JsonObject,
        requestId: String,
        pending: PendingResult
    ) {
        val runIds = command.get("run_ids")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { value -> value.isJsonPrimitive }?.asString } ?: emptyList()
        val requestIds = command.get("request_ids")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { value -> value.isJsonPrimitive }?.asString } ?: emptyList()
        val olderThanValue = command.get("older_than_seconds")
        val olderThanSeconds = if (olderThanValue == null || olderThanValue.isJsonNull) {
            3600L
        } else {
            olderThanValue.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asString
                ?.toLongOrNull()
                ?.takeIf { it in 60L..2_592_000L }
                ?: run {
                    setResultError(
                        pending,
                        "'older_than_seconds' must be an integer from 60 to 2592000",
                        requestId,
                        "INVALID_ARGUMENT"
                    )
                    return
                }
        }
        cliResultStore.markPending(requestId, "cleanup_exports")
        CliExecutionService.startExportCleanup(
            context = context,
            requestId = requestId,
            runIds = runIds,
            requestIds = requestIds,
            olderThanMs = olderThanSeconds * 1000L
        )
        setResultOk(pending, JsonObject().apply {
            addProperty("ok", true)
            addProperty("request_id", requestId)
            addProperty("status", "pending")
            addProperty("operation", "cleanup_exports")
        }.toString(), requestId)
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private fun parseCommand(intent: Intent): String? {
        val raw = intent.getStringExtra(EXTRA_COMMAND)
        if (!raw.isNullOrBlank()) {
            if (raw.length > MAX_COMMAND_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_COMMAND_BYTES) throw CommandTooLarge()
            return raw
        }

        val b64 = intent.getStringExtra(EXTRA_COMMAND_B64)
        if (!b64.isNullOrBlank()) {
            if (b64.length > MAX_ENCODED_COMMAND_BYTES) throw CommandTooLarge()
            return try {
                val decoded = Base64.decode(b64, Base64.DEFAULT)
                if (decoded.size > MAX_COMMAND_BYTES) throw CommandTooLarge()
                String(decoded, Charsets.UTF_8)
            } catch (e: CommandTooLarge) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to decode command_b64: ${e.message}")
                null
            }
        }
        return null
    }

    private fun parseCommandJson(json: String): JsonObject? {
        return try {
            JsonParser.parseString(json).asJsonObject
        } catch (e: Exception) {
            Log.w(TAG, "Invalid CLI JSON")
            null
        }
    }

    private class CommandTooLarge : Exception()

    private fun setResultOk(pending: PendingResult, resultJson: String, requestId: String) {
        val legacy = runCatching { JsonParser.parseString(resultJson).asJsonObject }.getOrElse {
            JsonObject().apply { addProperty("result", resultJson) }
        }
        val operationOk = legacy.get("ok")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        val status = legacy.get("status")?.takeIf { it.isJsonPrimitive }?.asString
            ?: if (operationOk) "completed" else "failed"
        val envelopeKeys = setOf(
            "protocolVersion", "ok", "requestId", "request_id", "status", "error", "error_code"
        )
        val data = JsonObject().apply {
            for ((key, value) in legacy.entrySet()) {
                if (key !in envelopeKeys) add(key, value)
            }
        }
        val response = if (operationOk) {
            CliProtocol.success(requestId, status, data)
        } else {
            val message = legacy.get("error")?.let { error ->
                if (error.isJsonPrimitive) error.asString else error.toString()
            } ?: "Operation failed"
            val code = legacy.get("error_code")?.takeIf { it.isJsonPrimitive }?.asString
                ?: "OPERATION_FAILED"
            CliProtocol.error(requestId, code, message, data.takeIf { it.size() > 0 })
        }
        for ((key, value) in legacy.entrySet()) {
            if (key !in envelopeKeys) {
                response.add(key, value)
            }
        }
        val output = response.toString()
        // Code security: results may contain observations or entered data; transport them without logging payloads.
        Log.i(TAG, "CLI_RESULT: status=$status ok=$operationOk")
        finishOnce(pending, if (operationOk) Activity.RESULT_OK else Activity.RESULT_CANCELED, output)
    }

    private fun setResultError(
        pending: PendingResult,
        error: String,
        requestId: String = "",
        code: String = "INVALID_REQUEST"
    ) {
        val response = CliProtocol.error(requestId, code, error)
        val resultJson = response.toString()
        Log.w(TAG, "CLI_ERROR: code=$code")
        finishOnce(pending, Activity.RESULT_CANCELED, resultJson)
    }

    private fun finishOnce(pending: PendingResult, resultCode: Int, resultJson: String) {
        if (!completedResults.add(pending)) return
        try {
            val encoded = Base64.encodeToString(resultJson.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val transportEnvelope = JsonObject().apply {
                addProperty("protocolVersion", CliProtocol.VERSION)
                addProperty("transportEncoding", "base64")
                addProperty("payload", encoded)
            }
            pending.setResult(resultCode, transportEnvelope.toString(), null)
        } finally {
            pending.finish()
        }
    }
}
