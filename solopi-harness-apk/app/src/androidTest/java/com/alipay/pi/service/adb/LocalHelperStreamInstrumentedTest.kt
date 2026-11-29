package com.alipay.pi.service.adb

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit opt-in: uses a disposable emulator's own ADB daemon. */
@RunWith(AndroidJUnit4::class)
class LocalHelperStreamInstrumentedTest {
    @Test fun localHelperCanOpenCloseAndOpenAgain() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableLocalAdb") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val adb = AdbManager(ApplicationProvider.getApplicationContext())
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            repeat(2) {
                val stream = adb.openLocalHelperStream("printf solopi-helper-fixture")
                try { assertEquals("solopi-helper-fixture", stream.source.readUtf8()) }
                finally { stream.close() }
            }
        } finally { adb.disconnect() }
    }
}
