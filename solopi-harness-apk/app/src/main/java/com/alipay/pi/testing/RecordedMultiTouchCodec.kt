package com.alipay.pi.testing

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** Versioned representation for case persistence. The caller must validate the display geometry. */
internal object RecordedMultiTouchCodec {
    fun encode(samples: List<RecordedMultiTouchCollector.Sample>): JsonObject = JsonObject().apply {
        addProperty("version", 1)
        add("events", JsonArray().apply {
            samples.forEach { sample -> add(JsonObject().apply {
                addProperty("action", sample.action.name)
                addProperty("index", sample.actionIndex)
                addProperty("time_ms", sample.offsetMs)
                add("pointers", JsonArray().apply { sample.pointers.forEach { pointer -> add(JsonObject().apply {
                    addProperty("id", pointer.id); addProperty("x", pointer.x); addProperty("y", pointer.y)
                }) } })
            }) }
        })
    }

    fun decode(value: JsonElement, width: Int, height: Int): List<RecordedMultiTouchCollector.Sample>? = runCatching {
        val root = value.asJsonObject
        require(integer(root.get("version")) == 1L)
        val events = root.getAsJsonArray("events")
        require(events.size() in 4..4096)
        val samples = events.map { element ->
            val event = element.asJsonObject
            val action = event.get("action").let { require(it.isJsonPrimitive && it.asJsonPrimitive.isString); LiveMultiPointerTracker.Action.valueOf(it.asString) }
            val index = integer(event.get("index")).toIntExact()
            val time = integer(event.get("time_ms"))
            val pointers = event.getAsJsonArray("pointers")
            require(pointers.size() in 1..2)
            RecordedMultiTouchCollector.Sample(action, index, time, pointers.map { item ->
                val pointer = item.asJsonObject
                RecordedMultiTouchCollector.Pointer(integer(pointer.get("id")).toIntExact(),
                    integer(pointer.get("x")).toIntExact(), integer(pointer.get("y")).toIntExact())
            })
        }
        // Code security: do not accept malformed imported steps or replay outside the recorded display.
        require(RecordedMultiTouchSchedule.valid(samples, width, height))
        samples
    }.getOrNull()

    private fun integer(value: JsonElement?): Long {
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return value.asBigDecimal.longValueExact()
    }

    private fun Long.toIntExact(): Int {
        require(this in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
        return toInt()
    }
}
