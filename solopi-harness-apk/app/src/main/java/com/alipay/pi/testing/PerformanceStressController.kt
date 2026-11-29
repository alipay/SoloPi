package com.alipay.pi.testing

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class PerformanceStressConfig(
    val cpuPercent: Int,
    val cpuWorkers: Int,
    val memoryMb: Int,
    val durationSeconds: Int
)

data class PerformanceStressLimits(
    val maxCpuWorkers: Int,
    val maxMemoryMb: Int,
    val maxDurationSeconds: Int = 1_800
) {
    fun validate(config: PerformanceStressConfig): String? = when {
        config.cpuPercent !in 0..100 -> "cpu_percent must be between 0 and 100"
        config.cpuWorkers !in 0..maxCpuWorkers ->
            "cpu_workers must be between 0 and $maxCpuWorkers"
        config.cpuPercent == 0 && config.cpuWorkers != 0 ->
            "cpu_workers must be 0 when cpu_percent is 0"
        config.cpuPercent > 0 && config.cpuWorkers == 0 ->
            "cpu_workers must be greater than 0 when cpu_percent is enabled"
        config.memoryMb !in 0..maxMemoryMb ->
            "memory_mb must be between 0 and $maxMemoryMb on this device"
        config.durationSeconds !in 1..maxDurationSeconds ->
            "duration_seconds must be between 1 and $maxDurationSeconds"
        config.cpuPercent == 0 && config.memoryMb == 0 ->
            "at least one of CPU or memory pressure must be enabled"
        else -> null
    }

    companion object {
        private const val MIB = 1024L * 1024L

        fun forRuntime(runtime: Runtime = Runtime.getRuntime()): PerformanceStressLimits {
            val workers = runtime.availableProcessors().coerceIn(1, 16)
            val memory = (runtime.maxMemory() / MIB / 4L).toInt().coerceIn(8, 256)
            return PerformanceStressLimits(workers, memory)
        }
    }
}

data class PerformanceStressState(
    val active: Boolean = false,
    val config: PerformanceStressConfig? = null,
    val allocatedMemoryMb: Int = 0,
    val startedAtMs: Long? = null,
    val endsAtMs: Long? = null,
    val stoppedAtMs: Long? = null,
    val stopReason: String? = null,
    val error: String? = null,
    val limits: PerformanceStressLimits
)

/** Owns the resources used to reproduce device-wide CPU and memory contention. */
@Singleton
class PerformanceStressController @Inject constructor() {
    val limits: PerformanceStressLimits = PerformanceStressLimits.forRuntime()

    private val mutex = Mutex()
    private val _state = MutableStateFlow(PerformanceStressState(limits = limits))
    val state: StateFlow<PerformanceStressState> = _state.asStateFlow()

    private var cpuExecutor: ExecutorService? = null
    private var cpuRunning = AtomicBoolean(false)
    private val memoryChunks = ArrayList<ByteArray>()

    fun validate(config: PerformanceStressConfig): String? = limits.validate(config)

    suspend fun start(config: PerformanceStressConfig): PerformanceStressState = mutex.withLock {
        limits.validate(config)?.let { error ->
            stopLocked("invalid_configuration")
            return@withLock publishFailure(config, error)
        }
        applyLoad(config)
    }

    internal suspend fun adjust(cpuPercent: Int, cpuWorkers: Int, memoryMb: Int): PerformanceStressState = mutex.withLock {
        val state = _state.value
        val previous = state.config?.takeIf { state.active } ?: return@withLock state
        val config = previous.copy(cpuPercent = cpuPercent, cpuWorkers = cpuWorkers, memoryMb = memoryMb)
        limits.validate(config)?.let { return@withLock state.copy(error = it) }
        applyLoad(config, state.startedAtMs, state.endsAtMs)
    }

