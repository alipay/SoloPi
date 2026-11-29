package com.alipay.pi.testing

import java.lang.ref.WeakReference

/** Serializes manual camera ownership with one generation-scoped protocol scan. */
internal class ScanSessionGate(private val now: () -> Long = System::currentTimeMillis) {
    data class Snapshot(
        val sessionId: String?, val generation: Long, val state: String,
        val content: String?, val format: String?, val codeType: String?, val error: String?,
        val requestedAt: Long?, val startedAt: Long?, val finishedAt: Long?,
        val manualScanActive: Boolean, val protocolActivityAttached: Boolean, val waitingForForeground: Boolean
    )
    data class Start(val generation: Long? = null, val timeoutEpoch: Long? = null, val errorCode: String? = null)
    data class Cancel(val errorCode: String? = null, val owner: Any? = null)

    private var sessionId: String? = null
    private var generation = 0L
    private var timeoutEpoch = 0L
    private var waitingForForeground = false
    private var state = "idle"
    private var content: String? = null
    private var format: String? = null
    private var codeType: String? = null
    private var error: String? = null
    private var requestedAt: Long? = null
    private var startedAt: Long? = null
    private var finishedAt: Long? = null
    private var manualOwner = WeakReference<Any>(null)
    private var protocolOwner = WeakReference<Any>(null)

    @Synchronized fun acquireManual(owner: Any): Boolean {
        val current = manualOwner.get()
        if (current === owner) return true
        if (current != null || protocolOwner.get() != null || isActive(state)) return false
        manualOwner = WeakReference(owner)
        return true
    }

    @Synchronized fun releaseManual(owner: Any) {
        if (manualOwner.get() === owner) manualOwner.clear()
    }

    @Synchronized fun start(id: String?): Start {
        if (id == null || !SESSION_ID.matches(id)) return Start(errorCode = "invalid_session_id")
        if (isActive(state)) return Start(errorCode = "scan_conflict")
        if (manualOwner.get() != null) return Start(errorCode = "manual_scan_active")
        if (protocolOwner.get() != null) return Start(errorCode = "scan_activity_busy")
        generation++
        timeoutEpoch++
        sessionId = id; state = "starting"; content = null; format = null; codeType = null; error = null
        waitingForForeground = false
        requestedAt = now(); startedAt = null; finishedAt = null
        return Start(generation = generation, timeoutEpoch = timeoutEpoch)
    }

    @Synchronized fun attach(id: String, expected: Long, owner: Any): Boolean {
        if (!matches(id, expected) || manualOwner.get() != null) return false
        val attached = protocolOwner.get()
        if (attached != null && attached !== owner) return false
        protocolOwner = WeakReference(owner)
        return true
    }

    @Synchronized fun ownsActive(id: String, expected: Long, owner: Any): Boolean =
        matches(id, expected) && protocolOwner.get() === owner

    @Synchronized fun canUseCamera(id: String, expected: Long, owner: Any): Boolean =
        matches(id, expected) && protocolOwner.get() === owner && !waitingForForeground

    @Synchronized fun permissionRequired(id: String, expected: Long, owner: Any) {
        if (matches(id, expected) && protocolOwner.get() === owner) { state = "pending-camera-permission"; timeoutEpoch++ }
    }

    @Synchronized fun permissionGranted(id: String, expected: Long, owner: Any): Long? {
        if (!matches(id, expected) || protocolOwner.get() !== owner) return null
        state = "starting"
        timeoutEpoch++
        return timeoutEpoch
    }

    @Synchronized fun ready(id: String, expected: Long, owner: Any) {
        if (matches(id, expected) && protocolOwner.get() === owner && !waitingForForeground) {
            state = "scanning"; if (startedAt == null) startedAt = now()
        }
    }

    @Synchronized fun background(id: String, expected: Long, owner: Any) {
        if (matches(id, expected) && protocolOwner.get() === owner) {
            waitingForForeground = true
            if (state == "scanning") state = "starting"
            timeoutEpoch++
        }
    }

    @Synchronized fun foreground(id: String, expected: Long, owner: Any): Long? {
        if (!matches(id, expected) || protocolOwner.get() !== owner) return null
        waitingForForeground = false
        if (state != "starting") return null
        timeoutEpoch++
        return timeoutEpoch
    }

    @Synchronized fun completed(id: String, expected: Long, owner: Any, value: String, codeFormat: String): Boolean {
        val type = CODE_TYPES[codeFormat] ?: return false
        if (!matches(id, expected) || protocolOwner.get() !== owner || waitingForForeground || value.isBlank() ||
            value.length > MAX_CONTENT_LENGTH || state != "scanning") return false
        content = value; format = codeFormat; codeType = type; state = "completed"; finishedAt = now(); error = null
        waitingForForeground = false
        return true
    }

    @Synchronized fun fail(id: String, expected: Long, message: String, owner: Any? = null) {
        if (matches(id, expected) && (owner == null || protocolOwner.get() === owner)) {
            state = "failed"; finishedAt = now(); error = message; waitingForForeground = false
        }
    }

    @Synchronized fun timeoutStarting(id: String, expected: Long, epoch: Long): Any? {
        if (!matches(id, expected) || waitingForForeground || state != "starting" || timeoutEpoch != epoch) return null
        state = "failed"; finishedAt = now(); error = "Unable to open the scan page or initialize the camera"; waitingForForeground = false
        return protocolOwner.get()
    }

    @Synchronized fun cancel(id: String?): Cancel {
        if (id == null || !SESSION_ID.matches(id)) return Cancel(errorCode = "invalid_session_id")
        if (sessionId != id) return Cancel(errorCode = "session_mismatch")
        if (isTerminal(state)) return Cancel()
        if (!isActive(state)) return Cancel(errorCode = "scan_not_active")
        state = "cancelled"; finishedAt = now(); error = null; waitingForForeground = false
        return Cancel(owner = protocolOwner.get())
    }

    @Synchronized fun detach(id: String, expected: Long, owner: Any, changingConfiguration: Boolean): Long? {
        if (protocolOwner.get() !== owner) return null
        protocolOwner.clear()
        if (matches(id, expected)) {
            if (changingConfiguration) {
                waitingForForeground = false
                if (state == "scanning") state = "starting"
                if (state == "starting") { timeoutEpoch++; return timeoutEpoch }
            } else { state = "cancelled"; finishedAt = now(); error = null; waitingForForeground = false }
        }
        return null
    }

    @Synchronized fun snapshot() = Snapshot(sessionId, generation, state, content, format, codeType, error,
        requestedAt, startedAt, finishedAt, manualOwner.get() != null, protocolOwner.get() != null, waitingForForeground)

    private fun matches(id: String, expected: Long) = sessionId == id && generation == expected && isActive(state)

    companion object {
        const val MAX_CONTENT_LENGTH = 16_384
        val SESSION_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
        val CODE_TYPES = mapOf("EAN_13" to "EAN-13", "EAN_8" to "EAN-8", "CODE_128" to "CODE 128",
            "CODE_39" to "CODE 39", "QR_CODE" to "QR CODE", "PDF_417" to "PDF 417", "DATA_MATRIX" to "Datamatrix")
        fun isActive(state: String) = state == "starting" || state == "pending-camera-permission" || state == "scanning"
        fun isTerminal(state: String) = state == "completed" || state == "cancelled" || state == "failed"
    }
}
