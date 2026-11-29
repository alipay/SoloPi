package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** Bounded metadata only; arguments and error text are deliberately excluded. */
internal class ReplayAttemptTrace {
    private val events = JsonArray()
    private var reservedBytes = 0
    private var truncated = false

    fun begin(step: TestStep, attempt: Int): JsonObject? {
        val event = JsonObject().apply {
            addProperty("stepId", step.id.take(128))
            addProperty("stepIdTruncated", step.id.length > 128)
            addProperty("toolName", step.toolName.take(128))
            addProperty("toolNameTruncated", step.toolName.length > 128)
            addProperty("attempt", attempt)
            addProperty("startedAtMs", System.currentTimeMillis())
            addProperty("status", "started")
        }
        // Reserve room for completion time, status and retryability added later.
        val size = event.toString().toByteArray(Charsets.UTF_8).size + 100
        if (events.size() >= 256 || size > 48 * 1024 - reservedBytes) {
            truncated = true
            return null
        }
        reservedBytes += size
        events.add(event)
        return event
    }

    fun finish(event: JsonObject?, status: String, retryable: Boolean? = null) {
        event ?: return
        event.addProperty("finishedAtMs", System.currentTimeMillis())
        event.addProperty("status", status)
        retryable?.let { event.addProperty("retryable", it) }
    }

    fun json(): String = JsonObject().apply {
        add("attempts", events)
        addProperty("truncated", truncated)
    }.toString()
}
