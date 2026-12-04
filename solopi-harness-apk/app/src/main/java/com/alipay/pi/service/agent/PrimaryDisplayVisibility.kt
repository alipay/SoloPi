package com.alipay.pi.service.agent

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object PrimaryDisplayVisibility : Application.ActivityLifecycleCallbacks {
    private const val BACKGROUND_DELAY_MS = 250L
    private val startedActivities = mutableSetOf<Activity>()
    private val handler = Handler(Looper.getMainLooper())
    private val _visible = MutableStateFlow(false)
    val visible = _visible.asStateFlow()
    private val markHidden = Runnable { _visible.value = startedActivities.isNotEmpty() }

    @Suppress("DEPRECATION")
    override fun onActivityStarted(activity: Activity) {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.display
            else activity.windowManager.defaultDisplay
        if (display?.displayId != Display.DEFAULT_DISPLAY) return
        handler.removeCallbacks(markHidden)
        startedActivities.add(activity)
        _visible.value = true
    }

    override fun onActivityStopped(activity: Activity) = remove(activity)

    override fun onActivityDestroyed(activity: Activity) = remove(activity)

    private fun remove(activity: Activity) {
        if (startedActivities.remove(activity) && startedActivities.isEmpty()) {
            handler.postDelayed(markHidden, BACKGROUND_DELAY_MS)
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
