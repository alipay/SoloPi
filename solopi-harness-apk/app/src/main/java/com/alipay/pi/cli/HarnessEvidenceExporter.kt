package com.alipay.pi.cli

import android.content.Context
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.repository.TestRepository
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HarnessEvidenceExporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: TestRepository,
    private val gson: Gson
) {
    companion object {
        internal const val MAX_TEXT_EVIDENCE_BYTES = 4L * 1024 * 1024
        internal const val MAX_BINARY_EVIDENCE_BYTES = 16L * 1024 * 1024
        internal const val MAX_TOTAL_EVIDENCE_BYTES = 32L * 1024 * 1024
    }

    data class ExportResult(
        val runId: String,
        val status: String,
        val relativePath: String,
        val byteSize: Long,
        val sha256: String,
        val reportCount: Int,
        val failedCases: List<String>
    )

    suspend fun exportRun(runId: String): ExportResult? {
        val evidenceView = repository.getRunEvidence(runId) ?: return null
        val run = evidenceView.run
        val reports = evidenceView.reports
        val exportDir = File(context.cacheDir, "harness_exports").apply { mkdirs() }
        val output = File(exportDir, "run-${safeName(runId)}.zip")
        val temporaryOutput = File.createTempFile("run-${safeName(runId)}-", ".zip.tmp", exportDir)
        val evidence = collectEvidence(run.aggregateLogcatPath, reports)
        val failedCases = reports.filter { it.status != "passed" }.map { it.caseName }.distinct()

        ZipOutputStream(FileOutputStream(temporaryOutput)).use { zip ->
            putJson(zip, "run-summary.json", JsonObject().apply {
                addProperty("schemaVersion", 1)
                addProperty("runId", run.id)
                addProperty("name", run.name)
                addProperty("intent", run.intent)
                addProperty("status", run.status)
                addProperty("totalCases", run.totalCases)
                addProperty("totalIterations", run.totalIterations)
                addProperty("passedIterations", run.passedIterations)
                addProperty("failedIterations", run.failedIterations)
                addProperty("durationMs", run.durationMs)
                addProperty("postProcessStatus", run.postProcessStatus)
                addProperty("error", redact(run.errorMsg))
                addProperty("createdAt", run.createdAt)
            })
            reports.forEach { report ->
                putJson(zip, "reports/${safeName(report.id)}.json", reportJson(report))
            }
            putJson(zip, "failure-context.json", failureContext(runId, run.status, reports))
            val exportedFiles = JsonArray()
            evidence.files.forEach { item ->
                zip.putNextEntry(ZipEntry(item.entryName))
                val exportedByteSize = writeEvidence(zip, item)
                zip.closeEntry()
                exportedFiles.add(JsonObject().apply {
                    addProperty("path", item.entryName)
                    addProperty("sourceByteSize", item.file.length())
                    addProperty("exportedByteSize", exportedByteSize)
                    addProperty("sanitized", isTextEvidence(item))
                    item.reportId?.let { addProperty("reportId", it) }
                    item.stepIndex?.let { addProperty("stepIndex", it) }
                    item.kind?.let { addProperty("kind", it) }
                })
            }
            putJson(zip, "manifest.json", JsonObject().apply {
                addProperty("schemaVersion", 1)
                addProperty("runId", runId)
                add("generatedFiles", JsonArray().apply {
                    add("run-summary.json")
                    add("failure-context.json")
                    add("manifest.json")
                    reports.forEach { add("reports/${safeName(it.id)}.json") }
                })
                add("files", exportedFiles)
                add("missingEvidence", JsonArray().apply { evidence.missing.forEach { add(it) } })
            })
        }
        Files.move(
            temporaryOutput.toPath(),
            output.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )

        return ExportResult(
            runId = runId,
            status = run.status,
            relativePath = output.relativeTo(context.cacheDir).invariantSeparatorsPath,
            byteSize = output.length(),
            sha256 = sha256(output),
            reportCount = reports.size,
            failedCases = failedCases
        )
    }

    private fun reportJson(report: TestReportEntity): JsonObject = JsonObject().apply {
        addProperty("id", report.id)
        addProperty("caseId", report.caseId)
        addProperty("caseName", report.caseName)
        addProperty("status", report.status)
        addProperty("iterationIndex", report.iterationIndex)
        addProperty("totalSteps", report.totalSteps)
        addProperty("passedSteps", report.passedSteps)
        addProperty("failedSteps", report.failedSteps)
        addProperty("durationMs", report.durationMs)
        addProperty("error", redact(report.errorMsg))
        add("steps", gson.toJsonTree(repository.decodeResults(report.stepsResultJson).map { result ->
            mapOf(
                "stepId" to result.stepId,
                "toolName" to result.toolName,
                "status" to result.status,
                "durationMs" to result.durationMs,
                "error" to redact(result.error),
                "observed" to redact(result.observed)
            )
        }))
        add("performance", gson.toJsonTree(repository.decodePerformance(report.performanceJson)))
        report.logcatAnalysisJson?.let { json ->
            repository.decodeLogcatAnalysis(json)?.let { add("logcatAnalysis", gson.toJsonTree(it)) }
        }
        addProperty("logcatSummary", redact(report.logcatSummary))
        addProperty("createdAt", report.createdAt)
    }

    private fun failureContext(runId: String, status: String, reports: List<TestReportEntity>): JsonObject =
        JsonObject().apply {
            addProperty("schemaVersion", 1)
            addProperty("runId", runId)
            addProperty("status", status)
            add("failedReports", JsonArray().apply {
                reports.filter { it.status != "passed" }.forEach { report ->
                    add(JsonObject().apply {
                        addProperty("reportId", report.id)
                        addProperty("caseId", report.caseId)
                        addProperty("caseName", report.caseName)
                        addProperty("status", report.status)
                        addProperty("error", redact(report.errorMsg))
                        add("failedSteps", gson.toJsonTree(
                            repository.decodeResults(report.stepsResultJson)
                                .filter { it.status == "failed" }
                                .map { mapOf(
                                    "stepId" to it.stepId,
                                    "toolName" to it.toolName,
                                    "error" to redact(it.error),
                                    "observed" to redact(it.observed)
                                ) }
                        ))
                    })
                }
            })
        }

    private data class EvidenceFile(val file: File, val entryName: String, val reportId: String? = null, val stepIndex: Int? = null, val kind: String? = null)
    private data class EvidenceCandidate(val name: String, val path: String?, val reportId: String? = null, val stepIndex: Int? = null, val kind: String? = null)
    private data class EvidenceSet(val files: List<EvidenceFile>, val missing: List<String>)

    private fun collectEvidence(aggregateLogcatPath: String?, reports: List<TestReportEntity>): EvidenceSet {
        val roots = listOf(context.filesDir.canonicalFile, context.cacheDir.canonicalFile)
        val candidates = mutableListOf<EvidenceCandidate>()
        candidates += EvidenceCandidate("run/aggregate.logcat", aggregateLogcatPath)
        reports.forEach { report ->
            val prefix = "reports/${safeName(report.id)}"
            candidates += EvidenceCandidate("$prefix/report.logcat", report.logcatPath)
            candidates += EvidenceCandidate("$prefix/evidence-manifest.json", report.evidenceManifestPath)
            repository.decodeResults(report.stepsResultJson).forEachIndexed { index, result ->
                val step = safeName(result.stepId.ifBlank { "step-$index" })
                candidates += EvidenceCandidate("$prefix/steps/$step/screenshot", result.screenshotPath, report.id, index, "screenshot")
                candidates += EvidenceCandidate("$prefix/steps/$step/ui-tree.json", result.uiTreePath, report.id, index, "ui-tree")
                generatedCodePath(result.observed)?.let { path ->
                    candidates += EvidenceCandidate("$prefix/steps/$step/generated-code.png", path, report.id, index, "generated-code")
                }
            }
        }
        val used = mutableSetOf<String>()
        val files = mutableListOf<EvidenceFile>()
        val missing = mutableListOf<String>()
        var totalSourceBytes = 0L
        candidates.forEach { candidate ->
            val logicalName = candidate.name
            val path = candidate.path
            if (path.isNullOrBlank()) {
                missing += "$logicalName: not recorded"
                return@forEach
            }
            val file = runCatching { File(path).canonicalFile }.getOrNull()
            if (file == null || !file.isFile || roots.none { root -> file.path.startsWith(root.path + File.separator) }) {
                missing += "$logicalName: unavailable"
                return@forEach
            }
            val sourceBytes = file.length()
            val textEvidence = isTextEvidence(logicalName, file)
            val perFileLimit = if (textEvidence) MAX_TEXT_EVIDENCE_BYTES else MAX_BINARY_EVIDENCE_BYTES
            if (sourceBytes > perFileLimit) {
                missing += "$logicalName: exceeds ${if (textEvidence) "text" else "binary"} evidence limit ($sourceBytes > $perFileLimit bytes)"
                return@forEach
            }
            if (sourceBytes > MAX_TOTAL_EVIDENCE_BYTES - totalSourceBytes) {
                missing += "$logicalName: exceeds total evidence limit ($MAX_TOTAL_EVIDENCE_BYTES bytes)"
                return@forEach
            }
            val ext = file.extension.takeIf { it.isNotBlank() && !logicalName.endsWith(".$it") }
                ?.let { ".$it" } ?: ""
            var entry = logicalName + ext
            var suffix = 2
            while (!used.add(entry)) entry = "$logicalName-$suffix$ext".also { suffix++ }
            files += EvidenceFile(file, entry, candidate.reportId, candidate.stepIndex, candidate.kind)
            totalSourceBytes += sourceBytes
        }
        return EvidenceSet(files, missing)
    }

    private fun generatedCodePath(observed: String?): String? {
        if (observed.isNullOrBlank()) return null
        return runCatching {
            JsonParser.parseString(observed).asJsonObject
                .get("file_path")?.takeIf { it.isJsonPrimitive }?.asString
        }.getOrNull()
    }

    private fun putJson(zip: ZipOutputStream, name: String, value: JsonObject) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(gson.toJson(HarnessEvidenceSanitizer.sanitizeJson(value)).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun safeName(value: String): String = value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)

    private fun isTextEvidence(item: EvidenceFile): Boolean {
        return isTextEvidence(item.entryName, item.file)
    }

    private fun isTextEvidence(logicalName: String, file: File): Boolean {
        val name = (logicalName + "." + file.extension).lowercase()
        return name.endsWith(".json") || name.endsWith(".xml") || name.endsWith(".txt") ||
            name.endsWith(".log") || name.contains("logcat") || name.contains("ui-tree")
    }

    private fun writeEvidence(zip: ZipOutputStream, item: EvidenceFile): Long {
        if (!isTextEvidence(item)) {
            FileInputStream(item.file).use { it.copyTo(zip) }
            return item.file.length()
        }
        if (item.entryName.lowercase().endsWith(".json")) {
            val bytes = HarnessEvidenceSanitizer.sanitizeTextEvidence(
                item.file.readText(Charsets.UTF_8)
            ).toByteArray(Charsets.UTF_8)
            zip.write(bytes)
            return bytes.size.toLong()
        }
        var byteCount = 0L
        item.file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val bytes = (HarnessEvidenceSanitizer.redactText(line) + "\n").toByteArray(Charsets.UTF_8)
                zip.write(bytes)
                byteCount += bytes.size
            }
        }
        return byteCount
    }

    private fun redact(value: String?): String? = value?.let(HarnessEvidenceSanitizer::redactText)

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Redacts credentials and stable device identifiers before text evidence enters an export ZIP. */
internal object HarnessEvidenceSanitizer {
    private const val REDACTED = "[REDACTED]"
    private val sensitiveKeys = setOf(
        "authorization", "apikey", "accesstoken", "refreshtoken", "token",
        "secret", "password", "deviceid", "androidid", "serial",
        "serialnumber", "deviceserial", "adbserial", "realsn", "execsn", "imei", "meid"
    )
    private val authorizationHeader = Regex("(?im)(authorization\\s*[:=]\\s*)[^\\r\\n,;]+")
    private val keyedValue = Regex(
        "(?i)(authorization|api[\\s_-]*key|(?:access|refresh|auth|session|id)[\\s_-]*token|token|" +
            "(?:client[\\s_-]*)?secret|password|device[\\s_-]*id|deviceSerial|adbSerial|realSn|execSn|" +
            "android[\\s_-]*id|serial(?:[\\s_-]*number)?|imei|meid)" +
            "(\\s*[\":=]\\s*[\"]?)[^\\s,;\"}]+"
    )
    private val bearer = Regex("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+")
    private val sensitiveQuery = Regex(
        "(?i)([?&](?:api[_-]?key|access[_-]?token|token|secret|password)=)[^&#\\s]+"
    )

