package com.alipay.pi.testing

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NetworkRecoveryStoreInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferenceName = "network_recovery_test_${java.util.UUID.randomUUID()}"
    private val prefs = context.getSharedPreferences(preferenceName, 0)
    private val store = SharedPreferencesNetworkRestrictionStore(context, preferenceName)

    @Before fun reset() { assertTrue(prefs.edit().clear().commit()) }
    @After fun clean() { assertTrue(prefs.edit().clear().commit()) }

    @Test fun incompleteActiveRecordsStayPending() = runBlocking {
        val cases = listOf(
            mapOf("active" to true),
            mapOf("active" to true, "target_package" to "com.example.target", "restore_token" to "token"),
            mapOf("active" to true, "target_package" to "com.example.target", "restore_token" to "token", "wifi_known" to true),
            mapOf("active" to true, "target_package" to "com.example.target", "restore_token" to "token", "wifi_known" to true, "wifi_enabled" to false)
        )
        for (fields in cases) {
            val editor = prefs.edit().clear()
            fields.forEach { (key, value) -> when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is String -> editor.putString(key, value)
            } }
            assertTrue(editor.commit())
            val runner = object : NetworkRestrictionCommandRunner {
                override val isConnected = false
                override suspend fun execute(command: String): String = error("No network command expected")
            }
            val controller = NetworkRestrictionController(store, runner)
            assertTrue(controller.state.value.restorePending)
            assertTrue(controller.stop().restorePending)
            assertTrue(prefs.getBoolean("active", false))
        }
    }

    @Test fun validRecordRoundTrips() {
        val snapshot = NetworkRestoreSnapshot("com.example.target", 60, 1, 2, true, false, "token")
        assertTrue(store.save(snapshot))
        assertEquals(snapshot, store.load())
        val legacySnapshot = snapshot.copy(mobileDataEnabled = null)
        assertTrue(store.save(legacySnapshot))
        assertEquals(legacySnapshot, store.load())
        assertTrue(store.clear())
        assertNull(store.load())
    }
}
