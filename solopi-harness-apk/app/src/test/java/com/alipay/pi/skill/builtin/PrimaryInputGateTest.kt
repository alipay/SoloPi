package com.alipay.pi.skill.builtin

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PrimaryInputGateTest {
    @Test fun callbackKeepsPrimaryInputReservedAfterCallerCloses() {
        val lease = requireNotNull(PrimaryInputGate.tryAcquire())
        var complete: ((Boolean) -> Unit)? = null
        try {
            lease.dispatch<Boolean>({ complete = it }, { })
            lease.close()
            assertNull(PrimaryInputGate.tryAcquire())
            requireNotNull(complete)(true)
            val next = PrimaryInputGate.tryAcquire()
            assertNotNull(next)
            next?.close()
        } finally { lease.close(); complete?.invoke(true) }
    }

    @Test fun failedDispatchReleasesRetainedReference() {
        val lease = requireNotNull(PrimaryInputGate.tryAcquire())
        try { runCatching { lease.dispatch<Boolean>({ error("dispatch failed") }, { }) } } finally { lease.close() }
        val next = PrimaryInputGate.tryAcquire()
        assertNotNull(next)
        next?.close()
    }
}
