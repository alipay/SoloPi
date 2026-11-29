package com.alipay.pi.testing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import com.alipay.pi.service.adb.AdbManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CpuThermalProbeInstrumentedTest {
    @Test fun missingCpuZoneDoesNotBecomeBatteryTemperature(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val local = CpuThermalProbe.readLocal()
        val collector = PerformanceCollector(context, AdbManager(context))
        val sample = collector.newSession().use { it.sample(context.packageName, items = setOf("Temperature")) }
        if (local == null) assertNull(sample.cpuTemperatureC)
        else assertTrue(sample.cpuTemperatureC == null || sample.cpuTemperatureC in -40f..200f)
    }

    @Test fun shellProbeReadsOnlyExplicitCpuZones() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.cacheDir, "cpu-thermal-fixture-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            fun zone(index: Int, type: String, value: String) {
                val directory = File(root, "thermal_zone$index").apply { check(mkdir()) }
                File(directory, "type").writeText(type)
                File(directory, "temp").writeText(value)
            }
            zone(0, "battery", "35000")
            zone(1, "cpu-thermal", "41000")
            zone(2, "cpu-0-0", "42500")
            val command = CpuThermalProbe.ADB_COMMAND.replace("/sys/class/thermal", root.absolutePath)
            val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor())
            assertTrue(output.contains("cpu-0-0"))
            assertEquals(42.5f, CpuThermalProbe.parse(output)!!, 0f)
        } finally { root.deleteRecursively() }
    }
}
