package com.alipay.pi.ui.chat

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.data.model.ModelConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Configures a disposable emulator to use the host's loopback-only scripted model. */
@RunWith(AndroidJUnit4::class)
class SecondaryTakeoverChatFixtureTest {
    @Test fun configure() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTakeoverChat") == "1")
        check(Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu"))
        val port = requireNotNull(args.getString("modelPort")?.toIntOrNull()).also { require(it in 1024..65535) }
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        app.configRepository.ensureMigrated()
        app.configRepository.saveConfig(ModelConfig(baseUrl = "http://127.0.0.1:$port/v1", modelName = "takeover-fixture", apiKey = "test-only"))
        app.soloPiSettingsRepository.updateSetting {
            it.copy(adbServer = "127.0.0.1:5555", secondaryDisplayControlEnabled = true)
        }
    }
}
