package com.alipay.pi.data.repository

import com.alipay.pi.data.db.PerformanceSampleDao
import com.alipay.pi.data.db.PerformanceSampleEntity
import com.alipay.pi.data.db.PerformanceResponseEventDao
import com.alipay.pi.data.db.PerformanceResponseEventEntity
import com.alipay.pi.data.db.PerformanceResetEventDao
import com.alipay.pi.data.db.PerformanceResetEventEntity
import com.alipay.pi.data.db.PerformanceSessionDao
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.ProcessPerformance
import com.google.gson.reflect.TypeToken
import com.alipay.pi.testing.PerformanceCollector
import com.alipay.pi.testing.ResponseTimeEventDraft
import com.alipay.pi.testing.PerformanceCsvArchive
import com.alipay.pi.testing.PerformanceExportSanitizer
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import java.io.OutputStream

internal enum class HistoryArchiveResult { EXPORTED, NOT_FOUND, ACTIVE, TOO_MANY_ITEMS, TEXT_LIMIT, CHANGED }

@Singleton
class PerformanceSessionRepository @Inject constructor(
    private val sessionDao: PerformanceSessionDao,
    private val sampleDao: PerformanceSampleDao,
    private val responseEventDao: PerformanceResponseEventDao,
    private val gson: Gson,
    private val resetEventDao: PerformanceResetEventDao
) {
    private val recovery = Mutex()
    private var recoveredInProcess = false

    suspend fun recoverInterruptedOnStartup() = recovery.withLock {
        if (!recoveredInProcess) {
            markInterruptedSessions("Controller process restarted during collection")
            recoveredInProcess = true
        }
    }

    fun observeSessions(): Flow<List<PerformanceSessionEntity>> = sessionDao.observeAll()

    fun observeSnapshots(sessionId: String): Flow<List<PerformanceSnapshot>> =
        sampleDao.observeBySession(sessionId).map { samples ->
            val coroutine = currentCoroutineContext()
            samples.map { sample -> coroutine.ensureActive(); sample.toModel() }
        }.flowOn(Dispatchers.Default)

    fun observeResponseEvents(sessionId: String): Flow<List<PerformanceResponseEventEntity>> =
        responseEventDao.observeBySession(sessionId)

    fun observeResetEvents(sessionId: String): Flow<List<PerformanceResetEventEntity>> =
        resetEventDao.observeBySession(sessionId)

    suspend fun recordReset(sessionId: String, metric: String): PerformanceResetEventEntity? =
        resetEventDao.recordIfRunning(sessionId, metric, System.currentTimeMillis())

    suspend fun createSession(session: PerformanceSessionEntity) = sessionDao.upsert(session)

    suspend fun appendSnapshot(sessionId: String, snapshot: PerformanceCollector.Snapshot, metricKey: String? = null) {
        require(metricKey == null || metricKey in com.alipay.pi.testing.PerformanceMetrics.all)
        sampleDao.insertAndRefreshCount(snapshot.toEntity(sessionId, metricKey))
    }

    suspend fun appendResponseEvents(events: List<ResponseTimeEventDraft>) {
        if (events.isEmpty()) return
        responseEventDao.insertAll(events.map { event ->
            PerformanceResponseEventEntity(
                sessionId = event.sessionId,
                clickedAtMs = event.clickedAtMs,
                sourceLabel = event.sourceLabel,
                responseTimeMs = event.responseTimeMs,
                refreshTimeMs = event.refreshTimeMs,
                changeEventCount = event.changeEventCount
            )
        })
    }

    suspend fun finishSession(id: String, status: String, errorMsg: String? = null) {
        sessionDao.finish(id, status, System.currentTimeMillis(), errorMsg)
    }

    suspend fun markInterruptedSessions(reason: String) {
        sessionDao.markRunningInterrupted(System.currentTimeMillis(), reason)
    }

    suspend fun recentSessions(limit: Int = 20): List<PerformanceSessionEntity> =
        sessionDao.getRecent(limit.coerceIn(1, 100))

    suspend fun getHistorySessions(limit: Int) = sessionDao.getRecent(limit.coerceIn(1, 500))
    suspend fun countHistorySessions() = sessionDao.countHistory()
    suspend fun getHistorySessionIds() = sessionDao.getHistoryIds()
    suspend fun deleteHistoryIfIdle(id: String) = sessionDao.deleteHistoryIfIdle(id)
    suspend fun getHistorySnapshots(id: String, limit: Int) =
        sampleDao.getHistoryBySession(id, limit.coerceIn(1, 64)).map { it.toModel() }

    suspend fun runningSession(): PerformanceSessionEntity? = sessionDao.getRunning()

    suspend fun latestWorkflowSession(): PerformanceSessionEntity? = sessionDao.getLatestWorkflow()

    suspend fun getSession(id: String): PerformanceSessionEntity? = sessionDao.getById(id)

    suspend fun getSnapshots(id: String): List<PerformanceSnapshot> =
        sampleDao.getBySession(id).map { it.toModel() }

    suspend fun latestSnapshot(id: String): PerformanceSnapshot? = sampleDao.getLatest(id)?.toModel()

    suspend fun latestMetricSnapshots(id: String): Map<String, PerformanceSnapshot> =
        com.alipay.pi.testing.PerformanceMetrics.all.mapNotNull { metric ->
            sampleDao.getLatestMetric(id, metric)?.let { metric to it.toModel() }
        }.toMap()

    suspend fun getResponseEvents(id: String): List<PerformanceResponseEventEntity> =
        responseEventDao.getBySession(id)

    suspend fun getHistoryResponseEvents(id: String) = responseEventDao.getHistoryBySession(id, 65)

    suspend fun latestResponseEvent(id: String): PerformanceResponseEventEntity? = responseEventDao.getLatest(id)

    suspend fun deleteSession(id: String) = sessionDao.delete(id)

    suspend fun exportSessionJson(id: String): String? {
        val session = getSession(id) ?: return null
        val samples = getSnapshots(id).map(PerformanceExportSanitizer::sanitize)
        val resets = exportResetEvents(id, samples)
        return sessionJson(session, samples, getResponseEvents(id), resets)
    }

    /** Writes a CSV archive for the same snapshot as its embedded JSON; returns false if missing. */
    suspend fun exportSessionCsvZip(id: String, output: OutputStream): Boolean {
        val session = getSession(id) ?: return false
        val samples = getSnapshots(id).map(PerformanceExportSanitizer::sanitize)
        val responses = getResponseEvents(id)
        val resets = exportResetEvents(id, samples)
        PerformanceCsvArchive.write(output, session, samples, responses, sessionJson(session, samples, responses, resets), resets)
        return true
    }

    /** Full bounded history export; never silently truncates samples or response events. */
    internal suspend fun exportHistoryCsvZip(id: String, output: OutputStream, maxItems: Int,
                                            maxTextBytes: Long = 8L * 1024 * 1024): HistoryArchiveResult {
        require(maxItems in 1..10_000)
        require(maxTextBytes in 1..8L * 1024 * 1024)
        val session = getSession(id) ?: return HistoryArchiveResult.NOT_FOUND
        if (session.status == PerformanceSessionStatus.RUNNING) return HistoryArchiveResult.ACTIVE
        if (session.sampleCount < 0) return HistoryArchiveResult.CHANGED
        if (session.sampleCount > maxItems) return HistoryArchiveResult.TOO_MANY_ITEMS
        val processBytes = sampleDao.historyProcessTextBytes(id)
        val labelBytes = responseEventDao.historySourceTextBytes(id)
        if (processBytes < 0 || labelBytes < 0 || processBytes > maxTextBytes || labelBytes > maxTextBytes - processBytes)
            return HistoryArchiveResult.TEXT_LIMIT
        val rawSamples = sampleDao.getHistoryBySession(id, maxItems + 1)
        val responses = responseEventDao.getHistoryBySession(id, maxItems + 1)
        if (rawSamples.size > maxItems || responses.size > maxItems) return HistoryArchiveResult.TOO_MANY_ITEMS
        var loadedTextBytes = 0L
        for (text in rawSamples.asSequence().mapNotNull { it.processesJson } + responses.asSequence().mapNotNull { it.sourceLabel }) {
            val bytes = text.toByteArray(Charsets.UTF_8).size.toLong()
            if (bytes > maxTextBytes - loadedTextBytes) return HistoryArchiveResult.TEXT_LIMIT
            loadedTextBytes += bytes
        }
        if (getSession(id) != session || rawSamples.size != session.sampleCount) return HistoryArchiveResult.CHANGED
        val samples = rawSamples.map { PerformanceExportSanitizer.sanitize(it.toModel()) }
        val resets = exportResetEvents(id, samples)
        PerformanceCsvArchive.write(output, session, samples, responses, sessionJson(session, samples, responses, resets), resets)
        return HistoryArchiveResult.EXPORTED
    }

    private suspend fun exportResetEvents(sessionId: String, samples: List<PerformanceSnapshot>): List<PerformanceResetEventEntity> {
        val lastSampleId = samples.mapNotNull { it.sampleId }.maxOrNull() ?: 0L
        return resetEventDao.getBySession(sessionId).filter { it.afterSampleId <= lastSampleId }
    }

    private fun sessionJson(session: PerformanceSessionEntity, samples: List<PerformanceSnapshot>,
                            responses: List<PerformanceResponseEventEntity>, resets: List<PerformanceResetEventEntity>): String {
        val root = JsonObject().apply {
            addProperty("schemaVersion", 1)
            add("session", gson.toJsonTree(session))
            add("samples", gson.toJsonTree(samples))
            add("responseEvents", gson.toJsonTree(responses))
            if (resets.isNotEmpty()) add("resetEvents", gson.toJsonTree(resets))
        }
        return gson.toJson(root)
    }

    private fun PerformanceCollector.Snapshot.toEntity(sessionId: String, metricKey: String?) = PerformanceSampleEntity(
        sessionId = sessionId,
        metricKey = metricKey,
        timestampMs = timestampMs,
        appPssMb = appPssMb,
        appPrivateDirtyMb = appPrivateDirtyMb,
        processVmSizeMb = processVmSizeMb,
        processVmRssMb = processVmRssMb,
        processThreadCount = processThreadCount,
        totalMemMb = totalMemMb,
        availMemMb = availMemMb,
        appCpuPercent = appCpuPercent,
        totalCpuPercent = totalCpuPercent,
        fps = fps,
        jankyFrames = jankyFrames,
        totalFrames = totalFrames,
        windowJankyFrames = windowJankyFrames,
        windowMaxFrameMs = windowMaxFrameMs,
        windowJankPercent = windowJankPercent,
        frameSampledAtMs = frameSampledAtMs,
        frameActivity = frameActivity,
        legacyFpsEstimate = legacyFpsEstimate,
        legacyJankyFrames = legacyJankyFrames,
        legacyMaxFrameMs = legacyMaxFrameMs,
        legacyJankPercent = legacyJankPercent,
        processesJson = processes?.let(gson::toJson),
        rxSpeedKbS = rxSpeedKbS,
        txSpeedKbS = txSpeedKbS,
        deviceRxBytes = deviceRxBytes,
        deviceTxBytes = deviceTxBytes,
        appUidRxBytes = appUidRxBytes,
        appUidTxBytes = appUidTxBytes,
        appUidTrafficSampledAtMs = appUidTrafficSampledAtMs,
        appUidTrafficPartial = appUidTrafficPartial,
        appUidTrafficSource = appUidTrafficSource,
        appUidRxSpeedKbS = appUidRxSpeedKbS,
        appUidTxSpeedKbS = appUidTxSpeedKbS,
        batteryCurrentMa = batteryCurrentMa,
        batteryVoltageMv = batteryVoltageMv,
        batteryPowerMw = batteryPowerMw,
        batteryTemperatureC = batteryTemperatureC,
        cpuTemperatureC = cpuTemperatureC,
        collectionMethod = collectionMethod
    )

    private fun PerformanceSampleEntity.toModel() = PerformanceSnapshot(
        timestampMs = timestampMs,
        sampleId = id,
        metricKey = metricKey,
        stepId = null,
        appPssMb = appPssMb,
        appPrivateDirtyMb = appPrivateDirtyMb,
        processVmSizeMb = processVmSizeMb,
        processVmRssMb = processVmRssMb,
        processThreadCount = processThreadCount,
        totalMemMb = totalMemMb,
        availMemMb = availMemMb,
        appCpuPercent = appCpuPercent,
        totalCpuPercent = totalCpuPercent,
        fps = fps,
        jankyFrames = jankyFrames,
        totalFrames = totalFrames,
        windowJankyFrames = windowJankyFrames,
        windowMaxFrameMs = windowMaxFrameMs,
        windowJankPercent = windowJankPercent,
        frameSampledAtMs = frameSampledAtMs,
        frameActivity = frameActivity,
        legacyFpsEstimate = legacyFpsEstimate,
        legacyJankyFrames = legacyJankyFrames,
        legacyMaxFrameMs = legacyMaxFrameMs,
        legacyJankPercent = legacyJankPercent,
        processes = processesJson?.let { json ->
            runCatching { gson.fromJson<List<ProcessPerformance>>(json, object : TypeToken<List<ProcessPerformance>>() {}.type) }.getOrNull()
        },
        rxSpeedKbS = rxSpeedKbS,
        txSpeedKbS = txSpeedKbS,
        deviceRxBytes = deviceRxBytes,
        deviceTxBytes = deviceTxBytes,
        appUidRxBytes = appUidRxBytes,
        appUidTxBytes = appUidTxBytes,
        appUidTrafficSampledAtMs = appUidTrafficSampledAtMs,
        appUidTrafficPartial = appUidTrafficPartial,
        appUidTrafficSource = appUidTrafficSource,
        appUidRxSpeedKbS = appUidRxSpeedKbS,
        appUidTxSpeedKbS = appUidTxSpeedKbS,
        batteryCurrentMa = batteryCurrentMa,
        batteryVoltageMv = batteryVoltageMv,
        batteryPowerMw = batteryPowerMw,
        batteryTemperatureC = batteryTemperatureC,
        cpuTemperatureC = cpuTemperatureC,
        collectionMethod = collectionMethod
    )
}
