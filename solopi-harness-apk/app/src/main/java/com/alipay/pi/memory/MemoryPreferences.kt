package com.alipay.pi.memory

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.memoryPreferences by preferencesDataStore(name = "chat_memory")

data class MemorySettings(
    val useMemory: Boolean = true,
    val autoRemember: Boolean = true,
    val extractionModelId: String? = null
)

@Singleton
class MemoryPreferences @Inject constructor(@ApplicationContext context: Context) {
    private val store = context.memoryPreferences

    val settings = store.data.map { MemorySettings(it[USE_MEMORY] ?: true, it[AUTO_REMEMBER] ?: true, it[EXTRACTION_MODEL]) }

    suspend fun isEnabled(): Boolean = try {
        settings.first().useMemory
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    suspend fun setUseMemory(enabled: Boolean) {
        store.edit { it[USE_MEMORY] = enabled }
    }

    suspend fun setAutoRemember(enabled: Boolean) {
        store.edit { it[AUTO_REMEMBER] = enabled }
    }

    suspend fun setExtractionModel(id: String?) {
        store.edit { prefs ->
            if (id == null) prefs.remove(EXTRACTION_MODEL) else prefs[EXTRACTION_MODEL] = id
        }
    }

    private companion object {
        val USE_MEMORY = booleanPreferencesKey("use_memory")
        val EXTRACTION_MODEL = stringPreferencesKey("extraction_model")
        val AUTO_REMEMBER = booleanPreferencesKey("auto_remember")
    }
}
