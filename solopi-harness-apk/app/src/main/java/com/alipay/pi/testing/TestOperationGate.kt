package com.alipay.pi.testing

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Job
import java.util.concurrent.CancellationException

data class HarnessReplayIdentity(val runId: String, val caseName: String, val requestId: String?)

data class HarnessReplayOutcome(
    val status: String?,
    val totalIterations: Int = 0,
    val passedIterations: Int = 0,
    val failedIterations: Int = 0,
    val wasCancelled: Boolean = false
)

data class HarnessReplaySnapshot(
    val identity: HarnessReplayIdentity,
    val state: String,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val outcome: HarnessReplayOutcome? = null
)

enum class HarnessCancelResult { ACCEPTED, RUN_ID_MISMATCH, NO_ACTIVE_RUN }
data class HarnessCancelDecision(val result: HarnessCancelResult, val snapshot: HarnessReplaySnapshot?)
internal data class ReplayControlsSnapshot(val token: String, val targetPackage: String?)

/** Coordinates direct recording with every test execution entry point in this process. */
@Singleton
class TestOperationGate @Inject constructor() {
    private var recording = false
    private var liveControl = false
    private var executing = false
    private var deletingHistory = false
    private var performanceActive = false
    private var deletingPerformanceHistory = false
    private var agentOwner: String? = null
    private val phoneActions = mutableSetOf<PhoneActionLease>()
    private var takeoverLease: PhoneActionLease? = null
    private var executionJob: Job? = null
    private var executionToken: String? = null
    private var replayControls: ReplayControlsSnapshot? = null
    private var cancellationRequested = false
    private var cancellable = false
    private var harnessRunId: String? = null
    private var harnessSnapshot: HarnessReplaySnapshot? = null

    @Synchronized
    fun tryStartRecording(): Boolean {
        if (recording || liveControl || executing || agentOwner != null || phoneActions.any { it.blocksRecordingAndReplay }) return false
        recording = true
        return true
    }

    @Synchronized
    fun finishRecording() {
        recording = false
    }

    @Synchronized
    fun tryStartExecution(harness: HarnessReplayIdentity? = null): Boolean {
        // Code security: replay and history deletion must not overlap.
        if (recording || liveControl || executing || deletingHistory || agentOwner != null ||
            phoneActions.any { it.blocksRecordingAndReplay }) return false
        executing = true
        executionToken = java.util.UUID.randomUUID().toString()
        cancellationRequested = false
        cancellable = true
        harnessRunId = harness?.runId
        if (harness != null) {
            harnessSnapshot = HarnessReplaySnapshot(harness, "running", System.currentTimeMillis())
        }
        return true
    }

    @Synchronized
    fun attachExecution(job: Job) {
        check(executing) { "No active test execution" }
        executionJob = job
        if (cancellationRequested) job.cancel(CancellationException("Replay cancelled"))
    }

    @Synchronized
    fun cancelExecution(): Boolean {
        if (!executing || !cancellable) return false
        cancellationRequested = true
        harnessSnapshot?.takeIf { it.identity.runId == harnessRunId }?.let {
            harnessSnapshot = it.copy(state = "cancel_requested")
        }
        executionJob?.cancel(CancellationException("Replay cancelled"))
        return true
    }

    @Synchronized
    fun currentExecutionToken(): String? = executionToken

    @Synchronized
    internal fun setReplayControls(token: String, targetPackage: String?) {
        if (executing && executionToken == token && !cancellationRequested) {
            replayControls = ReplayControlsSnapshot(token, targetPackage)
        }
    }

    @Synchronized
    internal fun activeReplayControls(): ReplayControlsSnapshot? =
        replayControls?.takeIf { executing && cancellable && !cancellationRequested && executionToken == it.token }

    /** Serialize notification restoration with execution completion and token replacement. */
    @Synchronized
    fun withCancellableExecution(block: (String) -> Unit) {
        if (executing && cancellable && !cancellationRequested) executionToken?.let(block)
    }

    @Synchronized
    fun cancelExecution(token: String): Boolean {
        if (executionToken != token) return false
        return cancelExecution()
    }

    @Synchronized
    fun cancelHarnessExecution(runId: String): HarnessCancelDecision {
        val snapshot = harnessSnapshot
        if (snapshot == null || snapshot.identity.runId != runId) return HarnessCancelDecision(HarnessCancelResult.RUN_ID_MISMATCH, snapshot)
        if (!executing || harnessRunId != runId || !cancellable || cancellationRequested) {
            return HarnessCancelDecision(HarnessCancelResult.NO_ACTIVE_RUN, snapshot)
        }
        cancelExecution()
        return HarnessCancelDecision(HarnessCancelResult.ACCEPTED, harnessSnapshot)
    }

    @Synchronized
    fun harnessReplaySnapshot(): HarnessReplaySnapshot? = harnessSnapshot

    @Synchronized
    fun isCancellationRequested(): Boolean = cancellationRequested

    @Synchronized
    fun beginCompletion(): Boolean {
        check(executing) { "No active test execution" }
        cancellable = false
        return !cancellationRequested
    }

