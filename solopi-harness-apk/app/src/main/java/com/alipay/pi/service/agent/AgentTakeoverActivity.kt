package com.alipay.pi.service.agent

import android.app.Activity
import android.os.Bundle
import com.alipay.pi.R
import com.alipay.pi.ui.chat.TakeoverAction
import com.alipay.pi.ui.chat.TakeoverPrompt
import com.alipay.pi.ui.chat.TakeoverReason
import com.alipay.pi.ui.chat.TakeoverStage

/** Private notification action that can dismiss the notification shade before the task moves. */
class AgentTakeoverActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(PROMPT_ID)
        val action = TakeoverAction.entries.firstOrNull { it.name == intent.getStringExtra(COMMAND) }
        if (id != null && action != null) AgentExecutionService.respondTakeover(id, action)
        finish()
    }

    companion object {
        internal const val PROMPT_ID = "prompt_id"
        internal const val COMMAND = "command"
    }
}

internal fun TakeoverPrompt.descriptionResource(): Int = when (stage) {
    TakeoverStage.WAITING -> if (moveFailed) R.string.takeover_move_failed else when (reason) {
        TakeoverReason.LOGIN -> R.string.takeover_login
        TakeoverReason.VERIFICATION -> R.string.takeover_verification
        TakeoverReason.DECISION -> R.string.takeover_decision
        TakeoverReason.OTHER -> R.string.takeover_other
    }
    TakeoverStage.USER_CONTROL -> if (moveFailed) R.string.takeover_return_failed else R.string.takeover_user_control
    TakeoverStage.MOVING -> R.string.takeover_moving
    TakeoverStage.RETURNING -> R.string.takeover_returning
}

internal fun TakeoverPrompt.actions(): List<Pair<TakeoverAction, Int>> = when (stage) {
    TakeoverStage.WAITING -> listOf(TakeoverAction.TAKE to R.string.takeover_take, TakeoverAction.SKIP to R.string.takeover_skip)
    TakeoverStage.USER_CONTROL -> listOf(TakeoverAction.RETURN to R.string.takeover_return, TakeoverAction.FINISH to R.string.takeover_finish)
    else -> emptyList()
}
