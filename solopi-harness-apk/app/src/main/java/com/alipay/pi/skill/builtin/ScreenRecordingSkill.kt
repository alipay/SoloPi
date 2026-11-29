package com.alipay.pi.skill.builtin

import android.content.Context
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.data.model.ScreenRecordingAnalysisOutcome
import com.alipay.pi.data.model.ScreenRecordingSession
import com.alipay.pi.data.model.ScreenRecordingAnalysis
import com.alipay.pi.data.repository.ScreenRecordingRepository
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.testing.ScreenRecordingAnalyzer
import com.alipay.pi.testing.ScreenRecordingConsentCoordinator
import com.alipay.pi.testing.ScreenRecordingService
import com.alipay.pi.testing.ScreenRecordingUploader
import com.alipay.pi.testing.LegacyScreenRecordingOptions
import com.google.gson.Gson
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal fun screenRecordingTerminalError(session: ScreenRecordingSession): String? =
    if (session.status == ScreenRecordingStatus.COMPLETED) null else
        "Screen recording ${session.id} ended ${session.status}: ${session.errorMessage ?: session.stopReason ?: "not completed"}"

internal fun legacyRecordingAnalysisError(id: String, analysis: ScreenRecordingAnalysis): String? =
    if (analysis.outcome == ScreenRecordingAnalysisOutcome.COMPLETED) null else
        "Screen recording $id analysis inconclusive: ${analysis.reason ?: "no result"}"

