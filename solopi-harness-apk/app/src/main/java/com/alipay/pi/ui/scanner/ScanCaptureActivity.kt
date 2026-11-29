package com.alipay.pi.ui.scanner

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.alipay.pi.R
import com.alipay.pi.testing.ScanStepMode
import com.alipay.pi.testing.ScanWorkflowCoordinator
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import android.widget.Toast

/** Private scanner used by the case editor to return decoded content and format. */
@AndroidEntryPoint
class ScanCaptureActivity : AppCompatActivity() {
    @Inject lateinit var scanWorkflow: ScanWorkflowCoordinator
    private var ownsManualScan = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = ScanStepMode.fromWireValue(intent.getStringExtra(EXTRA_MODE))
        if (mode == null) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        ownsManualScan = scanWorkflow.acquireManual(this)
        if (!ownsManualScan) {
            Toast.makeText(this, R.string.scanner_camera_busy, Toast.LENGTH_LONG).show()
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        setContent {
            MaterialTheme {
                ScannerCaptureScreen(
                    title = titleFor(mode),
                    onBack = ::finish,
                    onBarcodeDetected = { content, format ->
                        runOnUiThread {
                            setResult(
                                Activity.RESULT_OK,
                                Intent()
                                    .putExtra(EXTRA_MODE, mode.wireValue)
                                    .putExtra(EXTRA_CONTENT, content)
                                    .putExtra(EXTRA_FORMAT, format)
                            )
                            finish()
                        }
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        if (ownsManualScan) scanWorkflow.releaseManual(this)
        super.onDestroy()
    }

    private fun titleFor(mode: ScanStepMode): String = when (mode) {
        ScanStepMode.SCHEME -> getString(R.string.scanner_scheme)
        ScanStepMode.REMOTE_PARAMETERS -> getString(R.string.scanner_remote_parameters)
        ScanStepMode.QR_CODE -> getString(R.string.scanner_qr_content)
        ScanStepMode.BARCODE -> getString(R.string.scanner_barcode_content)
    }

    companion object {
        const val EXTRA_MODE = "scan_step_mode"
        const val EXTRA_CONTENT = "scan_content"
        const val EXTRA_FORMAT = "scan_format"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScannerCaptureScreen(
    title: String,
    onBack: () -> Unit,
    onBarcodeDetected: (String, String) -> Unit,
    supportedFormats: Set<String>? = null,
    onPermissionRequired: () -> Unit = {},
    onPermissionResult: (Boolean) -> Boolean = { true },
    canBindCamera: () -> Boolean = { true },
    acceptBarcode: (String, String) -> Boolean = { _, _ -> true },
    onCameraReady: () -> Unit = {},
    onCameraFailure: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (onPermissionResult(granted)) hasCameraPermission = granted }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            onPermissionRequired()
            permissionLauncher.launch(Manifest.permission.CAMERA)
        } else onPermissionResult(true)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = context.getString(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        if (hasCameraPermission) {
            ScannerCameraPreview(
                onBarcodeDetected = onBarcodeDetected,
                modifier = Modifier.fillMaxSize().padding(padding),
                supportedFormats = supportedFormats,
                canBindCamera = canBindCamera,
                acceptBarcode = acceptBarcode,
                onCameraReady = onCameraReady,
                onCameraFailure = onCameraFailure
            )
        } else {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Icon(
                        Icons.Filled.QrCodeScanner,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(context.getString(R.string.scanner_camera_permission))
                    Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text(context.getString(R.string.scanner_grant_permission))
                    }
                }
            }
        }
    }
}