    fun sanitizeTextEvidence(value: String): String {
        val trimmed = value.trimStart()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val parsed = runCatching { JsonParser.parseString(value) }.getOrNull()
            if (parsed != null) return Gson().toJson(sanitizeJson(parsed))
        }
        return redactText(value)
    }

    fun redactText(value: String): String = value
        .replace(authorizationHeader) { match -> "${match.groupValues[1]}$REDACTED" }
        .replace(bearer, "Bearer $REDACTED")
        .replace(sensitiveQuery) { match -> "${match.groupValues[1]}$REDACTED" }
        .replace(keyedValue) { match -> "${match.groupValues[1]}${match.groupValues[2]}$REDACTED" }

    fun sanitizeJson(element: JsonElement, key: String? = null): JsonElement {
        val normalizedKey = key?.lowercase()?.replace(Regex("[^a-z0-9]"), "")
        if (normalizedKey != null && isSensitiveKey(normalizedKey)) {
            return com.google.gson.JsonPrimitive(REDACTED)
        }
        return when {
            element.isJsonObject -> JsonObject().apply {
                element.asJsonObject.entrySet().forEach { (childKey, child) ->
                    add(childKey, sanitizeJson(child, childKey))
                }
            }
            element.isJsonArray -> JsonArray().apply {
                element.asJsonArray.forEach { add(sanitizeJson(it)) }
            }
            element.isJsonPrimitive && element.asJsonPrimitive.isString ->
                com.google.gson.JsonPrimitive(redactText(element.asString))
            element.isJsonNull -> JsonNull.INSTANCE
            else -> element.deepCopy()
        }
    }

    private fun isSensitiveKey(normalizedKey: String): Boolean =
        normalizedKey in sensitiveKeys ||
            normalizedKey.endsWith("token") ||
            normalizedKey.endsWith("secret") ||
            normalizedKey.endsWith("password") ||
            normalizedKey.endsWith("deviceid") ||
            normalizedKey.endsWith("androidid") ||
            normalizedKey.endsWith("serialnumber")
}
