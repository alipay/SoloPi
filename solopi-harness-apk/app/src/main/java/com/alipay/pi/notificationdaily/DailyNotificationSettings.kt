package com.alipay.pi.notificationdaily

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dailySettingsStore by preferencesDataStore(name = "daily_notification_settings")

data class DailyNotificationSettings(
    val enabled: Boolean = true,
    val hour: Int = 23,
    val minute: Int = 0,
    val excludedPackages: Set<String> = emptySet(),
    val enabledSinceEpochMillis: Long = 0L,
)

@Singleton
class DailyNotificationSettingsRepository internal constructor(private val context: Context, private val now: () -> Long) {
    @Inject constructor(@ApplicationContext context: Context) : this(context, System::currentTimeMillis)
    private val enabled = booleanPreferencesKey("enabled")
    private val hour = intPreferencesKey("hour")
    private val minute = intPreferencesKey("minute")
    private val excluded = stringSetPreferencesKey("excluded_packages")
    private val enabledSince = longPreferencesKey("enabled_since_epoch_millis")

    private fun read(prefs: Preferences) = DailyNotificationSettings(prefs[enabled] ?: true,
        (prefs[hour] ?: 23).coerceIn(0, 23), (prefs[minute] ?: 0).coerceIn(0, 59),
        prefs[excluded].orEmpty(), prefs[enabledSince] ?: 0L)

    val settings: Flow<DailyNotificationSettings> = context.dailySettingsStore.data.map(::read)

    suspend fun ensureEnabledSince(): DailyNotificationSettings = read(context.dailySettingsStore.edit { prefs ->
        if ((prefs[enabled] ?: true) && (prefs[enabledSince] ?: 0L) <= 0L) {
            prefs[enabledSince] = now()
        }
    })

    suspend fun update(value: DailyNotificationSettings) {
        require(value.hour in 0..23 && value.minute in 0..59)
        context.dailySettingsStore.edit { prefs ->
            val wasEnabled = prefs[enabled] ?: true
            if (value.enabled && (!wasEnabled || (prefs[enabledSince] ?: 0L) <= 0L)) {
                prefs[enabledSince] = now()
            }
            prefs[enabled] = value.enabled
            prefs[hour] = value.hour
            prefs[minute] = value.minute
            prefs[excluded] = value.excludedPackages.toSet()
        }
    }
}
