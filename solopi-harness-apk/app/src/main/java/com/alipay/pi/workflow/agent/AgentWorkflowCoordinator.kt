package com.alipay.pi.workflow.agent

import android.os.SystemClock
import android.os.Build
import android.accessibilityservice.AccessibilityService
import android.content.Context
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.AccessibilityUiEventClock
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.notification.AgentNotificationWake
import com.alipay.pi.testing.TestOperationGate
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.workflow.SoloPiWorkflowResult
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.security.MessageDigest
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Android-local Agent session lifecycle and main-screen observation. */
@Singleton
class AgentWorkflowCoordinator internal constructor(
    private val state: AgentSessionState,
    private val pages: AgentPageSource,
    private val permissionsReady: () -> Boolean,
    private val scope: CoroutineScope,
    private val actions: AgentActionExecutor = AgentActionExecutor { _, _, _ -> false },
    private val screenshots: AgentScreenshotSource? = null,
    private val events: () -> AccessibilityUiEventClock.Snapshot = AccessibilityUiEventClock::snapshot,
    private val frames: AgentTargetFrameSource? = null,
    private val virtualFactory: AgentVirtualFactory? = null,
    private val virtualAvailable: () -> Boolean = { false }
) {
    @Inject constructor(gate: TestOperationGate, adb: AdbManager, displayManager: SecondaryDisplayManager, @ApplicationContext context: Context) : this(
        AgentSessionState(object : AgentLease {
            override fun acquire(owner: String) = gate.tryStartAgent(owner)
            override fun held(owner: String) = gate.isAgentOwner(owner)
            override fun release(owner: String) = gate.finishAgent(owner)
        }, object : AgentClock {
            override fun elapsedMs() = SystemClock.elapsedRealtime()
            override fun wallMs() = System.currentTimeMillis()
        }, AgentTimelineStore(context.cacheDir)),
        AccessibilityAgentPageSource(),
        { AccessibilityCoreService.isRunning() && adb.isConnected },
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        AgentActionExecutor { request, signature, completed ->
            val service = AccessibilityCoreService.instance
            when (request.type) {
                "back", "home" -> {
                    val action = if (request.type == "back") AccessibilityService.GLOBAL_ACTION_BACK else AccessibilityService.GLOBAL_ACTION_HOME
                    val result = service?.performGlobalAction(action) == true
                    completed(result)
                    result
                }
                "click", "input", "longClick", "scroll" -> AccessibilityAgentPageSource().performNode(request, signature, completed)
                else -> false
            }
        },
        AgentScreenshotStore(context, adb),
        AccessibilityUiEventClock::snapshot,
        AgentTargetFrameSource { page -> AccessibilityAgentPageSource().captureTargetFrame(page) },
        AgentVirtualFactory { target -> AgentVirtualSession(displayManager, target) },
        { Build.VERSION.SDK_INT >= 34 && adb.isLocalConnected }
    )

    init {
        scope.launch {
            while (true) {
                delay(500)
                state.expireIfDue()
                state.claimAutomaticResourceCleanup()?.let { cleanup -> scope.launch { releaseResource(cleanup) } }
            }
        }
    }

    suspend fun execute(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult {
        val type = params["type"].orEmpty()
        if (type in MUTATIONS && !protectedCaller) return error("adb_required", "Agent changes require the protected ADB transport")
        return when (type) {
            "capabilities" -> capabilities()
            "start" -> start(params)
            "start-status" -> startStatus(params)
            "status" -> wrapSession(state.status(params["sessionId"], params["ownerToken"]))
            "observe" -> observe(params)
            "timeline" -> wrap(state.timeline(params["sessionId"], params["ownerToken"]))
            "pause", "resume", "end", "cancel" -> wrapSession(state.mutate(params["sessionId"], params["ownerToken"], type))
            "cleanup" -> cleanup(params)
            "receipt" -> receipt(params)
            "act" -> act(params)
            "notification-status" -> notificationStatus(params)
            "virtual-preview" -> virtualPreview(params)
            "" -> error("missing_type", "Parameter 'type' is required")
            else -> error("unsupported_type", "Unsupported Agent operation")
        }
    }

    private fun capabilities(): SoloPiWorkflowResult {
        val virtualSupported = virtualFactory != null && virtualAvailable()
        val agentReady = permissionsReady()
        val virtualReady = virtualSupported && agentReady
        return success(JsonObject().apply {
            addProperty("protocolVersion", "1.0")
            add("queries", strings("capabilities", "start-status", "status", "observe", "timeline", "receipt", "notification-status", "virtual-preview"))
            add("commands", strings("start", "act", "pause", "resume", "end", "cancel", "cleanup"))
            add("actions", strings("click", "longClick", "input", "scroll", "back", "home", "wait"))
            add("screenModes", if (virtualSupported) strings("main", "virtual") else strings("main"))
            add("virtualActions", strings("click", "input", "scroll"))
            addProperty("virtualScreenshotAvailable", virtualReady && screenshots?.supportsVirtual == true)
            addProperty("virtualOcrBundled", screenshots?.supportsVirtualOcr == true)
            addProperty("virtualVisualClickAvailable", virtualReady && screenshots?.supportsVirtual == true && screenshots.supportsVirtualOcr)
            addProperty("virtualVisualScrollAvailable", virtualReady && screenshots?.supportsVirtual == true && screenshots.supportsVirtualOcr)
            add("settleStrategies", strings("legacy", "event-stable-v1"))
            addProperty("defaultSettleStrategy", "legacy")
            add("actionValidationStrategies", if (frames != null) strings("full-page", "target-context-v1") else strings("full-page"))
            addProperty("defaultActionValidationStrategy", "full-page")
            addProperty("arbitraryShell", false)
            addProperty("mutationTransport", "adb-scheme")
            addProperty("partial", true)
            addProperty("screenshotAvailable", agentReady && screenshots?.mainCaptureAvailable == true)
        })
    }

    private fun start(params: Map<String, String>): SoloPiWorkflowResult {
        val token = params["ownerToken"] ?: return error("missing_parameter", "Parameter 'ownerToken' is required")
        val screenMode = params["screenMode"] ?: "main"
        if (screenMode !in setOf("main", "virtual")) return error("invalid_screen_mode", "Unknown screen mode")
        if (screenMode == "virtual" && (virtualFactory == null || !virtualAvailable()))
            return error("virtual_screen_unavailable", "Virtual screen requires Android 14 and local ADB")
        val target = if (screenMode == "virtual") params["targetPackage"] else null
        if (screenMode == "virtual" && (target == null || target.length > 255 ||
                !Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+").matches(target)))
            return error("invalid_target_package", "A valid target package is required")
        val strategy = params["settleStrategy"] ?: "legacy"
        if (strategy !in setOf("legacy", "event-stable-v1")) return error("invalid_settle_strategy", "This settle strategy is not available yet")
        val validation = params["actionValidationStrategy"] ?: "full-page"
        if (validation !in setOf("full-page", "target-context-v1"))
            return error("invalid_action_validation_strategy", "This action strategy is not available yet")
        if (screenMode == "virtual" && validation != "full-page") return error("virtual_strategy_unsupported", "Virtual sessions require full-page validation")
        if (validation == "target-context-v1" && frames == null) return error("invalid_action_validation_strategy", "This action strategy is not available yet")
        val config = try {
            AgentSessionConfig(
                intParam(params, "maxSteps", 50, 1..200),
                longParam(params, "maxDurationMs", 300_000, 1_000L..1_800_000L),
                longParam(params, "idleTimeoutMs", 30_000, 1_000L..300_000L),
                intParam(params, "maxRepeatedActions", 3, 1..20),
                intParam(params, "maxNoProgressSteps", 3, 1..20),
                strategy,
                validation,
                screenMode,
                target
            )
        } catch (e: InvalidAgentParameter) { return error("invalid_parameter", e.message ?: "Invalid Agent parameter") }
        val started = state.start(token, config)
        val ticket = started.value ?: return error(started.error ?: "start_failed", "Agent session could not start")
        scope.launch {
            var page: JsonObject? = null
            var failure: String? = "initial_observation_failed"
            var artifact: AgentScreenshotArtifact? = null
            var frame: AgentTargetFrame? = null
            try {
                var canCapture = true
                if (screenMode == "virtual") {
                    val control = requireNotNull(virtualFactory).create(requireNotNull(target))
                    if (!state.attachResource(ticket, control)) { failure = "session_cancelled"; canCapture = false }
                    else if (!permissionsReady() || !control.create()) { failure = "virtual_screen_unavailable"; canCapture = false }
                    else if (!state.submitWhileWorkActive(ticket) { runBlocking { control.launch() } }) {
                        failure = "virtual_launch_unconfirmed"; canCapture = false
                    }
                }
                val result = if (canCapture) loadPage(ticket) else AgentPageResult(error = failure)
                page = result.page
                failure = result.error
                if (page != null) {
                    val evidence = captureEvidence(ticket, page, includeOcr = params["skipVirtualOcr"] != "true")
                    page = evidence.page; artifact = evidence.artifact; failure = evidence.error
                    page?.let { frame = pinFrame(ticket, it) }
                }
            } catch (_: Exception) { failure = "initial_observation_failed" }
            finally {
                val finished = state.finishObservation(ticket, page, failure, initial = true, frame = frame)
                if (finished.value == null) artifact?.let { screenshots?.discard(it) }
            }
        }
        val snapshot = state.status(ticket.sessionId, token, touch = false).value ?: return error("start_failed", "Agent session could not be read")
        return success(JsonObject().apply { addProperty("accepted", true); add("session", snapshot) })
    }

    private fun startStatus(params: Map<String, String>): SoloPiWorkflowResult {
        val token = params["ownerToken"]
        val current = state.status(null, token, byOwner = true, touch = false)
        val session = current.value ?: return error(current.error ?: "session_not_found", "Agent session not found")
        val id = session.get("sessionId").asString
        val observation = state.currentObservation(id, token).value
        return success(JsonObject().apply {
            add("session", session)
            if (observation != null) add("observation", observation) else add("observation", com.google.gson.JsonNull.INSTANCE)
            val timeline = state.timeline(id, token).value
            addProperty("timelineAvailable", timeline?.get("timelineAvailable")?.asBoolean == true)
            addProperty("timelineComplete", timeline?.get("timelineComplete")?.asBoolean == true)
            timeline?.get("timelinePath")?.let { add("timelinePath", it.deepCopy()) }
        })
    }

    private suspend fun observe(params: Map<String, String>): SoloPiWorkflowResult {
        val started = state.beginObservation(params["sessionId"], params["ownerToken"])
        val ticket = started.value ?: return error(started.error ?: "observation_failed", "Observation cannot start")
        var page: JsonObject? = null
        var failure: String? = "observation_interrupted"
        var artifact: AgentScreenshotArtifact? = null
        var frame: AgentTargetFrame? = null
        val finished: AgentStateResult<JsonObject>
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                val captured = loadPage(ticket)
                page = captured.page
                failure = captured.error
                page?.let {
                    val evidence = captureEvidence(ticket, it, includeOcr = params["skipVirtualOcr"] != "true")
                    page = evidence.page; artifact = evidence.artifact; failure = evidence.error
                    page?.let { current -> frame = pinFrame(ticket, current) }
                }
            }
        } finally {
            finished = state.finishObservation(ticket, page, failure, initial = false, frame = frame)
            if (finished.value == null) artifact?.let { screenshots?.discard(it) }
        }
        val observation = finished.value ?: return error(finished.error ?: "observation_failed", "Observation could not be captured")
        val session = state.status(params["sessionId"], params["ownerToken"], touch = false).value
            ?: return error("session_not_found", "Agent session not found")
        return success(JsonObject().apply { add("session", session); add("observation", observation) })
    }

    private fun receipt(params: Map<String, String>): SoloPiWorkflowResult {
        val result = state.receipt(params["sessionId"], params["ownerToken"], params["stepId"])
        val value = result.value ?: return error(result.error ?: "receipt_not_found", "Agent receipt is unavailable")
        val session = state.status(params["sessionId"], params["ownerToken"], touch = false).value
            ?: return error("session_not_found", "Agent session not found")
        return success(JsonObject().apply { add("receipt", value); add("session", session) })
    }

    private fun notificationStatus(params: Map<String, String>): SoloPiWorkflowResult {
        val status = state.readVirtualSession(params["sessionId"], params["ownerToken"]) { AgentNotificationWake.counter.snapshot() }
        val value = status.value ?: return error(status.error ?: "virtual_screen_unavailable", "Agent notification status is unavailable")
        return success(JsonObject().apply { add("notification", value) })
    }

    private suspend fun virtualPreview(params: Map<String, String>): SoloPiWorkflowResult {
        val started = state.beginVirtualPreview(params["sessionId"], params["ownerToken"])
        val ticket = started.value ?: return error(started.error ?: "virtual_screen_unavailable", "Virtual preview is unavailable")
        var artifact: AgentScreenshotArtifact? = null
        var control: AgentVirtualControl? = null
        var preview: JsonObject? = null
        var failure: String? = "virtual_preview_unavailable"
        val completed: AgentStateResult<JsonObject>
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                control = state.workResource(ticket) as? AgentVirtualControl
                val display = control?.displayId()
                val original = if (display != null) capture(ticket).page else null
                if (original == null) failure = "virtual_screen_unavailable"
                else {
                    val captured = captureEvidenceWithoutOcr(ticket, original)
                    artifact = captured.artifact
                    val image = captured.artifact?.metadata
                    val encoded = if (image != null) screenshots?.virtualPreview(ticket.sessionId, image) else null
                    val after = if (state.workStillActive(ticket) && state.workResource(ticket) === control) capture(ticket).page else null
                    if (captured.page == null || encoded == null || display == null || after == null ||
                        control?.displayId() != display || after.get("signature")?.asString != captured.page.get("signature")?.asString ||
                        after.getAsJsonObject("page")?.get("displayId")?.asInt != display) {
                        failure = captured.error ?: "virtual_preview_stale"
                    } else {
                        encoded.addProperty("displayId", display)
                        preview = encoded
                        failure = null
                    }
                }
            }
        } catch (_: Exception) { failure = "virtual_preview_unavailable" }
        finally {
            artifact?.let { runCatching { screenshots?.discard(it) } }
            completed = state.finishVirtualPreview(ticket, control, preview, failure)
        }
        val value = completed.value ?: return error(completed.error ?: "virtual_preview_unavailable", "Virtual preview is unavailable")
        return success(value)
    }

    private suspend fun cleanup(params: Map<String, String>): SoloPiWorkflowResult {
        val id = params["sessionId"]
        val token = params["ownerToken"]
        val claimed = state.claimResourceCleanup(id, token)
        claimed.value?.let { releaseResource(it) }
        if (claimed.error != null && claimed.error != "resource_absent")
            return error(claimed.error, "Agent session cleanup could not be confirmed")
        return wrapSession(state.retryCleanup(id, token))
    }

    private suspend fun releaseResource(cleanup: AgentResourceCleanup) = withContext(NonCancellable + Dispatchers.IO) {
        var confirmed = false
        try { confirmed = cleanup.resource.release() } catch (_: Exception) { }
        finally { state.finishResourceCleanup(cleanup, confirmed) }
    }

    private fun act(params: Map<String, String>): SoloPiWorkflowResult {
        val session = state.status(params["sessionId"], params["ownerToken"], touch = false)
        if (session.value == null) return error(session.error ?: "session_not_found", "Agent session not found")
        val virtual = session.value.get("screenMode")?.asString == "virtual"
        val step = params["stepId"]?.takeIf { it.isNotEmpty() } ?: return error("missing_parameter", "Parameter 'stepId' is required")
        val observationId = params["observationId"]?.takeIf { it.isNotEmpty() } ?: return error("missing_parameter", "Parameter 'observationId' is required")
        val type = params["action"]?.takeIf { it.isNotEmpty() } ?: return error("missing_parameter", "Parameter 'action' is required")
        if (type !in setOf("click", "longClick", "input", "scroll", "back", "home", "wait")) return error("unsupported_action", "This Agent action is not available yet")
        if (virtual && (type !in setOf("click", "input", "scroll") || (type == "scroll" && (params["nodeId"].isNullOrEmpty() || params.containsKey("distance")))))
            return error("virtual_action_unsupported", "Virtual sessions support node click, input and scroll")
        val actionFields = setOf("nodeId", "text", "direction", "durationMs", "distance")
        val allowedFields = when (type) {
            "click" -> setOf("nodeId")
            "longClick" -> setOf("nodeId", "durationMs")
            "input" -> setOf("nodeId", "text")
            "scroll" -> setOf("nodeId", "direction", "distance")
            "wait" -> setOf("durationMs")
            else -> emptySet()
        }
        if (params.keys.any { it in actionFields && it !in allowedFields }) return error("invalid_action", "Unexpected action parameter")
        val nodeId = params["nodeId"]?.takeIf { it.length in 1..128 }
        if ((type in setOf("click", "longClick", "input") && nodeId == null) || (params.containsKey("nodeId") && nodeId == null))
            return error("invalid_action", "A valid nodeId is required")
        val input = if (type == "input") params["text"]?.takeIf { it.length <= MAX_INPUT_CHARS }
            ?: return error("invalid_action", "Input text is missing or too long") else null
        val duration = when (type) {
            "wait" -> params["durationMs"]?.toLongOrNull()?.takeIf { it in 100L..5_000L }
                ?: return error("invalid_action", "Wait duration must be between 100 and 5000 milliseconds")
            "longClick" -> if (!params.containsKey("durationMs")) 2_000L else params["durationMs"]?.toLongOrNull()?.takeIf { it in 100L..5_000L }
                ?: return error("invalid_action", "Long-click duration must be between 100 and 5000 milliseconds")
            else -> 0L
        }
        val direction = if (type == "scroll") params["direction"]?.takeIf { it in setOf("up", "down", "left", "right") }
            ?: return error("invalid_action", "Scroll direction must be up, down, left or right") else null
        val distance = if (type == "scroll") {
            if (!params.containsKey("distance")) 40 else params["distance"]?.toIntOrNull()?.takeIf { it in 1..90 }
                ?: return error("invalid_action", "Scroll distance must be between 1 and 90")
        } else 0
        val action = AgentActionRequest(type, nodeId, input, duration, direction, distance)
        val visualClick = virtual && type == "click" && nodeId?.startsWith("ocr-") == true
        val visualScroll = virtual && type == "scroll" && nodeId == "viewport-1"
        if (visualScroll && direction !in setOf("up", "down")) return error("invalid_action", "Visual scrolling supports up or down")
        val hashInput = JsonObject().apply {
            addProperty("type", type); addProperty("nodeId", nodeId); addProperty("text", input); addProperty("durationMs", duration)
            addProperty("direction", direction); addProperty("distance", distance)
        }
        val actionHash = MessageDigest.getInstance("SHA-256").digest(hashInput.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val reservation = state.reserveAction(params["sessionId"], params["ownerToken"], step, observationId, type, actionHash)
        val accepted = reservation.value ?: return error(reservation.error ?: "action_failed", "Agent action cannot be scheduled")
        accepted.ticket?.let { ticket ->
            scope.launch {
                var settled: JsonObject? = null
                var failure: String? = "action_interrupted"
                var artifact: AgentScreenshotArtifact? = null
                var verificationArtifact: AgentScreenshotArtifact? = null
                var baselineSignature: String? = null
                var settledFrame: AgentTargetFrame? = null
                try {
                    val completion = CompletableDeferred<Boolean>()
                    val fresh = loadPage(ticket)
                    val freshFrame = if (type == "click" && fresh.page != null) pinFrame(ticket, fresh.page) else null
                    try {
                        var checkedPage = fresh.page
                        var virtualPlan: AgentVirtualActionPlan? = null
                        var virtualControl: AgentVirtualControl? = null
                        var width = 0; var height = 0
                        var verificationError: String? = null
                        if (virtual && checkedPage != null) {
                            val before = state.workObservation(ticket)
                            val evidence = captureEvidence(ticket, checkedPage, includeOcr = visualClick)
                            checkedPage = evidence.page
                            verificationArtifact = evidence.artifact
                            val oldImage = before?.getAsJsonObject("screenshotArtifact")
                            val newImage = checkedPage?.getAsJsonObject("screenshotArtifact")
                            virtualControl = state.workResource(ticket) as? AgentVirtualControl
                            if (before == null || oldImage == null || newImage == null || checkedPage == null || virtualControl == null ||
                                before.get("signature")?.asString != checkedPage.get("signature")?.asString) {
                                verificationError = evidence.error ?: "stale_observation"
                            } else {
                                width = oldImage.get("width")?.asInt ?: 0
                                height = oldImage.get("height")?.asInt ?: 0
                                virtualPlan = when {
                                    visualClick -> AgentVirtualVisualGuard.plan(before.getAsJsonObject("page"),
                                        before.getAsJsonObject("ocr"), checkedPage.getAsJsonObject("ocr"), requireNotNull(nodeId), width, height)
                                    visualScroll -> AgentVirtualVisualGuard.scrollPlan(before.getAsJsonObject("page"),
                                        before.getAsJsonObject("ocr"), direction, width, height)
                                    else -> AgentVirtualActionGuard.plan(before.getAsJsonObject("page"), action, width, height)
                                }
                                if (virtualPlan == null) verificationError = "virtual_target_unavailable"
                                else if (screenshots?.compareVirtualRegions(ticket.sessionId, oldImage, newImage, virtualPlan.evidence) != true)
                                    verificationError = "target_pixels_changed"
                            }
                        }
                        baselineSignature = checkedPage?.get("signature")?.asString
                        val dispatchPage = checkedPage
                        failure = if (dispatchPage == null) verificationError ?: fresh.error ?: "page_capture_failed"
                        else if (verificationError != null) verificationError
                        else state.dispatchAction(ticket, dispatchPage, actionHash, action, freshFrame) { proof ->
                                val identity = proof?.path?.let { freshFrame?.identities?.get(it) }
                                if (proof != null && (identity == null || proof.freshNodeId == null)) false
                                else {
                                    val selected = if (proof != null) action.copy(nodeId = proof.freshNodeId, targetIdentity = identity) else action
                                    permissionsReady() && if (virtual) {
                                        val control = virtualControl
                                        control != null && state.workResource(ticket) === control &&
                                            if (visualClick) control.submitVisual(requireNotNull(virtualPlan), width, height, dispatchPage.get("signature").asString) { completion.complete(it) }
                                            else if (visualScroll) control.submitVisualScroll(requireNotNull(virtualPlan), requireNotNull(direction), width, height, dispatchPage.get("signature").asString) { completion.complete(it) }
                                            else control.submit(selected, requireNotNull(virtualPlan), width, height, dispatchPage.get("signature").asString) { completion.complete(it) }
                                    } else (type == "wait" || actions.submit(selected, dispatchPage.get("signature").asString) { completion.complete(it) })
                                }
                            }
                    } finally { freshFrame?.close(); verificationArtifact?.let { screenshots?.discard(it) } }
                    if (failure == null) {
                        // Code security: cancellation cannot release the lease while a submitted gesture may still be running.
                        val performed = type == "wait" || withContext(NonCancellable) { completion.await() }
                        if (!performed) failure = "action_interrupted"
                        else {
                            if (type == "wait") delay(duration)
                            val result = settle(ticket, requireNotNull(baselineSignature))
                            settled = result.page
                            failure = result.error
                            settled?.let {
                                val evidence = captureEvidence(ticket, it)
                                settled = evidence.page; artifact = evidence.artifact; failure = evidence.error
                                settled?.let { current -> settledFrame = pinFrame(ticket, current) }
                            }
                        }
                    }
                } catch (_: Exception) { failure = "action_interrupted" }
                finally {
                    val finished = state.finishAction(ticket, settled, failure, settledFrame)
                    if (finished.value?.get("status")?.asString != "succeeded") artifact?.let { screenshots?.discard(it) }
                }
            }
        }
        return success(JsonObject().apply {
            addProperty("accepted", true); addProperty("stepId", step)
            addProperty("duplicate", accepted.ticket == null)
            add("receipt", accepted.receipt)
        })
    }

    private data class CapturedEvidence(val page: JsonObject?, val artifact: AgentScreenshotArtifact? = null, val error: String? = null)

    private fun pinFrame(ticket: AgentWorkTicket, page: JsonObject): AgentTargetFrame? {
        if (state.workValidationStrategy(ticket) != "target-context-v1") return null
        val frame = frames?.capture(page)
        page.addProperty("targetContextAvailable", frame != null)
        return frame
    }

    private suspend fun captureEvidence(ticket: AgentWorkTicket, original: JsonObject, includeOcr: Boolean = true): CapturedEvidence {
        val result = captureEvidenceWithoutOcr(ticket, original)
        if (state.workScreenMode(ticket) != "virtual" || result.page == null || result.artifact == null) return result
        if (!includeOcr) { result.page.addProperty("ocrSkipped", true); return result }
        val source = screenshots ?: return result
        if (!source.supportsVirtualOcr) { result.page.addProperty("ocrError", "ocr_unavailable"); return result }
        var comparison: AgentScreenshotArtifact? = null
        try {
            val recognized = try {
                withTimeoutOrNull(8_000) {
                    source.recognizeVirtual(ticket.sessionId, result.artifact.metadata, result.page.getAsJsonObject("page"))
                }
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
            if (!state.workStillActive(ticket)) {
                source.discard(result.artifact)
                return CapturedEvidence(null, error = "action_cancelled")
            }
            if (recognized == null) { result.page.addProperty("ocrError", "ocr_unavailable"); return result }
            val fresh = captureEvidenceWithoutOcr(ticket, result.page.deepCopy())
            comparison = fresh.artifact
            val width = result.artifact.metadata.get("width").asInt
            val height = result.artifact.metadata.get("height").asInt
            val lines = recognized.getAsJsonArray("lines")
            val regions = lines?.mapNotNull { parseBounds(it.asJsonObject.getAsJsonObject("bounds")) }
            val checkedRegions = if (regions?.isEmpty() == true) listOf(AgentBounds(0, 0, width, height)) else regions
            val revalidationError = when {
                !state.workStillActive(ticket) -> "ocr_session_ended"
                fresh.page == null || comparison == null -> "ocr_frame_unavailable"
                fresh.page.get("signature")?.asString != result.page.get("signature")?.asString -> "ocr_page_changed"
                lines == null || checkedRegions == null || regions?.size != lines.size() -> "ocr_invalid_result"
                !source.compareVirtualRegionBatch(ticket.sessionId, result.artifact.metadata, comparison.metadata, checkedRegions) -> "ocr_pixels_changed"
                else -> null
            }
            if (revalidationError != null) result.page.addProperty("ocrError", revalidationError)
            else {
                result.page.add("ocr", recognized)
                AgentVirtualVisualGuard.progressSignature(result.page.get("signature")?.asString, recognized)?.let {
                    result.page.addProperty("progressSignature", it)
                }
                val viewport = AgentVirtualVisualGuard.scrollPlan(result.page.getAsJsonObject("page"), recognized, "up", width, height)
                if (viewport != null) result.page.add("visualViewport", JsonObject().apply {
                    addProperty("nodeId", "viewport-1")
                    add("bounds", JsonObject().apply {
                        addProperty("left", viewport.target.left); addProperty("top", viewport.target.top)
                        addProperty("right", viewport.target.right); addProperty("bottom", viewport.target.bottom)
                    })
                    add("directions", strings("up", "down"))
                })
            }
            return result
        } catch (failure: Throwable) {
            source.discard(result.artifact)
            throw failure
        } finally { comparison?.let(source::discard) }
    }

    private suspend fun captureEvidenceWithoutOcr(ticket: AgentWorkTicket, original: JsonObject): CapturedEvidence {
        if (state.workScreenMode(ticket) != "virtual") return captureEvidenceOnce(ticket, original)
        var current = original
        var reason = "virtual_screenshot_unavailable"
        repeat(3) { attempt ->
            if (!state.workStillActive(ticket)) return CapturedEvidence(null, error = "action_cancelled")
            if (waitForVirtualEventQuiet(ticket)) {
                current = capture(ticket).page ?: return CapturedEvidence(null, error = "virtual_observation_unavailable")
            }
            val result = captureEvidenceOnce(ticket, current)
            if (result.error != null || result.page?.get("screenshotAvailable")?.asBoolean == true) return result
            reason = result.page?.get("screenshotError")?.asString ?: reason
            if (reason !in setOf("virtual_window_unavailable", "virtual_screenshot_unavailable", "page_changed_during_capture"))
                return CapturedEvidence(null, error = reason)
            if (attempt < 2) {
                delay(400)
                current = capture(ticket).page ?: return CapturedEvidence(null, error = "virtual_observation_unavailable")
            }
        }
        return CapturedEvidence(null, error = reason)
    }

    /** Waiting is only a readiness hint; captureEvidenceOnce still checks the full event sequence. */
    private suspend fun waitForVirtualEventQuiet(ticket: AgentWorkTicket): Boolean {
        val deadline = System.nanoTime() / 1_000_000L + 1_200L
        var waited = false
        while (state.workStillActive(ticket)) {
            val now = System.nanoTime() / 1_000_000L
            val event = events()
            if (!event.available || event.lastEventMs <= 0 || now < event.lastEventMs ||
                now - event.lastEventMs >= 150L || now >= deadline) break
            waited = true
            delay(minOf(50L, deadline - now))
        }
        return waited
    }

    private suspend fun captureEvidenceOnce(ticket: AgentWorkTicket, original: JsonObject): CapturedEvidence {
        val virtual = state.workScreenMode(ticket) == "virtual"
        val source = screenshots ?: return CapturedEvidence(original.apply {
            if (virtual) { addProperty("screenshotAvailable", false); addProperty("screenshotError", "virtual_screenshot_unavailable") }
        })
        if (!state.workStillActive(ticket)) return CapturedEvidence(original)
        val control = if (virtual) state.workResource(ticket) as? AgentVirtualControl else null
        val page = original.getAsJsonObject("page")
        val displayId = if (virtual) control?.displayId() else null
        val bounds = if (virtual) parseBounds(page?.getAsJsonObject("windowBounds")) else null
        if (virtual && (control == null || displayId == null || displayId <= 0 ||
                page?.get("displayId")?.asInt != displayId || page.get("complete")?.asBoolean != true || bounds == null))
            return CapturedEvidence(original.apply { addProperty("screenshotAvailable", false); addProperty("screenshotError", "virtual_window_unavailable") })
        val eventBefore = if (virtual || state.workStrategy(ticket) == "event-stable-v1") events() else null
        val capturedElapsed = if (virtual) state.workElapsed(ticket) ?: return CapturedEvidence(null, error = "action_cancelled") else null
        val result = if (virtual) source.captureVirtual(ticket.sessionId, requireNotNull(displayId), requireNotNull(bounds)) else source.capture(ticket.sessionId)
        val artifact = result.artifact
        if (virtual && result.error == "virtual_protected_or_blank_frame") return CapturedEvidence(null, error = result.error)
        if (artifact == null) return CapturedEvidence(original.apply {
            addProperty("screenshotAvailable", false); addProperty("screenshotError", result.error ?: "screen_capture_failed")
        })
        try {
            val expected = original.get("signature")?.takeIf { it.isJsonPrimitive }?.asString
            val after = if (state.workStillActive(ticket)) capture(ticket).page else null
            val eventAfter = if (eventBefore != null) events() else null
            if (expected.isNullOrEmpty() || after == null || after.get("signature")?.asString != expected || !state.workStillActive(ticket) ||
                (virtual && (state.workResource(ticket) !== control || control?.displayId() != displayId)) ||
                (eventBefore != null && (!eventBefore.available || eventAfter?.available != true || eventBefore.sequence != eventAfter.sequence))) {
                source.discard(artifact)
                return CapturedEvidence(original.apply {
                    addProperty("screenshotAvailable", false); addProperty("screenshotError", "page_changed_during_capture")
                })
            }
            return CapturedEvidence(original.apply {
                addProperty("screenshotAvailable", true); remove("screenshotError")
                if (capturedElapsed != null) addProperty("virtualCapturedElapsedMs", capturedElapsed)
                add("screenshotArtifact", artifact.metadata.deepCopy())
            }, artifact)
        } catch (failure: Throwable) {
            source.discard(artifact)
            throw failure
        }
    }

    private fun parseBounds(value: JsonObject?): AgentBounds? = try {
        value?.let { AgentBounds(it.get("left").asInt, it.get("top").asInt, it.get("right").asInt, it.get("bottom").asInt) }
            ?.takeIf { it.valid }
    } catch (_: Exception) { null }

    private suspend fun settle(ticket: AgentWorkTicket, baseline: String): AgentPageResult {
        if (state.workStrategy(ticket) == "event-stable-v1") return eventStablePage(ticket, baseline, "post-action")
        val started = System.nanoTime() / 1_000_000L
        var previous: String? = null
        var latest: JsonObject? = null
        var samples = 0
        var stable = false
        while (System.nanoTime() / 1_000_000L - started < SETTLE_TIMEOUT_MS) {
            if (!state.workStillActive(ticket)) return AgentPageResult(error = "action_cancelled")
            delay(SETTLE_INTERVAL_MS)
            if (!state.workStillActive(ticket)) return AgentPageResult(error = "action_cancelled")
            samples++
            val page = capture(ticket).page
            if (page == null) { latest = null; previous = null; continue }
            val current = page.get("signature")?.asString ?: continue
            latest = page
            if (current != baseline && current == previous) { stable = true; break }
            previous = current
        }
        val page = latest ?: return AgentPageResult(error = "settle_failed")
        page.add("settleTiming", JsonObject().apply {
            addProperty("strategy", "legacy"); addProperty("phase", "post-action")
            addProperty("elapsedMs", System.nanoTime() / 1_000_000L - started)
            addProperty("treeSamples", samples); addProperty("settled", stable); addProperty("timedOut", !stable)
        })
        return AgentPageResult(page)
    }

    private suspend fun loadPage(ticket: AgentWorkTicket): AgentPageResult = when (state.workStrategy(ticket)) {
        "legacy" -> if (state.workScreenMode(ticket) == "virtual") awaitVirtualPage(ticket) else capture(ticket)
        "event-stable-v1" -> eventStablePage(ticket, null, "root-ready")
        else -> AgentPageResult(error = "action_cancelled")
    }

    private suspend fun eventStablePage(ticket: AgentWorkTicket, baseline: String?, phase: String): AgentPageResult {
        val waiter = AgentUiWaiter<JsonObject>()
        val read = {
            val before = events()
            val page = capture(ticket).page
            val after = events()
            AgentUiSample(page, page?.get("signature")?.asString, before, after)
        }
        val active = { state.workStillActive(ticket) }
        val result = if (baseline == null) waiter.await(ROOT_TIMEOUT_MS, null, active, read)
            else waiter.awaitWithGrace(SETTLE_TIMEOUT_MS, TRANSITION_GRACE_MS, baseline, active, read)
        if (result.cancelled) return AgentPageResult(error = "action_cancelled")
        val page = result.value ?: return AgentPageResult(error = if (baseline == null) "page_root_unavailable" else "settle_failed")
        page.add("settleTiming", JsonObject().apply {
            addProperty("strategy", "event-stable-v1"); addProperty("phase", phase); addProperty("elapsedMs", result.elapsedMs)
            addProperty("treeSamples", result.samples); addProperty("settled", result.settled); addProperty("timedOut", result.timedOut)
        })
        return AgentPageResult(page)
    }

    private suspend fun awaitVirtualPage(ticket: AgentWorkTicket): AgentPageResult {
        val deadline = System.nanoTime() / 1_000_000L + ROOT_TIMEOUT_MS
        while (state.workStillActive(ticket) && System.nanoTime() / 1_000_000L < deadline) {
            val result = capture(ticket)
            if (result.page != null) return result
            delay(100)
        }
        return AgentPageResult(error = if (state.workStillActive(ticket)) "page_root_unavailable" else "action_cancelled")
    }

    private fun capture(ticket: AgentWorkTicket): AgentPageResult {
        if (!permissionsReady()) return AgentPageResult(error = "observation_permission_required")
        return if (state.workScreenMode(ticket) == "virtual")
            (state.workResource(ticket) as? AgentVirtualControl)?.capture() ?: AgentPageResult(error = "virtual_screen_unavailable")
        else if (state.workStillActive(ticket)) pages.capture() else AgentPageResult(error = "action_cancelled")
    }
    private fun wrapSession(value: AgentStateResult<JsonObject>) = value.value?.let { session ->
        success(JsonObject().apply { add("session", session) })
    } ?: error(value.error ?: "session_failed", "Agent session request failed")
    private fun wrap(value: AgentStateResult<JsonObject>) = value.value?.let(::success)
        ?: error(value.error ?: "session_failed", "Agent session request failed")
    private fun success(data: JsonObject) = SoloPiWorkflowResult(true, "agent", "completed", "Agent session request completed", data = data)
    private fun error(code: String, message: String) = SoloPiWorkflowResult(false, "agent", "error", message, code)
    private fun strings(vararg values: String) = JsonArray().apply { values.forEach(::add) }
    private class InvalidAgentParameter(key: String, minimum: Long, maximum: Long) :
        IllegalArgumentException("$key must be between $minimum and $maximum")

    private fun intParam(params: Map<String, String>, key: String, default: Int, range: IntRange): Int {
        val parsed = longParam(params, key, default.toLong(), range.first.toLong()..range.last.toLong())
        return parsed.toInt()
    }
    private fun longParam(params: Map<String, String>, key: String, default: Long, range: LongRange): Long {
        if (!params.containsKey(key)) return default
        val parsed = params[key]?.toLongOrNull()
        if (parsed == null || parsed !in range) throw InvalidAgentParameter(key, range.first, range.last)
        return parsed
    }

    companion object {
        private const val SETTLE_INTERVAL_MS = 250L
        private const val SETTLE_TIMEOUT_MS = 3_000L
        private const val ROOT_TIMEOUT_MS = 5_000L
        private const val TRANSITION_GRACE_MS = 5_000L
        private const val MAX_INPUT_CHARS = 4_096
        private val MUTATIONS = setOf("start", "act", "pause", "resume", "end", "cancel", "cleanup")
    }
}

internal data class AgentActionRequest(
    val type: String, val nodeId: String?, val text: String?, val durationMs: Long = 0,
    val direction: String? = null, val distance: Int = 0, val targetIdentity: AgentNodeIdentity? = null
)
internal fun interface AgentActionExecutor {
    fun submit(action: AgentActionRequest, signature: String, completed: (Boolean) -> Unit): Boolean
}
