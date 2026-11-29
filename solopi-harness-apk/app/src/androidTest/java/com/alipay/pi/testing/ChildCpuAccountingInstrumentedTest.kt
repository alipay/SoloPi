package com.alipay.pi.testing

import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.TimeUnit
import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Uses one short-lived child owned and reaped by this test process. */
@RunWith(AndroidJUnit4::class)
class ChildCpuAccountingInstrumentedTest {
    @Test fun waitedChildCpuAppearsInSeparateDeviceShare() {
        val pid = Process.myPid()
        fun snapshot(): PerformanceCollector.Companion.CpuProcSnapshot {
            val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("cat /proc/stat")
            val data = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() } +
                "\n" + File("/proc/self/stat").readText()
            return requireNotNull(PerformanceCollector.parseCpuProcSnapshot(data))
        }

        val state = PerformanceCollector.SamplingState()
        val before = snapshot()
        assertNotNull(before.childTicks)
        state.cpu(pid, before)
        val child = ProcessBuilder("sh", "-c", "i=0; while [ \"\$i\" -lt 600000 ]; do i=\$((i+1)); done").start()
        try {
            assertTrue("Fixture child did not finish", child.waitFor(15, TimeUnit.SECONDS))
            assertTrue("Fixture child failed", child.exitValue() == 0)
        } finally { if (child.isAlive) child.destroyForcibly() }
        val after = snapshot()
        assertTrue("Reaped child must contribute measured CPU ticks", after.childTicks!! > before.childTicks!!)
        state.cpu(pid, after)
        val own = requireNotNull(state.cpuDeviceShare(pid))
        val includingChild = requireNotNull(state.cpuShareWithChildren(pid))
        assertTrue("Child-inclusive share must exceed parent-only share", includingChild > own)
    }
}
