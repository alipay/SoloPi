package com.alipay.pi.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.alipay.pi.data.model.SoloPiSettings
import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.data.model.GlobalReplayParameters
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Repository for SoloPi legacy settings, backed by DataStore.
 * Migrated from SoloPi's SPService (SharedPreferences).
 */
@Singleton
class SoloPiSettingsRepository @Inject constructor(
    private val context: Context
) {
    private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "solopi_settings")

    // Keys
    private object Keys {
        val AUTOMATION_FLOATING_CONTROLS = booleanPreferencesKey("automationFloatingControls")
        val ALLOW_REPLAY_DIFFERENT_APP = booleanPreferencesKey("allowReplayDifferentApp")
        val RESTART_APP_ON_PLAY = booleanPreferencesKey("restartAppOnPlay")
        val MAX_WAIT_TIME_MS = longPreferencesKey("maxWaitTimeMs")
        val MAX_SCROLL_FIND_COUNT = intPreferencesKey("maxScrollFindCount")
        val HIGHLIGHT_REPLAY_NODE = booleanPreferencesKey("highlightReplayNode")
        val GLOBAL_SETTINGS = stringPreferencesKey("globalSettings")
        val SCREENSHOT_RESOLUTION = intPreferencesKey("screenshotResolution")
        val DISPLAY_SYSTEM_APP = booleanPreferencesKey("displaySystemApp")
        val SECONDARY_DISPLAY_CONTROL_ENABLED = booleanPreferencesKey("secondaryDisplayControlEnabled")
        val SECONDARY_DISPLAY_PREVIEW_ENABLED = booleanPreferencesKey("secondaryDisplayPreviewEnabled")
        val SECONDARY_DISPLAY_INTERACTIVE_FOCUS_ENABLED = booleanPreferencesKey("secondaryDisplayInteractiveFocusEnabled")
        val AUTO_CLEAR_FILES_DAYS = intPreferencesKey("autoClearFilesDays")
        val ADB_SERVER = stringPreferencesKey("adbServer")
        val PERFORMANCE_UPLOAD_URL = stringPreferencesKey("performanceUploadUrl")
        val RECORD_SCREEN_UPLOAD_URL = stringPreferencesKey("recordScreenUploadUrl")
    }

    val settingsFlow: Flow<SoloPiSettings> = context.dataStore.data.map { it.toSettings() }

    suspend fun updateSetting(transform: (SoloPiSettings) -> SoloPiSettings) {
        context.dataStore.edit { prefs ->
            val current = prefs.toSettings()
            val candidate = transform(current).normalized()
            val updated = candidate.copy(
                adbServer = runCatching { AdbEndpoint.parse(candidate.adbServer) }
                    .fold(onSuccess = { candidate.adbServer }, onFailure = { current.adbServer }),
                globalSettings = GlobalReplayParameters.canonicalizeOrNull(candidate.globalSettings)
                    ?: current.globalSettings
            )
            prefs[Keys.ALLOW_REPLAY_DIFFERENT_APP] = updated.allowReplayDifferentApp
            prefs[Keys.AUTOMATION_FLOATING_CONTROLS] = updated.automationFloatingControls
            prefs[Keys.RESTART_APP_ON_PLAY] = updated.restartAppOnPlay
            prefs[Keys.MAX_WAIT_TIME_MS] = updated.maxWaitTimeMs
            prefs[Keys.MAX_SCROLL_FIND_COUNT] = updated.maxScrollFindCount
            prefs[Keys.HIGHLIGHT_REPLAY_NODE] = updated.highlightReplayNode
            prefs[Keys.GLOBAL_SETTINGS] = updated.globalSettings
            prefs[Keys.SCREENSHOT_RESOLUTION] = updated.screenshotResolution
            prefs[Keys.DISPLAY_SYSTEM_APP] = updated.displaySystemApp
            prefs[Keys.SECONDARY_DISPLAY_CONTROL_ENABLED] = updated.secondaryDisplayControlEnabled
            prefs[Keys.SECONDARY_DISPLAY_PREVIEW_ENABLED] = updated.secondaryDisplayPreviewEnabled
            prefs[Keys.SECONDARY_DISPLAY_INTERACTIVE_FOCUS_ENABLED] = updated.secondaryDisplayInteractiveFocusEnabled
            prefs[Keys.AUTO_CLEAR_FILES_DAYS] = updated.autoClearFilesDays
            prefs[Keys.ADB_SERVER] = updated.adbServer
            prefs[Keys.PERFORMANCE_UPLOAD_URL] = updated.performanceUploadUrl
            prefs[Keys.RECORD_SCREEN_UPLOAD_URL] = updated.recordScreenUploadUrl
        }
    }

    private fun Preferences.toSettings(): SoloPiSettings = SoloPiSettings(
        automationFloatingControls = this[Keys.AUTOMATION_FLOATING_CONTROLS] ?: false,
        allowReplayDifferentApp = this[Keys.ALLOW_REPLAY_DIFFERENT_APP] ?: false,
        restartAppOnPlay = this[Keys.RESTART_APP_ON_PLAY] ?: true,
        maxWaitTimeMs = this[Keys.MAX_WAIT_TIME_MS] ?: 10_000L,
        maxScrollFindCount = this[Keys.MAX_SCROLL_FIND_COUNT] ?: 2,
        highlightReplayNode = this[Keys.HIGHLIGHT_REPLAY_NODE] ?: true,
        globalSettings = GlobalReplayParameters.canonicalizeOrNull(this[Keys.GLOBAL_SETTINGS] ?: "{}") ?: "{}",
        screenshotResolution = this[Keys.SCREENSHOT_RESOLUTION] ?: 720,
        displaySystemApp = this[Keys.DISPLAY_SYSTEM_APP] ?: false,
        secondaryDisplayControlEnabled = this[Keys.SECONDARY_DISPLAY_CONTROL_ENABLED] ?: true,
        secondaryDisplayPreviewEnabled = this[Keys.SECONDARY_DISPLAY_PREVIEW_ENABLED] ?: true,
        secondaryDisplayInteractiveFocusEnabled = this[Keys.SECONDARY_DISPLAY_INTERACTIVE_FOCUS_ENABLED] ?: false,
        autoClearFilesDays = this[Keys.AUTO_CLEAR_FILES_DAYS] ?: 3,
        adbServer = this[Keys.ADB_SERVER] ?: "localhost:5555",
        performanceUploadUrl = this[Keys.PERFORMANCE_UPLOAD_URL] ?: "",
        recordScreenUploadUrl = this[Keys.RECORD_SCREEN_UPLOAD_URL] ?: ""
    ).normalized()
}
