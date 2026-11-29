package com.alipay.pi.workflow.agent

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.security.MessageDigest
import java.util.UUID

internal interface AgentLease {
    fun acquire(owner: String): Boolean
    fun held(owner: String): Boolean
    fun release(owner: String): Boolean
}

internal interface AgentClock {
    fun elapsedMs(): Long
    fun wallMs(): Long
}

internal data class AgentSessionConfig(
    val maxSteps: Int,
    val maxDurationMs: Long,
    val idleTimeoutMs: Long,
    val maxRepeatedActions: Int,
    val maxNoProgressSteps: Int,
    val settleStrategy: String = "legacy",
    val actionValidationStrategy: String = "full-page",
    val screenMode: String = "main",
    val targetPackage: String? = null
)

internal data class AgentStateResult<T>(val value: T? = null, val error: String? = null)
internal data class AgentWorkTicket(val sessionId: String, val generation: Long, val workId: Long)
internal data class AgentActionReservation(val ticket: AgentWorkTicket?, val receipt: JsonObject)
internal fun interface AgentSessionResource {
    suspend fun release(): Boolean
    fun taskRestorationStatus(): String = "unknown"
}
internal data class AgentResourceCleanup(val sessionId: String, val generation: Long, val sequence: Long,
                                         val resource: AgentSessionResource)

