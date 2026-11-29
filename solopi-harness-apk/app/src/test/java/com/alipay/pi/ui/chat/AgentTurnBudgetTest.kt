package com.alipay.pi.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTurnBudgetTest {
    @Test fun defaultBudgetAllowsLongTasksButStopsAtSixty() {
        val budget = AgentTurnBudget()
        repeat(60) { assertTrue(budget.tryStartTurn()) }
        assertFalse(budget.tryStartTurn())
        assertFalse(budget.tryStartTurn())
    }

    @Test(expected = IllegalArgumentException::class)
    fun budgetMustBePositive() {
        AgentTurnBudget(0)
    }
}
