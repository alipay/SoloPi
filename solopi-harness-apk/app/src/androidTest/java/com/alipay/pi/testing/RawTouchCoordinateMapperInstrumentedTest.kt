package com.alipay.pi.testing

import android.hardware.display.DisplayManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.DisplayMetrics
import android.view.Display
import com.alipay.pi.service.adb.AdbManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Requires an explicitly provisioned disposable virtual touchscreen and expected screen point. */
@RunWith(AndroidJUnit4::class)
class RawTouchCoordinateMapperInstrumentedTest {
    @Test fun modernInputReaderFormatParsesOnAndroidRuntime() {
        val device = RawTouchDeviceDiscovery.Device("/dev/input/event12", 0..1079, 0..1919)
        val dump = """
            Event Hub State:
              Devices:
                13: test touch
                  Path: /dev/input/event12
            Input Reader State:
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
                  Viewport INTERNAL: displayId=0, orientation=1, logicalFrame=[0, 0, 1920, 1080], physicalFrame=[210, 0, 2130, 1080], deviceSize=[2340, 1080], isActive=[1]
                  DisplayBounds: 1080x2340
                  PhysicalFrameInRotatedDisplay: Rect{210, 0, 2130, 1080}
                  InputDeviceOrientation: Rotation0
            Input Dispatcher State:
        """.trimIndent()
        val mapper = RawTouchCoordinateMapper.parse(dump, device, 36, 1920, 1080, 1)
        assertNotNull(mapper)
        assertEquals(RawTouchParser.Point(1496, 779), mapper!!.map(300, 1400))
    }

    @Test fun currentHardwareInputMappingCanBeRecognized() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Hardware probe must be explicitly enabled", InstrumentationRegistry.getArguments().getString("hardwareInputProbe") == "true")
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
        val capabilities = shell("getevent -lp")
        val discovery = RawTouchDeviceDiscovery.parse(capabilities)
        val direct = capabilities.lineSequence().count { "INPUT_PROP_DIRECT" in it }
        val axes = capabilities.lineSequence().count { "ABS_MT_POSITION_" in it }
        assertTrue("A unique supported direct input device is required (${discovery.javaClass.simpleName}; direct=$direct; axes=$axes)", discovery is RawTouchDeviceDiscovery.Result.Found)
        val device = (discovery as RawTouchDeviceDiscovery.Result.Found).device
        val display = instrumentation.targetContext.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
        val mapper = RawTouchCoordinateMapper.parse(shell("dumpsys input"), device, Build.VERSION.SDK_INT,
            metrics.widthPixels, metrics.heightPixels, display.rotation)
        assertNotNull("Hardware input-reader mapping is unsupported", mapper)
        val x = ((device.xAxis.first.toLong() + device.xAxis.last.toLong()) / 2).toInt()
        val y = ((device.yAxis.first.toLong() + device.yAxis.last.toLong()) / 2).toInt()
        assertNotNull("Center of the input axes must map onto the display", mapper!!.map(x, y))
    }

    @Test fun currentInputReaderMappingMatchesObservedTouch() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val rawX = args.getString("rawX")?.toIntOrNull()
        val rawY = args.getString("rawY")?.toIntOrNull()
        val expectedX = args.getString("expectedX")?.toIntOrNull()
        val expectedY = args.getString("expectedY")?.toIntOrNull()
        assumeTrue("Virtual touch coordinates must be supplied explicitly", rawX != null && rawY != null && expectedX != null && expectedY != null)
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
        val device = (RawTouchDeviceDiscovery.parse(shell("getevent -lp")) as? RawTouchDeviceDiscovery.Result.Found)?.device
        assertNotNull("Exactly one direct virtual touch device is required", device)
        val display = instrumentation.targetContext.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
        val mapper = RawTouchCoordinateMapper.parse(shell("dumpsys input"), device!!, Build.VERSION.SDK_INT,
            metrics.widthPixels, metrics.heightPixels, display.rotation)
        assertNotNull("Current input-reader mapping must be recognized", mapper)
        assertEquals(RawTouchParser.Point(expectedX!!, expectedY!!), mapper!!.map(rawX!!, rawY!!))
        args.getString("localAdbPort")?.toIntOrNull()?.let { port ->
            val adb = AdbManager(instrumentation.targetContext)
            try {
                adb.connect("127.0.0.1", port)
                val probed = RawTouchCoordinateProbe.discover(adb, device, metrics.widthPixels, metrics.heightPixels, display.rotation)
                assertNotNull("Local ADB probe must recognize the current mapping", probed)
                assertEquals(RawTouchParser.Point(expectedX, expectedY), probed!!.map(rawX, rawY))
            } finally {
                adb.disconnect()
            }
        }
        Unit
    }
}
