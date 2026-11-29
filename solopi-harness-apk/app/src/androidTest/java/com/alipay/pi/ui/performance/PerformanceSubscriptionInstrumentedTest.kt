package com.alipay.pi.ui.performance

import android.content.Intent
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.data.db.PerformanceSampleEntity
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.ui.MainActivity
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PerformanceSubscriptionInstrumentedTest {
    @Test fun inactivePageStopsObservingAndRefreshesWhenResubscribed() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val db = deps.database()
        val id = UUID.randomUUID().toString()
        val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        lateinit var model: PerformanceViewModel
        var subscription: kotlinx.coroutines.Job? = null
        var secondSubscription: kotlinx.coroutines.Job? = null
        try {
            db.performanceSessionDao().upsert(PerformanceSessionEntity(id = id, name = "subscription fixture",
                targetPackage = app.packageName, status = PerformanceSessionStatus.COMPLETED, sampleIntervalMs = 1000))
            db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = id, timestampMs = 1000, appPssMb = 1f,
                processesJson = """[{"pid":42,"name":"fixture","cpuPercent":3.5}]""", collectionMethod = "fixture"))
            instrumentation.runOnMainSync { model = ViewModelProvider(activity)[PerformanceViewModel::class.java] }
            withTimeout(10_000) { while (model.state.value.sessions.none { it.id == id }) delay(50) }
            instrumentation.runOnMainSync { model.selectSession(id) }
            subscription = CoroutineScope(Dispatchers.Main).launch { model.state.collect {} }
            withTimeout(10_000) { while (model.state.value.snapshots.size != 1) delay(50) }
            assertEquals(3.5f, model.state.value.snapshots.single().processes!!.single().cpuPercent!!, 0f)
            secondSubscription = CoroutineScope(Dispatchers.Main).launch { model.state.collect {} }
            delay(100)
            subscription.cancelAndJoin()
            subscription = null
            delay(300)
            assertEquals(1, model.state.value.snapshots.size)
            secondSubscription.cancelAndJoin()
            secondSubscription = null
            delay(300)
            db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = id, timestampMs = 2000, appPssMb = 2f, collectionMethod = "fixture"))
            delay(500)
            assertEquals(0, model.state.value.snapshots.size)
            assertEquals(2, db.performanceSampleDao().getBySession(id).size)
            subscription = CoroutineScope(Dispatchers.Main).launch { model.state.collect {} }
            withTimeout(10_000) { while (model.state.value.snapshots.size != 2) delay(50) }
            assertEquals(2f, model.state.value.snapshots.last().appPssMb!!, 0f)
            assertEquals("fixture", model.state.value.snapshots.first().processes!!.single().name)
        } finally {
            subscription?.cancelAndJoin()
            secondSubscription?.cancelAndJoin()
            db.performanceSessionDao().delete(id)
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
