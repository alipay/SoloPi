package com.alipay.pi.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.alipay.pi.workflow.SoloPiWorkflowRouter
import com.google.gson.Gson
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class SoloPiSchemeActivity : ComponentActivity() {

    @Inject lateinit var router: SoloPiWorkflowRouter
    @Inject lateinit var gson: Gson

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.dataString
        if (uri.isNullOrBlank()) {
            finishWithError("Workflow URI is required")
            return
        }
        lifecycleScope.launch {
            val result = router.executeProtected(uri)
            val resultJson = result.toJson(gson)
            Log.i(TAG, "action=${result.action} status=${result.status} success=${result.success}")
            setResult(
                if (result.success) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Intent().putExtra(EXTRA_RESULT, resultJson)
            )
            Toast.makeText(
                this@SoloPiSchemeActivity,
                if (result.success) "SoloPi ${result.action} 执行成功" else "SoloPi 工作流失败：${result.message}",
                Toast.LENGTH_LONG
            ).show()
            finish()
        }
    }

    private fun finishWithError(message: String) {
        Log.w(TAG, message)
        setResult(Activity.RESULT_CANCELED, Intent().putExtra(EXTRA_RESULT, message))
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    companion object {
        const val EXTRA_RESULT = "solopi_workflow_result"
        private const val TAG = "SoloPiScheme"
    }
}
