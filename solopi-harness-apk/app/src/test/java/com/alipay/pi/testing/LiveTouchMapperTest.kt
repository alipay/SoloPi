package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveTouchMapperTest {
    @Test fun mapsCornersAndCenterBetweenDifferentResolutions() {
        val source = LiveInputSession.Display(101, 201, 0)
        val peer = LiveInputSession.Display(201, 401, 0)
        assertEquals(LiveTouchMapper.Point(0, 0), LiveTouchMapper.map(0, 0, source, peer))
        assertEquals(LiveTouchMapper.Point(100, 200), LiveTouchMapper.map(50, 100, source, peer))
        assertEquals(LiveTouchMapper.Point(200, 400), LiveTouchMapper.map(100, 200, source, peer))
    }

    @Test fun rejectsOrientationMismatchAndInvalidBounds() {
        val source = LiveInputSession.Display(101, 201, 0)
        assertNull(LiveTouchMapper.map(0, 0, source, source.copy(rotation = 1)))
        assertNull(LiveTouchMapper.map(101, 0, source, source))
        assertNull(LiveTouchMapper.map(0, 0, source, source.copy(width = 1)))
    }
}
