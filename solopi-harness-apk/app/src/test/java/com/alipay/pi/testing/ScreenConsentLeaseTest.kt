package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test

class ScreenConsentLeaseTest {
    @Test fun consentAndAgentExcludeEachOtherUntilPageCloses() {
        val gate = TestOperationGate()
        val leases = ScreenConsentLease(gate)
        assertTrue(gate.tryStartAgent("agent"))
        assertNull(leases.reserve("recording"))
        assertTrue(gate.finishAgent("agent"))
        val epoch = leases.reserve("recording")!!
        assertFalse(gate.tryStartAgent("agent"))
        val page = Any()
        assertTrue(leases.attach("recording", page))
        assertFalse(leases.expire("recording", epoch))
        assertFalse(leases.attach("recording", Any()))
        leases.detach("recording", Any(), false)
        assertFalse(gate.tryStartAgent("agent"))
        leases.detach("recording", page, false)
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(gate.finishAgent("agent"))
    }

    @Test fun staleLaunchAndRecreationTimeoutsCannotReleaseAnAttachedPage() {
        val gate = TestOperationGate()
        val leases = ScreenConsentLease(gate)
        val firstEpoch = leases.reserve("first")!!
        assertTrue(leases.expire("first", firstEpoch))
        assertFalse(leases.attach("first", Any()))
        val nextEpoch = leases.reserve("second")!!
        val oldPage = Any()
        assertTrue(leases.attach("second", oldPage))
        val recreationEpoch = leases.detach("second", oldPage, true)!!
        val newPage = Any()
        assertTrue(leases.attach("second", newPage))
        assertFalse(leases.expire("second", nextEpoch))
        assertFalse(leases.expire("second", recreationEpoch))
        assertFalse(gate.tryStartAgent("agent"))
        leases.detach("second", newPage, false)
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(gate.finishAgent("agent"))
    }

    @Test fun abortOnlyReleasesAnUnattachedMatchingSession() {
        val gate = TestOperationGate()
        val leases = ScreenConsentLease(gate)
        leases.reserve("first")!!
        leases.abortUnattached("other")
        assertFalse(gate.tryStartAgent("agent"))
        leases.abortUnattached("first")
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(gate.finishAgent("agent"))
    }
}
