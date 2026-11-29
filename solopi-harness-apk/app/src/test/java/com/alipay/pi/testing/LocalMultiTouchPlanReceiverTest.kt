package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMultiTouchPlanReceiverTest {
    private fun validLines() = listOf("MULTI 4", "M 0 DOWN 0 1 0 10 20", "M 10 POINTER_DOWN 1 2 0 10 20 1 70 80",
        "M 20 POINTER_UP 0 2 0 10 20 1 70 80", "M 30 UP 0 1 1 70 80", "END")

    @Test fun exposesOnlyACompleteValidPlan() {
        val receiver = LocalMultiTouchPlanReceiver(100, 100)
        val results = validLines().map(receiver::accept)
        assertTrue(results.dropLast(1).all { it == LocalMultiTouchPlanReceiver.Result.More })
        assertEquals(4, (results.last() as LocalMultiTouchPlanReceiver.Result.Complete).samples.size)
        assertEquals(LocalMultiTouchPlanReceiver.Result.Rejected, receiver.accept("END"))
    }

    @Test fun rejectsInvalidAndIncompletePlans() {
        for (lines in listOf(
            listOf("MULTI 4097"),
            validLines().toMutableList().apply { this[2] = "M 10 POINTER_DOWN 1 2 0 100 20 1 70 80" },
            validLines().toMutableList().apply { this[3] = "M 9 POINTER_UP 0 2 0 10 20 1 70 80" },
            validLines().toMutableList().apply { this[2] = "END" }
        )) {
            val receiver = LocalMultiTouchPlanReceiver(100, 100)
            assertTrue(lines.map(receiver::accept).contains(LocalMultiTouchPlanReceiver.Result.Rejected))
        }
    }
}
