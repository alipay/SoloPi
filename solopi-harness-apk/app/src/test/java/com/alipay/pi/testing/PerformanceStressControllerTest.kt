package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

class PerformanceStressControllerTest {
    private val limits = PerformanceStressLimits(maxCpuWorkers = 8, maxMemoryMb = 128)

    @Test
    fun acceptsBoundedCpuAndMemoryPressure() {
        assertNull(
            limits.validate(
                PerformanceStressConfig(
                    cpuPercent = 50,
                    cpuWorkers = 2,
                    memoryMb = 64,
                    durationSeconds = 300
                )
            )
        )
    }

    @Test
    fun requiresAtLeastOnePressureDimension() {
        val error = limits.validate(
            PerformanceStressConfig(0, 0, 0, 60)
        )

        assertEquals("at least one of CPU or memory pressure must be enabled", error)
    }

    @Test
    fun rejectsCpuWorkersWithoutCpuLoad() {
        val error = limits.validate(
            PerformanceStressConfig(0, 1, 32, 60)
        )

        assertEquals("cpu_workers must be 0 when cpu_percent is 0", error)
    }

    @Test
    fun rejectsValuesAboveDeviceLimits() {
        val workerError = limits.validate(
            PerformanceStressConfig(50, 9, 0, 60)
        )
        val memoryError = limits.validate(
            PerformanceStressConfig(0, 0, 129, 60)
        )
        val durationError = limits.validate(
            PerformanceStressConfig(50, 1, 0, 1_801)
        )

        assertTrue(workerError.orEmpty().contains("between 0 and 8"))
        assertTrue(memoryError.orEmpty().contains("between 0 and 128"))
        assertTrue(durationError.orEmpty().contains("between 1 and 1800"))
    }

    @Test
    fun controllerStartsAndReleasesCpuAndMemoryResources() = runBlocking {
        val controller = PerformanceStressController()
        val config = PerformanceStressConfig(
            cpuPercent = 10,
            cpuWorkers = 1,
            memoryMb = 2,
            durationSeconds = 30
        )

        val started = controller.start(config)
        assertTrue(started.active)
        assertEquals(2, started.allocatedMemoryMb)

        val stopped = controller.stop("test")
        assertTrue(!stopped.active)
        assertEquals(0, stopped.allocatedMemoryMb)
        assertEquals("test", stopped.stopReason)
        assertTrue(
            Thread.getAllStackTraces().keys.none {
                it.isAlive && it.name.startsWith("solopi-performance-stress-")
            }
        )
    }
}
