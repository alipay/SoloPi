package com.alipay.pi.ui.scanner

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material3.MaterialTheme
import com.alipay.pi.R
import com.alipay.pi.testing.ScanSessionGate
import com.alipay.pi.testing.ScanWorkflowCoordinator
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** Private page for a user-directed scan; decoded content is returned, never executed. */
@AndroidEntryPoint
class ProtocolScanActivity : AppCompatActivity() {
    @Inject lateinit var workflow: ScanWorkflowCoordinator
    private var sessionId: String? = null
    private var generation: Long = -1L
    private var attached = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_SESSION_ID)
        val token = intent.getLongExtra(EXTRA_GENERATION, -1L)
        if (id == null || token < 0L || !workflow.attach(id, token, this)) { finish(); return }
        sessionId = id; generation = token; attached = true
        setContent {
            MaterialTheme {
                ScannerCaptureScreen(
                    title = getString(R.string.scanner_title),
                    onBack = ::finish,
                    supportedFormats = ScanSessionGate.CODE_TYPES.keys,
                    onPermissionRequired = { workflow.permissionRequired(id, token, this) },
                    onPermissionResult = { granted ->
                        if (!workflow.ownsActive(id, token, this)) { finish(); false }
                        else if (!granted) { workflow.fail(id, token, this, "Camera permission was denied"); finish(); false }
                        else { workflow.permissionGranted(id, token, this); true }
                    },
                    canBindCamera = { workflow.canUseCamera(id, token, this) },
                    acceptBarcode = { content, format -> workflow.completed(id, token, this, content, format) },
                    onCameraReady = { workflow.ready(id, token, this) },
                    onCameraFailure = { message -> workflow.fail(id, token, this, message); finish() },
                    onBarcodeDetected = { _, _ -> runOnUiThread { finish() } }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (attached) sessionId?.let { workflow.foreground(it, generation, this) }
    }

    override fun onStop() {
        if (attached) sessionId?.let { workflow.background(it, generation, this) }
        super.onStop()
    }

    override fun onDestroy() {
        if (attached) sessionId?.let { workflow.detach(it, generation, this, isChangingConfigurations) }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SESSION_ID = "scan_session_id"
        const val EXTRA_GENERATION = "scan_generation"
    }
}
