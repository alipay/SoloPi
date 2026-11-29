package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUidRealtimeReaderTest {
    @Test fun acceptsOnlyMatchingUidAndBoundedNonnegativeCounters() {
        assertEquals(AppUidNetworkStats.Counters(1024, 2048), AppUidRealtimeReader.parse("STAT 10042 1024 2048", 10042))
        assertNull(AppUidRealtimeReader.parse("STAT 10043 1024 2048", 10042))
        assertNull(AppUidRealtimeReader.parse("STAT 10042 -1 2048", 10042))
        assertNull(AppUidRealtimeReader.parse("STAT 10042 9223372036854775808 1", 10042))
        assertNull(AppUidRealtimeReader.parse("STAT 10042 1 2 extra", 10042))
    }
}
