package com.alipay.pi.ui.chat

internal class AgentTurnBudget(private val limit: Int = 60) {
    init { require(limit > 0) }

    private var started = 0

    fun tryStartTurn(): Boolean {
        if (started >= limit) return false
        started++
        return true
    }
}
