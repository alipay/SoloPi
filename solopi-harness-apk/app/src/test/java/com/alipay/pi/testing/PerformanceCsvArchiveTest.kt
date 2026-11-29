package com.alipay.pi.testing

import com.alipay.pi.data.db.PerformanceResponseEventEntity
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.ProcessPerformance
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceCsvArchiveTest {
    @Test fun resetNetworkStatusMarksTrailingSamplingGapUnavailable() {
        val session = PerformanceSessionEntity(id = "gap", name = "gap", targetPackage = "fixture", sampleIntervalMs = 1000, startedAt = 1000, endedAt = 4000)
        val samples = listOf(PerformanceSnapshot(timestampMs = 1000, sampleId = 1, metricKey = "Network", deviceRxBytes = 100),
            PerformanceSnapshot(timestampMs = 2000, sampleId = 2, metricKey = "Network", deviceRxBytes = null))
        val reset = com.alipay.pi.data.db.PerformanceResetEventEntity(id = 1, sessionId = "gap", metric = "Network", afterSampleId = 0, requestedAtMs = 1)
        val output = ByteArrayOutputStream()
        PerformanceCsvArchive.write(output, session, samples, emptyList(), "{}", listOf(reset))
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8) }
        }
        val status = JsonParser.parseString(entries.getValue("network-counter-status.json")).asJsonObject
        assertTrue(status.getAsJsonObject("rx").get("counterUnavailable").asBoolean)
    }
    @Test fun networkResetExportsSeparateDeviceUidAndProcessBaselines() {
        val session = PerformanceSessionEntity(id = "network-reset", name = "network", targetPackage = "fixture",
            sampleIntervalMs = 1000, startedAt = 1000, endedAt = 5000)
        val samples = listOf(0, 1, 2, 3).map { index -> PerformanceSnapshot(
            timestampMs = 1000L + index * 1000L, sampleId = index + 1L, metricKey = "Network",
            deviceRxBytes = 1000L + index * 1024L, deviceTxBytes = 2000L + index * 1024L,
            appUidRxBytes = index * 100L, appUidTxBytes = index * 200L,
            processes = listOf(ProcessPerformance(pid = 7, name = "fixture", wlanNamespaceRxKb = index * 2f, wlanNamespaceTxKb = index * 3f))
        ) }
        val reset = com.alipay.pi.data.db.PerformanceResetEventEntity(id = 1, sessionId = session.id, metric = "Network", afterSampleId = 2, requestedAtMs = 2500)
        val output = ByteArrayOutputStream()
        PerformanceCsvArchive.write(output, session, samples, emptyList(), "{}", listOf(reset))
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8) }
        }
        assertEquals("RecordTime,sessionDeviceRx(KB),extra,SimpleTime\n1000,0.0,,0.0\n2000,1.0,,1.0\n3000,0.0,,2.0\n4000,1.0,,3.0\n", entries["sessionDeviceRx_Network_1000_5000.csv"])
        assertEquals("RecordTime,resetAppUidRx(bytes),extra,SimpleTime\n1000,0.0,,0.0\n2000,100.0,,1.0\n3000,0.0,,2.0\n4000,100.0,,3.0\n", entries["resetAppUidRx_Network_1000_5000.csv"])
        assertEquals("RecordTime,pid7p0-resetWlanNamespaceRx(KB),extra,SimpleTime\n1000,0.0,,0.0\n2000,2.0,,1.0\n3000,0.0,,2.0\n4000,2.0,,3.0\n", entries["pid7p0-resetWlanNamespaceRx_Network_1000_5000.csv"])
        assertTrue(entries.getValue("appUidRx_Network_1000_5000.csv").contains("4000,300"))
    }
    @Test fun batteryAverageRestartsAtResetWithoutLosingEarlierSamples() {
        val session = PerformanceSessionEntity(id = "average", name = "average", targetPackage = "fixture",
            sampleIntervalMs = 1000, startedAt = 1000, endedAt = 5000)
        val samples = listOf(2f, 4f, 10f, 14f).mapIndexed { index, value ->
            PerformanceSnapshot(timestampMs = (index + 1L) * 1000, sampleId = index + 1L, batteryCurrentMa = value)
        }
        val reset = com.alipay.pi.data.db.PerformanceResetEventEntity(id = 1, sessionId = "average", metric = "Battery", afterSampleId = 2, requestedAtMs = 2500)
        val output = ByteArrayOutputStream()
        PerformanceCsvArchive.write(output, session, samples, emptyList(), "{}", listOf(reset))
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8) }
        }
        assertEquals("RecordTime,batteryAverageCurrent(mA),extra,SimpleTime\n1000,2.0,,0.0\n2000,3.0,,1.0\n3000,10.0,,2.0\n4000,12.0,,3.0\n",
            entries["batteryAverageCurrent_Battery_1000_5000.csv"])
    }
    @Test fun deviceUsedMemoryExportUsesOnlyValidCompleteMemorySamples() {
        val session = PerformanceSessionEntity(id = "memory", name = "memory", targetPackage = "fixture",
            sampleIntervalMs = 1000, startedAt = 1000, endedAt = 6000)
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 2000, metricKey = "Memory", totalMemMb = 4000, availMemMb = 1500),
            PerformanceSnapshot(timestampMs = 3000, metricKey = "Memory", totalMemMb = 4000),
            PerformanceSnapshot(timestampMs = 4000, metricKey = "Memory", totalMemMb = 4000, availMemMb = 4001),
            PerformanceSnapshot(timestampMs = 5000, metricKey = "Memory", totalMemMb = 4000, availMemMb = 4000))
        val output = ByteArrayOutputStream()
        PerformanceCsvArchive.write(output, session, samples, emptyList(), "{}")
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8) }
        }
        assertEquals("RecordTime,deviceUsedMemory(MB),extra,SimpleTime\n2000,2500,,1.0\n5000,0,,4.0\n",
            entries["deviceUsedMemory_Memory_1000_6000.csv"])
    }
    @Test fun metricExportsFollowActualSampleTimes() {
        val session = PerformanceSessionEntity(id = "ordered", name = "ordered", targetPackage = "fixture",
            sampleIntervalMs = 1000, startedAt = 1000, endedAt = 5000)
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 3000, frameSampledAtMs = 2900, fps = 50, appUidTrafficSampledAtMs = 2800, appUidRxBytes = 2),
            PerformanceSnapshot(timestampMs = 4000, frameSampledAtMs = 2200, fps = 60, appUidTrafficSampledAtMs = 2300, appUidRxBytes = 1)
        )
        val output = ByteArrayOutputStream()
        PerformanceCsvArchive.write(output, session, samples, emptyList(), "{}")
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8) }
        }
        assertEquals("RecordTime,windowFpsEstimate(fps),extra,SimpleTime\n2200,60,,1.2\n2900,50,,1.9\n", entries["windowFpsEstimate_FPS_1000_5000.csv"])
        assertEquals("RecordTime,appUidRx(bytes),extra,SimpleTime\n2300,1,,1.3\n2800,2,,1.8\n", entries["appUidRx_Network_1000_5000.csv"])
    }

    @Test fun deviceTrafficExportStartsAtFirstObservedCounterAndStopsOnReset() {
        val session = PerformanceSessionEntity(id = "network", name = "network", targetPackage = "fixture",
            sampleIntervalMs = 1000, startedAt = 1000, endedAt = 6000)
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 3000, deviceRxBytes = 4096, deviceTxBytes = null),
            PerformanceSnapshot(timestampMs = 2000, deviceRxBytes = 1024, deviceTxBytes = 500),
            PerformanceSnapshot(timestampMs = 4000, deviceRxBytes = 200, deviceTxBytes = 1524),
            PerformanceSnapshot(timestampMs = 5000, deviceRxBytes = 8192, deviceTxBytes = 2548)
        )
        val output = ByteArrayOutputStream()
        PerformanceCsvArchive.write(output, session, samples, emptyList(), "{}")
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8) }
        }
        assertEquals("RecordTime,sessionDeviceRx(KB),extra,SimpleTime\n2000,0.0,,1.0\n3000,3.0,,2.0\n", entries["sessionDeviceRx_Network_1000_6000.csv"])
        assertEquals("RecordTime,sessionDeviceTx(KB),extra,SimpleTime\n2000,0.0,,1.0\n", entries["sessionDeviceTx_Network_1000_6000.csv"])
        assertTrue(entries.getValue("deviceRx_Network_1000_6000.csv").contains("4000,200"))
        val status = JsonParser.parseString(entries.getValue("network-counter-status.json")).asJsonObject
        assertTrue(status.getAsJsonObject("rx").get("counterReset").asBoolean)
        assertEquals(4000L, status.getAsJsonObject("rx").get("resetTimestampMs").asLong)
        assertFalse(status.getAsJsonObject("tx").get("counterReset").asBoolean)
        assertTrue(status.getAsJsonObject("tx").get("counterUnavailable").asBoolean)
    }
    @Test fun legacyFrameEstimatesExportWithFrameTimestamp() {
        val session = PerformanceSessionEntity(id = "legacy", name = "legacy", targetPackage = "fixture",
            sampleIntervalMs = 1000, startedAt = 1000, endedAt = 3000)
        val sample = PerformanceSnapshot(timestampMs = 2500, frameSampledAtMs = 2000, frameActivity = "org.example/org.example.Home",
            legacyFpsEstimate = 57, legacyJankyFrames = 2, legacyMaxFrameMs = 50, legacyJankPercent = 66.5f)
        val output = ByteArrayOutputStream()
        PerformanceCsvArchive.write(output, session, listOf(sample), emptyList(), "{}")
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(entries.getValue("legacyFpsEstimate_FPS_1000_3000.csv").contains("2000,57,org.example/org.example.Home,1.0"))
        assertTrue(entries.getValue("legacyJankyFrames_FPS_1000_3000.csv").contains("2000,2"))
        assertTrue(entries.getValue("legacyMaxFrame_FPS_1000_3000.csv").contains("2000,50"))
        assertTrue(entries.getValue("legacyJankPercent_FPS_1000_3000.csv").contains("2000,66.5"))
    }
    @Test fun invalidActivityCannotEnterCsvExtra() {
        val session = PerformanceSessionEntity(id = "unsafe", name = "unsafe", targetPackage = "fixture",
            sampleIntervalMs = 1000, startedAt = 1000, endedAt = 3000)
        val sample = PerformanceSnapshot(timestampMs = 2000, frameActivity = "=CMD(),x", legacyFpsEstimate = 50)
        val output = ByteArrayOutputStream()
        PerformanceCsvArchive.write(output, session, listOf(sample), emptyList(), "{}")
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            var found = false
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name.startsWith("legacyFpsEstimate_")) {
                    val csv = zip.readBytes().toString(Charsets.UTF_8)
                    assertTrue(csv.contains("2000,50,,1.0"))
                    assertFalse(csv.contains("=CMD"))
                    found = true
                }
            }
            assertTrue(found)
        }
    }
    @Test fun nonFiniteMeasurementsBecomeMissingInJsonAndFiniteMeasurementsStayIntact() {
        val original = PerformanceSnapshot(timestampMs = 2000, appPssMb = Float.NaN,
            appCpuPercent = Float.POSITIVE_INFINITY, totalCpuPercent = 0f, batteryCurrentMa = -2.5f,
            processes = listOf(ProcessPerformance(42, "fixture", cpuPercent = Float.NEGATIVE_INFINITY, pssMb = 3f,
                cpuDeviceSharePercent = Float.NaN, cpuDeviceShareWithChildrenPercent = Float.POSITIVE_INFINITY)))
        val safe = PerformanceExportSanitizer.sanitize(original)
        val json = JsonParser.parseString(Gson().toJson(safe)).asJsonObject
        assertFalse(json.has("appPssMb"))
        assertFalse(json.has("appCpuPercent"))
        assertEquals(0f, json.get("totalCpuPercent").asFloat, 0f)
        assertEquals(-2.5f, json.get("batteryCurrentMa").asFloat, 0f)
        val process = json.getAsJsonArray("processes")[0].asJsonObject
        assertFalse(process.has("cpuPercent"))
        assertFalse(process.has("cpuDeviceSharePercent"))
        assertFalse(process.has("cpuDeviceShareWithChildrenPercent"))
        assertEquals(3f, process.get("pssMb").asFloat, 0f)
        assertTrue(original.appPssMb!!.isNaN())
    }

    @Test fun archiveContainsActualValuesAndOmitsMissingAndNonfiniteValues() {
        val session = PerformanceSessionEntity(id = "session", name = "test", targetPackage = "fixture",
            sampleIntervalMs = 1000, startedAt = 1000, endedAt = 5000)
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 2000, appPssMb = 0f, totalCpuPercent = Float.NaN,
                fps = 45, jankyFrames = 12, frameSampledAtMs = 1750, appUidRxBytes = 123, appUidTrafficSampledAtMs = 1800,
                batteryCurrentMa = -2.5f, processes = listOf(ProcessPerformance(42, "=unsafe/name", cpuPercent = 4f, cpuDeviceSharePercent = 1f, cpuDeviceShareWithChildrenPercent = 2f))),
            PerformanceSnapshot(timestampMs = 3000, appPssMb = null,
                processes = listOf(ProcessPerformance(42, "different", cpuPercent = 8f)))
        )
        val responses = listOf(PerformanceResponseEventEntity(sessionId = "session", clickedAtMs = 2500,
            sourceLabel = "=unsafe", responseTimeMs = 0, refreshTimeMs = 65, changeEventCount = 1))
        val buffer = ByteArrayOutputStream()
        PerformanceCsvArchive.write(buffer, session, samples, responses, "{\"test\":true}")
        val entries = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(buffer.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertEquals("{\"test\":true}", entries["session.json"])
        assertEquals("RecordTime,appPss(MB),extra,SimpleTime\n2000,0.0,,1.0\n", entries["appPss_Memory_1000_5000.csv"])
        assertTrue(entries["windowFpsEstimate_FPS_1000_5000.csv"]!!.contains("1750,45,,0.75"))
        assertTrue(entries["jankyFrames_FPS_1000_5000.csv"]!!.contains("2000,12,,1.0"))
        assertTrue(entries["appUidRx_Network_1000_5000.csv"]!!.contains("1800,123,,0.8"))
        assertTrue(entries["batteryCurrent_Battery_1000_5000.csv"]!!.contains("2000,-2.5,,1.0"))
        assertTrue(entries["batteryDischargeCurrent_Battery_1000_5000.csv"]!!.contains("2000,2.5,,1.0"))
        assertTrue(entries["responseTime_Response_1000_5000.csv"]!!.contains("2500,0,,1.5"))
        assertEquals(2, entries.keys.count { it.startsWith("pid42p") && it.contains("-cpu_") })
        assertTrue(entries["pid42p0-cpuDeviceShare_CPU_1000_5000.csv"]!!.contains("2000,1.0"))
        assertTrue(entries["pid42p0-cpuDeviceShareWithChildren_CPU_1000_5000.csv"]!!.contains("2000,2.0"))
        val processes = JsonParser.parseString(entries["processes.json"]).asJsonObject.getAsJsonArray("processes")
        assertEquals(2, processes.size())
        val mapping = processes.map { it.asJsonObject }.associate { it.get("name").asString to it.get("id").asString }
        assertEquals("pid42p0", mapping["=unsafe/name"])
        assertEquals("pid42p1", mapping["different"])
        assertTrue(mapping.values.all { id -> entries.keys.any { it.startsWith("$id-cpu_") } })
        assertTrue(entries.keys.filter { it.startsWith("pid42p") }.all {
            Regex("^[^_]+_[^_]+_[0-9]+_[0-9]+\\.csv$").matches(it)
        })
        assertFalse(entries.keys.any { it.contains("unsafe") || it.startsWith("deviceCpu_") })
        assertFalse(entries.filterKeys { it.endsWith(".csv") }.values.any { it.contains("unsafe") || it.contains("NaN") })
    }

    @Test fun emptyArchiveKeepsJsonWithoutInventingCsvValues() {
        val session = PerformanceSessionEntity(id = "empty", name = "empty", targetPackage = "fixture",
            sampleIntervalMs = 1000, startedAt = 1000)
        val buffer = ByteArrayOutputStream()
        PerformanceCsvArchive.write(buffer, session, emptyList(), emptyList(), "{}")
        ZipInputStream(ByteArrayInputStream(buffer.toByteArray())).use { zip ->
            assertEquals("session.json", zip.nextEntry.name)
            assertEquals("{}", zip.readBytes().toString(Charsets.UTF_8))
            assertEquals(null, zip.nextEntry)
        }
    }

    @Test fun batteryAveragesUseOnlyFiniteSessionSamplesInTimeOrder() {
        val session = PerformanceSessionEntity(id = "average", name = "average", targetPackage = "fixture",
            sampleIntervalMs = 1000, startedAt = 1000, endedAt = 5000)
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 4000, batteryCurrentMa = 0f, batteryPowerMw = 6f),
            PerformanceSnapshot(timestampMs = 2000, batteryCurrentMa = -4f, batteryPowerMw = 2f),
            PerformanceSnapshot(timestampMs = 3000, batteryCurrentMa = Float.NaN, batteryPowerMw = null)
        )
        val buffer = ByteArrayOutputStream()
        PerformanceCsvArchive.write(buffer, session, samples, emptyList(), "{}")
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(buffer.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertEquals("RecordTime,batteryAverageCurrent(mA),extra,SimpleTime\n2000,-4.0,,1.0\n4000,-2.0,,3.0\n",
            entries["batteryAverageCurrent_Battery_1000_5000.csv"])
        assertEquals("RecordTime,batteryAveragePower(mW),extra,SimpleTime\n2000,2.0,,1.0\n4000,4.0,,3.0\n",
            entries["batteryAveragePower_Battery_1000_5000.csv"])
        assertEquals("RecordTime,batteryDischargeAverageCurrent(mA),extra,SimpleTime\n2000,4.0,,1.0\n4000,2.0,,3.0\n",
            entries["batteryDischargeAverageCurrent_Battery_1000_5000.csv"])
        assertEquals("RecordTime,batteryDischargeAveragePower(mW),extra,SimpleTime\n2000,-2.0,,1.0\n4000,-4.0,,3.0\n",
            entries["batteryDischargeAveragePower_Battery_1000_5000.csv"])
        assertEquals("RecordTime,batteryDischargePower(mW),extra,SimpleTime\n2000,-2.0,,1.0\n4000,-6.0,,3.0\n",
            entries["batteryDischargePower_Battery_1000_5000.csv"])
    }
}
