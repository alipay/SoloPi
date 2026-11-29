package com.alipay.pi.debug

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.TextView
import com.alipay.pi.testing.LegacyHistoryStore
import com.alipay.pi.ui.test.LegacyHistoryActivity

/** Local-only probe for exercising the real system document grant. */
class LegacyHistoryGrantFixtureActivity : Activity() {
    private val fixtureContext by lazy {
        if (intent.getBooleanExtra("production", false)) this else object : ContextWrapper(this) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                this@LegacyHistoryGrantFixtureActivity.getSharedPreferences("legacy_grant_fixture", Context.MODE_PRIVATE)
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent.getStringExtra("operation")) {
            "open" -> {
                startActivity(LegacyHistoryActivity.intent(this, intent.getStringExtra("kind") ?: "replay"))
                finish()
            }
            "read" -> show(runCatching {
                val store = LegacyHistoryStore(fixtureContext)
                "replay=${store.records("replay").size}, performance=${store.records("performance").size}"
            }.getOrElse { "read failed: ${it.javaClass.simpleName}" })
            "clear" -> show(runCatching { LegacyHistoryStore.clearTree(fixtureContext); "cleared" }
                .getOrElse { "clear failed: ${it.javaClass.simpleName}" })
            "revoke" -> show(runCatching {
                val value = requireNotNull(fixtureContext.getSharedPreferences("legacy_history_tree", Context.MODE_PRIVATE).getString("uri", null))
                contentResolver.releasePersistableUriPermission(android.net.Uri.parse(value), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                "revoked"
            }.getOrElse { "revoke failed: ${it.javaClass.simpleName}" })
            "delete" -> show(runCatching {
                val store = LegacyHistoryStore(fixtureContext)
                val record = store.records("replay").single()
                val result = store.deleteRecord(record)
                "deleted=${result.success}, files=${result.deletedFiles}, error=${result.error}"
            }.getOrElse { "delete failed: ${it.javaClass.simpleName}" })
            else -> {
                val initial = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents/solopi-history-fixture")
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial), 1)
            }
        }
    }
    @Deprecated("Activity result used for the debug-only probe")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != 1 || resultCode != RESULT_OK || uri == null) { show("cancelled"); return }
        show(runCatching {
            if (intent.getStringExtra("operation") == "write") LegacyHistoryStore.grantWrite(fixtureContext, uri)
            else LegacyHistoryStore.setTree(fixtureContext, uri)
            "granted"
        }
            .getOrElse { "grant failed: ${it.javaClass.simpleName}" })
    }
    private fun show(message: String) { setContentView(TextView(this).apply { text = message; textSize = 24f }) }
}
