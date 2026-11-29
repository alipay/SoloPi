package com.alipay.pi.testing

import com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint
import org.junit.Assert.*
import org.junit.Test

class LocalGesturePlanReceiverTest {
    @Test fun `only exposes complete strictly ordered bounded plan`() {
        val receiver = LocalGesturePlanReceiver(100, 200)
        assertEquals(LocalGesturePlanReceiver.Result.More, receiver.accept("PLAN 3 50"))
        assertEquals(LocalGesturePlanReceiver.Result.More, receiver.accept("P 0 1 2"))
        assertEquals(LocalGesturePlanReceiver.Result.More, receiver.accept("P 25 10 20"))
        assertEquals(LocalGesturePlanReceiver.Result.More, receiver.accept("P 50 99 199"))
        val result = receiver.accept("END") as LocalGesturePlanReceiver.Result.Complete
        assertEquals(listOf(0L, 25L, 50L), result.samples.map { it.offsetMs })
        assertEquals(ScreenPoint(99, 199), result.samples.last().point)
        assertEquals(LocalGesturePlanReceiver.Result.Rejected, receiver.accept("END"))
    }

    @Test fun `rejects malformed oversized out of bounds or incomplete plans`() {
        val cases = listOf(
            listOf("PLAN 4097 50"), listOf("PLAN 2 30001"), listOf("PLAN 2 1", "P 0 -1 2"),
            listOf("PLAN 2 1", "P 0 100 2"), listOf("PLAN 2 1", "P 0 1 2", "P 0 2 3"),
            listOf("PLAN 2 2", "P 0 1 2", "P 1 2 3", "END"),
            listOf("PLAN 2 1", "P 0 1 2", "END"), listOf("PLAN 2 1", "P 0 1 2", "P 1 2 3", "END extra"),
            listOf("PLAN 2 1", "P 0 1 2", "P 1 2 3", "X".repeat(81))
        )
        for (lines in cases) {
            val receiver = LocalGesturePlanReceiver(100, 200)
            assertEquals(lines.toString(), LocalGesturePlanReceiver.Result.Rejected, lines.map(receiver::accept).last())
            assertEquals(LocalGesturePlanReceiver.Result.Rejected, receiver.accept("END"))
        }
    }
}
