package com.alipay.pi.ui.chat

import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonParser
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal enum class TakeoverReason { LOGIN, VERIFICATION, DECISION, OTHER }
internal enum class TakeoverStage { WAITING, MOVING, USER_CONTROL, RETURNING }
internal enum class TakeoverAction { TAKE, RETURN, FINISH, SKIP }
internal enum class TakeoverResult { RESUMED, USER_FINISHED, SKIPPED, UNAVAILABLE, TIMED_OUT, TRANSFER_UNCONFIRMED }

private val explicitTakeoverEnding =
    Regex("(?:^|[，,。；;]\\s*|然后\\s*)(?:请\\s*)?(?:让我|我来|由我)\\s*接管[。！!]?\\s*$")

internal fun requestsTakeoverAtEnd(input: String): Boolean = explicitTakeoverEnding.containsMatchIn(input.trim())

internal data class TakeoverPrompt(
    val id: String,
    val reason: TakeoverReason,
    val stage: TakeoverStage = TakeoverStage.WAITING,
    val moveFailed: Boolean = false,
)

internal interface TakeoverPort {
    suspend fun pin(): Boolean
    suspend fun transfer(toUser: Boolean): Int
    suspend fun forget()
}

/** One waiting tool call per chat turn. User commands are scoped to one prompt and stage. */
internal class SecondaryTakeover(
    private val port: TakeoverPort,
    private val reserve: () -> AutoCloseable?,
    private val timeoutMs: Long = 5 * 60_000L,
    private val onPrompt: (SecondaryTakeover, TakeoverPrompt?) -> Unit = { _, _ -> },
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SecondaryTakeover>

    private class Pending(val actions: Channel<TakeoverAction> = Channel(1))
    private var pending: Pending? = null
    private val _prompt = MutableStateFlow<TakeoverPrompt?>(null)
    val prompt = _prompt.asStateFlow()

    private fun publish(value: TakeoverPrompt?) {
        _prompt.value = value
        onPrompt(this, value)
    }

    @Synchronized
    fun respond(id: String, action: TakeoverAction): Boolean {
        val current = _prompt.value?.takeIf { it.id == id } ?: return false
        val next = when (action) {
            TakeoverAction.TAKE -> TakeoverStage.MOVING.takeIf { current.stage == TakeoverStage.WAITING }
            TakeoverAction.SKIP -> TakeoverStage.MOVING.takeIf { current.stage == TakeoverStage.WAITING }
            TakeoverAction.RETURN, TakeoverAction.FINISH -> TakeoverStage.RETURNING.takeIf { current.stage == TakeoverStage.USER_CONTROL }
        } ?: return false
        publish(current.copy(stage = next, moveFailed = false))
        if (pending?.actions?.trySend(action)?.isSuccess != true) {
            publish(current)
            return false
        }
        return true
    }

    suspend fun request(reason: TakeoverReason): TakeoverResult {
        val request = synchronized(this) {
            if (pending != null) return TakeoverResult.UNAVAILABLE
            Pending().also { pending = it }
        }
        var lease: AutoCloseable? = null
        var pinned = false
        var mayBeOnMain = false
        try {
            lease = reserve() ?: return TakeoverResult.UNAVAILABLE
            withContext(NonCancellable) { pinned = port.pin() }
            if (!pinned) return TakeoverResult.UNAVAILABLE
            val initial = TakeoverPrompt(UUID.randomUUID().toString(), reason)
            publish(initial)
            fun show(stage: TakeoverStage, failed: Boolean = false) =
                publish(initial.copy(id = UUID.randomUUID().toString(), stage = stage, moveFailed = failed))
            val started = System.nanoTime()
            while (true) {
                val remaining = timeoutMs - (System.nanoTime() - started) / 1_000_000
                val action = withTimeoutOrNull(remaining) { request.actions.receive() } ?: return TakeoverResult.TIMED_OUT
                when (action) {
                    TakeoverAction.SKIP -> return TakeoverResult.SKIPPED
                    TakeoverAction.TAKE -> {
                        var result = 2
                        withContext(NonCancellable) {
                            mayBeOnMain = true
                            result = port.transfer(true)
                            mayBeOnMain = result != 0
                        }
                        when (result) {
                            0 -> show(TakeoverStage.WAITING, failed = true)
                            1 -> show(TakeoverStage.USER_CONTROL)
                            else -> return TakeoverResult.TRANSFER_UNCONFIRMED
                        }
                    }
                    TakeoverAction.RETURN, TakeoverAction.FINISH -> {
                        val result = withContext(NonCancellable) {
                            port.transfer(false).also { if (it == 1) mayBeOnMain = false }
                        }
                        when (result) {
                            0 -> show(TakeoverStage.USER_CONTROL, failed = true)
                            1 -> return if (action == TakeoverAction.RETURN) TakeoverResult.RESUMED else TakeoverResult.USER_FINISHED
                            else -> return TakeoverResult.TRANSFER_UNCONFIRMED
                        }
                    }
                }
            }
        } finally {
            try {
                // If the task may still be on the main screen, preserve the helper's cleanup identity.
                if (pinned && !mayBeOnMain) withContext(NonCancellable) { port.forget() }
            } finally {
                synchronized(this) { publish(null); pending = null; request.actions.close() }
                lease?.close()
            }
        }
    }
}

/** Drops the old batch and protects subsequent model turns even if the model ignores the tool result. */
internal class TakeoverContinuation {
    private var needsScreenshot = false
    private var readOnly = false
    val restricted: Boolean get() = needsScreenshot || readOnly

    fun returned(userFinished: Boolean) {
        needsScreenshot = true
        readOnly = userFinished
    }

    fun declined() { readOnly = true }

    fun isOffered(tool: String): Boolean = when {
        needsScreenshot -> tool == "secondary_screenshot"
        readOnly -> tool == "secondary_screenshot" || tool in READ_ONLY
        else -> true
    }

    fun blocked(tool: String, id: String, unmodifiedScreenshot: Boolean): ToolResult? = when {
        !readOnly && !needsScreenshot -> null
        tool == "secondary_screenshot" && unmodifiedScreenshot -> null
        readOnly && tool in READ_ONLY && !needsScreenshot -> null
        readOnly -> ToolResult(id, "Only read-only verification is allowed after this takeover result. Do not perform any action.", true)
        else -> ToolResult(id, "The user changed the page. Call secondary_screenshot without arguments before any other tool.", true)
    }

    fun observed(tool: String, result: ToolResult) {
        if (needsScreenshot && tool == "secondary_screenshot" && !result.isError && runCatching {
                val json = JsonParser.parseString(result.content).asJsonObject
                json.get("success")?.asBoolean == true && !json.has("crop_id") &&
                    json.get("coordinate_space")?.asString == "image_pixels" &&
                    !json.get("observation_id")?.asString.isNullOrBlank() &&
                    json.get("message")?.asString?.startsWith("data:image/png;base64,") == true
            }.getOrDefault(false)) needsScreenshot = false
    }

    private companion object {
        val READ_ONLY = setOf("secondary_get_ui_tree", "secondary_read_screen_text", "secondary_get_element")
    }
}
