package com.alipay.pi.workflow

import com.google.gson.Gson
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class SoloPiWorkflowResultSerializationTest {
    @Test fun performanceCurrentRetainsNullValuesOnlyForThatResponse() {
        val data = JsonObject().apply {
            addProperty("queryMode", "current")
            add("values", JsonObject().apply { add("Frame Rate", JsonNull.INSTANCE) })
        }
        fun serialize(action: String) = JsonParser.parseString(SoloPiWorkflowResult(true, action, "running", "ok", data = data).toJson(Gson()))
            .asJsonObject.getAsJsonObject("data").getAsJsonObject("values")
        assertTrue(serialize("performance").get("Frame Rate").isJsonNull)
        assertFalse(serialize("other").has("Frame Rate"))
    }
}
