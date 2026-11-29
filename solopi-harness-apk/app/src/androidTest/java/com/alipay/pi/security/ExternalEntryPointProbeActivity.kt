package com.alipay.pi.security

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log

class ExternalEntryPointProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dumpGranted = checkSelfPermission(DUMP_PERMISSION) == PackageManager.PERMISSION_GRANTED
        val schemeBlocked = try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(STATUS_URI)).apply {
                    component = ComponentName(CONTROLLER_PACKAGE, SCHEME_ACTIVITY)
                }
            )
            false
        } catch (_: SecurityException) {
            true
        }
        Log.i(TAG, "dumpPermissionGranted=$dumpGranted schemeBlocked=$schemeBlocked")
        finish()
    }

    private companion object {
        const val TAG = "SoloPiSecurityProbe"
        const val DUMP_PERMISSION = "android.permission.DUMP"
        const val CONTROLLER_PACKAGE = "com.alipay.pi"
        const val SCHEME_ACTIVITY = "com.alipay.pi.ui.SoloPiSchemeActivity"
        const val STATUS_URI = "solopi://startaction/status?type=status"
    }
}
