package com.alipay.pi.testing

import android.content.Context
import com.alipay.pi.service.accessibility.PhoneActionSupport
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.AdbResult
import com.flyfishxu.kadb.stream.AdbStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Device-scheduled legacy gesture; failures after plan submission must never be retried. */
internal class LocalBatchGestureReplay(private val context: Context, private val adb: AdbManager) {
    suspend fun execute(points: List<PhoneActionSupport.ScreenPoint>, durationMs: Long): LocalGestureReplay.Result = executePlan { display ->
        val samples = LocalGestureSchedule.legacy(points, durationMs, display.width, display.height) ?: return@executePlan null
        val payload = buildString {
            append("PLAN ${samples.size} $durationMs\n")
            samples.forEach { append("P ${it.offsetMs} ${it.point.x} ${it.point.y}\n") }
            append("END\n")
        }
        payload to durationMs
    }

    suspend fun executeTaps(x: Int, y: Int, count: Int, intervalMs: Long): LocalGestureReplay.Result = executePlan { display ->
        val line = "TAPS $count $intervalMs $x $y"
        val plan = LocalMultiTapSchedule.parse(line, display.width, display.height) ?: return@executePlan null
        "$line\n" to plan.durationMs
    }

    suspend fun executeMulti(samples: List<RecordedMultiTouchCollector.Sample>): LocalGestureReplay.Result = executePlan { display ->
        // Code security: validate all coordinates and transitions before submitting the input plan.
        if (!RecordedMultiTouchSchedule.valid(samples, display.width, display.height)) return@executePlan null
        val payload = buildString {
            append("MULTI ${samples.size}\n")
            samples.forEach { sample ->
                append("M ${sample.offsetMs} ${sample.action.name} ${sample.actionIndex} ${sample.pointers.size}")
                sample.pointers.forEach { append(" ${it.id} ${it.x} ${it.y}") }
                append('\n')
            }
            append("END\n")
        }
        payload to samples.last().offsetMs
    }

    private suspend fun executePlan(planFor: (LiveInputSession.Display) -> Pair<String, Long>?): LocalGestureReplay.Result =
        withContext(Dispatchers.IO) {
            var stream: AdbStream? = null
            var submitted = false
            var terminalRead: Future<String>? = null
            var upload: Future<Unit>? = null
            var planAccepted = false
            val workers = Executors.newFixedThreadPool(2) { runnable -> Thread(runnable, "batch-gesture-io").apply { isDaemon = true } }
            suspend fun <T : Any> await(future: Future<T>, timeoutMs: Long): T = withTimeoutOrNull(timeoutMs) {
                while (!future.isDone) delay(10)
                future.get()
            } ?: throw IllegalStateException("Batch gesture operation timed out")
            suspend fun read(active: AdbStream, timeoutMs: Long): String {
                val future = workers.submit<String> { active.source.readUtf8LineStrict(256) }
                terminalRead = future
                return await(future, timeoutMs).also { terminalRead = null }
            }
            suspend fun drainRelease(active: AdbStream, existing: Future<String>?, sawPlan: Boolean): Boolean {
                var accepted = sawPlan
                var next = existing
                repeat(2) {
                    val reply = if (next != null) await(next!!, 1_500L).also { next = null } else read(active, 1_500L)
                    if (!accepted && reply == "PLAN_OK") { accepted = true; return@repeat }
                    if (reply != "DONE" && !reply.startsWith("ERROR released ")) return false
                    return await(workers.submit<Boolean> { active.source.exhausted() }, 1_500L)
                }
                return false
            }
            try {
                val dump = (withTimeoutOrNull(5_000L) { adb.executeShell("dumpsys activity activities") } as? AdbResult.Success)?.output
                    ?: return@withContext LocalGestureReplay.Result(false, false)
                val target = LocalGestureReplay.foregroundPackage(dump) ?: return@withContext LocalGestureReplay.Result(false, false)
                val probe = LiveActivityProbe.open(context, adb, target)
                val activity = try { probe.current() } finally { probe.close() } ?: return@withContext LocalGestureReplay.Result(false, false)
                val sessionId = java.util.UUID.randomUUID().toString().replace("-", "")
                val active = adb.openLocalHelperStream(BatchGesturePlanTransport.command(context.applicationInfo.sourceDir, target, sessionId))
                stream = active
                val display = parseReady(read(active, 5_000L)) ?: return@withContext LocalGestureReplay.Result(false, false)
                val (payload, durationMs) = planFor(display) ?: return@withContext LocalGestureReplay.Result(false, false)
                // Once END might reach the helper, an interrupted operation cannot be retried.
                submitted = true
                upload = workers.submit<Unit> {
                    active.sink.writeUtf8("CHECK 1 $activity\n").writeUtf8(payload).flush()
                }
                await(upload, 5_000L)
                check(read(active, 5_000L) == "PLAN_OK")
                planAccepted = true
                val result = read(active, durationMs + 5_000L)
                if (result != "DONE" && !result.startsWith("ERROR released ")) return@withContext LocalGestureReplay.Result(false, true)
                val closed = await(workers.submit<Boolean> { active.source.exhausted() }, 2_000L)
                LocalGestureReplay.Result(result == "DONE" && closed, true, closed)
            } catch (error: CancellationException) {
                withContext(NonCancellable) {
                    val active = stream
                    if (submitted && active != null) runCatching {
                        upload?.let { await(it, 1_500L) }
                        await(workers.submit<Unit> { active.sink.writeUtf8("STOP\n").flush() }, 1_500L)
                        drainRelease(active, terminalRead, planAccepted)
                    }
                }
                throw error
            } catch (_: Exception) {
                LocalGestureReplay.Result(false, submitted)
            } finally {
                runCatching { stream?.close() }
                workers.shutdownNow()
            }
        }

    companion object {
        internal fun parseReady(value: String): LiveInputSession.Display? {
            val parts = value.split(' ')
            if (parts.size != 5 || parts[0] != "READY" || parts[1] != "3") return null
            val width = parts[2].toIntOrNull() ?: return null
            val height = parts[3].toIntOrNull() ?: return null
            val rotation = parts[4].toIntOrNull() ?: return null
            return if (width in 2..16_384 && height in 2..16_384 && rotation in 0..3)
                LiveInputSession.Display(width, height, rotation) else null
        }
    }
}
