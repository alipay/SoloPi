package com.alipay.pi.testing

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import com.google.gson.JsonObject

/** Capture non-identifier device characteristics at the start of a replay. */
internal object ReplayDeviceSnapshot {
    fun capture(context: Context): String? = runCatching {
        JsonObject().apply {
            addProperty("capturedAtMs", System.currentTimeMillis())
            addProperty("apiLevel", Build.VERSION.SDK_INT)
            addProperty("androidVersion", Build.VERSION.RELEASE.take(128))
            addProperty("manufacturer", Build.MANUFACTURER.take(128))
            addProperty("model", Build.MODEL.take(128))
            runCatching displayCapture@{
                val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@displayCapture
                @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(display::getRealMetrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0 && display.rotation in 0..3) {
                    add("display", JsonObject().apply {
                        addProperty("width", metrics.widthPixels)
                        addProperty("height", metrics.heightPixels)
                        addProperty("rotation", display.rotation)
                    })
                }
            }
        }.toString()
    }.getOrNull()
}
