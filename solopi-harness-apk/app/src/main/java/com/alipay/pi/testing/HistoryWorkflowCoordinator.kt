package com.alipay.pi.testing

import android.content.Context
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.db.TestRunEntity
import com.alipay.pi.data.repository.PerformanceSessionRepository
import com.alipay.pi.data.repository.HistoryArchiveResult
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.skill.builtin.CodeSandbox
import com.alipay.pi.workflow.SoloPiWorkflowResult
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import java.io.File
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Android history uses Room records, not the source application's on-disk folder layout. */
@Singleton
class HistoryWorkflowCoordinator @Inject constructor(
    private val tests: TestRepository,
    private val performance: PerformanceSessionRepository,
    private val gate: TestOperationGate,
    private val gson: Gson,
    @param:ApplicationContext context: Context
) {
    private val logs = HistoryLogPreview(context.filesDir)
    private val screenshots = HistoryScreenshotPreview(context.filesDir)
    private val legacy = LegacyHistoryStore(context)
    private val cacheDir = context.cacheDir
    private val screenshotExportLock = Any()
    private val archiveExportLock = Mutex()
    private val receiptLock = Any()
    private val receipts = LinkedHashMap<String, JsonObject>(64, 0.75f, true)

    suspend fun execute(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult =
        withContext(Dispatchers.IO) { executeInBackground(params, protectedCaller) }

    private suspend fun executeInBackground(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult {
        val action = params["action"].orEmpty()
        if ((action == "deleteReplay" || action == "deletePerformance") && !protectedCaller) {
            // Code security: only the app-owned DUMP-protected dispatch can enable mutation.
            return error("mutation_transport_required", "History deletion requires the protected ADB transport")
        }
        return try {
            when (action) {
                "listReplay" -> listReplay(limit(params["limit"]))
                "getReplay" -> getReplay(requireId(params["id"], "replay"), protectedCaller)
                "getReplayScreenshot" -> if (protectedCaller) getReplayScreenshot(params) else error("protected_transport_required", "Screenshot requires protected transport")
                "listPerformance" -> listPerformance(limit(params["limit"]))
                "getPerformance" -> getPerformance(requireId(params["id"], "performance"))
                "exportPerformance" -> if (protectedCaller) exportPerformance(requireId(params["id"], "performance"))
                    else error("protected_transport_required", "Performance export requires protected transport")
                "deleteReplay", "deletePerformance" -> delete(params, action)
                "mutationStatus" -> mutationStatus(requireRequestId(params["requestId"]))
                "" -> error("missing_action", "Parameter 'action' is required")
                else -> error("unsupported_action", "Unsupported history action")
            }
        } catch (e: HistoryError) {
            error(e.code, e.message ?: "Invalid history request")
        } catch (_: SecurityException) {
            error("legacy_permission_unavailable", "Legacy history directory permission is unavailable")
        } catch (_: java.io.IOException) {
            error("legacy_history_unavailable", "Legacy history directory cannot be read")
        }
    }

    private suspend fun listReplay(limit: Int): SoloPiWorkflowResult {
        val entries = (tests.getHistoryRuns(limit).map { ReplayEntry(it.createdAt, run = it) } +
            tests.getUnassociatedHistory(limit).map { ReplayEntry(it.createdAt, report = it) })
            .sortedWith(compareByDescending<ReplayEntry> { it.createdAt }.thenByDescending { it.internalId })
        val old = legacy.records("replay")
        val roomIds = (tests.getHistoryRunIds().map { stableId("replay", "run:$it") } +
            tests.getUnassociatedHistoryIds().map { stableId("replay", "report:$it") }).toSet()
        if (old.any { it.id in roomIds }) throw HistoryError("history_id_conflict", "Legacy and Room history IDs conflict")
        val merged = (entries.map { replaySummary(it) } + old.map { legacy.summary(it) })
            .sortedWith(compareByDescending<JsonObject> { it.get("modifiedAt").asLong }.thenBy { it.get("id").asString })
        val total = tests.countHistoryRuns() + tests.countUnassociatedHistory() + old.size
        return success(JsonObject().apply {
            addProperty("kind", "replay")
            add("records", JsonArray().apply { merged.take(limit).forEach { add(it) } })
            addProperty("total", total)
            addProperty("returned", minOf(limit, merged.size))
            addProperty("truncated", total > limit)
        })
    }

    private suspend fun getReplay(id: String, protectedCaller: Boolean): SoloPiWorkflowResult {
        val entry = findReplay(id)
        val old = legacy.records("replay").singleOrNull { it.id == id }
        if (entry != null && old != null) return error("history_id_conflict", "Legacy and Room history IDs conflict")
        if (old != null) return success(if (protectedCaller) legacy.detail(old) else legacy.summary(old))
        if (entry == null) return error("record_not_found", "Replay history record was not found")
        val reports = entry.run?.let { tests.getHistoryReports(it.id, MAX_DETAIL_ITEMS) } ?: listOf(requireNotNull(entry.report))
        val totalReports = entry.run?.let { tests.countHistoryReports(it.id) } ?: 1
        val preview = JsonArray()
        val files = JsonArray()
        var screenshotCount = 0
        var previewBytes = 0
        reports.forEachIndexed { reportIndex, report ->
            val item = reportSummary(report, protectedCaller).apply { addProperty("reportIndex", reportIndex) }
            logs.read(report, protectedCaller)?.let { log ->
                item.add("log", log)
                files.add(log.deepCopy().apply { remove("text"); remove("charset") })
            }
            if (protectedCaller) {
                val steps = report.stepsResultJson.takeIf { it.length <= MAX_DETAIL_BYTES && it.toByteArray(Charsets.UTF_8).size <= MAX_DETAIL_BYTES }
                    ?.let { runCatching { JsonParser.parseString(it).asJsonArray }.getOrNull() }
                val images = JsonArray()
                var truncated = steps == null || steps.size() > MAX_DETAIL_ITEMS
                item.add("screenshotPreviews", images)
                item.addProperty("screenshotPreviewsTruncated", true)
                steps?.take(MAX_DETAIL_ITEMS)?.forEachIndexed { stepIndex, step ->
                    if (step.isJsonObject) {
                        val path = step.asJsonObject.get("screenshotPath")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                        if (path != null) {
                            val image = if (screenshotCount < 4) screenshots.read(report.id, path) else null
                            if (image == null) truncated = true
                            else {
                                image.addProperty("reportIndex", reportIndex); image.addProperty("stepIndex", stepIndex)
                                images.add(image)
                                if (item.toString().toByteArray(Charsets.UTF_8).size <= MAX_DETAIL_BYTES - previewBytes) screenshotCount++
                                else { images.remove(images.size() - 1); truncated = true }
                            }
                        }
                    }
                }
                item.addProperty("screenshotPreviewsTruncated", truncated)
            }
            val planned = report.plannedStepsJson
            item.addProperty("plannedStepsAvailable", planned != null)
            if (protectedCaller && planned != null) {
                val planBytes = planned.toByteArray(Charsets.UTF_8).size
                val array = if (planBytes <= 64 * 1024 && ImportJsonDepth.isAllowed(planned)) {
                    runCatching { JsonParser.parseString(planned).takeIf { it.isJsonArray }?.asJsonArray }.getOrNull()
                } else null
                when {
                    planBytes > 64 * 1024 -> item.addProperty("plannedStepsStatus", "content_limit")
                    array == null -> item.addProperty("plannedStepsStatus", "invalid")
                    else -> {
                        item.add("plannedSteps", array)
                        item.addProperty("plannedStepsStatus", "available")
                        if (item.toString().toByteArray(Charsets.UTF_8).size > MAX_DETAIL_BYTES - previewBytes) {
                            item.remove("plannedSteps")
                            item.addProperty("plannedStepsStatus", "total_limit")
                        }
                    }
                }
            }
            val trace = report.controlFlowTraceJson
            item.addProperty("controlFlowTraceAvailable", trace != null)
            if (protectedCaller && trace != null) {
                val parsedTrace = if (trace.toByteArray(Charsets.UTF_8).size <= 64 * 1024 && ImportJsonDepth.isAllowed(trace))
                    runCatching { JsonParser.parseString(trace).takeIf { it.isJsonObject }?.asJsonObject }.getOrNull() else null
                if (parsedTrace == null) item.addProperty("controlFlowTraceStatus", "invalid")
                else {
                    item.add("controlFlowTrace", parsedTrace)
                    item.addProperty("controlFlowTraceStatus", "available")
                    if (item.toString().toByteArray(Charsets.UTF_8).size > MAX_DETAIL_BYTES - previewBytes) {
                        item.remove("controlFlowTrace")
                        item.addProperty("controlFlowTraceStatus", "total_limit")
                    }
                }
            }
            val device = report.deviceSnapshotJson
            item.addProperty("deviceSnapshotAvailable", device != null)
            if (protectedCaller && device != null) {
                val parsedDevice = if (device.toByteArray(Charsets.UTF_8).size <= 4096 && ImportJsonDepth.isAllowed(device))
                    runCatching { JsonParser.parseString(device).takeIf { it.isJsonObject }?.asJsonObject }.getOrNull() else null
                if (parsedDevice == null) item.addProperty("deviceSnapshotStatus", "invalid")
                else {
                    item.add("deviceSnapshot", parsedDevice)
                    item.addProperty("deviceSnapshotStatus", "available")
                    if (item.toString().toByteArray(Charsets.UTF_8).size > MAX_DETAIL_BYTES - previewBytes) {
                        item.remove("deviceSnapshot")
                        item.addProperty("deviceSnapshotStatus", "total_limit")
                    }
                }
            }
            val attempts = report.attemptTraceJson
            item.addProperty("attemptTraceAvailable", attempts != null)
            if (protectedCaller && attempts != null) {
                val parsedAttempts = if (attempts.toByteArray(Charsets.UTF_8).size <= 64 * 1024 && ImportJsonDepth.isAllowed(attempts))
                    runCatching { JsonParser.parseString(attempts).takeIf { it.isJsonObject }?.asJsonObject }.getOrNull() else null
                if (parsedAttempts == null) item.addProperty("attemptTraceStatus", "invalid")
                else {
                    item.add("attemptTrace", parsedAttempts)
                    item.addProperty("attemptTraceStatus", "available")
                    if (item.toString().toByteArray(Charsets.UTF_8).size > MAX_DETAIL_BYTES - previewBytes) {
                        item.remove("attemptTrace")
                        item.addProperty("attemptTraceStatus", "total_limit")
                    }
                }
            }
            val bytes = item.toString().toByteArray(Charsets.UTF_8).size
            if (bytes <= MAX_DETAIL_BYTES - previewBytes) { preview.add(item); previewBytes += bytes }
        }
        return success(replaySummary(entry).apply {
            add("info", JsonObject().apply {
                addProperty("caseName", entry.run?.name ?: entry.report?.caseName)
                addProperty("startTime", entry.createdAt - (entry.run?.durationMs ?: entry.report?.durationMs ?: 0L))
                addProperty("endTime", entry.createdAt)
                addProperty("status", entry.run?.status ?: entry.report?.status)
            })
            add("reports", preview)
            addProperty("reportCount", totalReports)
            addProperty("reportsTruncated", totalReports > preview.size())
            addProperty("contentLimitBytes", MAX_DETAIL_BYTES)
            add("files", files)
            addProperty("filesAvailable", files.size() > 0)
            addProperty("filesScope", "report-logcat-only")
            addProperty("filesTruncated", true)
            addProperty("storage", "android-room")
        })
    }

    private suspend fun listPerformance(limit: Int): SoloPiWorkflowResult {
        val sessions = performance.getHistorySessions(limit)
        val old = legacy.records("performance")
        val roomIds = performance.getHistorySessionIds().map { stableId("performance", "session:$it") }.toSet()
        if (old.any { it.id in roomIds }) throw HistoryError("history_id_conflict", "Legacy and Room history IDs conflict")
        val merged = (sessions.map { performanceSummary(it) } + old.map { legacy.summary(it) })
            .sortedWith(compareByDescending<JsonObject> { it.get("startTime")?.takeUnless { v -> v.isJsonNull }?.let { v -> runCatching { v.asLong }.getOrNull() } ?: it.get("modifiedAt").asLong }.thenBy { it.get("id").asString })
        val total = performance.countHistorySessions() + old.size
        return success(JsonObject().apply {
            addProperty("kind", "performance")
            add("records", JsonArray().apply { merged.take(limit).forEach { add(it) } })
            addProperty("total", total)
            addProperty("returned", minOf(limit, merged.size))
            addProperty("truncated", total > limit)
        })
    }

    private suspend fun getReplayScreenshot(params: Map<String, String>): SoloPiWorkflowResult {
        val id = requireId(params["id"], "replay")
        fun index(name: String): Int = params[name]?.toIntOrNull()?.takeIf { it in 0 until MAX_DETAIL_ITEMS }
            ?: throw HistoryError("invalid_index", "Invalid screenshot index")
        val reportIndex = index("reportIndex"); val stepIndex = index("stepIndex")
        val entry = findReplay(id) ?: return error("record_not_found", "Replay history record was not found")
        val reports = entry.run?.let { tests.getHistoryReports(it.id, MAX_DETAIL_ITEMS) } ?: listOf(requireNotNull(entry.report))
        val report = reports.getOrNull(reportIndex) ?: return error("screenshot_not_found", "Screenshot unavailable")
        val raw = report.stepsResultJson.takeIf { it.length <= MAX_DETAIL_BYTES && it.toByteArray(Charsets.UTF_8).size <= MAX_DETAIL_BYTES }
            ?: return error("screenshot_not_found", "Screenshot unavailable")
        val steps = runCatching { JsonParser.parseString(raw).asJsonArray }.getOrNull()
        val path = steps?.takeIf { stepIndex < it.size() }?.get(stepIndex)?.takeIf { it.isJsonObject }?.asJsonObject?.get("screenshotPath")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            ?: return error("screenshot_not_found", "Screenshot unavailable")
        val bytes = screenshots.load(report.id, path) ?: return error("screenshot_not_found", "Screenshot unavailable")
        return synchronized(screenshotExportLock) {
            try {
                val root = File(cacheDir.canonicalFile, "harness_exports/history")
                if (root.canonicalFile != root || !(root.isDirectory || root.mkdirs())) return@synchronized error("screenshot_unavailable", "Screenshot export unavailable")
                val entries = root.listFiles() ?: return@synchronized error("screenshot_unavailable", "Screenshot export unavailable")
                if (entries.size >= 64 || entries.sumOf { it.length().coerceAtLeast(0) } + bytes.size > 64L * 1024 * 1024)
                    return@synchronized error("screenshot_quota_exceeded", "Screenshot export quota exceeded")
                val file = File.createTempFile("history-", ".png", root)
                try {
                    file.outputStream().use { it.write(bytes) }
                    val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    success(JsonObject().apply {
                        addProperty("relative_path", "harness_exports/history/${file.name}"); addProperty("byte_size", bytes.size)
                        addProperty("sha256", digest); addProperty("media_type", "image/png")
                    })
                } catch (e: Exception) { file.delete(); throw e }
            } catch (_: Exception) { error("screenshot_unavailable", "Screenshot export unavailable") }
        }
    }

    private suspend fun getPerformance(id: String): SoloPiWorkflowResult {
        val internal = findPerformanceId(id)
        val old = legacy.records("performance").singleOrNull { it.id == id }
        if (internal != null && old != null) return error("history_id_conflict", "Legacy and Room history IDs conflict")
        if (old != null) return success(legacy.detail(old))
        if (internal == null) return error("record_not_found", "Performance history record was not found")
        val session = performance.getSession(internal) ?: return error("record_not_found", "Performance history record was not found")
        val snapshots = performance.getHistorySnapshots(internal, MAX_DETAIL_ITEMS)
        val responses = performance.getHistoryResponseEvents(internal)
        val identities = snapshots.asSequence().flatMap { it.processes.orEmpty().asSequence() }
            .filter { it.pid > 0 }.map { it.pid to it.name }.distinct().take(17).toList()
        val allowed = identities.take(16).toSet()
        val boundedSamples = snapshots.map { sample -> PerformanceExportSanitizer.sanitize(sample.copy(
            processes = sample.processes?.filter { (it.pid to it.name) in allowed })) }
        val csv = generatedCsvPreview(session, boundedSamples, responses.take(64))
        val inputTruncated = session.sampleCount > snapshots.size || identities.size > 16 || responses.size > 64
        if (inputTruncated) csv.first.forEach { it.asJsonObject.addProperty("truncated", true) }
        var size = 0
        val samples = JsonArray()
        snapshots.forEach { sample ->
            val json = gson.toJsonTree(PerformanceExportSanitizer.sanitize(sample))
            val bytes = json.toString().toByteArray(Charsets.UTF_8).size
            if (bytes <= MAX_DETAIL_BYTES - size) { samples.add(json); size += bytes }
        }
        return success(performanceSummary(session).apply {
            add("samples", samples)
            addProperty("samplesTruncated", session.sampleCount > samples.size())
            add("generatedCsvPreviews", csv.first)
            addProperty("generatedCsvFilesTruncated", csv.second)
            addProperty("generatedCsvSampleCount", snapshots.size)
            addProperty("generatedCsvSamplesTruncated", session.sampleCount > snapshots.size)
            addProperty("generatedCsvScope", "bounded-samples-processes-responses")
            addProperty("generatedCsvProcessesTruncated", identities.size > 16)
            addProperty("generatedCsvResponseCount", minOf(responses.size, 64))
            addProperty("generatedCsvResponsesTruncated", responses.size > 64)
            addProperty("contentLimitBytes", 512 * 1024)
            add("files", JsonArray().apply {
                csv.first.forEach { element ->
                    val generated = element.asJsonObject
                    val fileName = generated.get("fileName").asString
                    val parts = CSV_FILE.matchEntire(fileName)
                    add(JsonObject().apply {
                        addProperty("fileName", fileName)
                        addProperty("generated", true)
                        addProperty("pathAvailable", false)
                        generated.get("sizeBytes")?.let { add("sizeBytes", it.deepCopy()) }
                        parts?.let {
                            addProperty("name", it.groupValues[1]); addProperty("source", it.groupValues[2])
                            addProperty("startTime", it.groupValues[3].toLong()); addProperty("endTime", it.groupValues[4].toLong())
                        }
                        add("preview", generated.deepCopy().apply {
                            addProperty("charset", "UTF-8")
                            addProperty("truncated", inputTruncated || generated.get("truncated").asBoolean)
                            addProperty("scope", "bounded-samples-processes-responses")
                        })
                    })
                }
            })
            addProperty("filesAvailable", false)
            addProperty("filesScope", "generated-previews-only")
            addProperty("filesTruncated", inputTruncated || csv.second || csv.first.any { it.asJsonObject.get("truncated").asBoolean })
            addProperty("storage", "android-room")
        })
    }

    private suspend fun exportPerformance(id: String): SoloPiWorkflowResult = archiveExportLock.withLock {
        val internal = findPerformanceId(id) ?: return@withLock error("record_not_found", "Performance history record was not found")
        if (!gate.tryStartHistoryDeletion()) return@withLock error("history_busy", "History export is temporarily unavailable")
        var file: File? = null
        var published = false
        try {
            val root = File(cacheDir.canonicalFile, "harness_exports/history-performance")
            if (root.canonicalFile != root || !(root.isDirectory || root.mkdirs()))
                return@withLock error("archive_unavailable", "Performance archive unavailable")
            val entries = root.listFiles() ?: return@withLock error("archive_unavailable", "Performance archive unavailable")
            if (entries.size >= 64 || entries.sumOf { it.length().coerceAtLeast(0) } + MAX_ARCHIVE_BYTES > 64L * 1024 * 1024)
                return@withLock error("archive_quota_exceeded", "Performance archive quota exceeded")
            val archive = File.createTempFile("performance-", ".zip", root)
            file = archive
            val digest = MessageDigest.getInstance("SHA-256")
            val bounded = CodeSandbox.LimitedOutputStream(java.security.DigestOutputStream(archive.outputStream(), digest), MAX_ARCHIVE_BYTES)
            val result = try { performance.exportHistoryCsvZip(internal, bounded, 10_000) } finally { bounded.close() }
            when (result) {
                HistoryArchiveResult.NOT_FOUND -> return@withLock error("record_not_found", "Performance history record was not found")
                HistoryArchiveResult.ACTIVE -> return@withLock error("performance_active", "An active performance session cannot be exported")
                HistoryArchiveResult.TOO_MANY_ITEMS -> return@withLock error("archive_item_limit", "Performance archive exceeds the item limit")
                HistoryArchiveResult.TEXT_LIMIT -> return@withLock error("archive_text_limit", "Performance archive exceeds the text limit")
                HistoryArchiveResult.CHANGED -> return@withLock error("archive_changed", "Performance history changed during export")
                HistoryArchiveResult.EXPORTED -> Unit
            }
            if (bounded.isTruncated) return@withLock error("archive_size_limit", "Performance archive exceeds the size limit")
            val response = success(JsonObject().apply {
                addProperty("relative_path", "harness_exports/history-performance/${archive.name}")
                addProperty("byte_size", archive.length())
                addProperty("sha256", digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) })
                addProperty("media_type", "application/zip")
                addProperty("generated", true)
                addProperty("source", "android-room")
            })
            published = true
            response
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error("archive_unavailable", "Performance archive unavailable")
        } finally {
            if (!published) file?.delete()
            gate.finishHistoryDeletion()
        }
    }

    private fun generatedCsvPreview(session: PerformanceSessionEntity, snapshots: List<com.alipay.pi.data.model.PerformanceSnapshot>, responses: List<com.alipay.pi.data.db.PerformanceResponseEventEntity>): Pair<JsonArray, Boolean> {
        val result = JsonArray()
        val archive = ByteArrayOutputStream()
        PerformanceCsvArchive.write(archive, session, snapshots, responses, "{}")
        var total = 0
        var truncated = false
        ZipInputStream(ByteArrayInputStream(archive.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "network-counter-status.json") {
                    val status = runCatching {
                        val buffer = ByteArray(4097)
                        var length = 0
                        while (length < buffer.size) {
                            val count = zip.read(buffer, length, buffer.size - length)
                            if (count < 0) break
                            if (count == 0) continue
                            length += count
                        }
                        val bytes = buffer.copyOf(length)
                        require(bytes.size <= 4096)
                        JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject
                    }.getOrNull()
                    if (status != null) result.forEach { element ->
                        val item = element.asJsonObject
                        val name = item.get("fileName").asString
                        val key = when {
                            name.startsWith("sessionDeviceRx_") -> "rx"
                            name.startsWith("sessionDeviceTx_") -> "tx"
                            else -> null
                        }
                        key?.let { status.getAsJsonObject(it)?.let { info -> item.add("counterStatus", info.deepCopy()) } }
                    }
                    continue
                }
                if (!entry.name.endsWith(".csv")) continue
                if (result.size() >= 64 || total >= 512 * 1024) { truncated = true; break }
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                val limit = minOf(64 * 1024, 512 * 1024 - total)
                while (bytes.size() <= limit) {
                    val n = zip.read(buffer, 0, minOf(buffer.size, limit + 1 - bytes.size()))
                    if (n <= 0) break
                    bytes.write(buffer, 0, n)
                }
                val content = bytes.toByteArray()
                total += minOf(content.size, limit)
                result.add(JsonObject().apply {
                    addProperty("fileName", entry.name); addProperty("generated", true); addProperty("pathAvailable", false)
                    addProperty("text", String(content, 0, minOf(content.size, limit), Charsets.UTF_8))
                    addProperty("truncated", content.size > limit)
                    if (content.size <= limit) addProperty("sizeBytes", content.size)
                    addProperty("contentLimitBytes", limit)
                })
            }
        }
        return result to truncated
    }

    private suspend fun delete(params: Map<String, String>, action: String): SoloPiWorkflowResult {
        val kind = if (action == "deleteReplay") "replay" else "performance"
        val requestId = requireRequestId(params["requestId"])
        val id = requireId(params["id"], kind)
        if (params["confirmId"] != id) return error("confirmation_mismatch", "Parameter 'confirmId' must exactly match 'id'")
        synchronized(receiptLock) {
            val existing = receipts[requestId]
            if (existing != null) {
                if (existing.get("action").asString != action || existing.get("id").asString != id) {
                    return error("request_id_conflict", "The requestId is already associated with another mutation")
                }
                return receiptResult(existing.deepCopy())
            }
            if (receipts.size >= 64) {
                // Never evict a mutation still running; its caller must receive a terminal receipt.
                val evict = receipts.entries.firstOrNull { it.value.get("state").asString != "in_progress" }
                    ?: return error("receipt_capacity_exceeded", "Too many history mutations are in progress")
                receipts.remove(evict.key)
            }
            receipts[requestId] = JsonObject().apply {
                addProperty("success", true); addProperty("requestId", requestId); addProperty("action", action)
                addProperty("kind", kind); addProperty("id", id); addProperty("state", "in_progress")
                addProperty("requestedAt", System.currentTimeMillis())
            }
        }
        // Code security: once accepted, complete the bounded mutation and publish its receipt even if the caller disconnects.
        return withContext(NonCancellable + Dispatchers.IO) {
            var deletedFiles = 0
            val failure = try {
                val old = legacy.records(kind).singleOrNull { it.id == id }
                if (old == null) {
                    if (kind == "replay") deleteReplay(id) else deletePerformance(id)
                } else {
                    val collision = if (kind == "replay") findReplay(id) != null else findPerformanceId(id) != null
                    if (collision) "history_id_conflict" to "Legacy and Room history IDs conflict"
                    else if (kind == "replay" && !gate.tryStartHistoryDeletion()) "replay_active" to "An active replay prevents history deletion"
                    else if (kind == "performance" && !gate.tryStartPerformanceHistoryDeletion()) "performance_active" to "An active performance session prevents history deletion"
                    else try {
                        if (kind == "performance" && performance.runningSession() != null) "performance_active" to "An active performance session prevents history deletion"
                        else {
                            val result = legacy.deleteRecord(old)
                            deletedFiles = result.deletedFiles
                            if (result.success) null else (result.error ?: "delete_failed") to "Unable to delete legacy history record"
                        }
                    } finally {
                        if (kind == "replay") gate.finishHistoryDeletion() else gate.finishPerformanceHistoryDeletion()
                    }
                }
            } catch (_: Exception) { "delete_failed" to "Unable to delete history record" }
            val receipt = synchronized(receiptLock) {
                val value = requireNotNull(receipts[requestId]).deepCopy()
                value.addProperty("success", failure == null)
                value.addProperty("state", if (failure == null) "completed" else "failed")
                value.addProperty("deleted", failure == null)
                value.addProperty("deletedFiles", deletedFiles)
                value.addProperty("completedAt", System.currentTimeMillis())
                if (failure != null) { value.addProperty("errorCode", failure.first); value.addProperty("error", failure.second) }
                receipts[requestId] = value
                value.deepCopy()
            }
            receiptResult(receipt)
        }
    }

    private suspend fun deleteReplay(id: String): Pair<String, String>? {
        if (legacy.records("replay").any { it.id == id }) return "legacy_read_only" to "Legacy history is read-only"
        if (!gate.tryStartHistoryDeletion()) return "replay_active" to "An active replay prevents history deletion"
        try {
            val entry = findReplay(id) ?: return "record_not_found" to "Replay history record was not found"
            // Code security: only stable, direct-child evidence names can reach deletion sinks.
            if (entry.run != null) {
                if (!SAFE_STORAGE_ID.matches(entry.run.id) || tests.getReportsByRun(entry.run.id).any { !SAFE_STORAGE_ID.matches(it.id) }) {
                    return "unsafe_record" to "History contains an unsafe evidence identifier"
                }
                tests.deleteRun(entry.run.id)
            } else {
                val report = requireNotNull(entry.report)
                if (!SAFE_STORAGE_ID.matches(report.id)) return "unsafe_record" to "History contains an unsafe evidence identifier"
                tests.deleteReport(report.id)
            }
            return null
        } finally { gate.finishHistoryDeletion() }
    }

    private suspend fun deletePerformance(id: String): Pair<String, String>? {
        if (legacy.records("performance").any { it.id == id }) return "legacy_read_only" to "Legacy history is read-only"
        val internal = findPerformanceId(id) ?: return "record_not_found" to "Performance history record was not found"
        // Code security: the running-session check and delete are one SQLite statement.
        if (performance.deleteHistoryIfIdle(internal) == 1) return null
        return if (performance.getSession(internal) == null) "record_not_found" to "Performance history record was not found"
        else "performance_active" to "An active performance session prevents history deletion"
    }

    private fun mutationStatus(requestId: String): SoloPiWorkflowResult {
        val receipt = synchronized(receiptLock) { receipts[requestId]?.deepCopy() }
            ?: return error("receipt_not_found", "Mutation receipt was not found")
        return success(JsonObject().apply {
            addProperty("requestId", requestId); addProperty("state", receipt.get("state").asString); add("mutation", receipt)
        })
    }

    private suspend fun findReplay(id: String): ReplayEntry? {
        tests.getHistoryRunIds().firstOrNull { stableId("replay", "run:$it") == id }?.let {
            return tests.getRunEntity(it)?.let { run -> ReplayEntry(run.createdAt, run = run) }
        }
        tests.getUnassociatedHistoryIds().firstOrNull { stableId("replay", "report:$it") == id }?.let {
            return tests.getReport(it)?.let { report -> ReplayEntry(report.createdAt, report = report) }
        }
        return null
    }

    private suspend fun findPerformanceId(id: String): String? =
        performance.getHistorySessionIds().firstOrNull { stableId("performance", "session:$it") == id }

    private fun replaySummary(entry: ReplayEntry) = JsonObject().apply {
        addProperty("id", stableId("replay", entry.internalId)); addProperty("kind", "replay")
        addProperty("modifiedAt", entry.createdAt); addProperty("pathAvailable", false)
        addProperty("metadataAvailable", true); addProperty("caseName", entry.run?.name ?: entry.report?.caseName)
        addProperty("startTime", entry.createdAt - (entry.run?.durationMs ?: entry.report?.durationMs ?: 0L))
        addProperty("timeSource", "recorded_at_minus_duration")
        addProperty("status", entry.run?.status ?: entry.report?.status); addProperty("endTime", entry.createdAt)
        addProperty("storageUnit", if (entry.run != null) "run" else "unassociated-report")
    }

    private fun reportSummary(report: TestReportEntity, protectedCaller: Boolean) = JsonObject().apply {
        addProperty("caseName", report.caseName.take(200)); addProperty("status", report.status.take(64))
        addProperty("totalSteps", report.totalSteps); addProperty("passedSteps", report.passedSteps)
        addProperty("failedSteps", report.failedSteps); addProperty("durationMs", report.durationMs)
        addProperty("iterationIndex", report.iterationIndex); addProperty("createdAt", report.createdAt)
        addProperty("errorAvailable", !report.errorMsg.isNullOrBlank())
        val raw = report.stepsResultJson
        val parsed = if (raw.length <= MAX_DETAIL_BYTES && raw.toByteArray(Charsets.UTF_8).size <= MAX_DETAIL_BYTES) {
            runCatching { JsonParser.parseString(raw).takeIf { it.isJsonArray }?.asJsonArray }.getOrNull()
        } else null
        val steps = JsonArray()
        parsed?.take(MAX_DETAIL_ITEMS)?.forEachIndexed { stepIndex, element ->
            if (element.isJsonObject) {
                val original = element.asJsonObject
                steps.add(JsonObject().apply {
                    addProperty("stepIndex", stepIndex)
                    listOf("stepId", "toolName", "status").forEach { key ->
                        original.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                            ?.asString?.take(200)?.let { addProperty(key, it) }
                    }
                    original.get("durationMs")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                        ?.let { runCatching { it.asLong }.getOrNull() }?.let { addProperty("durationMs", it) }
                    original.get("attemptCount")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                        ?.let { runCatching { it.asInt }.getOrNull() }?.takeIf { it > 0 }?.let { addProperty("attemptCount", it) }
                    if (protectedCaller) {
                        original.get("resolvedStepOmitted")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
                            ?.let { addProperty("resolvedStepOmitted", it.asBoolean) }
                        val snapshot = original.get("resolvedStepJson")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                        if (snapshot != null && snapshot.toByteArray(Charsets.UTF_8).size <= 16 * 1024 && ImportJsonDepth.isAllowed(snapshot)) {
                            runCatching { JsonParser.parseString(snapshot).takeIf { it.isJsonObject }?.asJsonObject }
                                .getOrNull()?.let { add("resolvedStep", it) }
                        }
                    }
                    addProperty("detailsRedacted", true)
                })
            }
        }
        add("steps", steps)
        addProperty("stepDetailsAvailable", parsed != null)
        addProperty("stepsTruncated", parsed == null || parsed.size() > steps.size())
    }

    private fun performanceSummary(session: PerformanceSessionEntity) = JsonObject().apply {
        addProperty("id", stableId("performance", "session:${session.id}")); addProperty("kind", "performance")
        addProperty("modifiedAt", session.endedAt ?: session.startedAt); addProperty("pathAvailable", false)
        addProperty("name", session.name); addProperty("targetApp", session.targetPackage)
        addProperty("status", session.status); addProperty("startTime", session.startedAt)
        session.endedAt?.let { addProperty("endTime", it) }
        addProperty("sampleCount", session.sampleCount); addProperty("filesAvailable", false)
        add("metrics", JsonArray().apply { session.selectedItems?.split(',')?.filter(String::isNotBlank)?.forEach { add(it) } })
        addProperty("metricsTruncated", false)
    }

    private fun stableId(kind: String, internalId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$kind\u0000$internalId".toByteArray(Charsets.UTF_8))
        return kind + "-" + digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
    private fun requireId(id: String?, kind: String): String {
        if (id.isNullOrEmpty()) throw HistoryError("missing_id", "Parameter 'id' is required")
        if (!Regex("^$kind-[0-9a-f]{64}$").matches(id)) throw HistoryError("invalid_id", "Parameter 'id' is invalid")
        return id
    }
    private fun requireRequestId(id: String?): String {
        if (id.isNullOrEmpty()) throw HistoryError("missing_request_id", "Parameter 'requestId' is required")
        if (!REQUEST_ID.matches(id)) throw HistoryError("invalid_request_id", "Parameter 'requestId' is invalid")
        return id
    }
    private fun limit(raw: String?): Int {
        if (raw.isNullOrEmpty()) return 100
        return raw.toIntOrNull()?.takeIf { it in 1..500 }
            ?: throw HistoryError("invalid_limit", "Parameter 'limit' must be an integer between 1 and 500")
    }
    private fun receiptResult(receipt: JsonObject): SoloPiWorkflowResult {
        val ok = receipt.get("success").asBoolean
        return SoloPiWorkflowResult(ok, "history", receipt.get("state").asString,
            if (ok) "History mutation" else receipt.get("error").asString,
            if (ok) null else receipt.get("errorCode").asString, receipt)
    }
    private fun success(data: JsonObject) = SoloPiWorkflowResult(true, "history", "completed", "History query", data = data)
    private fun error(code: String, message: String) = SoloPiWorkflowResult(false, "history", "failed", message, code)
    private data class ReplayEntry(val createdAt: Long, val run: TestRunEntity? = null, val report: TestReportEntity? = null) {
        val internalId: String get() = run?.let { "run:${it.id}" } ?: "report:${requireNotNull(report).id}"
    }
    private class HistoryError(val code: String, message: String) : IllegalArgumentException(message)
    private companion object {
        val REQUEST_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
        val SAFE_STORAGE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
        val CSV_FILE = Regex("^([^_]+)_([^_]+)_(\\d+)_(\\d+)\\.csv$")
        const val MAX_DETAIL_ITEMS = 64
        const val MAX_DETAIL_BYTES = 256 * 1024
        const val MAX_ARCHIVE_BYTES = 16 * 1024 * 1024
    }
}
