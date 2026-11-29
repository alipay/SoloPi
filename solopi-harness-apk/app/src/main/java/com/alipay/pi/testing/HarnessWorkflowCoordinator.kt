package com.alipay.pi.testing

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.db.TestCaseSummary
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.workflow.SoloPiWorkflowResult
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Android-local Harness queries; unsupported source operations are never advertised as available. */
@Singleton
class HarnessWorkflowCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val tests: TestRepository,
    private val settings: SoloPiSettingsRepository,
    private val adb: AdbManager,
    private val gate: TestOperationGate,
    private val adbConnect: HarnessAdbConnectCoordinator
) {
    private data class DeleteReceipt(val caseName: String, val caseId: String?, val result: SoloPiWorkflowResult)
    private data class ImportReceipt(val path: String, val replace: Boolean, val result: SoloPiWorkflowResult)
    private fun copyReceipt(result: SoloPiWorkflowResult) = result.copy(data = result.data.deepCopy())
    private val deleteMutex = Mutex()
    private val deleteReceipts = LinkedHashMap<String, DeleteReceipt>(64, 0.75f, true)
    private val importMutex = Mutex()
    private val importReceipts = LinkedHashMap<String, ImportReceipt>(64, 0.75f, true)

    suspend fun execute(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult =
        withContext(Dispatchers.IO) {
            val type = params["type"].orEmpty()
            when (type) {
                "capabilities" -> capabilities()
                "health" -> health()
                "info" -> info()
                "cases" -> cases(params)
                "case" -> case(params)
                "apps" -> apps(params)
                "status", "result" -> success(replayStatus())
                "cancel" -> cancel(params, protectedCaller)
                "case-delete" -> deleteCase(params, protectedCaller)
                "case-delete-status" -> deleteStatus(params)
                "case-import" -> importCase(params, protectedCaller)
                "case-import-status" -> importStatus(params)
                "adb-connect" -> adbConnect(params, protectedCaller)
                "adb-connect-status" -> adbConnectStatus(params)
                "" -> error("missing_type", "Parameter 'type' is required")
                else -> error("unsupported_type", "Unsupported Harness type")
            }
        }

    private fun capabilities() = success(JsonObject().apply {
        addProperty("protocolVersion", "2.0")
        addProperty("packageName", context.packageName)
        add("queries", strings("capabilities", "health", "info", "apps", "cases", "case", "status", "result", "case-delete-status", "case-import-status", "adb-connect-status"))
        add("commands", strings("replay", "cancel", "config", "record", "stress", "screen-record", "video-analysis", "history", "scan", "case-delete", "case-import", "adb-connect"))
        add("performanceQueries", strings("listItems", "status", "current"))
        add("performanceCommands", strings("start", "stop"))
        add("performanceDisplayQueries", strings("status"))
        add("performanceDisplayCommands", strings("start", "stop"))
        add("screenRecordQueries", strings("status"))
        add("screenRecordCommands", strings("start", "stop"))
        add("scanQueries", strings("status"))
        add("scanCommands", strings("start", "cancel"))
        add("videoAnalysisQueries", strings("status"))
        add("videoAnalysisCommands", strings("start"))
        add("historyQueries", strings("listReplay", "getReplay", "listPerformance", "getPerformance", "mutationStatus"))
        add("historyProtectedQueries", strings("getReplayScreenshot", "exportPerformance"))
        add("historyCommands", strings("deleteReplay", "deletePerformance"))
        addProperty("agentProtocolVersion", "1.0")
        add("agentQueries", strings("capabilities", "start-status", "status", "observe", "receipt", "timeline", "virtual-preview", "notification-status"))
        add("agentCommands", strings("start", "act", "pause", "resume", "end", "cancel", "cleanup"))
        addProperty("agentPartial", true)
        add("transports", strings("adb-scheme"))
        addProperty("partial", true)
        addProperty("storage", "android-room")
        addProperty("sourceOperationLogCompatible", false)
    })

    private fun adbConnect(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult {
        if (!protectedCaller) return error("adb_required", "ADB connection requires the protected ADB transport")
        val requestId = params["requestId"] ?: return error("missing_request_id", "Parameter 'requestId' is required")
        if (!REQUEST_ID.matches(requestId)) return error("invalid_request_id", "Invalid requestId")
        return adbReceipt(adbConnect.start(requestId))
    }

    private fun adbConnectStatus(params: Map<String, String>): SoloPiWorkflowResult {
        val requestId = params["requestId"] ?: return error("missing_request_id", "Parameter 'requestId' is required")
        if (!REQUEST_ID.matches(requestId)) return error("invalid_request_id", "Invalid requestId")
        return adbConnect.status(requestId)?.let(::adbReceipt)
            ?: error("adb_connect_receipt_not_found", "No matching ADB connection receipt is available")
    }

    private fun adbReceipt(receipt: HarnessAdbReceipt): SoloPiWorkflowResult {
        val data = JsonObject().apply {
            addProperty("requestId", receipt.requestId)
            addProperty("state", receipt.state)
            addProperty("connected", receipt.connected)
            addProperty("local", receipt.local)
            addProperty("terminal", receipt.state != "connecting")
            addProperty("userActionRequired", receipt.userActionRequired)
            if (receipt.userActionRequired) addProperty("requiredUserAction", "Check the configured ADB address and approve device authorization")
            addProperty("startedAt", receipt.startedAt)
            addProperty("finishedAt", receipt.finishedAt)
            addProperty("cleanupPending", receipt.cleanupPending)
            addProperty("connectionMayFinishLater", receipt.connectionMayFinishLater)
        }
        return SoloPiWorkflowResult(receipt.state != "failed", "harness", receipt.state,
            if (receipt.state == "failed") "ADB connection request failed" else "ADB connection request status",
            receipt.errorCode, data)
    }

    private fun replayStatus(snapshot: HarnessReplaySnapshot? = gate.harnessReplaySnapshot()): JsonObject {
        return JsonObject().apply {
            addProperty("state", snapshot?.state ?: "idle")
            addProperty("active", snapshot?.state in setOf("running", "cancel_requested"))
            addProperty("terminal", snapshot?.state in setOf("passed", "failed", "cancelled"))
            addProperty("runId", snapshot?.identity?.runId)
            addProperty("requestId", snapshot?.identity?.requestId)
            addProperty("caseName", snapshot?.identity?.caseName)
            addProperty("startedAt", snapshot?.startedAt)
            addProperty("finishedAt", snapshot?.finishedAt)
            snapshot?.let {
                addProperty("durationMs", ((it.finishedAt ?: System.currentTimeMillis()) - it.startedAt).coerceAtLeast(0))
            }
            if (snapshot?.state == "failed") addProperty("error", "Replay failed or its result could not be read")
            add("results", JsonArray().apply {
                snapshot?.outcome?.takeIf { it.status != null }?.let { outcome ->
                    add(JsonObject().apply {
                        addProperty("caseName", snapshot.identity.caseName)
                        addProperty("status", snapshot.state)
                        addProperty("totalIterations", outcome.totalIterations)
                        addProperty("passedIterations", outcome.passedIterations)
                        addProperty("failedIterations", outcome.failedIterations)
                    })
                }
            })
        }
    }

    private fun cancel(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult {
        if (!protectedCaller) return error("adb_required", "Cancel requires the protected ADB transport")
        val runId = params["runId"]?.takeIf { it.isNotBlank() && it.length <= 128 }
            ?: return error("missing_run_id", "Parameter 'runId' is required")
        val decision = gate.cancelHarnessExecution(runId)
        return when (decision.result) {
            HarnessCancelResult.ACCEPTED -> success(JsonObject().apply {
                addProperty("accepted", true)
                add("run", replayStatus(decision.snapshot))
            })
            HarnessCancelResult.RUN_ID_MISMATCH -> error("run_id_mismatch", "Harness runId does not match the latest run")
            HarnessCancelResult.NO_ACTIVE_RUN -> error("no_active_run", "There is no cancellable Harness run")
        }
    }

    private suspend fun deleteCase(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult {
        if (!protectedCaller) return error("adb_required", "Case deletion requires the protected ADB transport")
        val requestId = params["requestId"]?.takeIf(REQUEST_ID::matches)
            ?: return error("invalid_request_id", "A valid requestId is required")
        val name = params["caseName"]?.takeIf { it.isNotBlank() && it.length <= 200 }
            ?: return error("missing_case_name", "A caseName of at most 200 characters is required")
        if (params["confirmCaseName"] != name) return error("confirmation_mismatch", "confirmCaseName must exactly match caseName")
        val id = params["caseId"]
        if (id != null && (id.isBlank() || id.length > 128)) return error("invalid_case_id", "Invalid caseId")
        return deleteMutex.withLock {
            deleteReceipts[requestId]?.let { receipt ->
                return@withLock if (receipt.caseName == name && receipt.caseId == id) copyReceipt(receipt.result)
                else error("request_id_conflict", "requestId was already used for a different deletion")
            }
            if (!gate.tryStartHistoryDeletion()) return@withLock error("case_active", "A replay or deletion is active")
            try {
                withContext(NonCancellable) {
                    val matches = if (id == null) tests.findCasesByName(name)
                    else listOfNotNull(tests.getCase(id)?.takeIf { it.name == name })
                    val result = when {
                        matches.isEmpty() -> error("case_not_found", "Case was not found")
                        matches.size > 1 -> error("ambiguous_case", "Multiple cases match; provide caseId")
                        !tests.deleteCaseIfUnchanged(matches.single(), requireUniqueName = id == null) ->
                            error("case_changed", "Case changed or became ambiguous before deletion")
                        else -> {
                            val data = JsonObject().apply {
                                addProperty("requestId", requestId)
                                addProperty("caseId", matches.single().id)
                                addProperty("caseName", name)
                                addProperty("deleted", true)
                                addProperty("historyRetained", true)
                            }
                            success(data)
                        }
                    }
                    result.data.addProperty("requestId", requestId)
                    deleteReceipts[requestId] = DeleteReceipt(name, id, copyReceipt(result))
                    if (deleteReceipts.size > 64) deleteReceipts.remove(deleteReceipts.entries.first().key)
                    result
                }
            } finally { gate.finishHistoryDeletion() }
        }
    }

    private suspend fun deleteStatus(params: Map<String, String>): SoloPiWorkflowResult {
        val requestId = params["requestId"]?.takeIf(REQUEST_ID::matches)
            ?: return error("invalid_request_id", "A valid requestId is required")
        return deleteMutex.withLock {
            deleteReceipts[requestId]?.let { copyReceipt(it.result) }
                ?: error("case_delete_receipt_not_found", "No matching case delete receipt is available")
        }
    }

    private suspend fun importCase(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult {
        if (!protectedCaller) return error("adb_required", "Case import requires the protected ADB transport")
        val requestId = params["requestId"]?.takeIf(REQUEST_ID::matches)
            ?: return error("invalid_request_id", "A valid requestId is required")
        val path = params["path"]?.takeIf { it.isNotBlank() && it.length <= 4096 }
            ?: return error("missing_path", "A managed import path is required")
        val replace = when (params["replace"]?.lowercase()) {
            null, "false" -> false
            "true" -> true
            else -> return error("invalid_replace", "replace must be true or false")
        }
        return importMutex.withLock {
            importReceipts[requestId]?.let { receipt ->
                return@withLock if (receipt.path == path && receipt.replace == replace) copyReceipt(receipt.result)
                else error("request_id_conflict", "requestId was already used for a different import")
            }
            if (!gate.tryStartHistoryDeletion()) return@withLock error("case_active", "A replay or maintenance operation is active")
            try {
                withContext(NonCancellable) {
                    val read = ManagedHarnessImportReader.read(context.getExternalFilesDir("harness-import"), path)
                    val imported = if (read.error == null) tests.importHarnessCase(requireNotNull(read.content), replace) else null
                    val result = if (read.error != null) error(read.error, "Unable to read the managed case import")
                    else if (imported?.error != null) error(imported.error, "Case import could not be validated or committed")
                    else {
                        val successfulImport = requireNotNull(imported)
                        val case = requireNotNull(successfulImport.case)
                        val data = JsonObject().apply {
                            addProperty("requestId", requestId)
                            addProperty("imported", true)
                            addProperty("caseName", case.name)
                            addProperty("caseId", case.id)
                            addProperty("replaced", successfulImport.replaced)
                            addProperty("stepCount", JsonParser.parseString(case.stepsJson).asJsonArray.size())
                            addProperty("format", successfulImport.format)
                            addProperty("sourceRetained", true)
                        }
                        success(data)
                    }
                    result.data.addProperty("requestId", requestId)
                    importReceipts[requestId] = ImportReceipt(path, replace, copyReceipt(result))
                    if (importReceipts.size > 64) importReceipts.remove(importReceipts.entries.first().key)
                    result
                }
            } finally { gate.finishHistoryDeletion() }
        }
    }

    private suspend fun importStatus(params: Map<String, String>): SoloPiWorkflowResult {
        val requestId = params["requestId"]?.takeIf(REQUEST_ID::matches)
            ?: return error("invalid_request_id", "A valid requestId is required")
        return importMutex.withLock {
            importReceipts[requestId]?.let { copyReceipt(it.result) }
                ?: error("import_receipt_not_found", "No matching case import receipt is available")
        }
    }

    private fun health(): SoloPiWorkflowResult {
        val accessibility = AccessibilityCoreService.isRunning()
        val localAdb = adb.isLocalConnected
        val overlay = Settings.canDrawOverlays(context)
        val power = context.getSystemService(PowerManager::class.java)
        val ignoringBattery = power?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        return success(JsonObject().apply {
            addProperty("protocolVersion", "2.0")
            addProperty("appInitialized", true)
            add("permissions", JsonObject().apply {
                addProperty("adb", localAdb)
                addProperty("accessibility", accessibility)
                addProperty("float", overlay)
                addProperty("powerSave", ignoringBattery)
            })
            addProperty("ready", false)
            addProperty("readyReason", "Source auto-start and background permission state are not available")
            add("executionProfiles", JsonObject().apply {
                add("host", JsonObject().apply {
                    addProperty("replayMode", "headless")
                    add("requiredPermissions", strings("adb", "accessibility"))
                    add("advisoryPermissions", strings("powerSave"))
                    addProperty("ready", localAdb && accessibility)
                })
            })
            add("run", replayStatus())
        })
    }

    @Suppress("DEPRECATION")
    private fun info() = success(JsonObject().apply {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        addProperty("protocolVersion", "2.0")
        addProperty("packageName", context.packageName)
        addProperty("versionName", info.versionName)
        addProperty("versionCode", if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong())
        add("device", JsonObject().apply {
            addProperty("manufacturer", Build.MANUFACTURER)
            addProperty("brand", Build.BRAND)
            addProperty("model", Build.MODEL)
            addProperty("product", Build.PRODUCT)
            addProperty("androidVersion", Build.VERSION.RELEASE)
            addProperty("sdk", Build.VERSION.SDK_INT)
            add("supportedAbis", strings(*Build.SUPPORTED_ABIS))
        })
    })

    private suspend fun cases(params: Map<String, String>): SoloPiWorkflowResult {
        val limit = limit(params) ?: return error("invalid_limit", "limit must be between 1 and 500")
        val cases = tests.getCasesLimited(limit)
        val total = tests.countCases()
        return success(JsonObject().apply {
            addProperty("count", total)
            addProperty("returned", cases.size)
            addProperty("truncated", total > cases.size)
            add("cases", JsonArray().apply { cases.forEach { add(summary(it)) } })
        })
    }

    private suspend fun case(params: Map<String, String>): SoloPiWorkflowResult {
        val name = params["caseName"]?.takeIf { it.isNotBlank() && it.length <= 200 }
            ?: return error("missing_case_name", "A caseName of at most 200 characters is required")
        val id = params["caseId"]
        if (id != null && (id.isBlank() || id.length > 128)) return error("invalid_case_id", "Invalid caseId")
        val matches = if (id == null) tests.findCasesByName(name) else listOfNotNull(tests.getCase(id)?.takeIf { it.name == name })
        if (matches.isEmpty()) return error("case_not_found", "Case was not found")
        if (matches.size > 1) return error("ambiguous_case", "Multiple cases match; provide caseId")
        val selected = matches.single()
        if (selected.stepsJson.toByteArray(Charsets.UTF_8).size > MAX_DETAIL_BYTES) {
            return error("case_too_large", "Case steps exceed the response limit")
        }
        val steps = runCatching { JsonParser.parseString(selected.stepsJson) }.getOrNull()
        if (steps == null || !steps.isJsonArray) return error("invalid_stored_case", "Stored case steps cannot be loaded")
        // Code security: never expose a retained source log after the executable case changes.
        val sourceLog = selected.legacyOperationLog?.takeIf {
            selected.legacySnapshotFingerprint == ReplayCaseFingerprint.of(selected)
        }
        val sourceMetadata = if (sourceLog != null) selected.legacySourceMetadataJson?.let(LegacySourceMetadata::parseStored) else null
        val detailBytes = selected.stepsJson.toByteArray(Charsets.UTF_8).size.toLong() +
            (sourceLog?.let { com.google.gson.JsonPrimitive(it).toString().toByteArray(Charsets.UTF_8).size } ?: 0) +
            (sourceMetadata?.toString()?.toByteArray(Charsets.UTF_8)?.size ?: 0)
        if (detailBytes > MAX_DETAIL_BYTES) {
            return error("case_too_large", "Case details exceed the response limit")
        }
        return success(JsonObject().apply {
            add("case", summary(selected).apply {
                addProperty("caseName", selected.name)
                addProperty("caseDesc", selected.intent)
                addProperty("gmtCreate", selected.createdAt)
                addProperty("gmtModify", selected.updatedAt)
                addProperty("caseFingerprint", ReplayCaseFingerprint.of(selected))
                add("steps", steps)
                if (sourceLog != null) addProperty("operationLog", sourceLog)
                sourceMetadata?.entrySet()?.forEach { (key, value) -> add(key, value.deepCopy()) }
                addProperty("operationLogFormat", if (sourceLog != null) "solopi-operation-log" else "solopi-ai-test-steps")
                addProperty("sourceOperationLogCompatible", sourceLog != null)
                addProperty("sourceMetadataCompatible", sourceMetadata != null)
            })
        })
    }

    @Suppress("DEPRECATION")
    private suspend fun apps(params: Map<String, String>): SoloPiWorkflowResult {
        val limit = limit(params) ?: return error("invalid_limit", "limit must be between 1 and 500")
        val includeSystem = settings.settingsFlow.first().displaySystemApp
        val pm = context.packageManager
        val apps = pm.getInstalledApplications(0).asSequence()
            .filter { includeSystem || it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .sortedBy { it.packageName }.toList()
        return success(JsonObject().apply {
            addProperty("count", apps.size)
            addProperty("returned", minOf(limit, apps.size))
            addProperty("truncated", apps.size > limit)
            addProperty("includesSystemApps", includeSystem)
            add("apps", JsonArray().apply {
                apps.take(limit).forEach { app ->
                    add(JsonObject().apply {
                        addProperty("packageName", app.packageName)
                        addProperty("label", runCatching { app.loadLabel(pm).toString() }.getOrDefault(app.packageName))
                        addProperty("system", app.flags and ApplicationInfo.FLAG_SYSTEM != 0)
                        runCatching { pm.getPackageInfo(app.packageName, 0) }.getOrNull()?.let { info ->
                            addProperty("versionName", info.versionName)
                            addProperty("versionCode", if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong())
                        }
                    })
                }
            })
        })
    }

    private fun summary(item: TestCaseEntity) = summary(TestCaseSummary(
        item.id, item.name, item.intent, item.targetPackage, item.source, item.createdAt, item.updatedAt
    ))

    private fun summary(item: TestCaseSummary) = JsonObject().apply {
        addProperty("id", item.id)
        addProperty("name", item.name)
        addProperty("description", item.intent)
        addProperty("targetAppPackage", item.targetPackage)
        addProperty("storageSource", item.source)
        addProperty("createdAt", item.createdAt)
        addProperty("modifiedAt", item.updatedAt)
    }

    private fun limit(params: Map<String, String>): Int? = params["limit"]?.toIntOrNull()?.takeIf { it in 1..500 }
        ?: if (params.containsKey("limit")) null else 100
    private fun strings(vararg values: String) = JsonArray().apply { values.forEach { add(it) } }
    private fun success(data: JsonObject) = SoloPiWorkflowResult(true, "harness", "completed", "Harness query completed", data = data)
    private fun error(code: String, message: String) = SoloPiWorkflowResult(false, "harness", "error", message, code)

    companion object {
        private const val MAX_DETAIL_BYTES = 128 * 1024
        private val REQUEST_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    }
}
