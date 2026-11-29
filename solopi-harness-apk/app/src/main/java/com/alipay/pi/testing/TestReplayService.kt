package com.alipay.pi.testing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.alipay.pi.data.repository.TestRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Foreground service that runs a test case replay. Exists because [com.alipay.pi.service.accessibility.TestCommandReceiver]
 * cannot run long replays directly — BroadcastReceiver.goAsync() has a ~10s ceiling, after which
 * the system ANR-kills the process (with screenshot capture + LLM visual judging, a 5-step
 * replay easily takes tens of seconds). The receiver therefore just starts this service;
 * the service holds a foreground notification (no ANR timer) and runs the replay on
 * [Dispatchers.IO], logging progress under TAG [TAG] for ADB observation.
 */
@AndroidEntryPoint
class TestReplayService : Service() {

    companion object {
        private const val TAG = "TestReplayService"
        private const val CHANNEL_ID = "test_replay_channel"
        private const val NOTIFICATION_ID = 2002
        const val EXTRA_CASE_ID = "case_id"
        const val EXTRA_CASE_KEY = "case_key" // id-prefix or name substring for fuzzy lookup
        // Run-plan (压测 / 多用例合并报告) extras. case_keys is a |-separated list of id-prefixes /
        // name substrings resolved at runtime. iterations defaults to 1.
        const val EXTRA_RUN_PLAN = "run_plan"
        const val EXTRA_CASE_KEYS = "case_keys"
        const val EXTRA_ITERATIONS = "iterations"
        // A2A Dispatcher orchestration extra: a natural-language goal run through the multi-agent
        // topology (plan → executor → perf → assertor → corrector → summary). Stored under
        // EXTRA_DISPATCH_GOAL.
        const val EXTRA_DISPATCH = "dispatch"
        const val EXTRA_DISPATCH_GOAL = "dispatch_goal"
        const val EXTRA_DISPATCH_CASE_KEYS = "dispatch_case_keys" // comma-separated candidate case keys (id-prefix/name substring). Empty = all cases.
        // A2A Dispatcher orchestration with auto-save: generate steps from natural language,
        // auto-save as permanent test case, then execute via 5-Agent pipeline.
        const val EXTRA_DISPATCH_WITH_SAVE = "dispatch_with_save"

        fun start(context: Context, caseId: String) {
            val intent = Intent(context, TestReplayService::class.java).putExtra(EXTRA_CASE_ID, caseId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Start a stress-test / merged-report run (压测 / 多用例合并报告) in the foreground service. */
        fun startRunPlan(context: Context, caseKeys: List<String>, iterations: Int) {
            val intent = Intent(context, TestReplayService::class.java)
                .putExtra(EXTRA_RUN_PLAN, true)
                .putExtra(EXTRA_CASE_KEYS, caseKeys.joinToString(","))
                .putExtra(EXTRA_ITERATIONS, iterations.coerceAtLeast(1))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Start an A2A multi-agent orchestration run in the foreground service. */
        fun startDispatch(context: Context, goal: String, candidateCaseKeys: List<String>) {
            val intent = Intent(context, TestReplayService::class.java)
                .putExtra(EXTRA_DISPATCH, true)
                .putExtra(EXTRA_DISPATCH_GOAL, goal)
                .putExtra(EXTRA_DISPATCH_CASE_KEYS, candidateCaseKeys.joinToString(","))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Start an A2A orchestration with auto-save: generate test case from natural language, save, then execute. */
        fun startDispatchWithSave(context: Context, goal: String) {
            val intent = Intent(context, TestReplayService::class.java)
                .putExtra(EXTRA_DISPATCH_WITH_SAVE, true)
                .putExtra(EXTRA_DISPATCH_GOAL, goal)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    @Inject lateinit var testRepository: TestRepository
    @Inject lateinit var executionEngine: TestExecutionEngine
    @Inject lateinit var a2aRegistry: com.alipay.pi.a2a.A2ARegistry

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification("正在回放测试用例…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (activeJob?.isActive == true) {
            Log.w(TAG, "Ignoring replay request while a service operation is active")
            return START_NOT_STICKY
        }

        val caseId = intent?.getStringExtra(EXTRA_CASE_ID)
        val caseKey = intent?.getStringExtra(EXTRA_CASE_KEY)
        val isRunPlan = intent?.getBooleanExtra(EXTRA_RUN_PLAN, false) == true
        val isDispatch = intent?.getBooleanExtra(EXTRA_DISPATCH, false) == true
        val isDispatchWithSave = intent?.getBooleanExtra(EXTRA_DISPATCH_WITH_SAVE, false) == true
        if (!isRunPlan && !isDispatch && !isDispatchWithSave && caseId == null && caseKey == null) {
            Log.w(TAG, "no case_id/case_key provided, stopping")
            stopSelf()
            return START_NOT_STICKY
        }

        activeJob = scope.launch {
            try {
                if (isDispatchWithSave) {
                    // A2A orchestration with auto-save: generate case from goal, save, then execute
                    val goal = intent?.getStringExtra(EXTRA_DISPATCH_GOAL) ?: ""
                    Log.i(TAG, "dispatch_with_save: goal='$goal'")
                    runA2ADispatchWithSave(goal)
                } else if (isDispatch) {
                    val goal = intent?.getStringExtra(EXTRA_DISPATCH_GOAL) ?: ""
                    val candKeys = intent?.getStringExtra(EXTRA_DISPATCH_CASE_KEYS)?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()
                    if (candKeys.isEmpty()) {
                        // No candidate cases → ephemeral execution
                        Log.i(TAG, "dispatch: no candidates, using ephemeral execution for goal='$goal'")
                        runA2ADispatchEphemeral(goal)
                    } else {
                        val all = testRepository.getAllCases()
                        val candidates = all.filter { c -> candKeys.any { k -> c.id.startsWith(k) || c.name.contains(k) } }
                        if (candidates.isEmpty()) {
                            Log.w(TAG, "dispatch: no candidate cases matched, falling back to ephemeral")
                            runA2ADispatchEphemeral(goal)
                        } else {
                            runA2ADispatch(goal, candidates)
                        }
                    }
                } else if (isRunPlan) {
                    val keys = intent?.getStringExtra(EXTRA_CASE_KEYS)?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()
                    val iterations = intent?.getIntExtra(EXTRA_ITERATIONS, 1) ?: 1
                    val ids = keys.mapNotNull { resolveCaseId(it) }
                    if (ids.isEmpty()) {
                        Log.w(TAG, "run_plan: no cases resolved from keys=$keys")
                        return@launch
                    }
                    Log.i(TAG, "run_plan starting: ${ids.size} cases × $iterations iters")
                    updateNotification("压测运行中：${ids.size} 用例 × $iterations 次")
                    val runId = executionEngine.runCases(ids, iterations, null)
                    val run = testRepository.getRun(runId)
                    Log.i(TAG, "run_plan done: runId=$runId status=${run?.status} passedIters=${run?.passedIterations}/${run?.totalIterations}")
                    updateNotification("压测完成：${run?.status} (${run?.passedIterations}/${run?.totalIterations})")
                } else {
                    val id = caseId ?: resolveCaseId(caseKey!!)
                    if (id == null) {
                        Log.w(TAG, "case not found for key=$caseKey")
                        return@launch
                    }
                    val case = testRepository.getCase(id)
                    Log.i(TAG, "replay starting: '${case?.name}' ($id), ${testRepository.getSteps(id).size} steps")
                    val reportId = executionEngine.replay(id)
                    val report = testRepository.getReport(reportId)
                    Log.i(TAG, "replay done: reportId=$reportId status=${report?.status} passed=${report?.passedSteps}/${report?.totalSteps} err=${report?.errorMsg}")
                    updateNotification("回放完成：${report?.status}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "replay failed", e)
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** A2A multi-agent orchestration: hand the goal + candidate cases to the Dispatcher. */
    private suspend fun runA2ADispatch(goal: String, candidates: List<com.alipay.pi.data.db.TestCaseEntity>) {
        updateNotification("多 Agent 编排中：$goal")
        val candArr = com.google.gson.JsonArray().apply {
            candidates.forEach { c ->
                add(com.google.gson.JsonObject().apply {
                    addProperty("id", c.id); addProperty("name", c.name); addProperty("intent", c.intent)
                })
            }
        }
        val payload = com.google.gson.JsonObject().apply {
            addProperty("goal", goal)
            add("candidates", candArr)
        }
        Log.i(TAG, "dispatch: goal='$goal' candidates=${candidates.size}")
        val result = a2aRegistry.sendTask(com.alipay.pi.a2a.A2ARole.DISPATCHER, "host", "orchestrate", payload)
        Log.i(TAG, "dispatch done: success=${result.success} content=${result.content} err=${result.error}")
        updateNotification("编排完成：${result.content.take(40)}")
    }

    /** A2A ephemeral orchestration: generate and execute steps on-the-fly from a natural-language goal. */
    private suspend fun runA2ADispatchEphemeral(goal: String) {
        updateNotification("临时执行中：$goal")
        val payload = com.google.gson.JsonObject().apply {
            addProperty("goal", goal)
        }
        Log.i(TAG, "dispatch_ephemeral: goal='$goal'")
        val result = a2aRegistry.sendTask(com.alipay.pi.a2a.A2ARole.DISPATCHER, "host", "orchestrate_ephemeral", payload)
        Log.i(TAG, "dispatch_ephemeral done: success=${result.success} content=${result.content} err=${result.error}")
        updateNotification("临时执行完成：${result.content.take(40)}")
    }

    /** A2A orchestration with auto-save: generate steps from natural language, auto-save as case, then execute. */
    private suspend fun runA2ADispatchWithSave(goal: String) {
        updateNotification("生成+执行中：$goal")
        val payload = com.google.gson.JsonObject().apply {
            addProperty("goal", goal)
        }
        Log.i(TAG, "dispatch_with_save: goal='$goal'")
        val result = a2aRegistry.sendTask(com.alipay.pi.a2a.A2ARole.DISPATCHER, "host", "orchestrate_with_save", payload)
        Log.i(TAG, "dispatch_with_save done: success=${result.success} content=${result.content} err=${result.error}")
        updateNotification("生成+执行完成：${result.content.take(40)}")
    }

    private suspend fun resolveCaseId(key: String): String? {
        // Match by id prefix first, then by name substring (same rule as TestCommandReceiver).
        testRepository.getAllCases().firstOrNull { it.id.startsWith(key) }?.let { return it.id }
        return testRepository.getAllCases().firstOrNull { it.name.contains(key) }?.id
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "测试回放",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SoloPi-AI 测试回放")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
