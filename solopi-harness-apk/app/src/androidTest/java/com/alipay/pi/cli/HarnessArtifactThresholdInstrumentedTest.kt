package com.alipay.pi.cli

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.gson.JsonObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HarnessArtifactThresholdInstrumentedTest {
    @Test fun schemeResponsesAboveLimitUseOwnedArtifact() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.cacheDir, "artifact-threshold-${UUID.randomUUID()}")
        check(root.mkdir())
        val isolated = object : ContextWrapper(context) { override fun getCacheDir(): File = root }
        try {
            val store = HarnessArtifactStore(isolated)
            fun content(length: Int) = JsonObject().apply { addProperty("value", "a".repeat(length)) }.toString()
            val inline = store.externalize("execute_solopi_scheme", "fixture-small", content(31 * 1024)).asJsonObject
            assertFalse(inline.has("externalized"))
            val external = store.externalize("execute_solopi_scheme", "fixture-large", content(33 * 1024)).asJsonObject
            assertTrue(external.get("externalized").asBoolean)
            val metadata = external.getAsJsonObject("artifact")
            assertEquals("harness_exports/artifacts/fixture-large.json", metadata.get("relative_path").asString)
            val bytes = File(root, metadata.get("relative_path").asString).readBytes()
            assertEquals(bytes.size.toLong(), metadata.get("byte_size").asLong)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(digest, metadata.get("sha256").asString)
        } finally { root.deleteRecursively() }
    }
}
