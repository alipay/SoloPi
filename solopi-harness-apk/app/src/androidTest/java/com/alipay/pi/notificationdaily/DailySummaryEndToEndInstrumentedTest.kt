package com.alipay.pi.notificationdaily

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.alipay.pi.data.model.ModelProfile
import com.alipay.pi.data.repository.AttachmentStorage
import com.alipay.pi.data.repository.ChatRepository
import com.alipay.pi.data.repository.ConfigRepository
import com.alipay.pi.ui.settings.NotificationDailyActivity
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Uses only a dedicated test package, an in-memory database and synthetic notifications. */
@RunWith(AndroidJUnit4::class)
class DailySummaryEndToEndInstrumentedTest {
    @Test fun enablingAgainStartsANewCollectionPeriod() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        assumeTrue("Requires an isolated test application", context.packageName.endsWith(".isolated") || context.packageName.endsWith(".dailytest"))
        var now = 1_000L
        val settings = DailyNotificationSettingsRepository(context) { now }
        val previous = settings.settings.first()
        try {
            settings.update(previous.copy(enabled = false))
            settings.update(previous.copy(enabled = true))
            assertEquals(1_000L, settings.ensureEnabledSince().enabledSinceEpochMillis)
            now = 2_000L
            settings.update(previous.copy(enabled = true, hour = 8))
            assertEquals(1_000L, settings.ensureEnabledSince().enabledSinceEpochMillis)
            settings.update(previous.copy(enabled = false))
            settings.update(previous.copy(enabled = true))
            assertEquals(2_000L, settings.ensureEnabledSince().enabledSinceEpochMillis)
        } finally {
            settings.update(previous)
        }
    }

    @Test fun twoAppsGenerateReportAndNotificationOpensSelectedDate() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        assumeTrue("Requires an isolated test application", context.packageName.endsWith(".isolated") || context.packageName.endsWith(".dailytest"))
        assumeTrue("Notification permission must be granted for this test", Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        WorkManager.getInstance(context).cancelAllWork().result.get(10, TimeUnit.SECONDS)
        val settings = DailyNotificationSettingsRepository(context) {
            LocalDate.now().minusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
        val previousSettings = settings.settings.first()
        val gson = Gson()
        val profiles = ConfigRepository(context, gson)
        val previousProfiles = profiles.profilesFlow.first()
        val previousActive = profiles.activeProfileFlow.first()?.id.orEmpty()
        val db = Room.inMemoryDatabaseBuilder(context, DailyNotificationDatabase::class.java).build()
        val repository = DailyNotificationRepository(db)
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val reportId = today.toEpochDay().toInt()
        val server = LocalModelServer()
        var activity: android.app.Activity? = null
        try {
            settings.update(DailyNotificationSettings(enabled = false))
            settings.update(DailyNotificationSettings(enabled = true))
            val profile = ModelProfile(displayName = "local-test", baseUrl = "http://127.0.0.1:${server.port}/v1",
                apiKey = "test-only", modelName = "test-model")
            profiles.saveProfiles(listOf(profile))
            profiles.setActiveModelId(profile.id)
            val collector = DailyNotificationCollector(context, settings, repository)
            val now = System.currentTimeMillis() - 1000
            val first = fakeNotification(context, "test.fixture.alpha", 1, now, "Alpha", "Fixture message A")
            val second = fakeNotification(context, "test.fixture.beta", 2, now + 1, "Beta", "Fixture message B")
            collector.save(requireNotNull(collector.snapshot(first)))
            collector.save(requireNotNull(collector.snapshot(second)))
            assertEquals(null, collector.snapshot(first))

            val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
            val service = DailySummaryService(context, settings, repository, profiles,
                ChatRepository(client, gson, AttachmentStorage(context)), gson)
            service.run(today.toString())
            val report = requireNotNull(repository.report(today.toString()))
            assertEquals("success", report.status)
            assertEquals(2, report.notificationCount)
            assertTrue(report.content.contains("test.fixture.alpha"))
            assertTrue(report.content.contains("test.fixture.beta"))
            assertTrue(report.content.contains("Category"))
            assertEquals(2, server.requests.size)
            assertTrue(server.requests.any { it.contains("Fixture message A") })
            assertTrue(server.requests.any { it.contains("Fixture message B") })
            server.requests.forEach { request ->
                val json = JsonParser.parseString(request).asJsonObject
                assertFalse(json.has("tools") && !json.get("tools").isJsonNull)
            }

            val notification = notificationManager.activeNotifications.singleOrNull {
                it.id == reportId && it.notification.channelId == "daily_notification_summary"
            }
            assertNotNull("Report reminder must be posted", notification)
            val published = requireNotNull(notification).notification
            val shown = published.extras.toString()
            assertFalse(shown.contains("Fixture message"))
            val monitor = instrumentation.addMonitor(NotificationDailyActivity::class.java.name, null, false)
            requireNotNull(published.contentIntent).send()
            activity = instrumentation.waitForMonitorWithTimeout(monitor, 10_000)
            assertNotNull("Reminder must open the daily report activity", activity)
            assertEquals(today.toString(), requireNotNull(activity).intent.getStringExtra(NotificationDailyActivity.EXTRA_DATE))
            instrumentation.removeMonitor(monitor)

            val yesterdayTime = yesterday.atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            assertTrue(repository.insert(DailyNotificationEntity("old-1", "fixture.yesterday", "Yesterday", yesterdayTime, "One", "First")))
            service.run(yesterday.toString())
            assertEquals("success", repository.report(yesterday.toString())?.status)
            repository.deleteReport(yesterday.toString(), emptySet())
            val requestsAfterDelete = server.requests.size
            service.run(null)
            assertEquals(null, repository.report(yesterday.toString()))
            assertEquals(requestsAfterDelete, server.requests.size)

            assertTrue(repository.insert(DailyNotificationEntity("old-2", "fixture.yesterday", "Yesterday", yesterdayTime + 1, "Two", "Second")))
            service.run(null)
            assertEquals(2, repository.report(yesterday.toString())?.notificationCount)
            repository.deleteReport(yesterday.toString(), emptySet())
            service.run(yesterday.toString())
            assertEquals("success", repository.report(yesterday.toString())?.status)
        } finally {
            activity?.finish()
            notificationManager.cancel(reportId)
            notificationManager.cancel(yesterday.toEpochDay().toInt())
            server.close()
            settings.update(previousSettings)
            profiles.saveProfiles(previousProfiles)
            profiles.setActiveModelId(previousActive)
            db.close()
        }
    }

    @Suppress("DEPRECATION")
    private fun fakeNotification(context: Context, packageName: String, id: Int, time: Long,
                                 title: String, text: String): StatusBarNotification {
        val notification = Notification.Builder(context, "fixture").setContentTitle(title).setContentText(text).build()
        return StatusBarNotification(packageName, packageName, id, null, 0, 0, 0, notification, Process.myUserHandle(), time)
    }
}

