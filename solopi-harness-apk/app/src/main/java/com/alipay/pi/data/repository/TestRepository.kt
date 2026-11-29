package com.alipay.pi.data.repository

import android.util.Log
import com.alipay.pi.data.db.TestCaseDao
import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.db.TestCaseSummary
import com.alipay.pi.data.db.TestReportDao
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.db.TestRunDao
import com.alipay.pi.data.db.TestRunEntity
import com.alipay.pi.data.model.AggregatePerf
import com.alipay.pi.data.model.LogcatAnalysis
import com.alipay.pi.data.model.LogcatTagSummary
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.PostProcessStatus
import com.alipay.pi.data.model.TestCaseSource
import com.alipay.pi.data.model.TestCaseParameterConfig
import com.alipay.pi.data.model.TestRun
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.model.TestStepResult
import com.alipay.pi.testing.LegacySoloPiCrypto
import com.alipay.pi.testing.ImportJsonDepth
import com.alipay.pi.testing.ReplayCaseFingerprint
import com.alipay.pi.testing.LegacySourceMetadata
import com.alipay.pi.testing.LegacyActionReplayUpgrade
import com.alipay.pi.testing.PerformanceCounterAggregation
import com.alipay.pi.testing.EvidenceQuotaExceededException
import com.alipay.pi.testing.EvidenceStorage
import com.alipay.pi.testing.SoloPiCaseConverter
import com.alipay.pi.testing.TestCaseParameterConfigs
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Repository for test cases and test reports. UI and execution layers go through here
 * rather than touching DAOs directly. Test steps and step results are serialized to JSON
 * via Gson, mirroring the [ConversationRepository] toolCallsJson convention.
 */
