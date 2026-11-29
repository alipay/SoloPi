package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RawTouchCoordinateMapperTest {
    private val device = RawTouchDeviceDiscovery.Device("/dev/input/event12", 0..1079, 0..1919)

    private fun dump(api: Int): String {
        val old = api == 26
        val dimensions = if (old) "1600, 800" else "1920, 1080"
        val physical = if (old) "0, 60, 1920, 1020" else "210, 0, 2130, 1080"
        val size = if (old) "1920, 1080" else "2340, 1080"
        val extra = when (api) {
            26 -> "SurfaceWidth: 900px\n      SurfaceHeight: 1600px\n      SurfaceLeft: 50\n      SurfaceTop: 0\n      SurfaceOrientation: 1"
            30 -> "RawSurfaceWidth: 1080px\n      RawSurfaceHeight: 2340px\n      SurfaceLeft: 0\n      SurfaceTop: 210\n      SurfaceOrientation: 1"
            else -> "DisplayWidth: 1080px\n      DisplayHeight: 2340px\n      PhysicalWidth: 1080px\n      PhysicalHeight: 1920px\n      PhysicalLeft: 0\n      PhysicalTop: 210\n      InputDeviceOrientation: 0"
        }
        return """
            Event Hub State:
              Devices:
                13: test touch
                  Path: /dev/input/event12
            ${if (api >= 33) "Input Reader State (Nums of device: 14):" else "Input Reader State:"}
              Device 14: test touch
                Touch Input Mapper (mode - direct):
                  AssociatedDisplay: hasAssociatedDisplay=true
                  OrientationAware: true
                  Raw Touch Axes:
                    X: min=0, max=1079, flat=0
                    Y: min=0, max=1919, flat=0
                  Calibration:
                  Affine Transformation:
                    X scale: 1.000
                    X ymix: 0.000
                    X offset: 0.000
                    Y xmix: 0.000
                    Y scale: 1.000
                    Y offset: 0.000
                  Viewport INTERNAL: displayId=0, orientation=1, logicalFrame=[0, 0, $dimensions], physicalFrame=[$physical], deviceSize=[$size], isActive=[1]
        """.trimIndent() + "\n      $extra\nInput Dispatcher State:\n"
    }

    @Test fun scaledViewportMatchesObservedAndroidCoordinates() {
        val a26 = RawTouchCoordinateMapper.parse(dump(26), device, 26, 1600, 800, 1)
        val a30 = RawTouchCoordinateMapper.parse(dump(30), device, 30, 1920, 1080, 1)
        val a33 = RawTouchCoordinateMapper.parse(dump(33), device, 33, 1920, 1080, 1)
        assertEquals(RawTouchParser.Point(1166, 599), a26!!.map(300, 1400))
        assertEquals(RawTouchParser.Point(1496, 780), a30!!.map(300, 1400))
        assertEquals(RawTouchParser.Point(1496, 780), a33!!.map(300, 1400))
        assertNull(a30.map(300, 0))
    }

    @Test fun rejectsWrongDeviceViewportCalibrationAndUnconfirmedOrientation() {
        val valid = dump(30)
        assertNotNull(RawTouchCoordinateMapper.parse(valid, device, 30, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(valid, device.copy(path = "/dev/input/event99"), 30, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(valid, device.copy(xAxis = 0..500), 30, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(valid.replace("X scale: 1.000", "X scale: 0.900"), device, 30, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(valid.replace("displayId=0", "displayId=1"), device, 30, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(valid.replace("OrientationAware: true", "OrientationAware: false"), device, 30, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(valid.replace("isActive=[1]", "isActive=[0]"), device, 30, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(valid, device, 30, 1920, 1080, 0))
        assertNull(RawTouchCoordinateMapper.parse(dump(33).replace("InputDeviceOrientation: 0", "InputDeviceOrientation: 1"), device, 33, 1920, 1080, 1))
    }

    @Test fun android11MapsAllFourOrientationsWithoutOffByOne() {
        val expected = listOf(RawTouchParser.Point(300, 1496), RawTouchParser.Point(1496, 780),
            RawTouchParser.Point(780, 423), RawTouchParser.Point(423, 300))
        for (rotation in 0..3) {
            val width = if (rotation % 2 == 0) 1080 else 1920
            val height = if (rotation % 2 == 0) 1920 else 1080
            val mapper = RawTouchCoordinateMapper(device.xAxis, device.yAxis, width, height, rotation, 30, 1080, 2340, 0, 210, 1080, 1920)
            assertEquals(expected[rotation], mapper.map(300, 1400))
        }
    }

    @Test fun modernInputReaderUsesDiscreteRotationAndValidatesReportedGeometry() {
        val modern = dump(33).replace(
            "DisplayWidth: 1080px\n      DisplayHeight: 2340px\n      PhysicalWidth: 1080px\n      PhysicalHeight: 1920px\n      PhysicalLeft: 0\n      PhysicalTop: 210\n      InputDeviceOrientation: 0",
            "DisplayBounds: 1080x2340\n      PhysicalFrameInRotatedDisplay: Rect{210, 0, 2130, 1080}\n      InputDeviceOrientation: Rotation0"
        )
        val mapper = RawTouchCoordinateMapper.parse(modern, device, 36, 1920, 1080, 1)
        assertNotNull(mapper)
        val pixel = modern.replace("hasAssociatedDisplay=true", "isExternal=false, displayId=''")
            .replace("orientation=1, logicalFrame=", "orientation=1, densityDpi=420 xDpi=428.625000, yDpi=426.292999, logicalFrame=")
        assertNotNull(RawTouchCoordinateMapper.parse(pixel, device, 36, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(pixel.replace("isExternal=false", "isExternal=true"), device, 36, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(pixel.replace("displayId=''", "displayId='external'"), device, 36, 1920, 1080, 1))
        assertEquals(RawTouchParser.Point(1496, 779), mapper!!.map(300, 1400))
        assertEquals(RawTouchParser.Point(1496, 779), RawTouchCoordinateMapper.parse(modern.replace("Rotation0", "0"), device, 34, 1920, 1080, 1)!!.map(300, 1400))
        assertNull(RawTouchCoordinateMapper.parse(modern.replace("1080x2340", "1080x2339"), device, 36, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(modern.replace("Rect{210, 0, 2130, 1080}", "Rect{211, 0, 2130, 1080}"), device, 36, 1920, 1080, 1))
        assertNull(RawTouchCoordinateMapper.parse(modern.replace("Rotation0", "Rotation90"), device, 36, 1920, 1080, 1))
    }

    @Test fun modernInputReaderRotatesIntegerCoordinatesBeforeScaling() {
        val expected = listOf(RawTouchParser.Point(333, 1942), RawTouchParser.Point(1942, 865),
            RawTouchParser.Point(865, 720), RawTouchParser.Point(720, 333))
        for (rotation in 0..3) {
            val width = if (rotation % 2 == 0) 1200 else 2664
            val height = if (rotation % 2 == 0) 2664 else 1200
            val viewport = RawTouchCoordinateMapper.RotatedViewport(width, height, 0, 0, width, height)
            val mapper = RawTouchCoordinateMapper(device.xAxis, device.yAxis, width, height, rotation, 36, 1200, 2664, 0, 0, 1200, 2664, viewport)
            assertEquals(expected[rotation], mapper.map(300, 1400))
        }
    }
}