private class LocalModelServer : AutoCloseable {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    val port: Int = server.localPort
    val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val worker = thread(name = "daily-fixture-model", isDaemon = true) {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: java.io.IOException) { break }
            socket.use {
                it.soTimeout = 10_000
                val input = BufferedInputStream(it.getInputStream())
                val header = readHeader(input)
                val length = Regex("(?im)^content-length:\\s*(\\d+)").find(header)?.groupValues?.get(1)?.toInt() ?: 0
                require(length in 1..1_000_000)
                val body = ByteArray(length)
                var pos = 0
                while (pos < length) {
                    val count = input.read(body, pos, length - pos)
                    check(count > 0)
                    pos += count
                }
                requests.add(String(body, StandardCharsets.UTF_8))
                val response = ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Category: fixture\"}}]}\n\n" +
                    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n").toByteArray(StandardCharsets.UTF_8)
                val output = it.getOutputStream()
                output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.write(response)
                output.flush()
            }
        }
    }

    private fun readHeader(input: BufferedInputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() < 32_768) {
            val next = input.read()
            check(next >= 0)
            bytes.write(next)
            val buffer = bytes.toByteArray()
            val n = buffer.size
            if (n >= 4 && buffer[n - 4] == 13.toByte() && buffer[n - 3] == 10.toByte() &&
                buffer[n - 2] == 13.toByte() && buffer[n - 1] == 10.toByte()) return String(buffer, StandardCharsets.US_ASCII)
        }
        error("HTTP headers too long")
    }

    override fun close() {
        server.close()
        worker.join(10_000)
        check(!worker.isAlive)
    }
}