@Singleton
class TestRepository @Inject constructor(
    private val testCaseDao: TestCaseDao,
    private val testReportDao: TestReportDao,
    private val testRunDao: TestRunDao,
    private val gson: Gson,
    private val evidenceStorage: EvidenceStorage
) {
    companion object {
        private const val TAG = "TestRepository"
        private const val MAX_CASE_NAME_LENGTH = 200
        private const val MAX_CASE_INTENT_LENGTH = 2_000
        private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }

    /** Consistent repository-level view consumed by the external Harness evidence exporter. */
    data class RunEvidence(
        val run: TestRunEntity,
        val reports: List<TestReportEntity>
    )

    // ---------------- Test cases ----------------

    fun observeAllCases(): Flow<List<TestCaseEntity>> = testCaseDao.observeAll()
    fun observeCaseSummaries(): Flow<List<TestCaseSummary>> = testCaseDao.observeSummaries()

    suspend fun getAllCases(): List<TestCaseEntity> = testCaseDao.getAllIndividually()

    suspend fun getCasesLimited(limit: Int): List<TestCaseSummary> = testCaseDao.getLimited(limit)

    suspend fun countCases(): Int = testCaseDao.count()

    suspend fun findCasesByName(name: String): List<TestCaseEntity> = testCaseDao.findByName(name)

    suspend fun getCase(id: String): TestCaseEntity? = testCaseDao.getById(id)

    suspend fun saveCase(
        name: String,
        intent: String,
        steps: List<TestStep>,
        targetPackage: String? = null,
        parameterConfig: TestCaseParameterConfig = TestCaseParameterConfig(),
        source: String = TestCaseSource.RECORDED,
        id: String? = null
    ): String {
        val caseId = id ?: java.util.UUID.randomUUID().toString()
        val entity = caseEntity(caseId, name, intent, steps, targetPackage, parameterConfig, source)
        testCaseDao.upsert(entity)
        return caseId
    }

    /** Update steps / metadata on an existing case. */
    suspend fun updateCase(
        id: String,
        name: String? = null,
        intent: String? = null,
        steps: List<TestStep>? = null
    ) {
        val existing = testCaseDao.getById(id) ?: return
        val updated = existing.copy(
            name = name ?: existing.name,
            intent = intent ?: existing.intent,
            stepsJson = steps?.let { encodeSteps(it) } ?: existing.stepsJson,
            updatedAt = System.currentTimeMillis()
        )
        testCaseDao.upsert(updated)
    }

    suspend fun updateCaseMetadata(
        id: String,
        name: String,
        intent: String,
        targetPackage: String?
    ) {
        val existing = testCaseDao.getById(id) ?: error("Test case not found: $id")
        val normalizedName = name.trim()
        val normalizedIntent = intent.trim()
        val normalizedPackage = targetPackage?.trim()?.takeIf { it.isNotEmpty() }
        require(normalizedName.isNotEmpty()) { "用例名称不能为空" }
        require(normalizedName.length <= MAX_CASE_NAME_LENGTH) { "用例名称不能超过 $MAX_CASE_NAME_LENGTH 个字符" }
        require(normalizedIntent.length <= MAX_CASE_INTENT_LENGTH) { "测试意图不能超过 $MAX_CASE_INTENT_LENGTH 个字符" }
        require(normalizedPackage == null || PACKAGE_NAME.matches(normalizedPackage)) { "目标应用包名格式无效" }
        testCaseDao.upsert(
            existing.copy(
                name = normalizedName,
                intent = normalizedIntent,
                targetPackage = normalizedPackage,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun updateCaseParameterConfig(id: String, config: TestCaseParameterConfig) {
        val existing = testCaseDao.getById(id) ?: error("Test case not found: $id")
        val evaluated = TestCaseParameterConfigs.evaluate(config)
        require(evaluated.isSuccess) { evaluated.error ?: "参数配置无效" }
        testCaseDao.upsert(
            existing.copy(
                parameterConfigJson = gson.toJson(evaluated.config),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun getCaseParameterConfig(id: String): TestCaseParameterConfig {
        val entity = testCaseDao.getById(id) ?: error("Test case not found: $id")
        return decodeCaseParameterConfig(entity.parameterConfigJson)
    }

    fun decodeCaseParameterConfig(json: String): TestCaseParameterConfig {
        val decoded = TestCaseParameterConfigs.decode(json)
        require(decoded.isSuccess) { decoded.error ?: "参数配置无效" }
        return decoded.config
    }

    suspend fun deleteCase(id: String) {
        testCaseDao.delete(id) // Reports are historical snapshots and are retained.
    }

    suspend fun deleteCaseIfUnchanged(case: TestCaseEntity, requireUniqueName: Boolean): Boolean =
        testCaseDao.deleteIfUnchanged(case.id, case.name, case.intent, case.targetPackage,
            case.parameterConfigJson, case.stepsJson, case.legacyOperationLog, case.legacySnapshotFingerprint, case.legacySourceMetadataJson,
            case.source, case.createdAt, case.updatedAt, requireUniqueName) == 1

    suspend fun getSteps(caseId: String): List<TestStep> {
        val entity = testCaseDao.getById(caseId) ?: return emptyList()
        return decodeSteps(entity.stepsJson)
    }

    // ---------------- Import / Export ----------------

    /**
     * Portable JSON shape for a test case. Excludes id/timestamps so a case exported from one
     * device imports cleanly on another with a fresh id. Steps are kept verbatim (tool calls
     * are device-independent); assertions and retry config travel with them.
     */
    data class TestCaseExport(
        val name: String,
        val intent: String,
        val targetPackage: String?,
        val parameterConfig: TestCaseParameterConfig = TestCaseParameterConfig(),
        val source: String,
        val steps: List<TestStep>
    )

    data class ImportCasesResult(
        val caseIds: List<String> = emptyList(),
        val format: String? = null,
        val error: String? = null
    ) {
        val isSuccess: Boolean get() = error == null

        companion object {
            const val FORMAT_NATIVE = "solopi-ai"
            const val FORMAT_LEGACY = "solopi-legacy"
        }
    }

    /** Serialize a case to a portable JSON string. */
    suspend fun exportCase(caseId: String, legacyAesSeed: String = LegacySoloPiCrypto.DEFAULT_SEED): String? {
        val entity = testCaseDao.getById(caseId) ?: return null
        return exportCaseEntity(entity, legacyAesSeed)
    }

    private fun exportCaseEntity(entity: TestCaseEntity, legacyAesSeed: String, requireVerifiedSnapshot: Boolean = false): String {
        val originalSteps = decodeSteps(entity.stepsJson)
        val metadata = entity.legacySourceMetadataJson?.let(LegacySourceMetadata::parseStored)
        val log = entity.legacyOperationLog
        val candidateSteps = LegacyActionReplayUpgrade.apply(entity, originalSteps, legacyAesSeed)
        val inputMarkers = setOf("legacy_global_input", "legacy_required_input_text")
        val onlySupportedUpgrades = candidateSteps.size == originalSteps.size && candidateSteps.zip(originalSteps).all { (candidate, original) ->
            val normalized = candidate.copy(arguments = candidate.arguments.filterKeys { it !in inputMarkers || original.arguments.containsKey(it) })
            normalized == original || (original.toolName == "phone_hide_keyboard" && original.arguments.isEmpty() &&
                normalized.toolName == "phone_hide_keyboard_if_visible" && normalized.arguments == mapOf("legacy_required" to true) &&
                normalized.copy(toolName = original.toolName, arguments = original.arguments) == original)
        }
        val candidateEntity = entity.copy(stepsJson = gson.toJson(candidateSteps))
        val snapshot = if (log != null && metadata != null) JsonObject().apply {
            addProperty("operationLog", log); add("metadata", metadata)
        } else null
        val canRestoreUpgrade = candidateSteps != originalSteps && onlySupportedUpgrades && snapshot != null &&
            validateExportedLegacySnapshot(snapshot, candidateEntity, legacyAesSeed) != null
        val exportEntity = if (canRestoreUpgrade) candidateEntity else entity
        val export = TestCaseExport(
            name = entity.name,
            intent = entity.intent,
            targetPackage = entity.targetPackage,
            parameterConfig = decodeCaseParameterConfig(entity.parameterConfigJson),
            source = entity.source,
            steps = if (canRestoreUpgrade) candidateSteps else originalSteps
        )
        val document = gson.toJsonTree(export).asJsonObject
        if (log != null && metadata != null && hasValidLegacyStepIds(log) && !hasOldActionConversion(log, export.steps) &&
            entity.legacySnapshotFingerprint == ReplayCaseFingerprint.of(entity)) {
            val snapshot = JsonObject().apply {
                addProperty("operationLog", log)
                add("metadata", metadata)
            }
            if ((!requireVerifiedSnapshot && !isPlainLegacyLog(log)) || validateExportedLegacySnapshot(snapshot, exportEntity, legacyAesSeed) != null) {
                document.add("legacySource", snapshot)
            }
        }
        return document.toString()
    }

    private fun isPlainLegacyLog(log: String): Boolean = runCatching {
        if (!ImportJsonDepth.isAllowed(log)) return false
        val steps = JsonParser.parseString(log).asJsonObject.getAsJsonArray("steps") ?: return false
        steps.all { element ->
            val flag = element.asJsonObject.getAsJsonObject("operationMethod")?.get("encrypt")
            flag?.isJsonPrimitive == true && flag.asJsonPrimitive.isBoolean && !flag.asBoolean
        }
    }.getOrDefault(false)

    private fun hasValidLegacyStepIds(log: String): Boolean = runCatching {
        if (!ImportJsonDepth.isAllowed(log)) return false
        val steps = JsonParser.parseString(log).asJsonObject.getAsJsonArray("steps") ?: return false
        if (steps.size() == 0) return false
        steps.forEach { element ->
            val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return false
            val value = obj.get("stepId") ?: return@forEach
            if (value.isJsonNull) return@forEach
            if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) return false
        }
        true
    }.getOrDefault(false)

    /** Earlier converters mapped these source actions differently; do not export an unverifiable snapshot. */
    private fun hasOldActionConversion(log: String, steps: List<TestStep>): Boolean = runCatching {
        val sourceSteps = JsonParser.parseString(log).asJsonObject.getAsJsonArray("steps")
        fun hasAction(enumName: String, code: String) = sourceSteps.any { element ->
            val action = element.asJsonObject.getAsJsonObject("operationMethod")?.get("actionEnum")?.asString
            action == enumName || action?.equals(code, ignoreCase = true) == true
        }
        fun countAction(enumName: String, code: String) = sourceSteps.count { element ->
            val action = element.asJsonObject.getAsJsonObject("operationMethod")?.get("actionEnum")?.asString
            action == enumName || action?.equals(code, ignoreCase = true) == true
        }
        val sourceFields = mapOf("text" to "text", "description" to "desc", "resourceId" to "resource_id")
        val emptyFields = sourceFields.filter { (source, _) -> sourceSteps.any { element ->
            val value = element.asJsonObject.getAsJsonObject("operationNode")?.get(source)
            value?.isJsonPrimitive == true && value.asJsonPrimitive.isString && value.asString.isEmpty()
        } }.values
        fun oldLocator(value: Map<*, *>): Boolean = value["legacy_node"] == true && emptyFields.any { !value.containsKey(it) }
        (hasAction("HANDLE_ALERT", "handleAlert") && steps.any { it.toolName == "phone_handle_alert" && it.arguments["action"] == "confirm" }) ||
            (hasAction("HANDLE_PERMISSION_ALERT", "permissionAlert") && steps.any { it.toolName == "phone_handle_alert" && it.arguments["action"] == "allow" }) ||
            (hasAction("HIDE_INPUT_METHOD", "inputMethod") && steps.any { it.toolName == "phone_hide_keyboard" }) ||
            (hasAction("KEYBOARD_INPUT", "keyboardInput") && steps.any { it.toolName == "phone_input_text" && it.arguments["legacy_keyboard"] != true }) ||
            (hasAction("SCREENSHOT", "screenshot") && steps.any { it.toolName == "phone_screenshot" && !it.arguments.containsKey("legacy_screenshot_name") }) ||
            ((hasAction("GENERATE_QR_CODE", "generateQrCode") || hasAction("GENERATE_BAR_CODE", "generateBarCode")) &&
                steps.any { it.toolName == "phone_generate_barcode" && it.arguments["legacy_publish_gallery"] != true }) ||
            (hasAction("INPUT_SEARCH", "inputSearch") && steps.any { it.toolName == "phone_press_enter" && !it.arguments.containsKey("legacy_editor_text") }) ||
            (countAction("INPUT_GLOBAL", "inputGlobal") > steps.count { it.toolName == "phone_legacy_replace_text" && it.arguments["legacy_global_input"] == true }) ||
            (countAction("INPUT", "input") > steps.count { it.toolName == "phone_legacy_input_node" } +
                steps.count { it.id.endsWith("-focus") && it.arguments.containsKey("legacy_required_input_text") }) ||
            (emptyFields.isNotEmpty() && steps.any { oldLocator(it.arguments) || (it.arguments["locator"] as? Map<*, *>)?.let(::oldLocator) == true })
    }.getOrDefault(true)

    /** Format a list of cases as a JSON array export. */
    suspend fun exportCases(caseIds: List<String>, legacyAesSeed: String = LegacySoloPiCrypto.DEFAULT_SEED): String {
        val arr = caseIds.map { requireNotNull(exportCase(it, legacyAesSeed)) { "Selected case unavailable" } }
        // Each exportCase returns a JSON object string; wrap into an array.
        return "[" + arr.joinToString(",") + "]"
    }

    data class CaseExportResult(val json: String, val omittedLegacySnapshots: Int)

    suspend fun exportCasesWithDiagnostics(caseIds: List<String>, legacyAesSeed: String): CaseExportResult = withContext(Dispatchers.Default) {
        val documents = mutableListOf<String>()
        var omitted = 0
        for (id in caseIds) {
            val entity = requireNotNull(testCaseDao.getById(id)) { "Selected case unavailable" }
            val document = exportCaseEntity(entity, legacyAesSeed, requireVerifiedSnapshot = true)
            documents.add(document)
            if (entity.legacyOperationLog != null && entity.legacySnapshotFingerprint == ReplayCaseFingerprint.of(entity) &&
                !JsonParser.parseString(document).asJsonObject.has("legacySource")) omitted++
        }
        CaseExportResult("[" + documents.joinToString(",") + "]", omitted)
    }

    /** Import a single exported case JSON, returning the new caseId. */
    suspend fun importCase(json: String): String? {
        return importCases(json).singleOrNull()
    }

    /** Compatibility wrapper for existing Harness callers that only consume generated IDs. */
    suspend fun importCases(json: String): List<String> {
        return importCasesDetailed(json).caseIds
    }

    /**
     * Import native SoloPi-AI JSON or legacy SoloPi RecordCaseInfo JSON atomically. The full
     * batch is parsed, converted, and validated before Room receives its single transactional
     * insert. [legacyAesSeed] is only consulted for encrypted legacy operation parameters.
     */
    suspend fun importCasesDetailed(
        json: String,
        legacyAesSeed: String = LegacySoloPiCrypto.DEFAULT_SEED
    ): ImportCasesResult {
        val prepared = withContext(Dispatchers.Default) { prepareImportCases(json, legacyAesSeed) }
        if (prepared.error != null) return ImportCasesResult(error = prepared.error)
        testCaseDao.upsertAll(prepared.entities)
        return ImportCasesResult(caseIds = prepared.entities.map { it.id }, format = prepared.format)
    }

    data class HarnessImportResult(
        val case: TestCaseEntity? = null,
        val format: String? = null,
        val replaced: Int = 0,
        val error: String? = null
    )

    /** Prepares a single case fully before a transactional, name-checked replacement. */
    suspend fun importHarnessCase(json: String, replace: Boolean): HarnessImportResult {
        if (!ImportJsonDepth.isAllowed(json)) return HarnessImportResult(error = "invalid_case_json")
        val root = runCatching { JsonParser.parseString(json) }.getOrNull()
        if (root == null || !root.isJsonObject) return HarnessImportResult(error = "invalid_case_json")
        val objectValue = root.asJsonObject
        val nameValue = objectValue.get(if (objectValue.has("caseName")) "caseName" else "name")
        if (nameValue?.isJsonPrimitive != true || !nameValue.asJsonPrimitive.isString ||
            nameValue.asString.isBlank() || nameValue.asString.length > MAX_CASE_NAME_LENGTH) {
            return HarnessImportResult(error = "invalid_case")
        }
        val prepared = try { prepareImportCases(json, LegacySoloPiCrypto.DEFAULT_SEED) }
        catch (_: IllegalArgumentException) { return HarnessImportResult(error = "invalid_case") }
        if (prepared.error != null || prepared.entities.size != 1) return HarnessImportResult(error = "invalid_case_json")
        val case = prepared.entities.single()
        val target = case.targetPackage
        if (target == null || target.length > 255 || !PACKAGE_NAME.matches(target) || case.intent.length > MAX_CASE_INTENT_LENGTH ||
            runCatching { JsonParser.parseString(case.stepsJson).asJsonArray.size() }.getOrDefault(0) == 0) {
            return HarnessImportResult(error = "invalid_case")
        }
        val replaced = testCaseDao.insertHarnessCase(case, replace)
        if (replaced < 0) return HarnessImportResult(error = "duplicate_case")
        return HarnessImportResult(case = case, format = prepared.format, replaced = replaced)
    }

    private data class PreparedImport(val entities: List<TestCaseEntity> = emptyList(), val format: String? = null, val error: String? = null)

    private fun prepareImportCases(json: String, legacyAesSeed: String): PreparedImport {
        if (!ImportJsonDepth.isAllowed(json)) return PreparedImport(error = "JSON 嵌套过深或结构不完整")
        val root = runCatching { JsonParser.parseString(json.trim()) }.getOrElse {
            Log.w(TAG, "importCases parse failed", it)
            return PreparedImport(error = "JSON 解析失败: ${it.message}")
        }
        val objects = when {
            root.isJsonArray -> root.asJsonArray.mapIndexed { index, element ->
                if (!element.isJsonObject) {
                    return PreparedImport(error = "用例[$index] 必须是 JSON 对象")
                }
                element.asJsonObject
            }
            root.isJsonObject -> listOf(root.asJsonObject)
            else -> null
        } ?: return PreparedImport(error = "根节点必须是用例对象或用例数组")
        if (objects.isEmpty()) return PreparedImport(error = "导入文件没有用例")

        val native = objects.map(::isValidCaseDocument)
        val legacy = objects.map(SoloPiCaseConverter::looksLikeLegacyCase)
        if (native.any { it } && !native.all { it }) {
            return PreparedImport(error = "导入批次混合了不同或无效的用例格式")
        }
        if (legacy.any { it } && !legacy.all { it }) {
            return PreparedImport(error = "导入批次混合了不同或无效的用例格式")
        }

        val format: String
        val exports: List<TestCaseExport>
        if (native.all { it }) {
            format = ImportCasesResult.FORMAT_NATIVE
            val normalizedObjects = objects.map(::normalizeCaseDocument)
            exports = runCatching {
                normalizedObjects.mapIndexed { index, value ->
                    val config = TestCaseParameterConfigs.decode(value.getAsJsonObject("parameterConfig"))
                    if (!config.isSuccess) error("用例[$index] 参数配置: ${config.error}")
                    gson.fromJson(value, TestCaseExport::class.java).copy(parameterConfig = config.config)
                }
            }.getOrElse {
                return PreparedImport(error = "SoloPi-AI 用例解析失败: ${it.message}")
            }
        } else if (legacy.all { it }) {
            format = ImportCasesResult.FORMAT_LEGACY
            val conversion = SoloPiCaseConverter.convert(objects, legacyAesSeed)
            if (!conversion.isSuccess) return PreparedImport(error = conversion.error)
            exports = conversion.cases.map { converted ->
                TestCaseExport(
                    name = converted.name,
                    intent = converted.intent,
                    targetPackage = converted.targetPackage,
                    parameterConfig = converted.parameterConfig,
                    source = TestCaseSource.IMPORTED,
                    steps = converted.steps
                )
            }
        } else {
            return PreparedImport(error = "无法识别用例格式，需要 SoloPi-AI 导出或 SoloPi RecordCaseInfo JSON")
        }

        // Validate the complete batch before the first database write to prevent partial imports.
        val entities = exports.mapIndexed { index, export ->
            val id = java.util.UUID.randomUUID().toString()
            val entity = caseEntity(
                id,
                export.name.ifBlank { "导入的用例" },
                export.intent,
                export.steps,
                export.targetPackage,
                export.parameterConfig,
                TestCaseSource.IMPORTED
            )
            if (format == ImportCasesResult.FORMAT_LEGACY) {
                val source = objects[index].get("operationLog")
                val rawLog = if (source.isJsonObject) source.toString() else source.asString
                entity.copy(legacyOperationLog = rawLog, legacySnapshotFingerprint = ReplayCaseFingerprint.of(entity),
                    legacySourceMetadataJson = LegacySourceMetadata.fromImport(objects[index])?.toString())
            } else if (objects[index].has("legacySource")) {
                val snapshot = validateExportedLegacySnapshot(objects[index].get("legacySource"), entity, legacyAesSeed)
                    ?: return PreparedImport(error = "用例[$index] 原版快照无效或与用例内容不一致")
                entity.copy(legacyOperationLog = snapshot.first, legacySourceMetadataJson = snapshot.second,
                    legacySnapshotFingerprint = ReplayCaseFingerprint.of(entity))
            } else entity
        }
        return PreparedImport(entities = entities, format = format)
    }

    /** Code security: a portable snapshot is untrusted until reconversion matches its executable case. */
    private fun validateExportedLegacySnapshot(value: JsonElement?, entity: TestCaseEntity, seed: String): Pair<String, String>? = runCatching {
        val snapshot = value?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        if (snapshot.keySet() != setOf("operationLog", "metadata")) return null
        val logValue = snapshot.get("operationLog")
        if (logValue?.isJsonPrimitive != true || !logValue.asJsonPrimitive.isString) return null
        val log = logValue.asString
        val metadataValue = snapshot.get("metadata")?.takeIf { it.isJsonObject } ?: return null
        val metadata = LegacySourceMetadata.parseStored(metadataValue.toString()) ?: return null
        val source = JsonObject().apply {
            addProperty("caseName", entity.name)
            addProperty("caseDesc", entity.intent)
            entity.targetPackage?.let { addProperty("targetAppPackage", it) }
            addProperty("operationLog", log)
            metadata.entrySet().forEach { (key, item) -> add(key, item.deepCopy()) }
        }
        val converted = SoloPiCaseConverter.convert(listOf(source), seed).takeIf { it.isSuccess }?.cases?.singleOrNull() ?: return null
        if (!hasValidLegacyStepIds(log) || converted.name != entity.name || converted.intent != entity.intent || converted.targetPackage != entity.targetPackage ||
            gson.toJsonTree(converted.parameterConfig) != JsonParser.parseString(entity.parameterConfigJson) ||
            !(legacyStepsMatch(converted, entity.stepsJson, log) ||
                legacyStepsMatchPriorInitialMode(converted, entity.stepsJson, log, metadata))) return null
        log to metadata.toString()
    }.getOrNull()

    /** Code security: accept the earlier encoding only when every executable field still matches. */
    private fun legacyStepsMatchPriorInitialMode(
        converted: SoloPiCaseConverter.ConvertedCase, actualJson: String, log: String, metadata: JsonObject
    ): Boolean = runCatching {
        val settings = JsonParser.parseString(metadata.get("advanceSettings").asString).asJsonObject
        val mode = settings.get("descriptorMode")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString?.trim()?.takeIf { it in setOf("accessibilityMode", "captureMode") } ?: return false
        val setup = converted.steps.firstOrNull() ?: return false
        if (setup.toolName != com.alipay.pi.testing.ReplayControlFlow.CHANGE_MODE || setup.arguments["mode"] != mode ||
            setup.id !in converted.generatedStepIds) return false
        val actual = JsonParser.parseString(actualJson).asJsonArray
        if (actual.size() + 1 != converted.steps.size || actual.size() == 0) return false
        val arguments = actual[0].asJsonObject.getAsJsonObject("arguments") ?: return false
        val marker = arguments.get("legacy_initial_mode")
        if (marker != null) {
            if (!marker.isJsonPrimitive || !marker.asJsonPrimitive.isString || marker.asString != mode) return false
            arguments.remove("legacy_initial_mode")
        }
        legacyStepsMatch(converted.copy(steps = converted.steps.drop(1)), gson.toJson(actual), log)
    }.getOrDefault(false)

    /** Generated IDs may differ after conversion, but their groups and all other fields must match. */
    private fun legacyStepsMatch(converted: SoloPiCaseConverter.ConvertedCase, actualJson: String, log: String): Boolean {
        val actual = JsonParser.parseString(actualJson).asJsonArray
        if (converted.steps.size != actual.size()) return false
        val explicitIds = JsonParser.parseString(log).asJsonObject.getAsJsonArray("steps").mapNotNull {
            it.asJsonObject.get("stepId")?.takeIf { value -> value.isJsonPrimitive && value.asJsonPrimitive.isString }
                ?.asString?.takeIf(String::isNotBlank)
        }
        val replacements = mutableMapOf<String, String>()
        for ((index, step) in converted.steps.withIndex()) {
            val matches = converted.generatedStepIds.filter { step.id == it || step.id.startsWith("$it-") }
            if (matches.size > 1) return false
            val root = matches.singleOrNull()
            if (root == null) {
                if (gson.toJsonTree(step) != actual[index]) return false
                continue
            }
            if (explicitIds.any { step.id == it || step.id.startsWith("$it-") }) return false
            val actualId = actual[index].takeIf { it.isJsonObject }?.asJsonObject?.get("id")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return false
            val suffix = step.id.substring(root.length)
            if (!actualId.endsWith(suffix) || actualId.length != 36 + suffix.length) return false
            val claimed = actualId.take(36)
            if (runCatching { java.util.UUID.fromString(claimed).toString() }.getOrNull() != claimed) return false
            if (explicitIds.any { it == claimed || it.startsWith("$claimed-") || claimed.startsWith("$it-") }) return false
            if (replacements[root]?.let { it != claimed } == true || replacements.any { it.key != root && it.value == claimed }) return false
            replacements[root] = claimed
            if (gson.toJsonTree(step.copy(id = actualId)) != actual[index]) return false
        }
        return true
    }

    private fun isValidCaseDocument(value: JsonObject): Boolean {
        if (!value.get("name")?.isJsonPrimitive.orFalse()) return false
        if (value.has("intent") && !value.get("intent").isJsonPrimitive) return false
        if (value.has("parameterConfig") && !value.get("parameterConfig").isJsonObject) return false
        val steps = value.get("steps")?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
        return steps.all { step ->
            if (!step.isJsonObject || step.asJsonObject.get("toolName")?.isJsonPrimitive != true) return@all false
            val geometry = step.asJsonObject.get("recordedDisplay")
            if (geometry != null && !geometry.isJsonNull) {
                if (!geometry.isJsonObject) return@all false
                // Code security: imported dimensions must be exact integers; Gson otherwise truncates fractions.
                fun field(name: String): Int? = runCatching {
                    val value = geometry.asJsonObject.get(name)
                    if (value?.isJsonPrimitive != true || !value.asJsonPrimitive.isNumber) null
                    else value.asBigDecimal.intValueExact()
                }.getOrNull()
                val width = field("width"); val height = field("height"); val rotation = field("rotation")
                if (width == null || width !in 2..16384 || height == null || height !in 2..16384 ||
                    rotation == null || rotation !in 0..3) return@all false
            }
            val assertion = step.asJsonObject.get("assertion")
            assertion == null || assertion.isJsonNull || (
                assertion.isJsonObject && assertion.asJsonObject.get("type")?.isJsonPrimitive == true
            )
        }
    }

    private fun normalizeCaseDocument(value: JsonObject): JsonObject = value.deepCopy().apply {
        if (!has("intent")) addProperty("intent", "")
        if (!has("source")) addProperty("source", TestCaseSource.IMPORTED)
        if (!has("parameterConfig")) {
            add("parameterConfig", JsonParser.parseString(TestCaseParameterConfigs.DEFAULT_JSON))
        }
        getAsJsonArray("steps").forEach { element ->
            element.asJsonObject.apply {
                if (!has("id")) addProperty("id", java.util.UUID.randomUUID().toString())
                if (!has("arguments")) add("arguments", JsonObject())
                if (!has("waitBeforeMs")) addProperty("waitBeforeMs", 0L)
                if (!has("continueOnFailure")) addProperty("continueOnFailure", false)
                if (!has("maxRetries")) addProperty("maxRetries", 0)
                if (!has("retryDelayMs")) addProperty("retryDelayMs", 1000L)
                get("assertion")?.takeIf { it.isJsonObject }?.asJsonObject?.let { assertion ->
                    if (!assertion.has("params")) assertion.add("params", JsonObject())
                }
            }
        }
    }

    private fun Boolean?.orFalse(): Boolean = this == true

    private fun caseEntity(
        id: String,
        name: String,
        intent: String,
        steps: List<TestStep>,
        targetPackage: String?,
        parameterConfig: TestCaseParameterConfig,
        source: String
    ): TestCaseEntity {
        val evaluated = TestCaseParameterConfigs.evaluate(parameterConfig)
        require(evaluated.isSuccess) { evaluated.error ?: "参数配置无效" }
        val now = System.currentTimeMillis()
        return TestCaseEntity(
            id = id,
            name = name,
            intent = intent,
            targetPackage = targetPackage,
            parameterConfigJson = gson.toJson(evaluated.config),
            stepsJson = encodeSteps(steps),
            source = source,
            createdAt = now,
            updatedAt = now
        )
    }

    // ---------------- Test reports ----------------

    fun observeAllReports(): Flow<List<TestReportEntity>> = testReportDao.observeAll()

    suspend fun getAllReports(): List<TestReportEntity> = testReportDao.getAll()

    suspend fun getUnassociatedHistory(limit: Int) = testReportDao.getUnassociatedHistory(limit.coerceIn(1, 500))
    suspend fun countUnassociatedHistory() = testReportDao.countUnassociatedHistory()
    suspend fun getUnassociatedHistoryIds() = testReportDao.getUnassociatedHistoryIds()
    suspend fun getHistoryReports(runId: String, limit: Int) = testReportDao.getHistoryByRun(runId, limit.coerceIn(1, 64))
    suspend fun countHistoryReports(runId: String) = testReportDao.countByRun(runId)

    suspend fun getReportsByCase(caseId: String): List<TestReportEntity> = testReportDao.getByCase(caseId)

    suspend fun getReport(id: String): TestReportEntity? = testReportDao.getById(id)

    suspend fun saveReport(
        caseId: String,
        caseName: String,
        status: String,
        results: List<TestStepResult>,
        durationMs: Long,
        errorMsg: String? = null,
        reportId: String = java.util.UUID.randomUUID().toString(),
        performanceSnapshots: List<PerformanceSnapshot> = emptyList(),
        logcatPath: String? = null,
        logcatAnalysis: LogcatAnalysis? = null,
        logcatSummary: String? = null,
        evidenceManifestPath: String? = null,
        runId: String? = null,
        iterationIndex: Int = 0,
        plannedSteps: List<TestStep>? = null,
        controlFlowTraceJson: String? = null,
        deviceSnapshotJson: String? = null,
        attemptTraceJson: String? = null
    ): String {
        val total = results.size
        val passed = results.count { it.status == TestStepResult.STATUS_PASSED }
        val failed = results.count { it.status == TestStepResult.STATUS_FAILED }
        val entity = TestReportEntity(
            id = reportId,
            caseId = caseId,
            caseName = caseName,
            status = status,
            totalSteps = total,
            passedSteps = passed,
            failedSteps = failed,
            durationMs = durationMs,
            stepsResultJson = encodeResults(results),
            performanceJson = encodePerformance(performanceSnapshots),
            logcatPath = logcatPath,
            logcatAnalysisJson = logcatAnalysis?.let { encodeLogcatAnalysis(it) },
            logcatSummary = logcatSummary,
            evidenceManifestPath = evidenceManifestPath,
            errorMsg = errorMsg,
            runId = runId,
            iterationIndex = iterationIndex,
            createdAt = System.currentTimeMillis(),
            plannedStepsJson = plannedSteps?.let(::encodeSteps)?.takeIf { it.toByteArray(Charsets.UTF_8).size <= 256 * 1024 },
            controlFlowTraceJson = controlFlowTraceJson?.takeIf { it.toByteArray(Charsets.UTF_8).size <= 64 * 1024 },
            deviceSnapshotJson = deviceSnapshotJson?.takeIf { it.toByteArray(Charsets.UTF_8).size <= 4096 },
            attemptTraceJson = attemptTraceJson?.takeIf { it.toByteArray(Charsets.UTF_8).size <= 64 * 1024 }
        )
        testReportDao.upsert(entity)
        return reportId
    }

    suspend fun deleteReport(id: String) {
        testReportDao.getById(id)?.let(evidenceStorage::deleteReport)
        testReportDao.delete(id)
    }

    /** Update just the logcatSummary field on an existing report (called after A2A analysis completes). */
    suspend fun updateReportLogcatSummary(reportId: String, summary: String?) {
        testReportDao.updateLogcatSummary(reportId, summary)
    }

    suspend fun getStepResults(reportId: String): List<TestStepResult> {
        val entity = testReportDao.getById(reportId) ?: return emptyList()
        return decodeResults(entity.stepsResultJson)
    }

    suspend fun getPerformanceSnapshots(reportId: String): List<PerformanceSnapshot> {
        val entity = testReportDao.getById(reportId) ?: return emptyList()
        return decodePerformance(entity.performanceJson)
    }

    suspend fun getLogcatAnalysis(reportId: String): LogcatAnalysis? {
        val entity = testReportDao.getById(reportId) ?: return null
        val json = entity.logcatAnalysisJson ?: return null
        return decodeLogcatAnalysis(json)
    }

    suspend fun getLogcatPath(reportId: String): String? {
        val entity = testReportDao.getById(reportId) ?: return null
        return entity.logcatPath
    }

    // ---------------- Test runs (压测 / 多用例合并报告) ----------------

    fun observeAllRuns(): Flow<List<TestRunEntity>> = testRunDao.observeAll()

    suspend fun getAllRuns(): List<TestRunEntity> = testRunDao.getAll()

    suspend fun getHistoryRuns(limit: Int) = testRunDao.getHistory(limit.coerceIn(1, 500))
    suspend fun countHistoryRuns() = testRunDao.countHistory()
    suspend fun getHistoryRunIds() = testRunDao.getHistoryIds()

    suspend fun getRunEntity(runId: String): TestRunEntity? = testRunDao.getById(runId)

    /** Fetch a run with decoded aggregate perf/logcat. Null if not found. */
    suspend fun getRun(runId: String): TestRun? {
        val e = testRunDao.getById(runId) ?: return null
        return TestRun(
            id = e.id, name = e.name, intent = e.intent, status = e.status,
            totalCases = e.totalCases, totalIterations = e.totalIterations,
            passedIterations = e.passedIterations, failedIterations = e.failedIterations,
            durationMs = e.durationMs, createdAt = e.createdAt, errorMsg = e.errorMsg,
            aggregatePerf = decodeAggregatePerf(e.aggregatePerfJson)?.copy(
                jankyFramesTotal = PerformanceCounterAggregation.observedJankyIncreases(
                    testReportDao.getByRun(runId).map { decodePerformance(it.performanceJson) }
                )
            ),
            aggregateLogcat = e.aggregateLogcatJson?.let { decodeLogcatAnalysis(it) },
            aggregateLogcatPath = e.aggregateLogcatPath,
            logcatSummary = e.logcatSummary,
            postProcessStatus = e.postProcessStatus,
            postProcessUpdatedAt = e.postProcessUpdatedAt
        )
    }

    suspend fun getReportsByRun(runId: String): List<TestReportEntity> = testReportDao.getByRun(runId)

    suspend fun getRunEvidence(runId: String): RunEvidence? {
        val run = testRunDao.getById(runId) ?: return null
        return RunEvidence(run, testReportDao.getByRun(runId))
    }

    suspend fun saveRun(
        runId: String,
        name: String,
        intent: String,
        status: String,
        totalCases: Int,
        totalIterations: Int,
        passedIterations: Int,
        failedIterations: Int,
        durationMs: Long,
        aggregatePerf: AggregatePerf?,
        aggregateLogcat: LogcatAnalysis?,
        aggregateLogcatPath: String? = null,
        logcatSummary: String? = null,
        errorMsg: String?
    ): String {
        val entity = TestRunEntity(
            id = runId, name = name, intent = intent, status = status,
            totalCases = totalCases, totalIterations = totalIterations,
            passedIterations = passedIterations, failedIterations = failedIterations,
            durationMs = durationMs,
            aggregatePerfJson = gson.toJson(aggregatePerf ?: AggregatePerf()),
            aggregateLogcatJson = aggregateLogcat?.let { encodeLogcatAnalysis(it) },
            aggregateLogcatPath = aggregateLogcatPath,
            logcatSummary = logcatSummary,
            postProcessStatus = PostProcessStatus.PENDING,
            postProcessUpdatedAt = System.currentTimeMillis(),
            errorMsg = errorMsg, createdAt = System.currentTimeMillis()
        )
        testRunDao.upsert(entity)
        return runId
    }

    /** Delete a run and all reports grouped under it (manual cascade; no FK declared on runId). */
    suspend fun deleteRun(runId: String) {
        evidenceStorage.deleteRun(runId, testReportDao.getByRun(runId))
        testReportDao.deleteByRun(runId)
        testRunDao.delete(runId)
    }

    /** Update just the logcatSummary field on an existing run (called after A2A analysis completes). */
    suspend fun updateRunLogcatSummary(runId: String, summary: String?) {
        testRunDao.updateLogcatSummary(runId, summary)
    }

    suspend fun updateRunPostProcessStatus(runId: String, status: String) {
        testRunDao.updatePostProcessStatus(runId, status, System.currentTimeMillis())
    }

    /**
     * Aggregate performance snapshots across all reports in a run into mean/peak/min stats.
     * Returns an empty [AggregatePerf] when there are no samples (e.g. legacy backfilled runs).
     */
    fun aggregatePerf(reports: List<TestReportEntity>): AggregatePerf {
        val reportSamples = reports.map { decodePerformance(it.performanceJson) }
        val snaps = reportSamples.flatten()
        if (snaps.isEmpty()) return AggregatePerf()
        val pss = snaps.mapNotNull { it.appPssMb }
        val cpu = snaps.mapNotNull { it.appCpuPercent }
        val fps = snaps.mapNotNull { it.fps }
        val rx = snaps.mapNotNull { it.rxSpeedKbS }
        val tx = snaps.mapNotNull { it.txSpeedKbS }
        val bp = snaps.mapNotNull { it.batteryPowerMw }
        return AggregatePerf(
            sampleCount = snaps.size,
            appPssMbMean = avg(pss), appPssMbPeak = pss.maxOrNull(),
            appCpuPercentMean = avg(cpu), appCpuPercentPeak = cpu.maxOrNull(),
            fpsMean = avg(fps.map { it.toFloat() }), fpsMin = fps.minOrNull(),
            rxSpeedKbSMean = avg(rx), rxSpeedKbSPeak = rx.maxOrNull(),
            txSpeedKbSMean = avg(tx), txSpeedKbSPeak = tx.maxOrNull(),
            batteryPowerMwMean = avg(bp), batteryPowerMwMin = bp.minOrNull(),
            jankyFramesTotal = PerformanceCounterAggregation.observedJankyIncreases(reportSamples),
            durationMsTotal = reports.sumOf { it.durationMs }
        )
    }

    /** Merge per-iteration [LogcatAnalysis] objects into one run-level summary. Null if none. */
    fun aggregateLogcat(reports: List<TestReportEntity>): LogcatAnalysis? {
        val analyses = reports.mapNotNull { it.logcatAnalysisJson?.let { j -> decodeLogcatAnalysis(j) } }
        if (analyses.isEmpty()) return null
        return LogcatAnalysis(
            totalLines = analyses.sumOf { it.totalLines },
            verboseCount = analyses.sumOf { it.verboseCount },
            debugCount = analyses.sumOf { it.debugCount },
            infoCount = analyses.sumOf { it.infoCount },
            warningCount = analyses.sumOf { it.warningCount },
            errorCount = analyses.sumOf { it.errorCount },
            fatalCount = analyses.sumOf { it.fatalCount },
            crashes = analyses.flatMap { it.crashes }.distinctBy { it.exception + it.timestamp }.take(20),
            anrs = analyses.flatMap { it.anrs }.distinct().take(10),
            topErrorTags = mergeTags(analyses.flatMap { it.topErrorTags }),
            topWarningTags = mergeTags(analyses.flatMap { it.topWarningTags })
        )
    }

    /**
     * Merge per-report logcat files into a single run-level file.
     * Concatenates all .logcat files referenced by the reports into
     * {filesDir}/test_logcat/run_{runId}.logcat.
     * Returns the merged file path, or null if no logcat files exist.
     */
    suspend fun aggregateLogcatFile(
        reports: List<TestReportEntity>,
        runId: String
    ): String? {
        val logcatFiles = reports.mapNotNull { r ->
            r.logcatPath?.let { java.io.File(it) }.takeIf { it?.exists() == true }
        }
        if (logcatFiles.isEmpty()) return null
        val mergedFile = evidenceStorage.runLogcatFile(runId)
        mergedFile.parentFile?.mkdirs()
        evidenceStorage.openOutput(mergedFile).bufferedWriter().use { writer ->
            for (file in logcatFiles) {
                try {
                    file.bufferedReader().use { reader ->
                        writer.write("=== Logcat from: ${file.name} ===")
                        writer.newLine()
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            writer.write(line)
                            writer.newLine()
                        }
                    }
                } catch (e: EvidenceQuotaExceededException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to read logcat file ${file.absolutePath}", e)
                }
            }
        }
        return mergedFile.absolutePath
    }

    private fun mergeTags(tags: List<LogcatTagSummary>): List<LogcatTagSummary> =
        tags.groupBy { it.tag }
            .map { (tag, list) -> LogcatTagSummary(tag, list.sumOf { it.count }, list.firstOrNull()?.sampleMessage ?: "") }
            .sortedByDescending { it.count }
            .take(10)

    private fun avg(list: List<Float>): Float? = if (list.isEmpty()) null else list.average().toFloat()

    private fun decodeAggregatePerf(json: String): AggregatePerf? {
        if (json.isBlank() || json == "{}") return null
        return try {
            gson.fromJson(json, AggregatePerf::class.java)
        } catch (e: Exception) {
            Log.w(TAG, "decodeAggregatePerf failed", e); null
        }
    }

    // ---------------- Serialization helpers ----------------

    fun encodeSteps(steps: List<TestStep>): String =
        try { gson.toJson(steps) } catch (e: Exception) { Log.w(TAG, "encodeSteps failed", e); "[]" }

    fun decodeSteps(json: String): List<TestStep> {
        if (json.isBlank()) return emptyList()
        return try {
            val type = object : TypeToken<List<TestStep>>() {}.type
            val list: List<TestStep> = gson.fromJson(json, type) ?: emptyList()
            // Gson sets non-null Kotlin fields to null when the JSON omits them; imported cases
            // (and some exported shapes) omit TestStep.id. Backfill a UUID so downstream code that
            // builds TestStepResult(stepId = step.id) doesn't hit a Kotlin nullability crash.
            list.mapIndexed { idx, step ->
                if (step.id == null) step.copy(id = java.util.UUID.randomUUID().toString()) else step
            }
        } catch (e: Exception) {
            Log.w(TAG, "decodeSteps failed", e); emptyList()
        }
    }

    private fun encodeResults(results: List<TestStepResult>): String =
        try { gson.toJson(results) } catch (e: Exception) { Log.w(TAG, "encodeResults failed", e); "[]" }

    fun decodeResults(json: String): List<TestStepResult> {
        if (json.isBlank()) return emptyList()
        return try {
            val type = object : TypeToken<List<TestStepResult>>() {}.type
            gson.fromJson(json, type) ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "decodeResults failed", e); emptyList()
        }
    }

    private fun encodePerformance(snapshots: List<PerformanceSnapshot>): String =
        try { gson.toJson(snapshots) } catch (e: Exception) { Log.w(TAG, "encodePerformance failed", e); "[]" }

    fun decodePerformance(json: String): List<PerformanceSnapshot> {
        if (json.isBlank()) return emptyList()
        return try {
            val type = object : TypeToken<List<PerformanceSnapshot>>() {}.type
            gson.fromJson(json, type) ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "decodePerformance failed", e); emptyList()
        }
    }

    private fun encodeLogcatAnalysis(analysis: LogcatAnalysis): String =
        try { gson.toJson(analysis) } catch (e: Exception) { Log.w(TAG, "encodeLogcatAnalysis failed", e); "{}" }

    fun decodeLogcatAnalysis(json: String): LogcatAnalysis? {
        if (json.isBlank()) return null
        return try {
            gson.fromJson(json, LogcatAnalysis::class.java)
        } catch (e: Exception) {
            Log.w(TAG, "decodeLogcatAnalysis failed", e); null
        }
    }
}
