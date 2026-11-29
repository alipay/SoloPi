package com.alipay.pi.data.repository

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.alipay.pi.data.model.RunningConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.runningConfigDataStore: DataStore<Preferences> by preferencesDataStore(name = "running_config")

@Singleton
class RunningConfigRepository @Inject constructor(
    private val context: Context,
    private val gson: Gson
) {
    companion object {
        private const val TAG = "RunningConfigRepository"
    }

    private object Keys {
        val RUNNING_CONFIG = stringPreferencesKey("running_config_json")
    }

    val runningConfigFlow: Flow<RunningConfig> = context.runningConfigDataStore.data.map { prefs ->
        val json = prefs[Keys.RUNNING_CONFIG]
        if (json.isNullOrBlank()) {
            RunningConfig()
        } else {
            try {
                gson.fromJson(json, RunningConfig::class.java) ?: RunningConfig()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse running config", e)
                RunningConfig()
            }
        }
    }

    suspend fun saveRunningConfig(config: RunningConfig) {
        context.runningConfigDataStore.edit { prefs ->
            prefs[Keys.RUNNING_CONFIG] = gson.toJson(config)
        }
    }

    suspend fun updateRunningConfig(transform: (RunningConfig) -> RunningConfig) {
        context.runningConfigDataStore.edit { prefs ->
            val currentJson = prefs[Keys.RUNNING_CONFIG]
            val current = if (currentJson.isNullOrBlank()) {
                RunningConfig()
            } else {
                try {
                    gson.fromJson(currentJson, RunningConfig::class.java) ?: RunningConfig()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse running config for update", e)
                    RunningConfig()
                }
            }
            val updated = transform(current)
            prefs[Keys.RUNNING_CONFIG] = gson.toJson(updated)
        }
    }
}
