package com.alipay.pi.skill.builtin

import android.content.Context
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.repository.PerformanceSessionRepository
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.testing.PerformanceCollector
import com.alipay.pi.testing.PerformanceMetrics
import com.alipay.pi.testing.PerformanceSessionService
import com.alipay.pi.testing.PerformanceSessionUploader
import com.alipay.pi.testing.PerformanceStressConfig
import com.alipay.pi.testing.PerformanceStressController
import com.alipay.pi.testing.PerformanceStressService
import com.alipay.pi.testing.PerformanceStressState
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException

internal fun performanceSessionStateError(session: PerformanceSessionEntity, expectedStatus: String): String? =
    if (session.status == expectedStatus) null else
        "Performance session ${session.id} is ${session.status}: ${session.errorMsg ?: "expected $expectedStatus"}"

class PerformanceSkill @Inject constructor(
    private val collector: PerformanceCollector,
    private val repository: PerformanceSessionRepository,
    private val uploader: PerformanceSessionUploader,
    private val stressController: PerformanceStressController,
    private val gson: Gson,
    @param:ApplicationContext private val context: Context
) : Skill {
    override val id = "builtin_performance"
    override val displayName = "性能采集"
    override val description = "采集性能快照，管理持久化性能会话，并提供有界、可取消的 CPU/内存环境加压。"
    override val isEditable = false
    override val isDeletable = false

    override fun getToolDefinitions() = listOf(
        ToolDefinition(
            name = "collect_performance",
            description = "采集被测应用性能快照；工具内部间隔约一秒采样两次以计算差分指标。网络为设备总流量，unavailable_fields 列出未采集到的字段。",
            parameters = objectSchema(
                properties = mapOf(
                    "package" to stringProperty("被测应用包名，如 com.example.app")
                ),
                required = listOf("package")
            )
        ),
        ToolDefinition(
            name = "start_performance_session",
            description = "启动持久化性能会话。采集在前台服务中运行，离开性能页面后仍会继续。",
            parameters = objectSchema(
                properties = mapOf(
                    "package" to stringProperty("被测应用包名"),
                    "name" to stringProperty("会话名称，默认使用包名"),
                    "interval_ms" to integerProperty("采样间隔，1000-30000 毫秒", 1_000, 30_000),
                    "items" to stringProperty("可选的逗号分隔指标：CPU、Memory、Status、FPS、Network、Battery、Temperature、Response")
                ),
                required = listOf("package")
            )
        ),
        ToolDefinition(
            name = "stop_performance_session",
            description = "停止当前性能会话并持久化终态与采样数量；兼容旧 SoloPi 用例时可同时上传。",
            parameters = objectSchema(
                properties = mapOf(
                    "session_id" to stringProperty("可选；为空时停止当前运行会话"),
                    "upload_url" to stringProperty("可选；停止后上传到 HTTPS 或 loopback HTTP")
                )
            )
        ),
        ToolDefinition(
            name = "list_performance_sessions",
            description = "按开始时间倒序列出性能会话。",
            parameters = objectSchema(
                properties = mapOf(
                    "limit" to integerProperty("返回数量，1-100，默认20", 1, 100)
                )
            )
        ),
        ToolDefinition(
            name = "get_performance_session",
            description = "读取一个性能会话及其全部采样。",
            parameters = objectSchema(
                properties = mapOf("session_id" to stringProperty("性能会话 ID")),
                required = listOf("session_id")
            )
        ),
        ToolDefinition(
            name = "export_performance_session",
            description = "按稳定 schemaVersion=1 JSON 格式导出一个性能会话及其全部采样。",
            parameters = objectSchema(
                properties = mapOf("session_id" to stringProperty("性能会话 ID")),
                required = listOf("session_id")
            )
        ),
        ToolDefinition(
            name = "upload_performance_session",
            description = "上传一个已结束的性能会话。默认使用设置中的性能上传 URL，也可显式提供 HTTPS URL。",
            parameters = objectSchema(
                properties = mapOf(
                    "session_id" to stringProperty("性能会话 ID"),
                    "url" to stringProperty("可选上传 URL；仅允许 HTTPS 或 loopback HTTP")
                ),
                required = listOf("session_id")
            )
        ),
        ToolDefinition(
            name = "start_performance_stress",
            description = "启动或替换有界的 CPU/内存环境加压。必须设置自动停止时长，离开页面后仍在前台服务中运行。",
            parameters = objectSchema(
                properties = mapOf(
                    "cpu_percent" to integerProperty("每个工作线程的 CPU 负载百分比，0 表示关闭", 0, 100),
                    "cpu_workers" to integerProperty(
                        "CPU 工作线程数；启用 CPU 时默认 1",
                        0,
                        stressController.limits.maxCpuWorkers
                    ),
                    "memory_mb" to integerProperty(
                        "控制器占用并触碰的内存 MiB，0 表示关闭",
                        0,
                        stressController.limits.maxMemoryMb
                    ),
                    "duration_seconds" to integerProperty(
                        "自动停止时长，默认 300 秒",
                        1,
                        stressController.limits.maxDurationSeconds
                    )
                )
            )
        ),
        ToolDefinition(
            name = "stop_performance_stress",
            description = "停止当前环境加压并立即释放 CPU 工作线程与已分配内存。",
            parameters = objectSchema(emptyMap())
        ),
        ToolDefinition(
            name = "get_performance_stress_status",
            description = "读取当前环境加压状态、实际内存占用、自动到期时间和设备安全上限。",
            parameters = objectSchema(emptyMap())
        )
    )

    override suspend fun execute(toolCall: ToolCall): ToolResult = when (toolCall.name) {
        "collect_performance" -> collect(toolCall)
        "start_performance_session" -> startSession(toolCall)
        "stop_performance_session" -> stopSession(toolCall)
        "list_performance_sessions" -> listSessions(toolCall)
        "get_performance_session" -> getSession(toolCall)
        "export_performance_session" -> exportSession(toolCall)
        "upload_performance_session" -> uploadSession(toolCall)
        "start_performance_stress" -> startStress(toolCall)
        "stop_performance_stress" -> stopStress(toolCall)
        "get_performance_stress_status" -> getStressStatus(toolCall)
        else -> errorResult(toolCall, "Unknown tool: ${toolCall.name}")
    }

    private suspend fun collect(toolCall: ToolCall): ToolResult {
        val pkg = stringArgument(toolCall, "package")
            ?: return errorResult(toolCall, "package is required")
        if (!PACKAGE_NAME.matches(pkg)) return errorResult(toolCall, "invalid package name")
        return runCatching { collector.sampleWindow(pkg) }
            .fold(
                onSuccess = { snapshot ->
                    val result = gson.toJsonTree(snapshot).asJsonObject
                    val complete = gson.newBuilder().serializeNulls().create().toJsonTree(snapshot).asJsonObject
                    result.add("unavailable_fields", JsonArray().apply {
                        complete.entrySet().filter { it.value.isJsonNull }.forEach { add(it.key) }
                    })
                    ToolResult(toolCall.id, gson.toJson(result))
                },
                onFailure = {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    errorResult(toolCall, "performance collection failed: ${it.message}")
                }
            )
    }

    private suspend fun startSession(toolCall: ToolCall): ToolResult {
        val pkg = stringArgument(toolCall, "package")
            ?: return errorResult(toolCall, "package is required")
        if (!PACKAGE_NAME.matches(pkg)) return errorResult(toolCall, "invalid package name")
        val intervalMs = longArgument(toolCall, "interval_ms")?.coerceIn(1_000L, 30_000L) ?: 3_000L
        val name = stringArgument(toolCall, "name") ?: pkg
        val rawItems = toolCall.arguments.get("items")
        if (rawItems != null && (!rawItems.isJsonPrimitive || !rawItems.asJsonPrimitive.isString)) return errorResult(toolCall, "items must be a string")
        val strictItems = toolCall.arguments.get("legacy_strict_items")?.let {
            runCatching { it.asBoolean }.getOrDefault(false)
        } ?: false
        val items = runCatching { PerformanceMetrics.parse(rawItems?.asString, requireNonEmptyEntries = strictItems) }
            .getOrElse { return errorResult(toolCall, it.message ?: "invalid performance items") }
        val samplingPolicy = stringArgument(toolCall, "sampling_policy") ?: "snapshot"
        if (samplingPolicy !in setOf("snapshot", "legacy_per_metric")) return errorResult(toolCall, "invalid sampling policy")
        val sessionId = UUID.randomUUID().toString()
        return try {
            PerformanceSessionService.start(context, sessionId, name, pkg, intervalMs, items = items,
                workflowMode = if (samplingPolicy == "legacy_per_metric") "legacy_per_metric" else "normal")
            val session = awaitSession(sessionId)
                ?: return errorResult(toolCall, "performance session start timed out")
            val stateError = performanceSessionStateError(session, PerformanceSessionStatus.RUNNING)
            if (stateError != null) {
                errorResult(toolCall, stateError)
            } else {
                successResult(toolCall, JsonObject().apply {
                    addProperty("success", true)
                    add("session", gson.toJsonTree(session))
                })
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            errorResult(toolCall, "performance session start failed: ${e.message}")
        }
    }

    private suspend fun stopSession(toolCall: ToolCall): ToolResult {
        val requestedId = stringArgument(toolCall, "session_id")
        val uploadUrl = stringArgument(toolCall, "upload_url")
        val running = repository.runningSession()
            ?: return errorResult(toolCall, "no performance session is running")
        if (requestedId != null && requestedId != running.id) {
            return errorResult(toolCall, "requested session is not the running session")
        }
        return try {
            PerformanceSessionService.stop(context, running.id)
            val stopped = awaitTerminalSession(running.id)
            if (stopped == null || stopped.status == PerformanceSessionStatus.RUNNING) {
                errorResult(toolCall, "performance session stop timed out")
            } else {
                performanceSessionStateError(stopped, PerformanceSessionStatus.COMPLETED)?.let { return errorResult(toolCall, it) }
                successResult(toolCall, JsonObject().apply {
                    addProperty("success", true)
                    add("session", gson.toJsonTree(stopped))
                    if (uploadUrl != null) {
                        add("upload", gson.toJsonTree(uploader.upload(stopped.id, uploadUrl)))
                    }
                })
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            errorResult(toolCall, "performance session stop failed: ${e.message}")
        }
    }

    private suspend fun listSessions(toolCall: ToolCall): ToolResult {
        val limit = longArgument(toolCall, "limit")?.toInt()?.coerceIn(1, 100) ?: 20
        return runCatching { repository.recentSessions(limit) }
            .fold(
                onSuccess = { sessions ->
                    successResult(toolCall, JsonObject().apply {
                        addProperty("count", sessions.size)
                        add("sessions", gson.toJsonTree(sessions))
                    })
                },
                onFailure = { errorResult(toolCall, "list performance sessions failed: ${it.message}") }
            )
    }

    private suspend fun getSession(toolCall: ToolCall): ToolResult {
        val id = stringArgument(toolCall, "session_id")
            ?: return errorResult(toolCall, "session_id is required")
        val json = repository.exportSessionJson(id)
            ?: return errorResult(toolCall, "performance session not found")
        return ToolResult(toolCall.id, json)
    }

    private suspend fun exportSession(toolCall: ToolCall): ToolResult {
        val id = stringArgument(toolCall, "session_id")
            ?: return errorResult(toolCall, "session_id is required")
        val json = repository.exportSessionJson(id)
            ?: return errorResult(toolCall, "performance session not found")
        return ToolResult(toolCall.id, json)
    }

    private suspend fun uploadSession(toolCall: ToolCall): ToolResult {
        val id = stringArgument(toolCall, "session_id")
            ?: return errorResult(toolCall, "session_id is required")
        val url = stringArgument(toolCall, "url")
        return runCatching { uploader.upload(id, url) }
            .fold(
                onSuccess = { result ->
                    successResult(toolCall, JsonObject().apply {
                        addProperty("success", true)
                        addProperty("statusCode", result.statusCode)
                        addProperty("uploadedBytes", result.uploadedBytes)
                        addProperty("responseTruncated", result.responseTruncated)
                        addProperty("responseBody", result.responseBody)
                    })
                },
                onFailure = { errorResult(toolCall, "performance session upload failed: ${it.message}") }
            )
    }

    private suspend fun startStress(toolCall: ToolCall): ToolResult {
        val cpuPercentLong = longArgument(toolCall, "cpu_percent") ?: 0L
        val cpuWorkersLong = longArgument(toolCall, "cpu_workers")
            ?: if (cpuPercentLong > 0L) 1L else 0L
        val memoryMbLong = longArgument(toolCall, "memory_mb") ?: 0L
        val durationLong = longArgument(toolCall, "duration_seconds") ?: 300L
        val numericValues = listOf(cpuPercentLong, cpuWorkersLong, memoryMbLong, durationLong)
        if (numericValues.any { it !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }) {
            return errorResult(toolCall, "performance stress parameter is outside integer range")
        }
        val config = PerformanceStressConfig(
            cpuPercent = cpuPercentLong.toInt(),
            cpuWorkers = cpuWorkersLong.toInt(),
            memoryMb = memoryMbLong.toInt(),
            durationSeconds = durationLong.toInt()
        )
        stressController.validate(config)?.let { return errorResult(toolCall, it) }

        val requestedAt = System.currentTimeMillis()
        return try {
            PerformanceStressService.start(context, config)
            val state = awaitStressStart(config, requestedAt)
                ?: return errorResult(toolCall, "performance stress start timed out")
            if (!state.active) errorResult(toolCall, state.error ?: "performance stress start failed")
            else stressResult(toolCall, state)
        } catch (e: Exception) {
            errorResult(toolCall, "performance stress start failed: ${e.message}")
        }
    }

    private suspend fun stopStress(toolCall: ToolCall): ToolResult {
        if (!stressController.state.value.active) {
            return errorResult(toolCall, "no performance stress is running")
        }
        return try {
            PerformanceStressService.stop(context)
            val state = awaitStressStop()
                ?: return errorResult(toolCall, "performance stress stop timed out")
            stressResult(toolCall, state)
        } catch (e: Exception) {
            errorResult(toolCall, "performance stress stop failed: ${e.message}")
        }
    }

    private fun getStressStatus(toolCall: ToolCall): ToolResult =
        stressResult(toolCall, stressController.state.value)

    private fun stressResult(toolCall: ToolCall, state: PerformanceStressState) =
        successResult(toolCall, JsonObject().apply {
            addProperty("success", true)
            add("stress", gson.toJsonTree(state))
        })

    private suspend fun awaitSession(id: String): PerformanceSessionEntity? {
        repeat(40) {
            repository.getSession(id)?.let { return it }
            delay(100L)
        }
        return null
    }

    private suspend fun awaitTerminalSession(id: String): PerformanceSessionEntity? {
        repeat(50) {
            repository.getSession(id)?.let { session ->
                if (session.status != PerformanceSessionStatus.RUNNING) return session
            }
            delay(100L)
        }
        return repository.getSession(id)
    }

    private suspend fun awaitStressStart(
        config: PerformanceStressConfig,
        requestedAt: Long
    ): PerformanceStressState? {
        repeat(100) {
            stressController.state.value.let { state ->
                if (state.config == config && (state.startedAtMs ?: 0L) >= requestedAt) return state
                if (state.config == config && state.error != null) return state
            }
            delay(100L)
        }
        return null
    }

    private suspend fun awaitStressStop(): PerformanceStressState? {
        repeat(50) {
            stressController.state.value.let { if (!it.active) return it }
            delay(100L)
        }
        return stressController.state.value.takeUnless { it.active }
    }

    private fun stringArgument(toolCall: ToolCall, name: String): String? =
        toolCall.arguments.get(name)?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }

    private fun longArgument(toolCall: ToolCall, name: String): Long? =
        runCatching { toolCall.arguments.get(name)?.takeIf { it.isJsonPrimitive }?.asLong }.getOrNull()

    private fun successResult(toolCall: ToolCall, value: JsonObject) = ToolResult(toolCall.id, value.toString())

    private fun errorResult(toolCall: ToolCall, message: String) = ToolResult(
        toolCall.id,
        JsonObject().apply {
            addProperty("success", false)
            addProperty("message", message)
        }.toString(),
        isError = true
    )

    private fun objectSchema(
        properties: Map<String, JsonObject>,
        required: List<String> = emptyList()
    ) = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply { properties.forEach { (name, schema) -> add(name, schema) } })
        if (required.isNotEmpty()) {
            add("required", JsonArray().apply { required.forEach(::add) })
        }
        addProperty("additionalProperties", false)
    }

    private fun stringProperty(description: String) = JsonObject().apply {
        addProperty("type", "string")
        addProperty("description", description)
    }

    private fun integerProperty(description: String, minimum: Int, maximum: Int) = JsonObject().apply {
        addProperty("type", "integer")
        addProperty("description", description)
        addProperty("minimum", minimum)
        addProperty("maximum", maximum)
    }

    private companion object {
        val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}
