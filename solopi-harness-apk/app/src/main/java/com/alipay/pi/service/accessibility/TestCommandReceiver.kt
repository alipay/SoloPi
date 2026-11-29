package com.alipay.pi.service.accessibility

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.alipay.pi.data.model.TestAssertion
import com.alipay.pi.data.repository.RunningConfigRepository
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.testing.TestReplayService
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Hidden ADB-facing receiver for test verification: lets a host inject a screenshot_judge
 * assertion into a saved case (bypassing UI text entry on devices where `adb input text`
 * doesn't reach Compose fields), and optionally trigger a replay immediately.
 *
 * Usage:
 *   # Inject assertion on step index N of a case (matched by name substring)
 *   adb shell am broadcast -a com.alipay.pi.TEST_CMD \
 *     --es cmd set_assertion --es case "支付宝" --ei step 4 \
 *     --es expectation "屏幕显示支付宝"
 *
 *   # Trigger replay right after (optional)
 *   adb shell am broadcast -a com.alipay.pi.TEST_CMD --es cmd run --es case "支付宝"
 *
 *   # Emit a real Toast for accessibility assertion verification
 *   adb shell am broadcast -a com.alipay.pi.TEST_CMD \
 *     --es cmd show_toast --es message "verification_message"
 *
 * Exported only in debug builds; release manifests keep this receiver private.
 */
@AndroidEntryPoint
class TestCommandReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.alipay.pi.TEST_CMD"
        private const val TAG = "TestCommandReceiver"
    }

    @Inject lateinit var testRepository: TestRepository
    @Inject lateinit var a2aRegistry: com.alipay.pi.a2a.A2ARegistry
    @Inject lateinit var a2aEndpointRepository: com.alipay.pi.a2a.A2AEndpointRepository
    @Inject lateinit var runningConfigRepository: RunningConfigRepository

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val cmd = intent.getStringExtra("cmd") ?: run { pending.finish(); return }
        val caseKey = intent.getStringExtra("case") ?: ""
        Log.i(TAG, "TEST_CMD rcvd: cmd=$cmd case=$caseKey")

        GlobalScope.launch(Dispatchers.IO) {
            try {
                // --- Commands that don't need a resolved case first ---
                when (cmd) {
                    "show_toast" -> {
                        val message = intent.getStringExtra("message")?.take(500)?.takeIf { it.isNotBlank() }
                            ?: return@launch
                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }
                    "import" -> {
                        // Seed test cases from a portable JSON array (TestRepository.TestCaseExport
                        // shape). Lets verification scripts populate cases without the UI / agent
                        // chat loop. Accepts raw `json` OR base64 `json_b64` (the latter avoids
                        // adb/shell quote-escaping hell with embedded double quotes in the JSON).
                        // Synchronous and fast, so safe inside goAsync.
                        val raw = intent.getStringExtra("json")
                        val b64 = intent.getStringExtra("json_b64")
                        val json = when {
                            !raw.isNullOrBlank() -> raw
                            !b64.isNullOrBlank() -> try {
                                String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
                            } catch (e: Exception) { Log.w(TAG, "import: bad base64"); return@launch }
                            else -> { Log.w(TAG, "import: no json/json_b64"); return@launch }
                        }
                        val ids = testRepository.importCases(json)
                        Log.i(TAG, "import done: ${ids.size} cases -> $ids")
                        return@launch
                    }
                    "run_plan" -> {
                        // 压测 / 多用例合并报告: case keys (comma-separated) × iterations -> one TestRun.
                        // Offloaded to the foreground service (replay exceeds goAsync's window).
                        // Comma separator (not '|') to avoid adb/shell pipe-interpretation issues.
                        val rawKeys = intent.getStringExtra("case_keys") ?: ""
                        val keys = rawKeys.split(",").map { it.trim() }.filter { it.isNotBlank() }
                        val iterations = intent.getIntExtra("iterations", 1).coerceAtLeast(1)
                        Log.i(TAG, "run_plan: rawKeys='$rawKeys' parsed=$keys iterations=$iterations")
                        if (keys.isEmpty()) {
                            Log.w(TAG, "run_plan: no case_keys")
                            return@launch
                        }
                        TestReplayService.startRunPlan(context, keys, iterations)
                        return@launch
                    }
                    "dispatch" -> {
                        // A2A multi-agent orchestration: hand a natural-language goal to the
                        // Dispatcher specialist, which plans + drives executor/perf/assertor/
                        // corrector. candidate case keys optional (empty = all cases). Base64 goal
                        // avoids Chinese-quote escaping issues through adb.
                        val goalRaw = intent.getStringExtra("goal")
                        val goalB64 = intent.getStringExtra("goal_b64")
                        val goal = when {
                            !goalRaw.isNullOrBlank() -> goalRaw
                            !goalB64.isNullOrBlank() -> try {
                                String(android.util.Base64.decode(goalB64, android.util.Base64.DEFAULT), Charsets.UTF_8)
                            } catch (e: Exception) { Log.w(TAG, "dispatch: bad goal_b64"); return@launch }
                            else -> { Log.w(TAG, "dispatch: no goal/goal_b64"); return@launch }
                        }
                        val candKeys = intent.getStringExtra("case_keys")?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()
                        Log.i(TAG, "dispatch: goal='$goal' candKeys=$candKeys")
                        TestReplayService.startDispatch(context, goal, candKeys)
                        return@launch
                    }
                    "a2a_direct" -> {
                        // Direct A2A task send to a specialist (bypasses Dispatcher). Used to
                        // verify individual specialists / "chat_with_agent 上非桩" (AC4) without the
                        // LLM loop. to=intent pair e.g. to=performance intent=sample.
                        // Fast/deterministic specialists run inline (perf/assert-element); the
                        // Executor/Dispatcher paths are offloaded to the service via dispatch.
                        val to = intent.getStringExtra("to") ?: ""
                        val intentName = intent.getStringExtra("intent") ?: ""
                        if (to.isBlank() || intentName.isBlank()) {
                            Log.w(TAG, "a2a_direct: to & intent required")
                            return@launch
                        }
                        // Optional package for perf sample reads from --es package.
                        val payload = com.google.gson.JsonObject().apply {
                            intent.getStringExtra("package")?.let { addProperty("package", it) }
                            intent.getStringExtra("caseId")?.let { addProperty("caseId", it) }
                            intent.getStringExtra("reportId")?.let { addProperty("reportId", it) }
                            intent.getStringExtra("expectation")?.let { addProperty("expectation", it) }
                        }
                        val r = a2aRegistry.sendTask(to, "adb", intentName, payload)
                        Log.i(TAG, "a2a_direct: to=$to intent=$intentName -> success=${r.success} content=${r.content} err=${r.error} data=${r.data}")
                        return@launch
                    }
                    "add_remote" -> {
                        // Register a remote (e.g. PC) A2A agent endpoint: agent_id / url / name.
                        // Persisted via A2AEndpointRepository; A2ARemoteWiring auto-syncs the card.
                        val agentId = intent.getStringExtra("agent_id") ?: ""
                        val url = intent.getStringExtra("url") ?: ""
                        val name = intent.getStringExtra("name") ?: agentId
                        val token = intent.getStringExtra("token") ?: ""
                        if (agentId.isBlank() || url.isBlank()) {
                            Log.w(TAG, "add_remote: agent_id & url required")
                            return@launch
                        }
                        a2aEndpointRepository.upsert(
                            com.alipay.pi.a2a.A2AEndpointConfig(agentId = agentId, name = name, url = url),
                            token
                        )
                        Log.i(TAG, "add_remote: registered $agentId -> $url")
                        return@launch
                    }
                    "remove_remote" -> {
                        val agentId = intent.getStringExtra("agent_id") ?: ""
                        if (agentId.isBlank()) {
                            Log.w(TAG, "remove_remote: agent_id required")
                            return@launch
                        }
                        a2aEndpointRepository.remove(agentId)
                        Log.i(TAG, "remove_remote: removed $agentId")
                        return@launch
                    }
                    "set_approval" -> {
                        val level = intent.getStringExtra("level")?.uppercase() ?: ""
                        if (level !in setOf("STRICT", "SMART", "AUTO", "OFF")) {
                            Log.w(TAG, "set_approval: invalid level '$level'")
                            return@launch
                        }
                        runningConfigRepository.updateRunningConfig { it.copy(approvalLevel = level) }
                        Log.i(TAG, "set_approval: level=$level")
                        return@launch
                    }
                    "pc_task" -> {
                        // Send a task to a REMOTE agent (e.g. the PC agent) — AC5 verification.
                        // Requires the endpoint to be added via add_remote first.
                        val to = intent.getStringExtra("to") ?: ""
                        val intentName = intent.getStringExtra("intent") ?: "remote_task"
                        val msgRaw = intent.getStringExtra("message")
                        val msgB64 = intent.getStringExtra("message_b64")
                        val message = when {
                            !msgRaw.isNullOrBlank() -> msgRaw
                            !msgB64.isNullOrBlank() -> try {
                                String(android.util.Base64.decode(msgB64, android.util.Base64.DEFAULT), Charsets.UTF_8)
                            } catch (e: Exception) { Log.w(TAG, "pc_task: bad message_b64"); return@launch }
                            else -> ""
                        }
                        if (to.isBlank()) { Log.w(TAG, "pc_task: to required"); return@launch }
                        val payload = com.google.gson.JsonObject().apply { addProperty("message", message) }
                        val r = a2aRegistry.sendTask(to, "phone", intentName, payload)
                        Log.i(TAG, "pc_task: to=$to intent=$intentName -> success=${r.success} content=${r.content} err=${r.error}")
                        return@launch
                    }
                }

                // --- Commands that operate on a resolved case ---
                val case = testRepository.getAllCases().firstOrNull {
                    it.id.startsWith(caseKey) || it.name.contains(caseKey)
                } ?: run { Log.w(TAG, "case not found for key=$caseKey"); return@launch }
                val steps = testRepository.getSteps(case.id)

                when (cmd) {
                    "set_assertion" -> {
                        val stepIdx = intent.getIntExtra("step", -1)
                        val expectation = intent.getStringExtra("expectation") ?: ""
                        if (stepIdx !in steps.indices || expectation.isBlank()) {
                            Log.w(TAG, "bad step=$stepIdx or expectation='$expectation'"); return@launch
                        }
                        val updated = steps.toMutableList()
                        updated[stepIdx] = updated[stepIdx].copy(
                            assertion = TestAssertion(
                                type = "screenshot_judge",
                                params = mapOf("expectation" to expectation)
                            )
                        )
                        testRepository.updateCase(case.id, steps = updated)
                        Log.i(TAG, "assertion set on step $stepIdx of '${case.name}': $expectation")
                    }
                    "run" -> {
                        // Run via a foreground service — replay takes tens of seconds (screenshots
                        // + LLM judging) and would ANR-kill the process if run inside the receiver's
                        // ~10s goAsync window. The receiver just kicks the service off.
                        Log.i(TAG, "starting TestReplayService for '${case.name}' (${case.id})")
                        TestReplayService.start(context, case.id)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "TEST_CMD failed", e)
            } finally {
                pending.finish()
            }
        }
    }
}
