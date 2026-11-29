package com.alipay.pi.data.model

import android.annotation.SuppressLint
import android.app.LocaleManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.app.AppLocalesMetadataHolderService
import androidx.core.app.LocaleManagerCompat
import androidx.core.app.AppLocalesStorageHelper
import androidx.core.os.LocaleListCompat
import java.util.Locale

/** One locale selection shared by Settings and background workflow callers. */
object AppLanguage {
    private const val PREFERENCES = "app_language_selection"
    private const val TAGS = "language_tags"
    private const val FRAMEWORK_MIGRATED = "framework_migrated"

    @SuppressLint("RestrictedApi") // AndroidX exposes no other pre-Activity API for its pre-33 stored locale.
    fun initialize(context: Context) {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33) {
            if (!prefs.getBoolean(FRAMEWORK_MIGRATED, false)) {
                val component = ComponentName(context, AppLocalesMetadataHolderService::class.java)
                val packageManager = context.packageManager
                if (packageManager.getComponentEnabledSetting(component) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                    val manager = requireNotNull(context.getSystemService(LocaleManager::class.java))
                    if (manager.applicationLocales.isEmpty) {
                        val tags = if (prefs.contains(TAGS)) prefs.getString(TAGS, "").orEmpty()
                        else AppLocalesStorageHelper.readLocales(context)
                        manager.applicationLocales = LocaleList.forLanguageTags(tags)
                    }
                    // AppCompat uses the metadata holder's enabled state as its migration marker.
                    // Our app-owned record is newer than its legacy file after a background update.
                    packageManager.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                }
                prefs.edit().putBoolean(FRAMEWORK_MIGRATED, true).commit()
            }
            return
        }
        val tags = if (!prefs.contains(TAGS)) {
            val oldTags = LocaleManagerCompat.getApplicationLocales(context).toLanguageTags()
            prefs.edit().putString(TAGS, oldTags).commit()
            oldTags
        } else prefs.getString(TAGS, "").orEmpty()
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tags))
    }

    fun selectedTags(context: Context): String = if (Build.VERSION.SDK_INT >= 33) {
        LocaleManagerCompat.getApplicationLocales(context).toLanguageTags()
    } else {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (prefs.contains(TAGS)) prefs.getString(TAGS, "").orEmpty()
        else LocaleManagerCompat.getApplicationLocales(context).toLanguageTags()
    }

    /** Call on the main thread: a locale change can recreate activities. */
    fun select(context: Context, tag: String) {
        if (Build.VERSION.SDK_INT >= 33) {
            val manager = requireNotNull(context.getSystemService(LocaleManager::class.java))
            manager.applicationLocales = LocaleList.forLanguageTags(tag)
        } else {
            val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            check(prefs.edit().putString(TAGS, tag).commit()) { "Cannot persist app language" }
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
        }
    }

    fun tag(value: Int): String = when (value) {
        0 -> ""
        1 -> "zh-CN"
        2 -> "en"
        3 -> "zh-TW"
        else -> error("Unsupported language")
    }

    fun code(tags: String): Int? {
        if (tags.isBlank()) return 0
        val locale = Locale.forLanguageTag(tags.substringBefore(','))
        return when (locale.language.lowercase(Locale.ROOT)) {
            "en" -> 2
            "zh" -> if (locale.script.equals("Hant", true) || locale.country.uppercase(Locale.ROOT) in setOf("TW", "HK", "MO")) 3 else 1
            else -> null
        }
    }
}
