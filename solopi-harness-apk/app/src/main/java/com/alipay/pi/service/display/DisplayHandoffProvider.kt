package com.alipay.pi.service.display

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import java.security.MessageDigest
import java.security.SecureRandom

/** One-use, in-memory handoff from the locally launched shell process. */
internal object DisplayHandoff {
    private var nonce: String? = null
    private var issuedAt = 0L
    private var helper: IDisplayHelper? = null

    @Synchronized fun issue(): String {
        check(nonce == null && helper == null) { "A display helper is already starting or active" }
        return ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
            .also { nonce = it; issuedAt = SystemClock.elapsedRealtime() }
    }

    @Synchronized fun accept(extras: Bundle?, uid: Int, pid: Int, apk: String): Bundle? {
        val expected = nonce ?: return null
        val supplied = extras?.getString("nonce") ?: return null
        if (uid != 2000 || pid <= 0 || extras.getInt("pid", -1) != pid ||
            extras.getString("apk") != apk || SystemClock.elapsedRealtime() - issuedAt !in 0..30_000 ||
            !MessageDigest.isEqual(expected.toByteArray(), supplied.toByteArray())) return null
        val binder = extras.getBinder("helper") ?: return null
        val candidate = IDisplayHelper.Stub.asInterface(binder)
        val identity = runCatching { candidate.identity() }.getOrNull() ?: return null
        if (identity.size != 2 || identity[0] != uid || identity[1] != pid) return null
        nonce = null
        helper = candidate
        return Bundle().apply { putBoolean("accepted", true) }
    }

    @Synchronized fun current(): IDisplayHelper? = helper
    @Synchronized fun clear() { nonce = null; helper = null }
}

class DisplayHandoffProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
        if (method == "attach") DisplayHandoff.accept(extras, Binder.getCallingUid(), Binder.getCallingPid(),
            requireNotNull(context).applicationInfo.sourceDir) else null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
