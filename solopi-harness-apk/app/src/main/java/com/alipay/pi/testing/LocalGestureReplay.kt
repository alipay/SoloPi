package com.alipay.pi.testing

import android.content.Context
import android.os.SystemClock
import com.alipay.pi.service.accessibility.PhoneActionSupport
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.AdbResult
import com.flyfishxu.kadb.stream.AdbStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.ceil

/** One continuous gesture on the local device, using the existing shell-only input helper. */
internal class LocalGestureReplay(private val context: Context, private val adb: AdbManager) {
    data class Result(val completed: Boolean, val mayHaveStarted: Boolean, val releaseConfirmed: Boolean = false,
                      val eventDurationMs: Long? = null)

    suspend fun execute(points: List<PhoneActionSupport.ScreenPoint>, durationMs: Long, equalSegmentTime: Boolean = false,
                        offsetsMs: List<Long>? = null): Result = withContext(Dispatchers.IO) {
        if (PhoneActionSupport.validateGesture(points, durationMs, legacyTiming = equalSegmentTime) != null) return@withContext Result(false, false)
        if (offsetsMs != null && !validOffsets(offsetsMs, points.size, durationMs)) return@withContext Result(false, false)
        var stream: AdbStream? = null
        var mayHaveStarted = false
        var releaseConfirmed = false
        var seq = 1
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "local-gesture-io").apply { isDaemon = true } }
        try {
            val dump = (withTimeoutOrNull(5_000L) { adb.executeShell("dumpsys activity activities") } as? AdbResult.Success)?.output
                ?: return@withContext Result(false, false)
            val target = foregroundPackage(dump) ?: return@withContext Result(false, false)
            val probe = LiveActivityProbe.open(context, adb, target)
            val activity = try { probe.current() } finally { probe.close() } ?: return@withContext Result(false, false)
            val apk = context.applicationInfo.sourceDir
            // Code security: only a validated APK path and package may enter the shell command.
            require(APK_PATH.matches(apk) && ".." !in apk && PhoneActionSupport.isValidPackageName(target))
            val sessionId = java.util.UUID.randomUUID().toString().replace("-", "")
            val active = adb.openLocalHelperStream(DetachedGestureTransport.command(apk, target, sessionId))
            stream = active
            fun readReply(): String = executor.submit<String> { active.source.readUtf8LineStrict(256) }.get(5, TimeUnit.SECONDS)
            val display = LiveInputPeer.parseReady(readReply()) ?: return@withContext Result(false, false)
            if (points.any { it.x !in 0 until display.width || it.y !in 0 until display.height }) return@withContext Result(false, false)
            fun exchange(command: String, expected: String) {
                executor.submit<Unit> {
                    active.sink.writeUtf8(command).writeByte('\n'.code).flush()
                    check(active.source.readUtf8LineStrict(256) == expected)
                }.get(2, TimeUnit.SECONDS)
            }
            var previousEventTime = -1L
            fun motion(action: String, point: PhoneActionSupport.ScreenPoint): Long {
                val eventSequence = seq++
                val reply = executor.submit<String> {
                    active.sink.writeUtf8("$action $eventSequence ${point.x} ${point.y}\n").flush()
                    active.source.readUtf8LineStrict(256)
                }.get(2, TimeUnit.SECONDS)
                val eventTime = parseMotionReply(reply, eventSequence, previousEventTime, SystemClock.uptimeMillis())
                    ?: error("Invalid gesture timing reply")
                previousEventTime = eventTime
                return eventTime
            }
            exchange("CHECK $seq $activity", "OK $seq"); seq++
            val first = points.first()
            // Once DOWN is attempted an interrupted or unacknowledged operation must not be retried.
            mayHaveStarted = true
            val started = motion("DOWN", first)
            var last = first
            var lastExchange = SystemClock.uptimeMillis()
            val thresholds = offsetsMs?.map { it.toDouble() / durationMs } ?: waypointFractions(points, equalSegmentTime)
            var nextWaypoint = 1
            while (true) {
                val elapsed = SystemClock.uptimeMillis() - started
                val fraction = (elapsed.toDouble() / durationMs).coerceIn(0.0, 1.0)
                while (nextWaypoint < points.lastIndex && thresholds[nextWaypoint] <= fraction) {
                    if (offsetsMs != null && elapsed > offsetsMs[nextWaypoint] + maxOf(25L, durationMs / 4))
                        return@withContext Result(false, true)
                    val waypointIndex = nextWaypoint++
                    val waypoint = points[waypointIndex]
                    if (waypoint != last) {
                        motion("MOVE", waypoint)
                        lastExchange = SystemClock.uptimeMillis()
                        last = waypoint
                    }
                    if (equalSegmentTime && !legacyWaypointOnTime(durationMs, points.size, waypointIndex, previousEventTime - started))
                        return@withContext Result(false, true)
                }
                val currentElapsed = SystemClock.uptimeMillis() - started
                if (nextWaypoint < points.lastIndex && thresholds[nextWaypoint] * durationMs <= currentElapsed) continue
                if (currentElapsed >= durationMs) break
                val currentFraction = (currentElapsed.toDouble() / durationMs).coerceIn(0.0, 1.0)
                val point = if (offsetsMs != null) pointAtOffsets(points, offsetsMs, currentElapsed.coerceIn(0L, durationMs))
                    else pointAt(points, currentFraction, equalSegmentTime)
                if (point != last) {
                    motion("MOVE", point)
                    lastExchange = SystemClock.uptimeMillis()
                    last = point
                }
                if (SystemClock.uptimeMillis() - lastExchange >= 1_000L) {
                    exchange("PING $seq", "OK $seq"); seq++
                    lastExchange = SystemClock.uptimeMillis()
                }
                val nextDeadline = if (nextWaypoint < points.lastIndex) ceil(thresholds[nextWaypoint] * durationMs).toLong() else durationMs
                val pause = pauseUntilNextDeadline(nextDeadline, SystemClock.uptimeMillis() - started)
                if (pause > 0) delay(pause) else yield()
            }
            val end = points.last()
            if (end != last) motion("MOVE", end)
            val ended = motion("UP", end)
            releaseConfirmed = true
            val actualDuration = ended - started
            exchange("STOP $seq", "STOPPED $seq")
            // The detached helper releases its cross-process lock before closing the relay.
            check(executor.submit<Boolean> { active.source.exhausted() }.get(2, TimeUnit.SECONDS))
            Result(timingWithinTolerance(durationMs, actualDuration, equalSegmentTime || offsetsMs != null), true, true, actualDuration)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            Result(false, mayHaveStarted, releaseConfirmed)
        } finally {
            val active = stream
            if (mayHaveStarted && !releaseConfirmed && active != null) {
                runCatching {
                    executor.submit<Unit> {
                        active.sink.writeUtf8("STOP $seq\n").flush()
                        check(active.source.readUtf8LineStrict(256) == "STOPPED $seq")
                    }.get(2, TimeUnit.SECONDS)
                }
            }
            runCatching { stream?.close() }
            executor.shutdownNow()
        }
    }

    companion object {
        private val APK_PATH = Regex("^/data/app/[A-Za-z0-9_+~=.\\-/]+/base\\.apk$")
        private val RESUMED = Regex("(?m)^\\s*(?:mResumedActivity|topResumedActivity|ResumedActivity)\\s*[:=].*?\\s([A-Za-z][A-Za-z0-9_.]*)/[A-Za-z0-9_.$]+")

        internal fun parseMotionReply(reply: String, sequence: Int, previous: Long, now: Long): Long? {
            val parts = reply.split(' ')
            if (parts.size != 3 || parts[0] != "OK" || parts[1] != sequence.toString() ||
                parts[2].isEmpty() || parts[2].length > 19 || !parts[2].all(Char::isDigit)) return null
            val time = parts[2].toLongOrNull() ?: return null
            return time.takeIf { it >= 0 && it >= previous && it <= now }
        }

        internal fun timingWithinTolerance(expectedMs: Long, actualMs: Long, legacyTiming: Boolean): Boolean =
            actualMs <= expectedMs + maxOf(if (legacyTiming) 25L else 250L, expectedMs / 4)

        internal fun pauseUntilNextDeadline(deadlineMs: Long, elapsedMs: Long): Long =
            (deadlineMs - elapsedMs).coerceIn(0L, 16L)

        internal fun legacyWaypointOnTime(durationMs: Long, pointCount: Int, index: Int, eventElapsedMs: Long): Boolean {
            require(durationMs > 0 && pointCount >= 3 && index in 1 until pointCount - 1 && eventElapsedMs >= 0)
            val segment = durationMs.toDouble() / (pointCount - 1)
            return eventElapsedMs <= segment * index + maxOf(25L, durationMs / 4)
        }

        internal fun validOffsets(offsets: List<Long>, pointCount: Int, durationMs: Long): Boolean =
            offsets.size == pointCount && offsets.size >= 2 && offsets.first() == 0L && offsets.last() == durationMs &&
                offsets.zipWithNext().all { (a, b) -> a >= 0 && a < b }

        internal fun pointAtOffsets(points: List<PhoneActionSupport.ScreenPoint>, offsets: List<Long>, time: Long): PhoneActionSupport.ScreenPoint {
            require(validOffsets(offsets, points.size, offsets.last()))
            val t = time.coerceIn(0L, offsets.last())
            val exact = offsets.binarySearch(t)
            if (exact >= 0) return points[exact]
            val end = -exact - 1
            val start = end - 1
            val fraction = (t - offsets[start]).toDouble() / (offsets[end] - offsets[start])
            val a = points[start]; val b = points[end]
            return PhoneActionSupport.ScreenPoint((a.x + (b.x - a.x) * fraction).roundToInt(),
                (a.y + (b.y - a.y) * fraction).roundToInt())
        }

        internal fun foregroundPackage(output: String): String? = RESUMED.findAll(output)
            .map { it.groupValues[1] }.filter(PhoneActionSupport::isValidPackageName).distinct().toList().singleOrNull()

        internal fun waypointFractions(points: List<PhoneActionSupport.ScreenPoint>, equalSegmentTime: Boolean = false): List<Double> {
            if (equalSegmentTime) return points.indices.map { it.toDouble() / points.lastIndex }
            val lengths = points.zipWithNext { a, b -> hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()) }
            val total = lengths.sum()
            var distance = 0.0
            return listOf(0.0) + lengths.map { length ->
                distance += length
                if (total == 0.0) 0.0 else distance / total
            }
        }

        internal fun pointAt(points: List<PhoneActionSupport.ScreenPoint>, fraction: Double, equalSegmentTime: Boolean = false): PhoneActionSupport.ScreenPoint {
            if (equalSegmentTime) {
                val position = fraction.coerceIn(0.0, 1.0) * points.lastIndex
                val index = position.toInt().coerceAtMost(points.lastIndex - 1)
                val f = position - index
                val a = points[index]; val b = points[index + 1]
                return PhoneActionSupport.ScreenPoint((a.x + (b.x - a.x) * f).roundToInt(), (a.y + (b.y - a.y) * f).roundToInt())
            }
            val lengths = points.zipWithNext { a, b -> hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()) }
            val total = lengths.sum()
            if (total == 0.0) return points.first()
            var distance = total * fraction.coerceIn(0.0, 1.0)
            for (i in lengths.indices) {
                val length = lengths[i]
                if (length > 0 && distance <= length) {
                    val f = distance / length
                    val a = points[i]; val b = points[i + 1]
                    return PhoneActionSupport.ScreenPoint((a.x + (b.x - a.x) * f).roundToInt(), (a.y + (b.y - a.y) * f).roundToInt())
                }
                distance -= length
            }
            return points.last()
        }
    }
}
