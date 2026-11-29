package com.alipay.pi.testing

import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BatteryTemperatureInstrumentedTest {
    @Test fun temperatureSamplesPreserveNegativeValuesAndMissingFields() = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        var broadcast: Intent? = null
        val context = object : ContextWrapper(base) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
                return if (receiver == null && filter?.hasAction(Intent.ACTION_BATTERY_CHANGED) == true) {
                    broadcast
                } else {
                    super.registerReceiver(receiver, filter)
                }
            }
        }
        val collector = PerformanceCollector(context, AdbManager(base))
        collector.newSession().use { session ->
            suspend fun temperature() = session.sample(base.packageName, pid = 0, items = setOf("Temperature"))
                .batteryTemperatureC

            broadcast = Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_TEMPERATURE, -55)
            assertEquals(-5.5f, temperature()!!, 0f)
            broadcast = Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
            assertEquals(0f, temperature()!!, 0f)
            broadcast = Intent(Intent.ACTION_BATTERY_CHANGED)
            assertNull(temperature())
            broadcast = null
            assertNull(temperature())
        }
    }
}
