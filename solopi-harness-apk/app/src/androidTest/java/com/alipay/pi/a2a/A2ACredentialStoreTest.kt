package com.alipay.pi.a2a

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class A2ACredentialStoreTest {
    @Test
    fun encryptedCredentialIsNotPlaintextAndDeleteRemovesKey() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = A2ACredentialStore(context, Gson())
        val agentId = "instrumentation-${UUID.randomUUID()}"
        val secret = "test-secret-${UUID.randomUUID()}"
        val storageFile = File(context.noBackupFilesDir, "a2a_credentials.json")

        try {
            store.putDevelopmentBearer(agentId, secret)

            assertEquals(secret, store.getDevelopmentBearer(agentId))
            assertTrue(store.hasKeyMaterial(agentId))
            assertFalse(storageFile.readText().contains(secret))

            store.remove(agentId)
            assertNull(store.getDevelopmentBearer(agentId))
            assertFalse(store.hasKeyMaterial(agentId))
        } finally {
            store.remove(agentId)
        }
    }
}
