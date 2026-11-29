package com.alipay.pi.service.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneActionSupportTest {
    @org.junit.Test fun uncertainClickStopsAllAutomaticFallback() {
        org.junit.Assert.assertTrue(PhoneActionSupport.stopClickFallback("""{"success":false,"retryable":false}"""))
        org.junit.Assert.assertTrue(PhoneActionSupport.stopClickFallback("""{"success":false,"code":"stale_element"}"""))
        org.junit.Assert.assertTrue(PhoneActionSupport.stopClickFallback("""{"success":false,"code":"ambiguous_element"}"""))
        org.junit.Assert.assertFalse(PhoneActionSupport.stopClickFallback("""{"success":false,"code":"element_not_found"}"""))
        org.junit.Assert.assertFalse(PhoneActionSupport.stopClickFallback("""{"success":true}"""))
    }
    @org.junit.Test fun nodeClickDistinguishesRejectedFromUnknownAfterDispatch() {
        var dispatched = 0
        val unknown = PhoneActionSupport.attemptNodeClick { dispatched++; throw IllegalStateException("after dispatch") }
        org.junit.Assert.assertEquals(1, dispatched)
        org.junit.Assert.assertEquals(PhoneActionSupport.NodeClickResult.UNCERTAIN, unknown)
        org.junit.Assert.assertEquals(PhoneActionSupport.NodeClickResult.REJECTED, PhoneActionSupport.attemptNodeClick { false })
        org.junit.Assert.assertEquals(PhoneActionSupport.NodeClickResult.ACCEPTED, PhoneActionSupport.attemptNodeClick { true })
        org.junit.Assert.assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            PhoneActionSupport.attemptNodeClick { throw kotlinx.coroutines.CancellationException("cancelled") }
        }
    }
    @org.junit.Test fun legacyWaitDistinguishesVisibleAndOffscreenBounds() {
        fun rect(l: Int, t: Int, r: Int, b: Int) = PhoneActionSupport.ScreenRect(l, t, r, b)
        org.junit.Assert.assertTrue(PhoneActionSupport.intersectsScreen(rect(90, 190, 110, 210), 100, 200))
        org.junit.Assert.assertNull(PhoneActionSupport.offscreenDirection(rect(90, 190, 110, 210), 100, 200))
        for ((box, direction) in listOf(rect(10, 200, 20, 210) to "up", rect(10, -20, 20, 0) to "down",
            rect(100, 10, 110, 20) to "left", rect(-10, 10, 0, 20) to "right")) {
            org.junit.Assert.assertFalse(PhoneActionSupport.intersectsScreen(box, 100, 200))
            org.junit.Assert.assertEquals(direction, PhoneActionSupport.offscreenDirection(box, 100, 200))
        }
        org.junit.Assert.assertFalse(PhoneActionSupport.intersectsScreen(rect(0, 0, 0, 0), 100, 200))
        org.junit.Assert.assertNull(PhoneActionSupport.offscreenDirection(rect(0, 0, 0, 0), 100, 200))
    }
    @org.junit.Test fun multiClickWaitAccountsForExecutionTime() {
        org.junit.Assert.assertEquals(60L, PhoneActionSupport.multiClickWaitMs(100L, 40L))
        org.junit.Assert.assertEquals(0L, PhoneActionSupport.multiClickWaitMs(100L, 100L))
        org.junit.Assert.assertEquals(0L, PhoneActionSupport.multiClickWaitMs(100L, 150L))
    }
    @Test fun screenBoundsRejectCoordinatesFromAnotherOrientation() {
        val points = listOf(PhoneActionSupport.ScreenPoint(1252, 480), PhoneActionSupport.ScreenPoint(1496, 780))
        assertTrue(PhoneActionSupport.pointsWithinScreen(1920, 1080, points))
        assertFalse(PhoneActionSupport.pointsWithinScreen(1080, 1920, points))
        assertFalse(PhoneActionSupport.pointsWithinScreen(1920, 1080, listOf(PhoneActionSupport.ScreenPoint(1920, 0))))
        assertFalse(PhoneActionSupport.pointsWithinScreen(0, 1080, points))
    }
    @Test fun globalScrollUsesScreenAxisAndFingerDirection() {
        assertEquals(listOf(PhoneActionSupport.ScreenPoint(350, 500), PhoneActionSupport.ScreenPoint(650, 500)),
            PhoneActionSupport.scrollPoints(1000, 1000, "right", 30))
        assertEquals(listOf(PhoneActionSupport.ScreenPoint(500, 700), PhoneActionSupport.ScreenPoint(500, 1300)),
            PhoneActionSupport.scrollPoints(1000, 2000, "down", 30))
        assertEquals(listOf(PhoneActionSupport.ScreenPoint(700, 1500), PhoneActionSupport.ScreenPoint(300, 1500)),
            PhoneActionSupport.scrollPoints(1000, 3000, "left", 40))
        assertEquals(listOf(PhoneActionSupport.ScreenPoint(2100, 500), PhoneActionSupport.ScreenPoint(900, 500)),
            PhoneActionSupport.scrollPoints(3000, 1000, "left", 40))
    }

    @Test fun nodeScrollUsesBoundsRelativeStartAndScreenClamping() {
        val rect = PhoneActionSupport.ScreenRect(100, 200, 500, 800)
        assertEquals(listOf(PhoneActionSupport.ScreenPoint(200, 650), PhoneActionSupport.ScreenPoint(200, 200)),
            PhoneActionSupport.nodeScrollPoints(1000, 1200, rect, "up", 75, 0.25, 0.75))
        assertEquals(listOf(PhoneActionSupport.ScreenPoint(200, 650), PhoneActionSupport.ScreenPoint(200, 1160)),
            PhoneActionSupport.nodeScrollPoints(1000, 1200, rect, "down", 1000, 0.25, 0.75))
        assertNull(PhoneActionSupport.nodeScrollPoints(1000, 1200, rect, "down", 100, Double.NaN, 0.5))
    }

    @Test
    fun packageNameValidationRejectsShellSyntaxAndAcceptsAndroidPackages() {
        assertTrue(PhoneActionSupport.isValidPackageName("com.example.target"))
        assertTrue(PhoneActionSupport.isValidPackageName("com.eg.android.AlipayGphone"))
        assertFalse(PhoneActionSupport.isValidPackageName("com.example;rm"))
        assertFalse(PhoneActionSupport.isValidPackageName("example"))
        assertFalse(PhoneActionSupport.isValidPackageName("1com.example"))
    }

    @Test
    fun multiClickAndGestureBoundsAreFinite() {
        assertEquals(1000L, PhoneActionSupport.legacyGestureDuration(500, 3))
        assertEquals(30_000L, PhoneActionSupport.legacyGestureDuration(15_000, 3))
        assertNull(PhoneActionSupport.legacyGestureDuration(15_001, 3))
        assertNull(PhoneActionSupport.legacyGestureDuration(Long.MAX_VALUE, 256))
        assertNull(PhoneActionSupport.legacyGestureDuration(0, 3))
        assertNull(PhoneActionSupport.legacyGestureDuration(1, 1))
        assertNull(PhoneActionSupport.validateMultiClick(99, 20))
        assertNotNull(PhoneActionSupport.validateMultiClick(100, 20))
        assertNotNull(PhoneActionSupport.validateMultiClick(2, 10))

        val points = listOf(
            PhoneActionSupport.ScreenPoint(10, 20),
            PhoneActionSupport.ScreenPoint(30, 40)
        )
        assertNull(PhoneActionSupport.validateGesture(points, 500))
        assertNotNull(PhoneActionSupport.validateGesture(points.take(1), 500))
        assertNotNull(PhoneActionSupport.validateGesture(points, 31_000))
        assertNotNull(PhoneActionSupport.validateGesture(points, 25))
        assertNull(PhoneActionSupport.validateGesture(points, 25, legacyTiming = true))
        assertNotNull(PhoneActionSupport.validateGesture(points, 0, legacyTiming = true))
        val forty = List(40) { PhoneActionSupport.ScreenPoint(it, it) }
        assertNotNull(PhoneActionSupport.validateGesture(forty, 1000))
        assertNull(PhoneActionSupport.validateGesture(forty, 1000, legacyTiming = true))
        assertNull(PhoneActionSupport.validateGesture(List(300) { forty.first() }, 1000, legacyTiming = true))
        assertNotNull(PhoneActionSupport.validateGesture(List(1025) { forty.first() }, 2000, legacyTiming = true))
    }

    @Test
    fun pinchGeometryMovesBothPointersSymmetrically() {
        val strokes = PhoneActionSupport.pinchStrokes(500, 800, 40, 120)
        assertNotNull(strokes)
        strokes!!
        assertTrue(strokes.firstEnd.x < strokes.firstStart.x)
        assertTrue(strokes.secondEnd.x > strokes.secondStart.x)
        assertEquals(1_000, strokes.firstStart.x + strokes.secondStart.x)
        assertEquals(1_600, strokes.firstEnd.y + strokes.secondEnd.y)
        assertNull(PhoneActionSupport.pinchStrokes(500, 800, 40, 40))
    }

    @Test fun legacyLandscapePinchKeepsRadiiWithinScreen() {
        val strokes = PhoneActionSupport.legacyPinchStrokes(1600, 720, 800, 266)!!
        assertEquals(PhoneActionSupport.ScreenPoint(0, 360), strokes.firstStart)
        assertEquals(PhoneActionSupport.ScreenPoint(1599, 360), strokes.secondStart)
        assertEquals(PhoneActionSupport.ScreenPoint(534, 360), strokes.firstEnd)
        assertEquals(PhoneActionSupport.ScreenPoint(1066, 360), strokes.secondEnd)
        val portrait = PhoneActionSupport.legacyPinchStrokes(1080, 2340, 540, 180)
        assertEquals(PhoneActionSupport.pinchStrokes(540, 1170, 540, 180), portrait)
        assertNull(PhoneActionSupport.legacyPinchStrokes(1600, 720, 801, 266))
    }
}
