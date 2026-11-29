package com.alipay.pi.a2a

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class A2ACredentialStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val gson: Gson
) {
    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val STORAGE_FILE = "a2a_credentials.json"
        private const val MAX_CREDENTIAL_BYTES = 16 * 1024
        private const val MAX_STORAGE_BYTES = 512 * 1024L
    }

    private val mutex = Mutex()
    private val storageFile: File
        get() = File(context.noBackupFilesDir, STORAGE_FILE)
    private val entryType = object : TypeToken<MutableMap<String, EncryptedCredential>>() {}.type

    suspend fun putDevelopmentBearer(agentId: String, credential: String) = withContext(Dispatchers.IO) {
        require(agentId.isNotBlank()) { "Agent ID is required" }
        val credentialBytes = credential.toByteArray(Charsets.UTF_8)
        require(credentialBytes.isNotEmpty() && credentialBytes.size <= MAX_CREDENTIAL_BYTES) {
            "Credential size is invalid"
        }
        mutex.withLock {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey(agentId))
            cipher.updateAAD(agentId.toByteArray(Charsets.UTF_8))
            val encrypted = cipher.doFinal(credentialBytes)
            val entries = readEntries()
            entries[agentId] = EncryptedCredential(
                version = 1,
                iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
                ciphertext = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            )
            writeEntries(entries)
        }
    }

    suspend fun getDevelopmentBearer(agentId: String): String? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val entry = readEntries()[agentId] ?: return@withLock null
            runCatching {
                val keyStore = loadKeyStore()
                val key = keyStore.getKey(alias(agentId), null) as? SecretKey ?: return@runCatching null
                val cipher = Cipher.getInstance(CIPHER)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    GCMParameterSpec(128, Base64.decode(entry.iv, Base64.NO_WRAP))
                )
                cipher.updateAAD(agentId.toByteArray(Charsets.UTF_8))
                cipher.doFinal(Base64.decode(entry.ciphertext, Base64.NO_WRAP))
                    .toString(Charsets.UTF_8)
            }.getOrNull()
        }
    }

    suspend fun contains(agentId: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock { agentId in readEntries() }
    }

    suspend fun remove(agentId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val entries = readEntries()
            if (entries.remove(agentId) != null) writeEntries(entries)
            val keyStore = loadKeyStore()
            val alias = alias(agentId)
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        }
    }

    internal fun hasKeyMaterial(agentId: String): Boolean {
        return loadKeyStore().containsAlias(alias(agentId))
    }

    private fun getOrCreateKey(agentId: String): SecretKey {
        val keyStore = loadKeyStore()
        (keyStore.getKey(alias(agentId), null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias(agentId),
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun loadKeyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun alias(agentId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(agentId.toByteArray(Charsets.UTF_8))
        val suffix = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(32)
        return "solopi_a2a_dev_$suffix"
    }

    private fun readEntries(): MutableMap<String, EncryptedCredential> {
        if (!storageFile.isFile || storageFile.length() > MAX_STORAGE_BYTES) return linkedMapOf()
        return runCatching {
            gson.fromJson<MutableMap<String, EncryptedCredential>>(storageFile.readText(), entryType)
        }.getOrNull() ?: linkedMapOf()
    }

    private fun writeEntries(entries: Map<String, EncryptedCredential>) {
        storageFile.parentFile?.mkdirs()
        if (entries.isEmpty()) {
            storageFile.delete()
            return
        }
        val temporary = File(storageFile.parentFile, "$STORAGE_FILE.tmp")
        FileOutputStream(temporary).use { output ->
            output.write(gson.toJson(entries).toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        try {
            Files.move(
                temporary.toPath(),
                storageFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                temporary.toPath(),
                storageFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (error: Exception) {
            temporary.delete()
            throw IllegalStateException("Unable to persist encrypted A2A credentials", error)
        }
    }

    private data class EncryptedCredential(
        val version: Int,
        val iv: String,
        val ciphertext: String
    )
}
