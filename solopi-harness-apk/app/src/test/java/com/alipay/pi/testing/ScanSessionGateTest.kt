package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test

class ScanSessionGateTest {
    @Test fun manualAndProtocolOwnershipAreExclusive() {
        val gate = ScanSessionGate()
        val manual = Any()
        assertTrue(gate.acquireManual(manual))
        assertEquals("manual_scan_active", gate.start("first").errorCode)
        assertFalse(gate.acquireManual(Any()))
        gate.releaseManual(Any())
        assertTrue(gate.snapshot().manualScanActive)
        gate.releaseManual(manual)
        val session = gate.start("first")
        val owner = Any()
        assertTrue(gate.attach("first", session.generation!!, owner))
        assertFalse(gate.acquireManual(manual))
        assertEquals("scan_conflict", gate.start("other").errorCode)
        assertEquals("session_mismatch", gate.cancel("other").errorCode)
        assertSame(owner, gate.cancel("first").owner)
        assertEquals("scan_activity_busy", gate.start("second").errorCode)
        gate.detach("first", session.generation, owner, false)
        assertNotNull(gate.start("second").generation)
    }

    @Test fun lateCallbacksCannotChangeCancelledOrNewSession() {
        var time = 1_000L
        val gate = ScanSessionGate { time++ }
        val first = gate.start("same").generation!!
        val owner = Any()
        assertTrue(gate.attach("same", first, owner))
        gate.permissionRequired("same", first, owner)
        assertEquals("pending-camera-permission", gate.snapshot().state)
        gate.cancel("same")
        gate.ready("same", first, owner)
        assertFalse(gate.completed("same", first, owner, "old", "QR_CODE"))
        gate.detach("same", first, owner, false)
        val next = gate.start("same").generation!!
        assertTrue(next > first)
        gate.fail("same", first, "late failure")
        assertEquals("starting", gate.snapshot().state)
        val nextOwner = Any()
        assertTrue(gate.attach("same", next, nextOwner))
        gate.ready("same", next, nextOwner)
        assertFalse(gate.completed("same", next, nextOwner, "ignored", "UPC_A"))
        assertTrue(gate.completed("same", next, nextOwner, "hello", "QR_CODE"))
        val state = gate.snapshot()
        assertEquals("completed", state.state)
        assertEquals("hello", state.content)
        assertEquals("QR CODE", state.codeType)
        assertTrue(state.finishedAt!! >= state.startedAt!!)
        gate.fail("same", next, "late failure")
        assertEquals("completed", gate.snapshot().state)
    }

    @Test fun startingTimeoutAndPermissionWaitHaveDifferentSemantics() {
        val gate = ScanSessionGate()
        val first = gate.start("one")
        gate.timeoutStarting("one", first.generation!!, first.timeoutEpoch!!)
        assertEquals("failed", gate.snapshot().state)
        val second = gate.start("two")
        val owner = Any()
        assertTrue(gate.attach("two", second.generation!!, owner))
        gate.permissionRequired("two", second.generation, owner)
        gate.timeoutStarting("two", second.generation, second.timeoutEpoch!!)
        assertEquals("pending-camera-permission", gate.snapshot().state)
        val newEpoch = gate.permissionGranted("two", second.generation, owner)!!
        gate.timeoutStarting("two", second.generation, second.timeoutEpoch)
        assertEquals("starting", gate.snapshot().state)
        gate.timeoutStarting("two", second.generation, newEpoch)
        assertEquals("failed", gate.snapshot().state)
    }

    @Test fun recreationDoesNotLetOldActivityControlNewOwner() {
        val gate = ScanSessionGate()
        val generation = gate.start("rotate").generation!!
        val old = Any()
        val current = Any()
        assertTrue(gate.attach("rotate", generation, old))
        gate.ready("rotate", generation, old)
        gate.detach("rotate", generation, old, changingConfiguration = true)
        assertEquals("starting", gate.snapshot().state)
        assertTrue(gate.attach("rotate", generation, current))
        gate.ready("rotate", generation, current)
        gate.detach("rotate", generation, old, changingConfiguration = false)
        gate.fail("rotate", generation, "stale", old)
        assertFalse(gate.completed("rotate", generation, old, "stale", "QR_CODE"))
        assertEquals("scanning", gate.snapshot().state)
        assertTrue(gate.completed("rotate", generation, current, "valid", "QR_CODE"))
    }

    @Test fun backgroundFramesAreIgnoredUntilCameraIsReadyAgain() {
        val gate = ScanSessionGate()
        val started = gate.start("background")
        val owner = Any()
        val generation = started.generation!!
        assertTrue(gate.attach("background", generation, owner))
        gate.ready("background", generation, owner)
        gate.background("background", generation, owner)
        assertTrue(gate.snapshot().waitingForForeground)
        assertEquals("starting", gate.snapshot().state)
        assertFalse(gate.canUseCamera("background", generation, owner))
        assertFalse(gate.completed("background", generation, owner, "stale", "QR_CODE"))
        gate.timeoutStarting("background", generation, started.timeoutEpoch!!)
        assertEquals("starting", gate.snapshot().state)
        val epoch = gate.foreground("background", generation, owner)!!
        assertTrue(gate.canUseCamera("background", generation, owner))
        gate.ready("background", generation, owner)
        gate.timeoutStarting("background", generation, epoch)
        assertTrue(gate.completed("background", generation, owner, "valid", "QR_CODE"))
    }
}
