package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CpuThermalProbeTest {
    @Test fun usesExplicitCpuZoneAndPrefersSourcePrimaryType() {
        val output = "0|battery|35000\n1|cpu-thermal|41000\n2|cpu-0-0|42500\n3|gpu|60000\n"
        assertEquals(42.5f, CpuThermalProbe.parse(output)!!, 0f)
    }

    @Test fun rejectsUnlabelledOutOfRangeAndMalformedValues() {
        assertNull(CpuThermalProbe.parse("0|battery|39000\n1|soc|43000\n"))
        assertNull(CpuThermalProbe.parse("2|cpu-thermal|999999\n64|cpu|42000\n3|cpu|invalid\n"))
        assertNull(CpuThermalProbe.parse("x".repeat(32 * 1024 + 1)))
    }
}