    private fun applyLoad(config: PerformanceStressConfig, startedAtMs: Long? = null, endsAtMs: Long? = null): PerformanceStressState {
        stopLocked("reconfigured", publish = false)
        val allocated = ArrayList<ByteArray>(config.memoryMb)
        try {
            repeat(config.memoryMb) { chunkIndex ->
                ByteArray(BYTES_PER_MIB).also { chunk ->
                    var offset = 0
                    while (offset < chunk.size) {
                        chunk[offset] = (chunkIndex and 0x7F).toByte()
                        offset += PAGE_BYTES
                    }
                    allocated += chunk
                }
            }
        } catch (oom: OutOfMemoryError) {
            allocated.clear()
            Runtime.getRuntime().gc()
            return publishFailure(
                config,
                "Unable to allocate ${config.memoryMb} MiB within the controller process limit"
            )
        }

        val running = AtomicBoolean(true)
        var executor: ExecutorService? = null
        try {
            if (config.cpuWorkers > 0) {
                executor = Executors.newFixedThreadPool(config.cpuWorkers, StressThreadFactory())
                repeat(config.cpuWorkers) {
                    executor.execute { runCpuWorker(running, config.cpuPercent) }
                }
            }
        } catch (error: OutOfMemoryError) {
            running.set(false)
            executor?.shutdownNow()
            allocated.clear()
            Runtime.getRuntime().gc()
            return publishFailure(
                config,
                "Unable to start ${config.cpuWorkers} CPU pressure workers: ${error.message ?: error.javaClass.simpleName}"
            )
        } catch (error: RuntimeException) {
            running.set(false)
            executor?.shutdownNow()
            allocated.clear()
            Runtime.getRuntime().gc()
            return publishFailure(
                config,
                "Unable to start ${config.cpuWorkers} CPU pressure workers: ${error.message ?: error.javaClass.simpleName}"
            )
        }

        memoryChunks += allocated
        cpuRunning = running
        cpuExecutor = executor
        val startedAt = startedAtMs ?: System.currentTimeMillis()
        _state.value = PerformanceStressState(
            active = true,
            config = config,
            allocatedMemoryMb = memoryChunks.size,
            startedAtMs = startedAt,
            endsAtMs = endsAtMs ?: (startedAt + TimeUnit.SECONDS.toMillis(config.durationSeconds.toLong())),
            limits = limits
        )
        return _state.value
    }

    suspend fun stop(reason: String = "manual"): PerformanceStressState = mutex.withLock {
        stopLocked(reason)
        _state.value
    }

    suspend fun reduceMemoryByHalf(reason: String): PerformanceStressState = mutex.withLock {
        if (!_state.value.active || memoryChunks.isEmpty()) return@withLock _state.value
        val targetSize = memoryChunks.size / 2
        while (memoryChunks.size > targetSize) memoryChunks.removeAt(memoryChunks.lastIndex)
        Runtime.getRuntime().gc()
        _state.value = _state.value.copy(
            allocatedMemoryMb = memoryChunks.size,
            stopReason = reason
        )
        _state.value
    }

    private fun stopLocked(reason: String, publish: Boolean = true) {
        cpuRunning.set(false)
        cpuExecutor?.let { executor ->
            executor.shutdownNow()
            runCatching { executor.awaitTermination(1, TimeUnit.SECONDS) }
        }
        cpuExecutor = null
        memoryChunks.clear()
        Runtime.getRuntime().gc()

        val previous = _state.value
        if (publish && previous.active) {
            _state.value = previous.copy(
                active = false,
                allocatedMemoryMb = 0,
                endsAtMs = null,
                stoppedAtMs = System.currentTimeMillis(),
                stopReason = reason
            )
        }
    }

    private fun publishFailure(config: PerformanceStressConfig, error: String): PerformanceStressState {
        _state.value = PerformanceStressState(
            active = false,
            config = config,
            stoppedAtMs = System.currentTimeMillis(),
            stopReason = "start_failed",
            error = error,
            limits = limits
        )
        return _state.value
    }

    private fun runCpuWorker(running: AtomicBoolean, percent: Int) {
        val busyNanos = CYCLE_NANOS * percent / 100L
        var accumulator = cpuSink
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val cycleStarted = System.nanoTime()
            val busyUntil = cycleStarted + busyNanos
            var iterations = 0
            while (System.nanoTime() < busyUntil) {
                accumulator = accumulator * 1_664_525L + 1_013_904_223L
                iterations += 1
                if (iterations and 0x3FFF == 0 && !running.get()) break
            }
            cpuSink = accumulator
            val remaining = CYCLE_NANOS - (System.nanoTime() - cycleStarted)
            if (remaining > 0L && running.get()) LockSupport.parkNanos(remaining)
        }
    }

    private class StressThreadFactory : ThreadFactory {
        private val sequence = AtomicInteger()

        override fun newThread(runnable: Runnable) = Thread(
            runnable,
            "solopi-performance-stress-${sequence.incrementAndGet()}"
        ).apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    private companion object {
        const val BYTES_PER_MIB = 1024 * 1024
        const val PAGE_BYTES = 4 * 1024
        const val CYCLE_NANOS = 100_000_000L

        @Volatile
        var cpuSink = 1L
    }
}
