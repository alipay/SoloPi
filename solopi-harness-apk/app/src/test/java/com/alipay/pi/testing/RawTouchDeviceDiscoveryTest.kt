package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Test

class RawTouchDeviceDiscoveryTest {
    @Test fun identifiesPixel8DirectTouchAmongOtherInputDevices() {
        val capabilities = """
            add device 1: /dev/input/event4
              name: "haptic"
              input props:
                <none>
            add device 2: /dev/input/event3
              name: "touchscreen"
              events:
                KEY (0001): KEY_POWER BTN_TOOL_FINGER BTN_TOUCH
                ABS (0003): ABS_X : value 0, min 0, max 1079, fuzz 0, flat 0, resolution 0
                            ABS_Y : value 0, min 0, max 2399, fuzz 0, flat 0, resolution 0
                            ABS_MT_SLOT : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0
                            ABS_MT_POSITION_X : value 0, min 0, max 1079, fuzz 0, flat 0, resolution 0
                            ABS_MT_POSITION_Y : value 0, min 0, max 2399, fuzz 0, flat 0, resolution 0
                            ABS_MT_TRACKING_ID : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
              input props:
                INPUT_PROP_DIRECT
            add device 3: /dev/input/event2
              name: "fingerprint"
              input props:
                <none>
        """.trimIndent()
        assertEquals(RawTouchDeviceDiscovery.Result.Found(
            RawTouchDeviceDiscovery.Device("/dev/input/event3", 0..1079, 0..2399)
        ), RawTouchDeviceDiscovery.parse(capabilities))
    }
    private fun device(id: Int, direct: Boolean = true) = """
        add device 1: /dev/input/event$id
          name: "touchscreen"
          events:
            ABS (0003): ABS_MT_SLOT           : value 0, min 0, max 9, fuzz 0
                        ABS_MT_POSITION_X     : value 0, min 10, max 1079, fuzz 0
                        ABS_MT_POSITION_Y     : value 0, min 20, max 2399, fuzz 0
                        ABS_MT_TRACKING_ID    : value 0, min 0, max 65535, fuzz 0
          input props:
            ${if (direct) "INPUT_PROP_DIRECT" else "<none>"}
    """.trimIndent()

    @Test fun findsOnlyDirectProtocolBDevice() {
        val result = RawTouchDeviceDiscovery.parse(device(1, false) + "\n" + device(3))
        assertEquals(RawTouchDeviceDiscovery.Result.Found(RawTouchDeviceDiscovery.Device("/dev/input/event3", 10..1079, 20..2399)), result)
    }

    @Test fun rejectsAmbiguousOrIncompleteDevices() {
        assertEquals(RawTouchDeviceDiscovery.Result.Ambiguous, RawTouchDeviceDiscovery.parse(device(3) + "\n" + device(4)))
        assertEquals(RawTouchDeviceDiscovery.Result.Unavailable, RawTouchDeviceDiscovery.parse(device(3).replace("ABS_MT_SLOT", "ABS_OTHER")))
        assertEquals(RawTouchDeviceDiscovery.Result.Ambiguous, RawTouchDeviceDiscovery.parse(device(3) + "\n" + device(4).replace("ABS_MT_SLOT", "ABS_OTHER")))
        assertEquals(RawTouchDeviceDiscovery.Result.Unavailable, RawTouchDeviceDiscovery.parse(device(3).replace("min 10, max 1079", "min 10, max 10")))
        assertEquals(RawTouchDeviceDiscovery.Result.Unavailable, RawTouchDeviceDiscovery.parse("x".repeat(256 * 1024 + 1)))
    }

    @Test fun acceptsSingleDirectTypeAOnlyWithTouchButtonAndTrackingId() {
        val noSlot = device(3).replace("ABS_MT_SLOT", "ABS_OTHER")
        val typeA = noSlot.replace("events:", "events:\n    KEY (0001): BTN_TOUCH")
        assertEquals(RawTouchDeviceDiscovery.Result.Found(RawTouchDeviceDiscovery.Device(
            "/dev/input/event3", 10..1079, 20..2399, RawTouchDeviceDiscovery.Protocol.TYPE_A)), RawTouchDeviceDiscovery.parse(typeA))
        assertEquals(RawTouchDeviceDiscovery.Result.Unavailable, RawTouchDeviceDiscovery.parse(typeA.replace("ABS_MT_TRACKING_ID", "ABS_OTHER")))
        assertEquals(RawTouchDeviceDiscovery.Result.Unavailable, RawTouchDeviceDiscovery.parse(noSlot))
        assertEquals(RawTouchDeviceDiscovery.Result.Ambiguous, RawTouchDeviceDiscovery.parse(typeA + "\n" + device(4)))
    }

    @Test fun recognizesAnAxisOnTheAbsCapabilitiesHeader() {
        val realFormat = """
            add device 1: /dev/input/event3
              events:
                KEY (0001): BTN_TOUCH
                ABS (0003): ABS_MT_POSITION_X : value 0, min 10, max 1079, fuzz 0
                            ABS_MT_POSITION_Y : value 0, min 20, max 2399, fuzz 0
                            ABS_MT_TRACKING_ID : value 0, min 0, max 65535, fuzz 0
              input props:
                INPUT_PROP_DIRECT
        """.trimIndent()
        assertEquals(RawTouchDeviceDiscovery.Result.Found(RawTouchDeviceDiscovery.Device(
            "/dev/input/event3", 10..1079, 20..2399, RawTouchDeviceDiscovery.Protocol.TYPE_A)), RawTouchDeviceDiscovery.parse(realFormat))
    }
}
