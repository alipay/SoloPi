package com.alipay.pi.testing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawTouchWindowGuardTest {
    private val target = RawTouchWindowGuard.Window(1, 3, true, false, bounds(0, 20, 100, 180))
    private fun bounds(left: Int, top: Int, right: Int, bottom: Int) = RawTouchWindowGuard.Bounds(left, top, right, bottom)
    private fun point(x: Int, y: Int) = RawTouchParser.Point(x, y)

    @Test fun allowsOnlyGesturesInsideActiveWindowAndOutsideHigherWindows() {
        val bar = RawTouchWindowGuard.Window(2, 4, false, false, bounds(0, 0, 100, 20))
        assertTrue(RawTouchWindowGuard.permits(listOf(target, bar), listOf(point(10, 30), point(80, 150))))
        assertFalse(RawTouchWindowGuard.permits(listOf(target, bar), listOf(point(10, 19))))
        assertFalse(RawTouchWindowGuard.permits(listOf(target, bar), listOf(point(100, 30))))
    }

    @Test fun rejectsIntersectingOverlayEvenWhenEndpointsAreOutsideIt() {
        val overlay = RawTouchWindowGuard.Window(2, 4, false, false, bounds(40, 40, 60, 60))
        assertFalse(RawTouchWindowGuard.permits(listOf(target, overlay), listOf(point(10, 50), point(90, 50))))
        assertTrue(RawTouchWindowGuard.permits(listOf(target, overlay.copy(layer = 2)), listOf(point(10, 50), point(90, 50))))
    }

    @Test fun rejectsKeyboardUnknownWindowAndAmbiguousActiveWindow() {
        val gesture = listOf(point(10, 30))
        assertFalse(RawTouchWindowGuard.permits(listOf(target, RawTouchWindowGuard.Window(2, 4, false, true, bounds(0, 80, 100, 180))), gesture))
        assertFalse(RawTouchWindowGuard.permits(listOf(target, RawTouchWindowGuard.Window(2, 4, false, false, bounds(0, 0, 0, 0))), gesture))
        assertFalse(RawTouchWindowGuard.permits(listOf(target, target.copy(id = 2)), gesture))
        assertFalse(RawTouchWindowGuard.permits(listOf(target.copy(active = false)), gesture))
    }
}