@Singleton
class ScreenRecordingSkill @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: ScreenRecordingRepository,
    private val analyzer: ScreenRecordingAnalyzer,
    private val uploader: ScreenRecordingUploader,
    private val gson: Gson,
    private val consent: ScreenRecordingConsentCoordinator
) : Skill {
    override val id = "screen_recording"
    override val displayName = "屏幕录制与响应分析"
    override val description = "通过 MediaProjection 录制被测应用，标记操作并计算首次变化与稳定完成耗时"
    override val isEditable = false
    override val isDeletable = false

    override fun getToolDefinitions(): List<ToolDefinition> = listOf(
        ToolDefinition(
            "start_screen_recording",
            "请求 Android 屏幕捕获授权并启动 H.264 MP4 录制。返回 pending_permission 后必须由用户确认系统授权。",
            objectSchema(
                mapOf(
                    "name" to stringProperty("录制名称，1-120 字符"),
                    "max_dimension" to integerProperty("视频最长边，480-2160，默认1080", 480, 2160),
                    "frame_rate" to integerProperty("帧率；普通配置 10-60，精确配置 1-120", 1, 120),
                    "bitrate_mbps" to integerProperty("视频码率 Mbps，1-40，默认8", 1, 40),
                    "output_width" to integerProperty("精确视频宽度，须与高度及 kbps 同时提供", 128, 4096),
                    "output_height" to integerProperty("精确视频高度，须与宽度及 kbps 同时提供", 128, 4096),
                    "bitrate_kbps" to integerProperty("精确码率 kbps，须与宽高同时提供", 100, 50_000),
                    "max_duration_seconds" to integerProperty("自动停止时长，1-1800秒，默认300", 1, 1800),
                    "difference_threshold_percent" to numberProperty("变化像素阈值百分比，0.1-100，默认2.0", 0.1, 100.0),
                    "wait_for_permission_seconds" to integerProperty(
                        "等待用户完成系统录屏授权的秒数，0 表示立即返回 pending，旧 SoloPi 用例默认使用60秒",
                        0,
                        120
                    )
                )
            )
        ),
        ToolDefinition(
            "mark_screen_recording_action",
            "在当前录屏中标记被测操作时刻，后续帧差分析以该时刻为 T1。",
            objectSchema(mapOf("recording_id" to stringProperty("可选录屏 ID；默认当前录屏")))
        ),
        ToolDefinition(
            "stop_screen_recording",
            "停止当前录屏并等待 MP4 大小与 SHA-256 落盘；兼容旧 SoloPi 用例时可自动分析并上传。",
            objectSchema(
                mapOf(
                    "recording_id" to stringProperty("可选录屏 ID；默认当前录屏"),
                    "analyze_after_stop" to booleanProperty("停止后立即执行内置响应耗时分析"),
                    "legacy_require_analysis" to booleanProperty("旧用例要求分析得到有效结果"),
                    "upload_url" to stringProperty("可选；分析完成后上传到 HTTPS 或 loopback HTTP")
                )
            )
        ),
        ToolDefinition(
            "get_screen_recording_status",
            "获取指定或当前录屏的权限、录制、终态、动作标记与分析状态。",
            objectSchema(mapOf("recording_id" to stringProperty("可选录屏 ID")))
        ),
        ToolDefinition(
            "list_screen_recordings",
            "按创建时间倒序列出录屏历史。",
            objectSchema(mapOf("limit" to integerProperty("返回数量，1-100，默认20", 1, 100)))
        ),
        ToolDefinition(
            "analyze_screen_recording",
            "对已停止且已标记操作时刻的 MP4 执行内置帧差分析。",
            objectSchema(
                mapOf(
                    "recording_id" to stringProperty("录屏 ID"),
                    "sample_interval_ms" to integerProperty("取帧间隔，40-500毫秒，默认50", 40, 500),
                    "max_window_ms" to integerProperty("动作后分析窗口，500-60000毫秒，默认15000", 500, 60000),
                    "stable_frame_count" to integerProperty("判定稳定所需连续帧数，2-10，默认3", 2, 10)
                ),
                required = listOf("recording_id")
            )
        ),
        ToolDefinition(
            "export_screen_recording",
            "导出录屏 MP4。Harness CLI 会把文件复制到受保护的 artifact 流并返回大小与 SHA-256。",
            objectSchema(
                mapOf("recording_id" to stringProperty("录屏 ID")),
                required = listOf("recording_id")
            )
        ),
        ToolDefinition(
            "upload_screen_recording_analysis",
            "上传结构化响应耗时结果。默认使用设置中的录屏上传 URL，仅允许 HTTPS 或开发机 loopback HTTP。",
            objectSchema(
                mapOf(
                    "recording_id" to stringProperty("录屏 ID"),
                    "url" to stringProperty("可选上传 URL")
                ),
                required = listOf("recording_id")
            )
        ),
        ToolDefinition(
            "delete_screen_recording",
            "删除一个已结束录屏的 MP4 与持久化元数据。",
            objectSchema(
                mapOf("recording_id" to stringProperty("录屏 ID")),
                required = listOf("recording_id")
            )
        )
    )

    override suspend fun execute(toolCall: ToolCall): ToolResult = try {
        when (toolCall.name) {
            "start_screen_recording" -> start(toolCall)
            "mark_screen_recording_action" -> mark(toolCall)
            "stop_screen_recording" -> stop(toolCall)
            "get_screen_recording_status" -> status(toolCall)
            "list_screen_recordings" -> list(toolCall)
            "analyze_screen_recording" -> analyze(toolCall)
            "export_screen_recording" -> export(toolCall)
            "upload_screen_recording_analysis" -> upload(toolCall)
            "delete_screen_recording" -> delete(toolCall)
            else -> failure(toolCall, "unknown_tool", "Unknown screen recording tool")
        }
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        failure(toolCall, "screen_recording_failed", error.message ?: "Screen recording operation failed")
    }

    private suspend fun start(toolCall: ToolCall): ToolResult {
        val args = toolCall.arguments
        val legacy = args.get("legacy_screen_config")?.let { raw ->
            require(raw.isJsonObject) { "Invalid legacy screen recording parameters" }
            val values = raw.asJsonObject.entrySet().associate { (key, value) ->
                require(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Invalid legacy screen recording parameter" }
                key to value.asString
            }
            LegacyScreenRecordingOptions.parse(values)
        }
        val exactKeys = listOf("output_width", "output_height", "bitrate_kbps")
        require(legacy == null || exactKeys.none(args::has)) { "Conflicting screen recording parameters" }
        val exact = if (exactKeys.any(args::has)) exactKeys.map { key ->
            val value = args.get(key)
            require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "$key must be an integer" }
            runCatching { value.asBigDecimal.intValueExact() }.getOrElse { throw IllegalArgumentException("$key must be an integer") }
        } else null
        val config = ScreenRecordingConfig(
            name = args.string("name") ?: "屏幕录制 ${System.currentTimeMillis()}",
            maxDimension = args.int("max_dimension") ?: 1080,
            frameRate = legacy?.frameRate ?: args.int("frame_rate") ?: 30,
            bitrateMbps = args.int("bitrate_mbps") ?: 8,
            maxDurationSeconds = args.int("max_duration_seconds") ?: 300,
            differenceThresholdPercent = legacy?.differenceThresholdPercent ?: args.double("difference_threshold_percent") ?: 2.0,
            outputWidth = legacy?.outputWidth ?: exact?.get(0),
            outputHeight = legacy?.outputHeight ?: exact?.get(1),
            bitrateKbps = legacy?.bitrateKbps ?: exact?.get(2)
        ).validated()
        val session = repository.reserve(config)
        return try {
            consent.launch(context, session.id, config)
            val waitSeconds = (args.int("wait_for_permission_seconds") ?: 0).coerceIn(0, 120)
            if (waitSeconds == 0) {
                success(
                    toolCall,
                    JsonObject().apply {
                        addProperty("status", "pending_permission")
                        addProperty("requires_user_consent", true)
                        add("recording", gson.toJsonTree(session))
                    }
                )
            } else {
                repeat(waitSeconds * 10) {
                    delay(100L)
                    val current = repository.getSession(session.id) ?: error("Screen recording disappeared")
                    when (current.status) {
                        ScreenRecordingStatus.RECORDING -> return success(
                            toolCall,
                            JsonObject().apply {
                                addProperty("status", "recording")
                                addProperty("requires_user_consent", false)
                                add("recording", gson.toJsonTree(current))
                            }
                        )
                        ScreenRecordingStatus.FAILED,
                        ScreenRecordingStatus.INTERRUPTED,
                        ScreenRecordingStatus.CANCELLED -> error(
                            current.errorMessage ?: "Screen capture permission was not granted"
                        )
                        else -> Unit
                    }
                }
                val timedOut = repository.failPending(session.id, "permission_timeout", "Timed out waiting for screen capture permission")
                if (!timedOut) {
                    val current = repository.getSession(session.id)
                    if (current?.status == ScreenRecordingStatus.RECORDING) {
                        return success(toolCall, JsonObject().apply {
                            addProperty("status", "recording")
                            addProperty("requires_user_consent", false)
                            add("recording", gson.toJsonTree(current))
                        })
                    }
                    if (current?.status == ScreenRecordingStatus.STARTING) error("Screen recording ${session.id} is still starting after timeout")
                }
                error("Timed out waiting for screen capture permission")
            }
        } catch (error: Exception) {
            if (error is CancellationException) {
                withContext(NonCancellable) { repository.cancelPending(session.id) }
                throw error
            }
            repository.failPending(session.id, "permission_ui_unavailable", error.message ?: "Unable to show screen capture permission")
            throw error
        }
    }

    private suspend fun mark(toolCall: ToolCall): ToolResult {
        val session = resolveActive(toolCall.arguments.string("recording_id"))
        val updated = repository.markAction(session.id)
        return success(toolCall, gson.toJsonTree(updated).asJsonObject)
    }

    private suspend fun stop(toolCall: ToolCall): ToolResult {
        val session = resolveActive(toolCall.arguments.string("recording_id"))
        check(session.status == ScreenRecordingStatus.RECORDING) {
            "Screen capture permission is still pending; finish or deny the Android consent dialog first"
        }
        ScreenRecordingService.stop(context, session.id)
        repeat(120) {
            delay(100L)
            val current = repository.getSession(session.id) ?: error("Screen recording disappeared")
            if (!current.status.isActive()) {
                screenRecordingTerminalError(current)?.let { error(it) }
                if (toolCall.arguments.boolean("analyze_after_stop") != true) {
                    return success(toolCall, gson.toJsonTree(current).asJsonObject)
                }
                val analysis = analyzer.analyzeAndPersist(current.id)
                if (toolCall.arguments.boolean("legacy_require_analysis") == true) {
                    legacyRecordingAnalysisError(current.id, analysis)?.let { error(it) }
                }
                return success(
                    toolCall,
                    JsonObject().apply {
                        add("recording", gson.toJsonTree(repository.getSession(current.id) ?: current))
                        add("analysis", gson.toJsonTree(analysis))
                        toolCall.arguments.string("upload_url")?.let { url ->
                            add("upload", gson.toJsonTree(uploader.upload(current.id, url)))
                        }
                    }
                )
            }
        }
        error("Timed out while finalizing the screen recording")
    }

    private fun status(toolCall: ToolCall): ToolResult {
        val requestedId = toolCall.arguments.string("recording_id")
        val session = if (requestedId != null) repository.getSession(requestedId) else repository.activeSession()
        return if (session == null) {
            failure(toolCall, "recording_not_found", "Screen recording not found")
        } else {
            success(toolCall, gson.toJsonTree(session).asJsonObject)
        }
    }

    private fun list(toolCall: ToolCall): ToolResult {
        val limit = (toolCall.arguments.int("limit") ?: 20).coerceIn(1, 100)
        return success(
            toolCall,
            JsonObject().apply {
                addProperty("count", minOf(limit, repository.sessionsFlow.value.size))
                add("recordings", gson.toJsonTree(repository.sessionsFlow.value.take(limit)))
            }
        )
    }

    private suspend fun analyze(toolCall: ToolCall): ToolResult {
        val id = toolCall.arguments.string("recording_id") ?: error("recording_id is required")
        val session = repository.getSession(id) ?: error("Screen recording not found")
        check(!session.status.isActive()) { "Screen recording must be stopped before analysis" }
        val analysis = analyzer.analyzeAndPersist(
            sessionId = id,
            sampleIntervalMs = (toolCall.arguments.int("sample_interval_ms") ?: 50).toLong(),
            maxWindowMs = (toolCall.arguments.int("max_window_ms") ?: 15_000).toLong(),
            stableFrameCount = toolCall.arguments.int("stable_frame_count") ?: 3
        )
        return success(toolCall, gson.toJsonTree(analysis).asJsonObject)
    }

    private fun export(toolCall: ToolCall): ToolResult {
        val id = toolCall.arguments.string("recording_id") ?: error("recording_id is required")
        val session = repository.getSession(id) ?: error("Screen recording not found")
        check(!session.status.isActive()) { "Screen recording must be stopped before export" }
        val file = repository.managedVideoFile(session) ?: error("Screen recording artifact is missing")
        return success(
            toolCall,
            JsonObject().apply {
                addProperty("recording_id", id)
                addProperty("video_path", file.absolutePath)
                addProperty("byte_size", file.length())
                session.videoSha256?.let { addProperty("sha256", it) }
                addProperty("media_type", "video/mp4")
            }
        )
    }

    private suspend fun upload(toolCall: ToolCall): ToolResult {
        val id = toolCall.arguments.string("recording_id") ?: error("recording_id is required")
        val result = uploader.upload(id, toolCall.arguments.string("url"))
        return success(toolCall, gson.toJsonTree(result).asJsonObject)
    }

    private suspend fun delete(toolCall: ToolCall): ToolResult {
        val id = toolCall.arguments.string("recording_id") ?: error("recording_id is required")
        repository.delete(id)
        return success(toolCall, JsonObject().apply { addProperty("deleted_recording_id", id) })
    }

    private fun resolveActive(id: String?) = (id?.let(repository::getSession) ?: repository.activeSession())
        ?: error("No active screen recording")

    private fun success(toolCall: ToolCall, data: JsonObject): ToolResult = ToolResult(
        toolCall.id,
        JsonObject().apply {
            addProperty("success", true)
            add("data", data)
        }.toString()
    )

    private fun failure(toolCall: ToolCall, code: String, message: String): ToolResult = ToolResult(
        toolCall.id,
        JsonObject().apply {
            addProperty("success", false)
            addProperty("code", code)
            addProperty("message", message)
        }.toString(),
        isError = true
    )

    private fun objectSchema(
        properties: Map<String, JsonObject>,
        required: List<String> = emptyList()
    ) = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply { properties.forEach(::add) })
        if (required.isNotEmpty()) add("required", gson.toJsonTree(required))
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

    private fun numberProperty(description: String, minimum: Double, maximum: Double) = JsonObject().apply {
        addProperty("type", "number")
        addProperty("description", description)
        addProperty("minimum", minimum)
        addProperty("maximum", maximum)
    }

    private fun booleanProperty(description: String) = JsonObject().apply {
        addProperty("type", "boolean")
        addProperty("description", description)
    }

    private fun JsonObject.string(name: String): String? = get(name)
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.asString
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    private fun JsonObject.int(name: String): Int? = runCatching { get(name)?.asInt }.getOrNull()

    private fun JsonObject.double(name: String): Double? = runCatching { get(name)?.asDouble }.getOrNull()

    private fun JsonObject.boolean(name: String): Boolean? = runCatching { get(name)?.asBoolean }.getOrNull()

    private fun ScreenRecordingStatus.isActive(): Boolean =
        this == ScreenRecordingStatus.PENDING_PERMISSION || this == ScreenRecordingStatus.STARTING || this == ScreenRecordingStatus.RECORDING
}
