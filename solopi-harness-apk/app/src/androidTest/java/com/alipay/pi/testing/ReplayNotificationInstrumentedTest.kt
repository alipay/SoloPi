package com.alipay.pi.testing

import android.app.Notification
import android.app.NotificationManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.R
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ReplayNotificationInstrumentedTest {
    @Test fun permissionRestoredDuringReplayShowsStopNotification() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableReplayRestore") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        assertTrue(!androidx.core.app.NotificationManagerCompat.from(app).areNotificationsEnabled())
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val caseId = UUID.randomUUID().toString()
        var runId: String? = null
        try {
            deps.tests().saveCase("restore fixture", "", listOf(TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 30))), id = caseId)
            val running = async { deps.engine().runSingleCase(caseId, includePostProcessing = false) }
            delay(2_000)
            InstrumentationRegistry.getInstrumentation().sendStatus(1, android.os.Bundle().apply { putString("replayRestore", "READY") })
            val manager = app.getSystemService(NotificationManager::class.java)
            val stop = withTimeout(20_000) {
                while (true) {
                    val notice = manager.activeNotifications.firstOrNull {
                        it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == app.getString(R.string.replay_notification_title)
                    }
                    val action = notice?.notification?.actions?.singleOrNull { it.title == app.getString(R.string.test_case_cancel_run) }?.actionIntent
                    if (action != null) return@withTimeout action
                    delay(100)
                }
                error("unreachable")
            }
            stop.send()
            runId = withTimeout(20_000) { running.await() }
            assertEquals(TestStatus.ABORTED, deps.tests().getReportsByRun(requireNotNull(runId)).single().status)
        } finally {
            deps.engine().cancelReplay()
            runId?.let { deps.tests().deleteRun(it) }
            deps.tests().deleteCase(caseId)
        }
    }

    @Test fun replayCompletesWhenNotificationsAreDisabled() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableReplayNoNotifications") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        assertTrue(!androidx.core.app.NotificationManagerCompat.from(app).areNotificationsEnabled())
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val caseId = UUID.randomUUID().toString()
        var runId: String? = null
        try {
            deps.tests().saveCase("notification disabled fixture", "", listOf(TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 0.2))), id = caseId)
            runId = withTimeout(20_000) { deps.engine().runSingleCase(caseId, includePostProcessing = false) }
            assertEquals(TestStatus.PASSED, deps.tests().getReportsByRun(requireNotNull(runId)).single().status)
        } finally {
            runId?.let { deps.tests().deleteRun(it) }
            deps.tests().deleteCase(caseId)
        }
    }

    @Test fun notificationCancelsWaitAndPreservesReport() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableReplayNotification") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val caseId = UUID.randomUUID().toString()
        var runId: String? = null
        try {
            deps.tests().saveCase("notification fixture", "", listOf(TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 30))), id = caseId)
            val running = async { deps.engine().runSingleCase(caseId, includePostProcessing = false) }
            val manager = app.getSystemService(NotificationManager::class.java)
            val stop = withTimeout(15_000) {
                while (true) {
                    val notice = manager.activeNotifications.firstOrNull {
                        it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == app.getString(R.string.replay_notification_title)
                    }
                    val action = notice?.notification?.actions?.singleOrNull { it.title == app.getString(R.string.test_case_cancel_run) }?.actionIntent
                    if (action != null) return@withTimeout action
                    delay(100)
                }
                error("unreachable")
            }
            delay(1_500)
            stop.send()
            runId = withTimeout(20_000) { running.await() }
            assertEquals(TestStatus.ABORTED, deps.tests().getReportsByRun(requireNotNull(runId)).single().status)
            assertTrue(manager.activeNotifications.none {
                it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == app.getString(R.string.replay_notification_title)
            })
        } finally {
            deps.engine().cancelReplay()
            runId?.let { deps.tests().deleteRun(it) }
            deps.tests().deleteCase(caseId)
        }
    }
}
