package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUidTrafficStateTest {
    @Test fun shellCountersKeepSeparateBaselinesAndRates() {
        val state = AppUidTrafficState()
        state.update(42, AppUidNetworkStats.Counters(1000, 500), 1000, 2000, AppUidTrafficState.SOURCE_REALTIME)
        val changed = state.update(42, AppUidNetworkStats.Counters(10_000, 5_000), 2000, 3000, AppUidTrafficState.SOURCE_SHELL_STATS)!!
        assertEquals(0L, changed.rx)
        assertTrue(changed.partial)
        assertNull(changed.rxRateKbS)
        val next = state.update(42, AppUidNetworkStats.Counters(12_048, 6_024), 3000, 4000, AppUidTrafficState.SOURCE_SHELL_STATS)!!
        assertEquals(2f, next.rxRateKbS!!, 0.001f)
        assertEquals(1f, next.txRateKbS!!, 0.001f)
        val reset = state.update(42, AppUidNetworkStats.Counters(20, 10), 4000, 5000, AppUidTrafficState.SOURCE_SHELL_STATS)!!
        assertEquals(2048L, reset.rx)
        assertNull(reset.rxRateKbS)
    }
    @Test fun tracksDeltasAndBoundsQueryFrequency() {
        val state = AppUidTrafficState()
        assertTrue(state.shouldRead(42, 1000))
        assertEquals(AppUidTrafficState.Sample(0, 0, 2000, false), state.update(42, AppUidNetworkStats.Counters(100, 50), 1000, 2000))
        assertFalse(state.shouldRead(42, 5999))
        assertTrue(state.shouldRead(42, 6000))
        assertEquals(AppUidTrafficState.Sample(200, 30, 7000, false), state.update(42, AppUidNetworkStats.Counters(300, 80), 6000, 7000))
        assertEquals(AppUidTrafficState.Sample(200, 30, 7000, false), state.cached(42))
        assertNull(state.cached(43))
    }

    @Test fun missingPermissionsAndCounterResetsMarkGapsWithoutInventingTraffic() {
        val state = AppUidTrafficState()
        state.update(42, AppUidNetworkStats.Counters(100, 100), 1000, 2000)
        state.update(42, AppUidNetworkStats.Counters(150, 150), 6000, 7000)
        assertNull(state.update(42, null, 7000, 8000))
        assertEquals(AppUidTrafficState.Sample(50, 50, 14000, true), state.update(42, AppUidNetworkStats.Counters(500, 500), 13000, 14000))
        assertEquals(AppUidTrafficState.Sample(50, 50, 19000, true), state.update(42, AppUidNetworkStats.Counters(10, 10), 18000, 19000))
        assertEquals(AppUidTrafficState.Sample(50, 50, 24000, true), state.update(42, AppUidNetworkStats.Counters(20, 30), 23000, 24000))
        assertEquals(AppUidTrafficState.Sample(60, 50, 29000, true), state.update(42, AppUidNetworkStats.Counters(510, 490), 28000, 29000))
        assertEquals(AppUidTrafficState.Sample(0, 0, 30000, false), state.update(43, AppUidNetworkStats.Counters(5, 5), 29000, 30000))
    }

    @Test fun realtimeRatesResetBaselineOnSourceChangeAndCounterReset() {
        val state = AppUidTrafficState()
        state.update(42, AppUidNetworkStats.Counters(1000, 500), 1000, 2000, AppUidTrafficState.SOURCE_REALTIME)
        val next = state.update(42, AppUidNetworkStats.Counters(3048, 1524), 2000, 3000, AppUidTrafficState.SOURCE_REALTIME)!!
        assertEquals(2f, next.rxRateKbS!!, 0.001f)
        assertEquals(1f, next.txRateKbS!!, 0.001f)
        val changed = state.update(42, AppUidNetworkStats.Counters(90_000, 80_000), 7000, 8000)!!
        assertEquals(2048, changed.rx)
        assertTrue(changed.partial)
        assertNull(changed.rxRateKbS)
        val resumed = state.update(42, AppUidNetworkStats.Counters(4000, 2000), 8000, 9000, AppUidTrafficState.SOURCE_REALTIME)!!
        assertEquals(2048, resumed.rx)
        assertNull(resumed.rxRateKbS)
        val reset = state.update(42, AppUidNetworkStats.Counters(20, 10), 9000, 10000, AppUidTrafficState.SOURCE_REALTIME)!!
        assertEquals(2048, reset.rx)
        assertNull(reset.rxRateKbS)
        assertEquals(3072, state.update(42, AppUidNetworkStats.Counters(1044, 10), 10000, 11000, AppUidTrafficState.SOURCE_REALTIME)!!.rx)
    }
}
