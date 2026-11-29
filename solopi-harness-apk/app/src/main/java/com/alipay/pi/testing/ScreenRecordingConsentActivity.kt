package com.alipay.pi.testing

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.data.repository.ScreenRecordingRepository
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

@AndroidEntryPoint
class ScreenRecordingConsentActivity : ComponentActivity() {
    @Inject lateinit var repository: ScreenRecordingRepository
    @Inject lateinit var commands: ScreenRecordingCommandCoordinator
    @Inject lateinit var consentCoordinator: ScreenRecordingConsentCoordinator

    private var sessionId: String? = null
    private var consentAttached = false
    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val id = sessionId
        val projectionData = result.data
        if (id != null && result.resultCode == Activity.RESULT_OK && projectionData != null) {
            lifecycleScope.launch {
                // Code security: timeout and consent compete for one atomic session transition.
                val started = withContext(NonCancellable) {
                    commands.grant(id, result.resultCode, projectionData)
                }
                setResult(if (started) Activity.RESULT_OK else Activity.RESULT_CANCELED)
                finish()
            }
            return@registerForActivityResult
        }
        if (id != null) {
            lifecycleScope.launch {
                repository.failPending(id, "permission_denied", "Screen capture permission was denied")
                setResult(Activity.RESULT_CANCELED)
                finish()
            }
            return@registerForActivityResult
        }
        setResult(Activity.RESULT_CANCELED)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        val id = sessionId
        val session = id?.let(repository::getSession)
        if (id.isNullOrBlank() || session?.status != ScreenRecordingStatus.PENDING_PERMISSION) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        if (!consentCoordinator.attach(id, this)) {
            lifecycleScope.launch { repository.failPending(id, "permission_ui_unavailable", "Screen capture permission page is no longer active") }
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        consentAttached = true
        if (savedInstanceState == null) {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val captureIntent = if (session.config.coldStartTarget != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent()
            projectionLauncher.launch(captureIntent)
        }
    }

    override fun onDestroy() {
        if (consentAttached) sessionId?.let { consentCoordinator.detach(it, this, isChangingConfigurations) }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_SESSION_ID = "session_id"

        fun start(context: Context, sessionId: String, config: ScreenRecordingConfig) {
            config.validated()
            context.startActivity(
                Intent(context, ScreenRecordingConsentActivity::class.java)
                    .putExtra(EXTRA_SESSION_ID, sessionId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
