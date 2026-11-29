package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkRestrictionServiceTest {
    @Test
    fun serviceDestructionUsesLifecycleReasonForAnActiveRestriction() {
        val reason = NetworkRestrictionStopPolicy.serviceDestroyReason(
            NetworkRestrictionState(active = true)
        )

        assertEquals("service_destroyed", reason)
    }

    @Test
    fun serviceDestructionDoesNotOverwriteDurationExpiryDuringPendingRestore() {
        val reason = NetworkRestrictionStopPolicy.serviceDestroyReason(
            NetworkRestrictionState(
                active = false,
                restorePending = true,
                stopReason = "duration_elapsed"
            )
        )

        assertEquals("duration_elapsed", reason)
    }

    @Test
    fun terminalStopPolicyPreservesTheFirstCompletedReason() {
        val state = NetworkRestrictionState(
            active = false,
            stopReason = "manual"
        )

        assertEquals(
            "manual",
            NetworkRestrictionStopPolicy.effectiveReason(state, "service_destroyed")
        )
    }
}
