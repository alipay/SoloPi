package com.alipay.pi.memory

import com.alipay.pi.data.db.MemoryEntity
import com.alipay.pi.data.db.MemorySource
import com.alipay.pi.data.security.KeystoreStringCipher
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class MemoryRecordCodec(
    private val gson: Gson,
    private val encrypt: (String, String) -> String = cipher::encrypt,
    private val decrypt: (String, String) -> String? = cipher::decrypt
) {
    suspend fun encode(value: MemoryEntity): MemoryEntity = withContext(Dispatchers.IO) {
        val text = gson.toJson(Text(value.topic, value.content, value.keywords, value.source))
        value.copy(topic = "", content = "", keywords = "", protectedText = encrypt(aad(value), text))
    }

    suspend fun decode(value: MemoryEntity): MemoryEntity? {
        val encrypted = value.protectedText ?: return value
        return withContext(Dispatchers.IO) {
            val json = decrypt(aad(value), encrypted) ?: return@withContext null
            val text = runCatching { gson.fromJson(json, Text::class.java) }.getOrNull() ?: return@withContext null
            value.copy(topic = text.topic, content = text.content, keywords = text.keywords, protectedText = null).also {
                it.source = text.source
            }
        }
    }

    private fun aad(value: MemoryEntity) = "${value.agentId.length}:${value.agentId}:${value.id}"

    private data class Text(val topic: String, val content: String, val keywords: String, val source: MemorySource?)

    private companion object {
        val cipher = KeystoreStringCipher("solopi_memory_v1")
    }
}
