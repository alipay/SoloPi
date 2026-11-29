package com.alipay.pi.testing

import com.alipay.pi.data.model.ScreenRecordingAnalysisOutcome
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.data.repository.ScreenRecordingRepository
import com.alipay.pi.workflow.SoloPiWorkflowResult
import com.google.gson.JsonObject
import java.io.File
import java.util.LinkedHashMap
import com.alipay.pi.data.model.ScreenRecordingAnalysis
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Source-compatible request lifecycle over the app's own bounded frame-difference analyzer. */
@Singleton
class VideoAnalysisWorkflowCoordinator private constructor(
    private val repository: ScreenRecordingRepository,
    private val analyze: suspend (String, Long, Double) -> ScreenRecordingAnalysis
) {
    @Inject constructor(repository: ScreenRecordingRepository, analyzer: ScreenRecordingAnalyzer) :
        this(repository, analyzer::analyzeExplicit)

    internal constructor(repository: ScreenRecordingRepository, runner: VideoAnalysisRunner) :
        this(repository, runner::analyze)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val receipts = LinkedHashMap<String, JsonObject>(32, 0.75f, true)
    private var activeRequestId: String? = null

    suspend fun execute(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult = withContext(Dispatchers.IO) {
        when (params["action"].orEmpty()) {
            "" -> error("missing_action", "Parameter 'action' is required")
            "status" -> status(params["requestId"])
            "start" -> if (!protectedCaller) error("adb_required", "Video analysis start requires the protected ADB transport") else start(params)
            else -> error("unsupported_action", "Unsupported video analysis action")
        }
    }

    private fun start(params: Map<String, String>): SoloPiWorkflowResult {
        val requestId = params["requestId"]
        if (!validRequestId(requestId)) return error("invalid_request_id", "Parameter 'requestId' is invalid")
        requestId!!
        synchronized(lock) { receipts[requestId]?.let { return receiptResult(it.deepCopy()) } }
        val offset = params["actionOffsetMs"]?.toLongOrNull()
        val threshold = params["differenceThreshold"]?.toDoubleOrNull()
        if (offset == null || offset !in 0L..3_600_000L || threshold == null || !threshold.isFinite() || threshold <= 0.0 || threshold > 1.0) {
            return rememberError(requestId, "invalid_parameter", "actionOffsetMs or differenceThreshold is invalid")
        }
        val rawPath = params["videoPath"].orEmpty()
        if (rawPath.isBlank() || rawPath.length > 4_096 || !File(rawPath).isAbsolute) {
            return rememberError(requestId, "invalid_parameter", "videoPath must identify a managed completed recording")
        }
        // Code security: resolve only by matching a completed app-owned repository record;
        // the supplied path never becomes an independent file read.
        val requestedFile = runCatching { File(rawPath).canonicalFile }.getOrNull()
            ?: return rememberError(requestId, "unsafe_video_path", "Unable to resolve the requested video path")
        val session = repository.sessionsFlow.value.firstOrNull { candidate ->
            candidate.status == ScreenRecordingStatus.COMPLETED &&
                repository.managedVideoFile(candidate)?.let { file ->
                    file.length() > 0L && file == requestedFile &&
                        runCatching { file == repository.createVideoFile(candidate.id) }.getOrDefault(false)
                } == true
        } ?: return rememberError(requestId, "invalid_parameter", "videoPath must identify a managed completed recording")
        val managed = repository.managedVideoFile(session)
            ?: return rememberError(requestId, "invalid_parameter", "Recording artifact is unavailable")
        val receipt = synchronized(lock) {
            receipts[requestId]?.let { return receiptResult(it.deepCopy()) }
            activeRequestId?.let { active ->
                val busy = failureReceipt(requestId, "analysis_busy", "Another video analysis is already active").apply {
                    addProperty("activeRequestId", active)
                }
                rememberLocked(requestId, busy)
                return receiptResult(busy)
            }
            activeRequestId = requestId
            JsonObject().apply {
                addProperty("success", true); addProperty("requestId", requestId); addProperty("state", "analyzing")
                addProperty("terminal", false); addProperty("videoFileName", managed.name)
                addProperty("videoPath", managed.absolutePath); addProperty("sizeBytes", managed.length())
                addProperty("actionOffsetMs", offset); addProperty("differenceThreshold", threshold)
                addProperty("measurement", "SoloPi-AI bounded frame difference")
                addProperty("analysisWindowMs", 60_000); addProperty("startedAt", System.currentTimeMillis())
                rememberLocked(requestId, this)
            }.deepCopy()
        }
        scope.launch {
            val result = try {
                val analysis = withTimeout(ANALYSIS_TIMEOUT_MS) { analyze(session.id, offset, threshold * 100.0) }
                if (analysis.outcome == ScreenRecordingAnalysisOutcome.COMPLETED && analysis.settledResponseTimeMs != null) {
                    Triple(analysis, null, null)
                } else Triple(analysis, "analysis_inconclusive", analysis.reason ?: "No stable visual response was observed")
            } catch (_: TimeoutCancellationException) {
                Triple(null, "analysis_timeout", "Video analysis exceeded its time limit")
            } catch (_: Throwable) {
                Triple(null, "analysis_failed", "Unable to analyze the managed recording")
            }
            synchronized(lock) {
                if (activeRequestId == requestId) {
                    val finished = requireNotNull(receipts[requestId]).deepCopy()
                    val analysis = result.first
                    val successful = result.second == null
                    finished.addProperty("success", successful); finished.addProperty("state", if (successful) "completed" else "failed")
                    finished.addProperty("terminal", true); finished.addProperty("completedAt", System.currentTimeMillis())
                    analysis?.let {
                        it.firstResponseTimeMs?.let { value -> finished.addProperty("firstResponseTimeMs", value) }
                        it.settledResponseTimeMs?.let { value -> finished.addProperty("visualResponseTimeMs", value) }
                        finished.addProperty("sampledFrames", it.sampledFrames)
                    }
                    if (!successful) { finished.addProperty("errorCode", result.second); finished.addProperty("error", result.third) }
                    activeRequestId = null
                    rememberLocked(requestId, finished)
                }
            }
        }
        return receiptResult(receipt)
    }

    private fun status(requestId: String?): SoloPiWorkflowResult {
        if (!validRequestId(requestId)) return error("invalid_request_id", "Parameter 'requestId' is invalid")
        val receipt = synchronized(lock) { receipts[requestId]?.deepCopy() }
            ?: return error("analysis_not_found", "Video analysis request was not found")
        return receiptResult(receipt)
    }

    private fun rememberError(requestId: String, code: String, message: String): SoloPiWorkflowResult = synchronized(lock) {
        receipts[requestId]?.let { return receiptResult(it.deepCopy()) }
        val receipt = failureReceipt(requestId, code, message)
        rememberLocked(requestId, receipt)
        receiptResult(receipt)
    }

    private fun rememberLocked(id: String, receipt: JsonObject) {
        receipts[id] = receipt.deepCopy()
        while (receipts.size > 32) {
            val removable = receipts.keys.firstOrNull { it != activeRequestId } ?: break
            receipts.remove(removable)
        }
    }
    private fun failureReceipt(id: String, code: String, message: String) = JsonObject().apply {
        addProperty("success", false); addProperty("requestId", id); addProperty("state", "failed")
        addProperty("terminal", true); addProperty("errorCode", code); addProperty("error", message)
    }
    private fun receiptResult(data: JsonObject): SoloPiWorkflowResult {
        val ok = data.get("success").asBoolean
        return SoloPiWorkflowResult(ok, "video-analysis", data.get("state").asString,
            if (ok) "Video analysis status" else data.get("error").asString,
            if (ok) null else data.get("errorCode").asString, data)
    }
    private fun error(code: String, message: String) = SoloPiWorkflowResult(false, "video-analysis", "failed", message, code)
    private fun validRequestId(id: String?) = id != null && REQUEST_ID.matches(id)
    private companion object {
        val REQUEST_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
        const val ANALYSIS_TIMEOUT_MS = 5 * 60 * 1_000L
    }
}

internal fun interface VideoAnalysisRunner {
    suspend fun analyze(id: String, actionOffsetMs: Long, thresholdPercent: Double): ScreenRecordingAnalysis
}
