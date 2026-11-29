package com.alipay.pi.cli

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.gson.JsonObject
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HarnessImportStagerInstrumentedTest {
    @Test fun maximumSizedPayloadCanBeCommittedWithoutTruncation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = requireNotNull(context.getExternalFilesDir("harness-import")).canonicalFile
        val stager = HarnessImportStager(context)
        val content = ByteArray(2 * 1024 * 1024) { (it % 239).toByte() }
        val digest = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        fun call(action: String, block: JsonObject.() -> Unit = {}) = stager.execute(JsonObject().apply { addProperty("action", action); block() })
        val id = call("begin") { addProperty("uploadId", "maximum"); addProperty("sizeBytes", content.size); addProperty("sha256", digest) }.get("stageId").asString
        var committed: File? = null
        try {
            var offset = 0
            while (offset < content.size) {
                val chunk = content.copyOfRange(offset, minOf(offset + 48 * 1024, content.size))
                call("append") { addProperty("stageId", id); addProperty("offset", offset); addProperty("data", Base64.encodeToString(chunk, Base64.NO_WRAP)) }
                offset += chunk.size
            }
            val result = call("commit") { addProperty("stageId", id) }
            committed = File(result.get("path").asString).canonicalFile
            assertEquals(root, committed.parentFile)
            assertArrayEquals(content, committed.readBytes())
        } finally {
            committed?.let { file -> check(file.parentFile == root && file.name == "staged-$id.json" && file.delete()) }
        }
    }

    @Test fun chunksAreBoundedIdempotentAndOnlyCommittedAfterDigestMatches() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = requireNotNull(context.getExternalFilesDir("harness-import")).canonicalFile
        val stager = HarnessImportStager(context)
        val content = ByteArray(60_000) { (it % 251).toByte() }
        val digest = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        fun call(action: String, block: JsonObject.() -> Unit = {}) = stager.execute(JsonObject().apply { addProperty("action", action); block() })
        fun expect(code: String, operation: () -> Unit) {
            try { operation(); fail("Expected $code") } catch (e: HarnessImportStager.StageError) { assertEquals(code, e.code) }
        }
        val id = call("begin") { addProperty("uploadId", "main"); addProperty("sizeBytes", content.size); addProperty("sha256", digest) }.get("stageId").asString
        var committed: File? = null
        try {
            val one = content.copyOfRange(0, 48_000)
            val two = content.copyOfRange(48_000, content.size)
            fun append(offset: Int, data: ByteArray) = call("append") {
                addProperty("stageId", id); addProperty("offset", offset); addProperty("data", Base64.encodeToString(data, Base64.NO_WRAP))
            }
            assertEquals(48_000, append(0, one).get("offset").asInt)
            val resumed = call("begin") { addProperty("uploadId", "main"); addProperty("sizeBytes", content.size); addProperty("sha256", digest) }
            assertEquals(id, resumed.get("stageId").asString)
            assertEquals(48_000, resumed.get("offset").asInt)
            expect("upload_id_conflict") { call("begin") { addProperty("uploadId", "main"); addProperty("sizeBytes", 1); addProperty("sha256", digest) } }
            assertEquals(48_000, append(0, one).get("offset").asInt)
            expect("chunk_conflict") { append(0, byteArrayOf(99)) }
            expect("invalid_offset") { append(50_000, two) }
            expect("incomplete_stage") { call("commit") { addProperty("stageId", id) } }
            assertEquals(content.size, append(48_000, two).get("offset").asInt)
            val done = call("commit") { addProperty("stageId", id) }
            committed = File(done.get("path").asString).canonicalFile
            assertEquals(root, committed.parentFile)
            assertEquals("staged-$id.json", committed.name)
            assertArrayEquals(content, committed.readBytes())
            assertEquals(committed.path, call("commit") { addProperty("stageId", id) }.get("path").asString)
            assertTrue(call("begin") { addProperty("uploadId", "main"); addProperty("sizeBytes", content.size); addProperty("sha256", digest) }.get("committed").asBoolean)
            expect("stage_committed") { call("abort") { addProperty("stageId", id) } }
            val wrong = call("begin") { addProperty("uploadId", "wrong"); addProperty("sizeBytes", 1); addProperty("sha256", "0".repeat(64)) }.get("stageId").asString
            call("append") { addProperty("stageId", wrong); addProperty("offset", 0); addProperty("data", "AQ==") }
            expect("sha256_mismatch") { call("commit") { addProperty("stageId", wrong) } }
            assertTrue(call("abort") { addProperty("stageId", wrong) }.get("aborted").asBoolean)
            val active = (1..4).map { index -> call("begin") { addProperty("uploadId", "capacity-$index"); addProperty("sizeBytes", 1); addProperty("sha256", "0".repeat(64)) }.get("stageId").asString }
            expect("staging_busy") { call("begin") { addProperty("uploadId", "capacity-overflow"); addProperty("sizeBytes", 1); addProperty("sha256", "0".repeat(64)) } }
            active.forEach { item -> call("abort") { addProperty("stageId", item) } }
            expect("invalid_stage_id") { call("commit") { addProperty("stageId", "../escape") } }
        } finally {
            committed?.let { file ->
                check(file.parentFile == root && file.name == "staged-$id.json")
                check(file.delete())
            }
        }
    }
}
