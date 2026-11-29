package com.alipay.pi.ui

import android.content.Context
import androidx.annotation.StringRes

sealed interface UiMessage {
    data class Resource(
        @param:StringRes val resId: Int,
        val args: List<Any> = emptyList()
    ) : UiMessage

    data class Plain(val value: String) : UiMessage
}

fun UiMessage.resolve(context: Context): String = when (this) {
    is UiMessage.Resource -> context.getString(
        resId,
        *args.map { if (it is UiMessage) it.resolve(context) else it }.toTypedArray()
    )
    is UiMessage.Plain -> value
}
