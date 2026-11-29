package com.alipay.pi.testing

import android.content.Context
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.service.adb.AdbManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Requires a disposable remote ADB peer, never a loopback alias. */
@RunWith(AndroidJUnit4::class)
class PerformanceRemoteAdbInstrumentedTest {
    @Test fun remoteAdbDoesNotReplaceLocalPerformanceData() = runBlocking {
        val address = InstrumentationRegistry.getArguments().getString("remotePerformancePeer")
        assumeTrue(!address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val endpoint = AdbEndpoint.parse(address!!)
        val adb = AdbManager(context)
        try {
            adb.connect(endpoint.host, endpoint.port)
            assertTrue(adb.isConnected)
            assertFalse(adb.isLocalConnected)
            PerformanceCollector(context, adb).newSession().use { session ->
                session.sample(context.packageName, Process.myPid(), setOf("CPU", "Memory"))
                delay(1_100)
                val sample = session.sample(context.packageName, Process.myPid(), setOf("CPU", "Memory"))
                assertEquals("android_api", sample.collectionMethod)
                assertNotNull("Local process CPU must remain available", sample.appCpuPercent)
                assertNotNull("Local process memory must remain available", sample.appPssMb)
                assertTrue(sample.appPssMb!! > 0)
                assertEquals(Process.myPid(), sample.processes?.singleOrNull()?.pid)
            }
        } finally { adb.disconnect() }
    }
}
