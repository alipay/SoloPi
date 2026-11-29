package com.alipay.pi.debug

import android.accessibilityservice.AccessibilityServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class IncludeViewsProbeControllerTest {
    private val bit = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS

    @Test fun restoresOnlyOriginalBitAndPreservesOtherFlagChanges() {
        var flags: Int? = 8
        val controller = IncludeViewsProbeController({ flags }, { flags = it; true })
        assertEquals("active", controller.start())
        assertEquals(true, controller.observedEnabled())
        flags = flags!! or 16
        assertEquals("already_active", controller.start())
        assertEquals("restored", controller.stop())
        assertEquals(24, flags)
        assertEquals(false, controller.observedEnabled())
        assertEquals("inactive", controller.status())
    }

    @Test fun preservesInitiallyEnabledFlag() {
        var flags: Int? = bit or 8
        val controller = IncludeViewsProbeController({ flags }, { flags = it; true })
        assertEquals("active", controller.start())
        assertEquals("restored", controller.stop())
        assertEquals(bit or 8, flags)
    }

    @Test fun unavailableServiceKeepsRestorePendingUntilConnected() {
        var flags: Int? = 8
        val controller = IncludeViewsProbeController({ flags }, { flags = it; true })
        assertEquals("active", controller.start())
        flags = null
        assertEquals(null, controller.observedEnabled())
        assertEquals("restore_unavailable", controller.stop())
        flags = bit or 8
        assertEquals("restored", controller.stop())
        assertEquals(8, flags)
    }

    @Test fun rejectedOrUnconfirmedEnableStillRequiresRestore() {
        var flags: Int? = 8
        var writes = 0
        val controller = IncludeViewsProbeController({ flags }, {
            writes++
            flags = it
            writes > 1
        })
        assertEquals("enable_unconfirmed", controller.start())
        assertEquals("active_or_unconfirmed", controller.status())
        assertEquals("restored", controller.stop())
        assertEquals(8, flags)
    }
}
