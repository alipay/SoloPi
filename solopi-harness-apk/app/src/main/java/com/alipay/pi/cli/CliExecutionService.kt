package com.alipay.pi.cli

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
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.SoloPiWorkflowSkill
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/**
 * Foreground service that executes long-running CLI tool calls on behalf of [CliReceiver].
 * Mirrors the pattern used by [com.alipay.pi.testing.TestReplayService]: the receiver
 * kicks off this service for tools that may exceed the goAsync() ~10s window, and the
 * caller polls for results via `op=cli_status`.
 *
 * The service starts a foreground notification (prevents ANR), runs the tool via
 * [SkillRegistry.executeTool], and writes the result to [CliResultStore] when done.
 */
@AndroidEntryPoint
class CliExecutionService : Service() {

    companion object {
        private const val TAG = "CliExecutionService"
        private const val CHANNEL_ID = "cli_execution_channel"
        private const val NOTIFICATION_ID = 3001

        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_TOOL_NAME = "tool_name"
        const val EXTRA_ARGUMENTS = "arguments"
        const val EXTRA_OPERATION = "operation"
        const val EXTRA_RUN_ID = "run_id"
        const val EXTRA_CASES_JSON = "cases_json"
        const val EXTRA_RUN_IDS = "run_ids"
        const val EXTRA_REQUEST_IDS = "request_ids"
        const val EXTRA_OLDER_THAN_MS = "older_than_ms"

        private const val OP_TOOL_CALL = "tool_call"
        private const val OP_EXPORT_RUN = "export_run"
        private const val OP_IMPORT_CASES = "import_cases"
        private const val OP_STAGE_HARNESS_IMPORT = "stage_harness_import"
        private const val OP_CLEANUP_EXPORTS = "cleanup_exports"

        fun startToolExecution(context: Context, requestId: String, toolName: String, argumentsJson: String) {
            val intent = Intent(context, CliExecutionService::class.java)
                .putExtra(EXTRA_REQUEST_ID, requestId)
                .putExtra(EXTRA_TOOL_NAME, toolName)
                .putExtra(EXTRA_ARGUMENTS, argumentsJson)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startEvidenceExport(context: Context, requestId: String, runId: String) {
            val intent = Intent(context, CliExecutionService::class.java)
                .putExtra(EXTRA_REQUEST_ID, requestId)
                .putExtra(EXTRA_OPERATION, OP_EXPORT_RUN)
                .putExtra(EXTRA_RUN_ID, runId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startCaseImport(context: Context, requestId: String, casesJson: String) {
            startOperation(Intent(context, CliExecutionService::class.java).apply {
                putExtra(EXTRA_REQUEST_ID, requestId)
                putExtra(EXTRA_OPERATION, OP_IMPORT_CASES)
                putExtra(EXTRA_CASES_JSON, casesJson)
            }, context)
        }

        fun startHarnessImportStaging(context: Context, requestId: String, argumentsJson: String) {
            startOperation(Intent(context, CliExecutionService::class.java).apply {
                putExtra(EXTRA_REQUEST_ID, requestId)
                putExtra(EXTRA_OPERATION, OP_STAGE_HARNESS_IMPORT)
                putExtra(EXTRA_ARGUMENTS, argumentsJson)
            }, context)
        }

        fun startExportCleanup(
            context: Context,
            requestId: String,
            runIds: List<String>,
            requestIds: List<String>,
            olderThanMs: Long
        ) {
            startOperation(Intent(context, CliExecutionService::class.java).apply {
                putExtra(EXTRA_REQUEST_ID, requestId)
                putExtra(EXTRA_OPERATION, OP_CLEANUP_EXPORTS)
                putStringArrayListExtra(EXTRA_RUN_IDS, ArrayList(runIds))
                putStringArrayListExtra(EXTRA_REQUEST_IDS, ArrayList(requestIds))
                putExtra(EXTRA_OLDER_THAN_MS, olderThanMs)
            }, context)
        }

        private fun startOperation(intent: Intent, context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    @Inject lateinit var skillRegistry: SkillRegistry
    @Inject lateinit var cliResultStore: CliResultStore
    @Inject lateinit var evidenceExporter: HarnessEvidenceExporter
    @Inject lateinit var artifactStore: HarnessArtifactStore
    @Inject lateinit var testRepository: TestRepository
    @Inject lateinit var importStager: HarnessImportStager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val lifecycleLock = Any()
    private var latestStartId = 0
    private var pendingStarts = 0

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(lifecycleLock) { latestStartId = startId; pendingStarts++ }
        val requestId = intent?.getStringExtra(EXTRA_REQUEST_ID)
        val operation = intent?.getStringExtra(EXTRA_OPERATION) ?: OP_TOOL_CALL
        val toolName = intent?.getStringExtra(EXTRA_TOOL_NAME)
        val argumentsJson = intent?.getStringExtra(EXTRA_ARGUMENTS)
        val runId = intent?.getStringExtra(EXTRA_RUN_ID)
        val casesJson = intent?.getStringExtra(EXTRA_CASES_JSON)
        val runIds = intent?.getStringArrayListExtra(EXTRA_RUN_IDS).orEmpty()
        val requestIds = intent?.getStringArrayListExtra(EXTRA_REQUEST_IDS).orEmpty()
        val olderThanMs = intent?.getLongExtra(EXTRA_OLDER_THAN_MS, 3_600_000L) ?: 3_600_000L

        if (requestId == null || (operation == OP_TOOL_CALL && toolName == null) ||
            (operation == OP_EXPORT_RUN && runId == null) ||
            (operation == OP_IMPORT_CASES && casesJson == null) ||
            (operation == OP_STAGE_HARNESS_IMPORT && argumentsJson == null) ||
            operation !in setOf(OP_TOOL_CALL, OP_EXPORT_RUN, OP_IMPORT_CASES, OP_CLEANUP_EXPORTS, OP_STAGE_HARNESS_IMPORT)
        ) {
            Log.w(TAG, "Missing arguments for operation, stopping")
            requestId?.let { cliResultStore.fail(it, "Missing arguments for operation=$operation") }
            synchronized(lifecycleLock) {
                pendingStarts--
                if (pendingStarts == 0 && activeJobs.isEmpty()) stopSelfResult(latestStartId)
            }
            return START_NOT_STICKY
        }

        val operationName = if (operation == OP_TOOL_CALL) toolName.orEmpty() else operation
        val notification = buildNotification("Executing: $operationName")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        Log.i(TAG, "Executing CLI operation")

        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                when (operation) {
                    OP_EXPORT_RUN -> executeEvidenceExport(requestId, requireNotNull(runId))
                    OP_IMPORT_CASES -> executeCaseImport(requestId, requireNotNull(casesJson))
                    OP_STAGE_HARNESS_IMPORT -> executeHarnessImportStaging(requestId, requireNotNull(argumentsJson))
                    OP_CLEANUP_EXPORTS -> executeExportCleanup(
                        requestId,
                        runIds,
                        requestIds,
                        olderThanMs
                    )
                    else -> executeTool(requestId, requireNotNull(toolName), argumentsJson)
                }
            } catch (e: Exception) {
                cliResultStore.fail(requestId, e.message ?: "Unknown error")
                // Code security: exception messages can contain tool arguments or screen data.
                Log.e(TAG, "CLI operation failed")
            } finally {
                synchronized(lifecycleLock) {
                    activeJobs.remove(requestId)
                    if (pendingStarts == 0 && activeJobs.isEmpty()) stopSelfResult(latestStartId)
                }
            }
        }
        synchronized(lifecycleLock) { activeJobs[requestId] = job; pendingStarts-- }
        job.start()

        return START_NOT_STICKY
    }

    private suspend fun executeTool(requestId: String, toolName: String, argumentsJson: String?) {
        val arguments = try {
            JsonParser.parseString(argumentsJson ?: "{}").asJsonObject
        } catch (_: Exception) {
            JsonObject()
        }
        // Code security: only this private service, reached through the DUMP-protected receiver,
        // grants protected Scheme transport; ordinary Skill and scanner calls remain unprivileged.
        val call = ToolCall(requestId, toolName, arguments)
        val result = if (toolName == SoloPiWorkflowSkill.TOOL_NAME) skillRegistry.executeProtectedScheme(call)
            else skillRegistry.executeTool(call)
        if (CliProtocol.isToolFailure(result)) {
            cliResultStore.fail(
                requestId,
                artifactStore.errorSummary(result.content),
                artifactStore.sanitizeError(requestId, result.content).toString()
            )
            Log.w(TAG, "CLI tool failed")
        } else {
            cliResultStore.complete(
                requestId,
                artifactStore.externalize(toolName, requestId, result.content).toString()
            )
            Log.i(TAG, "CLI tool completed")
        }
    }

    private suspend fun executeEvidenceExport(requestId: String, runId: String) {
        val exported = evidenceExporter.exportRun(runId)
            ?: throw IllegalArgumentException("Run not found: $runId")
        val result = JsonObject().apply {
            addProperty("run_id", exported.runId)
            addProperty("run_status", exported.status)
            addProperty("relative_path", exported.relativePath)
            addProperty("byte_size", exported.byteSize)
            addProperty("sha256", exported.sha256)
            addProperty("report_count", exported.reportCount)
            add("failed_cases", com.google.gson.JsonArray().apply {
                exported.failedCases.forEach { add(it) }
            })
        }
        cliResultStore.complete(requestId, result.toString())
        Log.i(TAG, "Evidence export completed for run=$runId")
    }

    private suspend fun executeCaseImport(requestId: String, casesJson: String) {
        val ids = testRepository.importCases(casesJson)
        if (ids.isEmpty()) throw IllegalArgumentException("No valid test cases were imported")
        cliResultStore.complete(requestId, JsonObject().apply {
            addProperty("count", ids.size)
            add("case_ids", com.google.gson.JsonArray().apply { ids.forEach { add(it) } })
        }.toString())
        Log.i(TAG, "Imported ${ids.size} cases")
    }

    private fun executeHarnessImportStaging(requestId: String, argumentsJson: String) {
        try {
            val arguments = JsonParser.parseString(argumentsJson).asJsonObject
            val result = importStager.execute(arguments)
            cliResultStore.complete(requestId, result.toString())
        } catch (error: HarnessImportStager.StageError) {
            cliResultStore.fail(requestId, error.message ?: "Import staging failed", JsonObject().apply {
                addProperty("errorCode", error.code)
            }.toString())
        }
    }

    private fun executeExportCleanup(
        requestId: String,
        runIds: List<String>,
        requestIds: List<String>,
        olderThanMs: Long
    ) {
        val cleaned = artifactStore.cleanup(runIds, requestIds, olderThanMs)
        cliResultStore.complete(requestId, JsonObject().apply {
            addProperty("removed_files", cleaned.removedFiles)
            addProperty("retained_files", cleaned.retainedFiles)
        }.toString())
        Log.i(TAG, "Cleaned ${cleaned.removedFiles} Harness exports")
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
                "CLI 执行",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SoloPi-AI CLI")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}
