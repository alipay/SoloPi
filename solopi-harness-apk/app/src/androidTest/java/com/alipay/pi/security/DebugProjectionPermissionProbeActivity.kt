package com.alipay.pi.security

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log

/** Runs under the independent test APK UID, without adopting shell permissions. */
class DebugProjectionPermissionProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dumpGranted = checkSelfPermission("android.permission.DUMP") == PackageManager.PERMISSION_GRANTED
        val blocked = try {
            startActivity(Intent().setComponent(ComponentName("com.alipay.pi", "com.alipay.pi.testing.ScreenProjectionProbeActivity")))
            false
        } catch (_: SecurityException) { true }
        Log.i("ProjectionPermissionProbe", "dumpGranted=$dumpGranted blocked=$blocked")
        finish()
    }
}