/** Owner- and generation-bound session; no screen data or owner credential is persisted. */
internal class AgentSessionState(private val lease: AgentLease, private val clock: AgentClock,
                                 private val timelineSink: AgentTimelineSink? = null) {
    private var sessionId: String? = null
    private var ownerHash: ByteArray? = null
    private var leaseOwner: String? = null
    private var generation = 0L
    private var state = "idle"
    private var config: AgentSessionConfig? = null
    private var startedElapsed = 0L
    private var lastElapsed = 0L
    private var startedAt = 0L
    private var lastActivityAt = 0L
    private var finishedAt: Long? = null
    private var terminalReason: String? = null
    private var workPending = false
    private var workSequence = 0L
    private var activeWorkId: Long? = null
    private var observation: JsonObject? = null
    private var observationElapsed = 0L
    private var targetFrame: AgentTargetFrame? = null
    private var observationConsumed = false
    private var acceptedSteps = 0
    private var lastActionHash: String? = null
    private var repeatedActions = 0
    private var noProgressSteps = 0
    private val receipts = LinkedHashMap<String, JsonObject>()
    private val receiptHashes = HashMap<String, String>()
    private var activeStepId: String? = null
    private var actionDispatched = false
    private val events = ArrayDeque<JsonObject>()
    private var sequence = 0L
    private var eventsTruncated = false
    private var timelinePath: String? = null
    private var timelineComplete = timelineSink != null
    private var resource: AgentSessionResource? = null
    private var taskRestorationStatus: String? = null
    private var resourceCleanupSequence = 0L
    private var resourceCleanupInFlight: AgentResourceCleanup? = null
    private var resourceCleanupAttempted = false

    @Synchronized
    fun start(ownerToken: String, requested: AgentSessionConfig): AgentStateResult<AgentWorkTicket> {
        expireLocked()
        if (isLive() || leaseOwner != null) return error("session_conflict")
        if (ownerToken.length !in 16..128) return error("invalid_owner_token")
        if (requested.maxSteps !in 1..200 || requested.maxDurationMs !in 1_000L..1_800_000L ||
            requested.idleTimeoutMs !in 1_000L..300_000L || requested.maxRepeatedActions !in 1..20 ||
            requested.maxNoProgressSteps !in 1..20 || requested.settleStrategy !in setOf("legacy", "event-stable-v1") ||
            requested.actionValidationStrategy !in setOf("full-page", "target-context-v1") ||
            requested.screenMode !in setOf("main", "virtual") ||
            (requested.screenMode == "virtual" && (requested.actionValidationStrategy != "full-page" ||
                requested.targetPackage == null || requested.targetPackage.length > 255 ||
                !Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+").matches(requested.targetPackage)))) return error("invalid_config")
        val newOwner = "agent-lease-${UUID.randomUUID()}"
        if (!lease.acquire(newOwner)) return error("lease_conflict")
        generation++
        sessionId = "agent-session-${UUID.randomUUID()}"
        ownerHash = hash(ownerToken)
        leaseOwner = newOwner
        config = requested
        state = "active"
        terminalReason = null
        taskRestorationStatus = null
        startedElapsed = clock.elapsedMs()
        lastElapsed = startedElapsed
        startedAt = clock.wallMs()
        lastActivityAt = startedAt
        finishedAt = null
        observation = null
        observationElapsed = 0L
        targetFrame?.close(); targetFrame = null
        observationConsumed = false
        acceptedSteps = 0
        lastActionHash = null
        repeatedActions = 0
        noProgressSteps = 0
        receipts.clear()
        receiptHashes.clear()
        activeStepId = null
        actionDispatched = false
        workPending = true
        events.clear()
        sequence = 0
        eventsTruncated = false
        timelinePath = null
        timelineComplete = timelineSink != null
        resource = null
        resourceCleanupInFlight = null
        resourceCleanupAttempted = false
        event("session_started")
        return AgentStateResult(newWorkTicket())
    }

    @Synchronized
    fun status(id: String?, token: String?, byOwner: Boolean = false, touch: Boolean = true): AgentStateResult<JsonObject> {
        val identityError = identity(id, token, byOwner) ?: run {
            expireLocked()
            if (isLive() && touch) touchLocked()
            return AgentStateResult(snapshotLocked())
        }
        return error(identityError)
    }

    @Synchronized
    fun currentObservation(id: String?, token: String?): AgentStateResult<JsonObject> {
        identity(id, token)?.let { return error(it) }
        return observation?.let { AgentStateResult(it.deepCopy()) } ?: error("observation_not_found")
    }

    @Synchronized
    fun <T> readVirtualSession(id: String?, token: String?, read: () -> T): AgentStateResult<T> {
        identity(id, token)?.let { return error(it) }
        expireLocked()
        if (!isLive()) return error(if (state == "expired") "session_expired" else "terminal_session")
        if (!hasLease()) return error("lease_lost")
        if (config?.screenMode != "virtual" || (resource as? AgentVirtualControl)?.displayId()?.let { it > 0 } != true)
            return error("virtual_screen_unavailable")
        return AgentStateResult(read())
    }

    @Synchronized
    fun beginVirtualPreview(id: String?, token: String?): AgentStateResult<AgentWorkTicket> {
        identity(id, token)?.let { return error(it) }
        expireLocked()
        if (!isLive()) return error(if (state == "expired") "session_expired" else "terminal_session")
        if (!hasLease()) return error("lease_lost")
        if (config?.screenMode != "virtual" || (resource as? AgentVirtualControl)?.displayId()?.let { it > 0 } != true)
            return error("virtual_screen_unavailable")
        if (workPending) return error("session_busy")
        workPending = true
        return AgentStateResult(newWorkTicket())
    }

    @Synchronized
    fun finishVirtualPreview(ticket: AgentWorkTicket, expected: AgentVirtualControl?, result: JsonObject?, failure: String?): AgentStateResult<JsonObject> {
        if (!matches(ticket) || !workPending) return error("stale_work")
        expireLocked()
        workPending = false
        activeWorkId = null
        if (!isLive()) { releaseLocked(); return error(if (state == "expired") "session_expired" else "terminal_session") }
        if (!hasLease()) { terminateLocked("failed", "lease_lost"); return error("lease_lost") }
        if (expected == null || resource !== expected || expected.displayId()?.let { it > 0 } != true)
            return error("virtual_screen_unavailable")
        if (failure != null || result == null) return error(failure ?: "virtual_preview_unavailable")
        return AgentStateResult(result)
    }

    @Synchronized
    fun beginObservation(id: String?, token: String?): AgentStateResult<AgentWorkTicket> {
        identity(id, token)?.let { return error(it) }
        expireLocked()
        if (!isLive()) return error(if (state == "expired") "session_expired" else "terminal_session")
        if (workPending) return error("session_busy")
        if (!hasLease()) { terminateLocked("failed", "lease_lost"); return error("lease_lost") }
        workPending = true
        touchLocked()
        return AgentStateResult(newWorkTicket())
    }

    @Synchronized
    fun finishObservation(ticket: AgentWorkTicket, captured: JsonObject?, failure: String?, initial: Boolean,
                          frame: AgentTargetFrame? = null): AgentStateResult<JsonObject> {
        if (!matches(ticket) || !workPending) { frame?.close(); return error("stale_work") }
        expireLocked()
        workPending = false
        activeWorkId = null
        if (!isLive()) { frame?.close(); releaseLocked(); return error(if (state == "expired") "session_expired" else "terminal_session") }
        if (!hasLease()) { frame?.close(); terminateLocked("failed", "lease_lost"); return error("lease_lost") }
        if (captured == null || failure != null) {
            frame?.close()
            if (initial) terminateLocked("failed", failure ?: "initial_observation_failed")
            return error(failure ?: "observation_failed")
        }
        val created = captured.deepCopy().apply {
            addProperty("observationId", "observation-${UUID.randomUUID()}")
            addProperty("createdAt", clock.wallMs())
        }
        observation = created
        observationElapsed = captured.get("virtualCapturedElapsedMs")?.asLong ?: clock.elapsedMs()
        targetFrame?.close(); targetFrame = frame
        observationConsumed = false
        touchLocked()
        event("observation_created", created.get("observationId").asString)
        return AgentStateResult(created.deepCopy())
    }

    /** Reserve a step before scheduling: duplicates can never dispatch a second operation. */
    @Synchronized
    fun reserveAction(id: String?, token: String?, stepId: String, observationId: String,
                      actionType: String, actionHash: String): AgentStateResult<AgentActionReservation> {
        identity(id, token)?.let { return error(it) }
        if (stepId.length !in 1..128 || observationId.length !in 1..128) return error("invalid_step_id")
        receipts[stepId]?.let {
            if (receiptHashes[stepId] != actionHash || it.get("observationId").asString != observationId) return error("step_id_conflict")
            return AgentStateResult(AgentActionReservation(null, it.deepCopy()))
        }
        expireLocked()
        if (!isLive()) return error(if (state == "expired") "session_expired" else "terminal_session")
        if (state == "paused") return error("session_paused")
        if (workPending) return error("session_busy")
        if (!hasLease()) { terminateLocked("failed", "lease_lost"); return error("lease_lost") }
        if (receipts.size >= MAX_RECEIPTS) return error("receipt_capacity")
        val receipt = JsonObject().apply {
            addProperty("stepId", stepId); addProperty("observationId", observationId)
            add("action", JsonObject().apply { addProperty("type", actionType) })
            addProperty("status", "accepted"); addProperty("acceptedAt", clock.wallMs())
        }
        receipts[stepId] = receipt
        receiptHashes[stepId] = actionHash
        activeStepId = stepId
        actionDispatched = false
        workPending = true
        state = "acting"
        touchLocked()
        event("action_reserved", observationId, stepId)
        return AgentStateResult(AgentActionReservation(newWorkTicket(), receipt.deepCopy()))
    }

    /** Validation and synchronous submission share the session lock with cancel and expiry. */
    @Synchronized
    fun dispatchAction(ticket: AgentWorkTicket, fresh: JsonObject?, actionHash: String,
                       action: AgentActionRequest? = null, freshFrame: AgentTargetFrame? = null,
                       submit: (AgentTargetVerification?) -> Boolean): String? {
        if (!matches(ticket) || !workPending || activeStepId == null) return "stale_work"
        if (receiptHashes[activeStepId] != actionHash) return "action_mismatch"
        expireLocked()
        if (!isLive()) return if (state == "expired") "session_expired" else "terminal_session"
        if (!hasLease()) { terminateLocked("failed", "lease_lost"); return "lease_lost" }
        val current = observation
        val requested = receipts[activeStepId]?.get("observationId")?.asString
        // Code security: a step requires the current complete observation and a device-owned validation proof.
        val currentValid = current != null && !observationConsumed && requested == current.get("observationId")?.asString &&
            current.getAsJsonObject("page")?.get("complete")?.asBoolean == true &&
            fresh?.getAsJsonObject("page")?.get("complete")?.asBoolean == true
        if (!currentValid) return "stale_observation"
        val settings = requireNotNull(config)
        if (settings.screenMode == "virtual" && (clock.elapsedMs() < observationElapsed ||
                clock.elapsedMs() - observationElapsed > 30_000L)) return "stale_observation"
        val beforeSignature = current!!.get("signature")?.asString ?: return "stale_observation"
        val freshSignature = fresh?.get("signature")?.asString ?: return "stale_observation"
        val verification = if (settings.actionValidationStrategy == "target-context-v1" && action?.type == "click") {
            val beforeFrame = targetFrame
            val afterFrame = freshFrame
            val result = if (beforeFrame == null || afterFrame == null || action.nodeId == null ||
                beforeFrame.signature != beforeSignature || afterFrame.signature != freshSignature) {
                AgentTargetVerification(false, "context_unavailable")
            } else AgentTargetContext.verify(beforeFrame, afterFrame, action.nodeId)
            result.also {
                receipts[activeStepId]?.add("actionValidation", JsonObject().apply {
                    addProperty("strategy", "target-context-v1"); addProperty("result", if (!it.accepted) "rejected" else if (it.reusable) "verified" else "not_applicable")
                    addProperty("reason", it.reason); addProperty("fullPageChanged", beforeSignature != freshSignature)
                    addProperty("effectiveStrategy", if (it.accepted && it.reusable) "target-context-v1" else if (it.accepted) "full-page" else "none")
                })
            }.takeIf { it.accepted } ?: return "stale_observation"
        } else {
            if (settings.actionValidationStrategy == "target-context-v1") {
                receipts[activeStepId]?.add("actionValidation", JsonObject().apply {
                    addProperty("strategy", "target-context-v1"); addProperty("result", "not_applicable")
                    addProperty("reason", "action_requires_full_page"); addProperty("fullPageChanged", beforeSignature != freshSignature)
                    addProperty("effectiveStrategy", "full-page")
                })
            }
            if (freshSignature != beforeSignature) return "stale_observation"
            null
        }
        if (acceptedSteps >= settings.maxSteps) { terminateLocked("failed", "step_budget_exhausted"); return "step_budget_exhausted" }
        val repeat = if (lastActionHash == actionHash) repeatedActions + 1 else 1
        if (repeat > settings.maxRepeatedActions) { terminateLocked("failed", "loop_detected"); return "loop_detected" }
        acceptedSteps++
        repeatedActions = repeat
        lastActionHash = actionHash
        observationConsumed = true
        actionDispatched = true
        touchLocked()
        event("action_dispatched", requested, activeStepId)
        return if (try { submit(verification) } catch (_: Exception) { false }) null else "action_dispatch_failed"
    }

    @Synchronized
    fun finishAction(ticket: AgentWorkTicket, settled: JsonObject?, failure: String?, frame: AgentTargetFrame? = null): AgentStateResult<JsonObject> {
        if (!matches(ticket) || !workPending) { frame?.close(); return error("stale_work") }
        expireLocked()
        val stepId = activeStepId ?: run { frame?.close(); return error("stale_work") }
        val receipt = requireNotNull(receipts[stepId])
        workPending = false
        activeWorkId = null
        activeStepId = null
        val terminal = !isLive()
        val reason = if (terminal) terminalReason ?: "terminal_session" else failure
        if (reason != null || settled == null || !hasLease()) {
            frame?.close()
            val code = reason ?: if (!hasLease()) "lease_lost" else "action_settle_failed"
            receipt.addProperty("status", if (!actionDispatched && !terminal) "rejected" else "failed")
            receipt.addProperty("errorCode", code)
            receipt.addProperty("finishedAt", clock.wallMs())
            event(if (!actionDispatched && !terminal) "action_rejected" else "action_failed", receipt.get("observationId").asString, stepId,
                JsonObject().apply { addProperty("errorCode", code) })
            if (terminal) releaseLocked()
            else if (actionDispatched || code == "lease_lost") terminateLocked("failed", code)
            else state = "active"
            return AgentStateResult(receipt.deepCopy())
        }
        val previousSignature = observation?.get("signature")?.asString
        val previousProgress = observation?.get("progressSignature")?.takeIf { it.isJsonPrimitive }?.asString
        val created = settled.deepCopy().apply {
            addProperty("observationId", "observation-${UUID.randomUUID()}")
            addProperty("createdAt", clock.wallMs())
        }
        observation = created
        observationElapsed = settled.get("virtualCapturedElapsedMs")?.asLong ?: clock.elapsedMs()
        targetFrame?.close(); targetFrame = frame
        observationConsumed = false
        val currentProgress = created.get("progressSignature")?.takeIf { it.isJsonPrimitive }?.asString
        val unchanged = if (previousProgress != null && currentProgress != null) previousProgress == currentProgress
            else created.get("signature")?.asString == previousSignature
        noProgressSteps = if (unchanged) noProgressSteps + 1 else 0
        state = "active"
        touchLocked()
        receipt.addProperty("status", "succeeded")
        receipt.addProperty("finishedAt", clock.wallMs())
        receipt.add("settledObservation", created.deepCopy())
        event("action_settled", created.get("observationId").asString, stepId,
            JsonObject().apply { addProperty("settledObservationId", created.get("observationId").asString) })
        if (noProgressSteps >= requireNotNull(config).maxNoProgressSteps) terminateLocked("failed", "no_progress_loop_detected")
        return AgentStateResult(receipt.deepCopy())
    }

    @Synchronized
    fun receipt(id: String?, token: String?, stepId: String?): AgentStateResult<JsonObject> {
        identity(id, token)?.let { return error(it) }
        if (stepId.isNullOrEmpty()) return error("missing_parameter")
        return receipts[stepId]?.let { AgentStateResult(it.deepCopy()) } ?: error("receipt_not_found")
    }

    @Synchronized
    fun mutate(id: String?, token: String?, action: String): AgentStateResult<JsonObject> {
        identity(id, token)?.let { return error(it) }
        expireLocked()
        if (!isLive()) return error(if (state == "expired") "session_expired" else "terminal_session")
        when (action) {
            "pause" -> {
                if (state == "paused") return error("already_paused")
                if (workPending) return error("session_busy")
                state = "paused"; touchLocked(); event("session_paused")
            }
            "resume" -> {
                if (state != "paused") return error("not_paused")
                state = "active"; touchLocked(); event("session_resumed")
            }
            "end", "cancel" -> terminateLocked(if (action == "end") "ended" else "cancelled", "client_$action")
            else -> return error("unsupported_type")
        }
        return AgentStateResult(snapshotLocked())
    }

    @Synchronized
    fun timeline(id: String?, token: String?): AgentStateResult<JsonObject> {
        identity(id, token)?.let { return error(it) }
        return AgentStateResult(JsonObject().apply {
            add("events", JsonArray().apply { events.forEach { add(it.deepCopy()) } })
            addProperty("eventsTruncated", eventsTruncated)
            addProperty("timelineAvailable", timelineAvailable())
            addProperty("timelineComplete", timelineComplete && timelineAvailable())
            if (timelineAvailable()) addProperty("timelinePath", timelinePath)
        })
    }

    @Synchronized
    fun retryCleanup(id: String?, token: String?): AgentStateResult<JsonObject> {
        identity(id, token)?.let { return error(it) }
        if (isLive()) return error("session_not_terminal")
        if (workPending) return error("cleanup_unconfirmed")
        val owner = leaseOwner ?: return AgentStateResult(snapshotLocked())
        if (!lease.held(owner)) return error("lease_lost")
        releaseLocked()
        return if (leaseOwner == null) AgentStateResult(snapshotLocked()) else error("cleanup_unconfirmed")
    }

    /** The resource is registered before any asynchronous creation can have side effects. */
    @Synchronized
    fun attachResource(ticket: AgentWorkTicket, value: AgentSessionResource): Boolean {
        expireLocked()
        if (!matches(ticket) || !workPending || !isLive() || !hasLease() || resource != null) return false
        resource = value
        return true
    }

    /** A terminal resource receives one automatic cleanup attempt; subsequent attempts require its owner. */
    @Synchronized
    fun claimAutomaticResourceCleanup(): AgentResourceCleanup? {
        expireLocked()
        return if (resourceCleanupAttempted) null else claimResourceCleanupLocked()
    }

    @Synchronized
    fun claimResourceCleanup(id: String?, token: String?): AgentStateResult<AgentResourceCleanup> {
        identity(id, token)?.let { return error(it) }
        expireLocked()
        if (isLive()) return error("session_not_terminal")
        if (workPending || resourceCleanupInFlight != null) return error("cleanup_unconfirmed")
        if (resource == null) return error("resource_absent")
        return AgentStateResult(claimResourceCleanupLocked() ?: return error("cleanup_unconfirmed"))
    }

    @Synchronized
    fun finishResourceCleanup(ticket: AgentResourceCleanup, confirmed: Boolean): Boolean {
        val active = resourceCleanupInFlight
        if (active == null || active.sequence != ticket.sequence || active.generation != ticket.generation ||
            active.sessionId != ticket.sessionId || active.resource !== ticket.resource || resource !== ticket.resource) return false
        resourceCleanupInFlight = null
        if (config?.screenMode == "virtual") {
            taskRestorationStatus = try { ticket.resource.taskRestorationStatus() } catch (_: Exception) { "unknown" }
            if (taskRestorationStatus !in setOf("restored", "no_tracked_tasks", "unconfirmed", "unknown"))
                taskRestorationStatus = "unknown"
        }
        if (confirmed) {
            resource = null
            event("resource_released")
            releaseLocked()
        } else event("resource_cleanup_unconfirmed")
        return true
    }

    private fun claimResourceCleanupLocked(): AgentResourceCleanup? {
        val current = resource ?: return null
        if (isLive() || workPending || resourceCleanupInFlight != null) return null
        resourceCleanupAttempted = true
        return AgentResourceCleanup(requireNotNull(sessionId), generation, ++resourceCleanupSequence, current)
            .also { resourceCleanupInFlight = it }
    }

    @Synchronized
    fun expireIfDue() { expireLocked() }

    @Synchronized
    fun workStillActive(ticket: AgentWorkTicket): Boolean {
        expireLocked()
        return matches(ticket) && workPending && isLive() && hasLease()
    }

    @Synchronized
    fun workStrategy(ticket: AgentWorkTicket): String? = if (workStillActive(ticket)) config?.settleStrategy else null

    @Synchronized
    fun workValidationStrategy(ticket: AgentWorkTicket): String? = if (workStillActive(ticket)) config?.actionValidationStrategy else null

    @Synchronized
    fun workScreenMode(ticket: AgentWorkTicket): String? = if (workStillActive(ticket)) config?.screenMode else null

    @Synchronized
    fun workElapsed(ticket: AgentWorkTicket): Long? = if (workStillActive(ticket)) clock.elapsedMs() else null

    @Synchronized
    fun workResource(ticket: AgentWorkTicket): AgentSessionResource? = if (workStillActive(ticket)) resource else null

    @Synchronized
    fun workObservation(ticket: AgentWorkTicket): JsonObject? =
        if (workStillActive(ticket) && !observationConsumed) observation?.deepCopy() else null

    @Synchronized
    fun submitWhileWorkActive(ticket: AgentWorkTicket, action: () -> Boolean): Boolean {
        if (!workStillActive(ticket)) return false
        return try { action() } catch (_: Exception) { false }
    }

    private fun identity(id: String?, token: String?, byOwner: Boolean = false): String? {
        if (sessionId == null) return "session_not_found"
        if (!byOwner && id != sessionId) return "session_not_found"
        val expected = ownerHash ?: return "session_not_found"
        if (token == null || token.length !in 16..128 || !MessageDigest.isEqual(expected, hash(token))) {
            return if (byOwner) "session_not_found" else "owner_mismatch"
        }
        return null
    }

    private fun expireLocked() {
        if (!isLive()) return
        val settings = config ?: return
        val now = clock.elapsedMs()
        when {
            now - startedElapsed >= settings.maxDurationMs -> terminateLocked("expired", "max_duration_exceeded")
            now - lastElapsed >= settings.idleTimeoutMs -> terminateLocked("expired", "idle_timeout")
        }
    }

    private fun terminateLocked(next: String, reason: String) {
        if (!isLive()) return
        state = next
        targetFrame?.close(); targetFrame = null
        terminalReason = reason
        finishedAt = clock.wallMs()
        event("session_terminal", observation?.get("observationId")?.asString, details = JsonObject().apply { addProperty("reason", reason) })
        if (!workPending) releaseLocked()
    }

    private fun releaseLocked() {
        val owner = leaseOwner ?: return
        // Code security: the same session retains the device lease until resource cleanup is confirmed.
        if (resource != null || resourceCleanupInFlight != null) return
        if (lease.release(owner)) { leaseOwner = null; event("lease_released") }
    }

    private fun hasLease() = leaseOwner?.let(lease::held) == true
    private fun isLive() = state == "active" || state == "paused" || state == "acting"
    private fun newWorkTicket(): AgentWorkTicket {
        val workId = ++workSequence
        activeWorkId = workId
        return AgentWorkTicket(requireNotNull(sessionId), generation, workId)
    }
    private fun matches(ticket: AgentWorkTicket) =
        ticket.sessionId == sessionId && ticket.generation == generation && ticket.workId == activeWorkId
    private fun touchLocked() { lastElapsed = clock.elapsedMs(); lastActivityAt = clock.wallMs() }
    private fun event(type: String, observationId: String? = null, stepId: String? = null, details: JsonObject? = null) {
        if (events.size == MAX_EVENTS) { events.removeFirst(); eventsTruncated = true }
        val item = JsonObject().apply {
            addProperty("sequence", ++sequence); addProperty("timestamp", clock.wallMs()); addProperty("type", type)
            addProperty("sessionId", sessionId); addProperty("generation", generation)
            // A caller can supply any observation ID on a rejected action; never persist it as device evidence.
            addProperty("observationId", observationId?.takeIf { it == observation?.get("observationId")?.asString })
            addProperty("stepId", stepId)
            if (details != null) add("details", details.deepCopy())
        }
        events.addLast(item)
        if (timelineComplete) {
            val path = try { timelineSink?.append(requireNotNull(sessionId), item.deepCopy()) } catch (_: Exception) { null }
            if (path == null || (timelinePath != null && path != timelinePath)) timelineComplete = false
            else timelinePath = path
        }
    }

    private fun timelineAvailable(): Boolean = timelinePath?.let { path ->
        try { timelineSink?.exists(path) == true } catch (_: Exception) { false }
    } ?: false

    private fun snapshotLocked() = JsonObject().apply {
        addProperty("sessionId", sessionId); addProperty("generation", generation)
        addProperty("state", state); addProperty("active", isLive()); addProperty("terminal", !isLive() && state != "idle")
        addProperty("terminalReason", terminalReason); addProperty("startedAt", startedAt); addProperty("lastActivityAt", lastActivityAt)
        addProperty("finishedAt", finishedAt); addProperty("acceptedSteps", acceptedSteps); addProperty("maxSteps", config?.maxSteps)
        addProperty("settleStrategy", config?.settleStrategy); addProperty("actionValidationStrategy", config?.actionValidationStrategy); addProperty("screenMode", config?.screenMode)
        if (config?.screenMode == "virtual") addProperty("targetPackage", config?.targetPackage)
        addProperty("observationId", observation?.get("observationId")?.asString)
        addProperty("leaseHeld", hasLease()); addProperty("cleanupPending", !isLive() && leaseOwner != null)
        if (config?.screenMode == "virtual") taskRestorationStatus?.let { addProperty("taskRestorationStatus", it) }
        addProperty("leaseScope", "record-replay-live-maintenance"); addProperty("observationPending", workPending)
    }

    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    private fun <T> error(code: String) = AgentStateResult<T>(error = code)
    companion object { private const val MAX_EVENTS = 512; private const val MAX_RECEIPTS = 512 }
}
