package com.alipay.pi.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.google.gson.JsonObject

internal object FixtureProtocol {
    const val ACTION = "com.alipay.pi.DEBUG_SECONDARY_FIXTURE"
    fun validId(id: String) = id.matches(Regex("[A-Za-z0-9_-]{1,64}"))
    fun validCommand(command: String) = command in setOf("start", "status", "cancel")
    fun mayCloseTask(expectedId: Int, currentId: Int) = expectedId >= 0 && expectedId == currentId
}

class SecondaryFixtureReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("request_id").orEmpty()
        val command = intent.getStringExtra("command").orEmpty()
        val response = when {
            intent.action != FixtureProtocol.ACTION || !FixtureProtocol.validId(id) || !FixtureProtocol.validCommand(command) ->
                FixtureCoordinator.response(false, "invalid_request", id)
            command == "status" -> FixtureCoordinator.status(id)
            command == "cancel" -> FixtureCoordinator.cancel(id)
            else -> {
                val reserved = FixtureCoordinator.reserve(id)
                if (reserved) {
                    try {
                        val start = Intent(context, SecondaryFixtureService::class.java).putExtra("request_id", id)
                        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(start) else context.startService(start)
                    } catch (_: Exception) { FixtureCoordinator.finish(id, "failed", "service_start", "service_unavailable") }
                }
                if (reserved) FixtureCoordinator.status(id) else FixtureCoordinator.response(false, "busy_or_duplicate", id)
            }
        }
        resultCode = if (response.get("ok").asBoolean) 0 else 1
        resultData = response.toString()
    }
}

internal object FixtureCoordinator {
    private var activeId: String? = null
    private var job: kotlinx.coroutines.Job? = null
    private val results = LinkedHashMap<String, JsonObject>()

    fun response(ok: Boolean, status: String, id: String, stage: String? = null, error: String? = null) = JsonObject().apply {
        addProperty("ok", ok); addProperty("status", status); addProperty("request_id", id)
        if (stage != null) addProperty("stage", stage)
        if (error != null) addProperty("error", error)
    }

    @Synchronized fun reserve(id: String): Boolean {
        if (activeId != null || results.containsKey(id)) return false
        if (results.size >= 100) results.remove(results.keys.first())
        activeId = id
        results[id] = response(true, "pending", id, "starting")
        return true
    }
    @Synchronized fun attach(id: String, value: kotlinx.coroutines.Job): Boolean {
        if (activeId != id) return false
        job = value
        return true
    }
    @Synchronized fun stage(id: String, stage: String) {
        if (activeId == id) results[id] = response(true, "pending", id, stage)
    }
    @Synchronized fun finish(id: String, state: String, stage: String, error: String? = null) {
        if (activeId != id) return
        results[id] = response(state == "completed", state, id, stage, error)
        job = null
        activeId = null
    }
    @Synchronized fun jobFinished(id: String, cause: Throwable?) {
        if (activeId != id) return
        if (cause is kotlinx.coroutines.CancellationException) finish(id, "cancelled", "starting")
        else finish(id, "failed", "starting", "runner_terminated")
    }
    @Synchronized fun status(id: String): JsonObject = results[id]?.deepCopy() ?: response(false, "not_found", id)
    @Synchronized fun cancel(id: String): JsonObject {
        if (activeId != id || job == null) return response(false, "not_running", id)
        job?.cancel()
        return response(true, "cancelling", id)
    }
}
