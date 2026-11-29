package com.alipay.pi.testing

/** Owns only the period in which a projection consent page may be shown. */
internal class ScreenConsentLease(private val gate: TestOperationGate) {
    private var id: String? = null
    private var owner: Any? = null
    private var lease: TestOperationGate.PhoneActionLease? = null
    private var epoch = 0L

    @Synchronized fun reserve(sessionId: String): Long? {
        if (id != null) return null
        val acquired = gate.tryStartPhoneAction() ?: return null
        id = sessionId
        lease = acquired
        return ++epoch
    }

    @Synchronized fun attach(sessionId: String, activity: Any): Boolean {
        if (id != sessionId || owner != null) return false
        owner = activity
        epoch++
        return true
    }

    /** A configuration change retains ownership while a replacement page attaches. */
    @Synchronized fun detach(sessionId: String, activity: Any, changingConfiguration: Boolean): Long? {
        if (id != sessionId || owner !== activity) return null
        owner = null
        if (changingConfiguration) return ++epoch
        releaseLocked()
        return null
    }

    @Synchronized fun expire(sessionId: String, expectedEpoch: Long): Boolean {
        if (id != sessionId || owner != null || epoch != expectedEpoch) return false
        releaseLocked()
        return true
    }

    @Synchronized fun abortUnattached(sessionId: String) {
        if (id == sessionId && owner == null) releaseLocked()
    }

    private fun releaseLocked() {
        lease?.close()
        lease = null
        id = null
        owner = null
        epoch++
    }
}
