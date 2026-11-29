package com.alipay.pi.ui.performance

import com.alipay.pi.testing.NetworkRestrictionState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRestorationConfirmationTest {
    @Test fun inactiveWithoutVerificationIsNotRestored() {
        val previous = NetworkRestrictionState(active = true)
        assertFalse(networkRestorationConfirmed(NetworkRestrictionState(), previous, false, 100))
        assertFalse(networkRestorationConfirmed(NetworkRestrictionState(restorePending = true, verificationStatus = "verified_restored"), previous, false, 100))
        assertTrue(networkRestorationConfirmed(NetworkRestrictionState(verificationStatus = "verified_restored"), previous, false, 100))
    }

    @Test fun uncertainStartRequiresNewConfirmedStop() {
        val old = NetworkRestrictionState(verificationStatus = "verified_restored", stoppedAtMs = 50)
        assertFalse(networkRestorationConfirmed(old, old, true, 100))
        assertFalse(networkRestorationConfirmed(old.copy(stoppedAtMs = 99), old, true, 100))
        assertTrue(networkRestorationConfirmed(old.copy(stoppedAtMs = 100), old, true, 100))
    }
}
