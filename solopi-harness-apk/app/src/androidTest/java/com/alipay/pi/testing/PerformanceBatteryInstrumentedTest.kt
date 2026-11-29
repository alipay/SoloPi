package com.alipay.pi.testing

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.service.adb.AdbManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PerformanceBatteryInstrumentedTest {
    @Test fun batterySampleRetainsSystemCurrentAndVoltage(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val currentBefore = manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val sample = PerformanceCollector(context, AdbManager(context)).newSession().use {
            it.sample(context.packageName, items = setOf("Battery"))
        }
        val currentAfter = manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val voltage = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
        assertNotNull(voltage)
        assertEquals(voltage, sample.batteryVoltageMv)
        // The system can change the reading while collecting, so check it only when stable.
        if (currentBefore == currentAfter && currentBefore != Long.MIN_VALUE) {
            assertEquals(currentBefore / 1000f, sample.batteryCurrentMa!!, 0.001f)
        }
    }
}