    @Synchronized
    fun finishExecution(outcome: HarnessReplayOutcome? = null) {
        check(executing) { "No active test execution" }
        harnessSnapshot?.takeIf { it.identity.runId == harnessRunId }?.let {
            val terminalState = when {
                cancellationRequested || outcome?.wasCancelled == true -> "cancelled"
                outcome?.status == "passed" -> "passed"
                else -> "failed"
            }
            harnessSnapshot = it.copy(state = terminalState, finishedAt = System.currentTimeMillis(), outcome = outcome)
        }
        executing = false
        executionToken = null
        replayControls = null
        executionJob = null
        cancellationRequested = false
        cancellable = false
        harnessRunId = null
    }

    @Synchronized
    fun hasActiveExecution(): Boolean = executing

    /** Prevent a replay from starting while its history and evidence are being removed. */
    @Synchronized
    fun tryStartHistoryDeletion(): Boolean {
        if (executing || deletingHistory || agentOwner != null) return false
        deletingHistory = true
        return true
    }

    @Synchronized
    fun finishHistoryDeletion() {
        check(deletingHistory) { "No active history deletion" }
        deletingHistory = false
    }

    @Synchronized
    fun tryStartPerformance(): Boolean {
        if (performanceActive || deletingPerformanceHistory) return false
        performanceActive = true
        return true
    }

    @Synchronized
    fun finishPerformance() { check(performanceActive); performanceActive = false }

    @Synchronized
    fun tryStartPerformanceHistoryDeletion(): Boolean {
        if (performanceActive || deletingPerformanceHistory) return false
        deletingPerformanceHistory = true
        return true
    }

    @Synchronized
    fun finishPerformanceHistoryDeletion() { check(deletingPerformanceHistory); deletingPerformanceHistory = false }

    @Synchronized
    fun isRecording(): Boolean = recording

    @Synchronized
    fun tryStartLiveControl(): Boolean {
        if (recording || liveControl || executing || agentOwner != null || phoneActions.isNotEmpty()) return false
        liveControl = true
        return true
    }

    @Synchronized
    fun finishLiveControl() { liveControl = false }

    @Synchronized
    fun isLiveControlActive(): Boolean = liveControl

    /** Reserves the shared recording, replay, live-control and maintenance gate for one protocol session. */
    @Synchronized
    fun tryStartAgent(owner: String): Boolean {
        // Code security: Agent sessions cannot overlap existing device-control owners.
        if (owner.isBlank() || recording || liveControl || executing || deletingHistory || agentOwner != null || phoneActions.isNotEmpty()) return false
        agentOwner = owner
        return true
    }

    /** A phone action cannot overlap an Agent session or live control. */
    @Synchronized
    internal fun tryStartPhoneAction(blocksRecordingAndReplay: Boolean = false): PhoneActionLease? {
        if (agentOwner != null || liveControl || takeoverLease != null) return null
        if (blocksRecordingAndReplay && (recording || executing || phoneActions.isNotEmpty())) return null
        return PhoneActionLease(this, blocksRecordingAndReplay).also(phoneActions::add)
    }

    @Synchronized
    internal fun tryStartTakeover(owner: PhoneActionLease?): PhoneActionLease? {
        if (recording || executing || agentOwner != null || liveControl || takeoverLease != null ||
            (owner != null && owner !in phoneActions) || phoneActions.any { it !== owner }) return null
        return PhoneActionLease(this, true).also { phoneActions.add(it); takeoverLease = it }
    }

    @Synchronized
    private fun finishPhoneAction(lease: PhoneActionLease) {
        phoneActions.remove(lease)
        if (takeoverLease === lease) takeoverLease = null
    }

    @Synchronized
    private fun retainPhoneAction(lease: PhoneActionLease): PhoneActionLease? {
        if (lease !in phoneActions) return null
        return PhoneActionLease(this, lease.blocksRecordingAndReplay).also(phoneActions::add)
    }

    internal class PhoneActionLease internal constructor(
        private val gate: TestOperationGate,
        internal val blocksRecordingAndReplay: Boolean
    ) : AutoCloseable {
        /** Keep ownership until an already-dispatched asynchronous operation finishes. */
        fun retain(): PhoneActionLease? = gate.retainPhoneAction(this)

        /** The callback owns its own lease, even if its caller has already returned. */
        fun <T> dispatch(start: ((T) -> Unit) -> Unit, callback: (T) -> Unit) {
            val pending = checkNotNull(retain()) { "Phone action lease is closed" }
            try {
                start { result ->
                    try { callback(result) } finally { pending.close() }
                }
            } catch (error: Throwable) {
                pending.close()
                throw error
            }
        }

        override fun close() = gate.finishPhoneAction(this)
    }

    @Synchronized
    fun isAgentOwner(owner: String): Boolean = agentOwner == owner

    @Synchronized
    fun finishAgent(owner: String): Boolean {
        if (agentOwner != owner) return false
        agentOwner = null
        return true
    }
}
