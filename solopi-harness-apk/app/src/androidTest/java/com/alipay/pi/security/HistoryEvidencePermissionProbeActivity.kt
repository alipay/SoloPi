package com.alipay.pi.security

import android.app.Activity
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log

/** Runs in the test APK UID; never adopts shell permissions or logs image contents. */
class HistoryEvidencePermissionProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra("name")
        if (name == null || !java.util.regex.Pattern.matches("history-[0-9]+\\.png", name)) { finish(); return }
        val granted = checkSelfPermission("android.permission.DUMP") == PackageManager.PERMISSION_GRANTED
        val blocked = try {
            val stream = contentResolver.openInputStream(Uri.parse("content://com.alipay.pi.evidence/harness_exports/history/" + name))
            if (stream != null) { try { stream.read() } finally { stream.close() } }
            false
        } catch (_: SecurityException) { true }
        Log.i("HistoryEvidenceProbe", "name=$name dumpGranted=$granted blocked=$blocked")
        finish()
    }
}
