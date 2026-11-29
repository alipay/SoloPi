package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test

class NamespaceWlanTrafficTest {
    private fun stat(pid: Int, start: Long) = "$pid (fixture process) " + (0..19).joinToString(" ") { if (it == 19) "$start" else "0" }
    private fun block(pid: Int, start: Long, rx: Long, tx: Long, endStart: Long = start) =
        "PID:$pid\n${stat(pid, start)}\nwlan0: $rx 1 2 3 4 5 6 7 $tx 9 10 11 12 13 14 15\n${stat(pid, endStart)}\n"

    @Test fun onlyCompleteStableAllowedProcessesAreParsed() {
        val input = block(12, 99, 1024, 2048) + block(13, 101, 1, 2, 102) + block(14, 4, 2, 3)
        val result = NamespaceWlanTraffic.parse(input, setOf(12, 13))
        assertEquals(mapOf(12 to NamespaceWlanTraffic.Counters(99, 1024, 2048)), result)
        assertTrue(NamespaceWlanTraffic.parse(block(12, 99, 1, 2) + block(12, 99, 1, 2), setOf(12)).isEmpty())
        assertTrue(NamespaceWlanTraffic.parse("PID:12\n${stat(12, 99)}\n${stat(12, 99)}\n", setOf(12)).isEmpty())
    }

    @Test fun baselineDisconnectResetAndPidReuseNeverInventDeltas() {
        val state = NamespaceWlanTraffic.Tracker()
        assertNull(state.update(12, NamespaceWlanTraffic.Counters(1, 1024, 2048), 1000))
        val sample = state.update(12, NamespaceWlanTraffic.Counters(1, 3072, 3072), 2000)!!
        assertEquals(2f, sample.rxKb, 0f); assertEquals(1f, sample.txKb, 0f)
        assertEquals(2f, sample.rxKbS!!, 0f); assertEquals(1f, sample.txKbS!!, 0f)
        assertNull(state.update(12, NamespaceWlanTraffic.Counters(2, 4096, 4096), 3000))
        assertNull(state.update(12, NamespaceWlanTraffic.Counters(2, 1, 1), 4000))
        assertNull(state.update(12, null, 5000))
        assertNull(state.update(12, NamespaceWlanTraffic.Counters(2, 100, 100), 6000))
        state.retain(emptySet())
        assertNull(state.update(12, NamespaceWlanTraffic.Counters(2, 200, 200), 7000))
    }
}
