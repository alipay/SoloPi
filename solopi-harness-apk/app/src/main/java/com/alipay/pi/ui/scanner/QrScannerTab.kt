package com.alipay.pi.ui.scanner

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.alipay.pi.R
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.workflow.SoloPiWorkflowResult
import com.google.gson.Gson
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors as JExecutors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * QR/barcode scanner tab — inline camera preview with real-time detection.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QrScannerTab(
    onSendToAgent: (QrScannerViewModel.ScanResult) -> Unit = {},
    viewModel: QrScannerViewModel = hiltViewModel(),
    onOpenDrawer: (() -> Unit)? = null
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val manualOwner = remember { Any() }
    var manualOwned by remember { mutableStateOf(false) }

    DisposableEffect(viewModel, manualOwner) {
        manualOwned = viewModel.acquireManual(manualOwner)
        onDispose { viewModel.releaseManual(manualOwner) }
    }

    // Camera permission launcher
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onPermissionResult(granted)
    }

    // Check initial permission state
    LaunchedEffect(manualOwned) {
        if (!manualOwned) return@LaunchedEffect
        val hasPermission = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.CAMERA
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        viewModel.onPermissionResult(hasPermission)
        if (!hasPermission) {
            permissionLauncher.launch(android.Manifest.permission.CAMERA)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.scanner_title)) },
                navigationIcon = {
                    onOpenDrawer?.let { open ->
                        IconButton(onClick = open) {
                            Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.nav_open_drawer))
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                !manualOwned -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text(stringResource(R.string.scanner_camera_busy))
                            Button(onClick = { manualOwned = viewModel.acquireManual(manualOwner) }) {
                                Text(stringResource(R.string.scanner_again))
                            }
                        }
                    }
                }
                !state.hasCameraPermission -> {
                    // Permission request view
                    Box(
                        modifier = Modifier.fillMaxSize(),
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
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                            Text(
                                stringResource(R.string.scanner_camera_permission),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(onClick = {
                                permissionLauncher.launch(android.Manifest.permission.CAMERA)
                            }) {
                                Text(stringResource(R.string.scanner_grant_permission))
                            }
                        }
                    }
                }
                state.scannedResult != null -> {
                    // Scan result view
                    ScanResultView(
                        result = state.scannedResult!!,
                        onCopy = {
                            clipboardManager.setText(AnnotatedString(state.scannedResult!!.content))
                            Toast.makeText(context, context.getString(R.string.scanner_copied), Toast.LENGTH_SHORT).show()
                        },
                        onOpenUrl = {
                            val url = state.scannedResult!!.content
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            } catch (e: Exception) {
                                Toast.makeText(context, context.getString(R.string.scanner_open_failed, e.message), Toast.LENGTH_LONG).show()
                            }
                        },
                        onSendToAgent = {
                            onSendToAgent(state.scannedResult!!)
                        },
                        workflowAction = state.workflowAction,
                        isWorkflowRunning = state.isWorkflowRunning,
                        workflowResult = state.workflowResult,
                        onExecuteWorkflow = viewModel::executeWorkflow,
                        onScanAgain = { viewModel.clearResult() },
                        modifier = Modifier.fillMaxSize()
                    )
                }
                else -> {
                    // Camera preview
                    ScannerCameraPreview(
                        onBarcodeDetected = viewModel::onBarcodeDetected,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

/**
 * Camera preview with a scan overlay (corner brackets animation).
 */
@Composable
internal fun ScannerCameraPreview(
    onBarcodeDetected: (String, String) -> Unit,
    modifier: Modifier = Modifier,
    supportedFormats: Set<String>? = null,
    canBindCamera: () -> Boolean = { true },
    acceptBarcode: (String, String) -> Boolean = { _, _ -> true },
    onCameraReady: () -> Unit = {},
    onCameraFailure: ((String) -> Unit)? = null
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val currentBarcode by rememberUpdatedState(onBarcodeDetected)
    val currentAccept by rememberUpdatedState(acceptBarcode)
    val currentReady by rememberUpdatedState(onCameraReady)
    val currentFailure by rememberUpdatedState(onCameraFailure)
    val currentCanBind by rememberUpdatedState(canBindCamera)
    val analyzer = remember(lifecycleOwner, supportedFormats) {
        BarcodeAnalyzer({ content, format -> currentBarcode(content, format) }, supportedFormats,
            { content, format -> currentAccept(content, format) })
    }
    val analysisExecutor = remember(lifecycleOwner) { JExecutors.newSingleThreadExecutor() }
    val disposed = remember(lifecycleOwner) { AtomicBoolean(false) }
    var boundCameraProvider: ProcessCameraProvider? by remember(lifecycleOwner) { mutableStateOf(null) }
    var boundPreview: Preview? by remember(lifecycleOwner) { mutableStateOf(null) }
    var boundAnalysis: ImageAnalysis? by remember(lifecycleOwner) { mutableStateOf(null) }
    var observedState: LiveData<CameraState>? by remember(lifecycleOwner) { mutableStateOf(null) }
    var stateObserver: Observer<CameraState>? by remember(lifecycleOwner) { mutableStateOf(null) }
    val failureReported = remember(lifecycleOwner) { AtomicBoolean(false) }
    val analyzerStarted = remember(lifecycleOwner) { AtomicBoolean(false) }

    DisposableEffect(lifecycleOwner) {
        onDispose {
            // Code security: never let a closing page unbind another scanner's camera use cases.
            disposed.set(true)
            stateObserver?.let { observedState?.removeObserver(it) }
            boundAnalysis?.clearAnalyzer()
            val owned = listOfNotNull(boundPreview, boundAnalysis).toTypedArray()
            if (owned.isNotEmpty()) runCatching { boundCameraProvider?.unbind(*owned) }
            analysisExecutor.shutdownNow()
        }
    }

    Box(modifier = modifier) {
        key(lifecycleOwner) { AndroidView(
            factory = { ctx ->
                val previewView = PreviewView(ctx)
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)

                cameraProviderFuture.addListener({
                    if (disposed.get() || !currentCanBind()) return@addListener
                    try {
                        val cameraProvider = cameraProviderFuture.get()
                        if (disposed.get() || !currentCanBind()) return@addListener
                        val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
                        val imageAnalysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                        boundCameraProvider = cameraProvider
                        boundPreview = preview
                        boundAnalysis = imageAnalysis
                        val camera = cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            imageAnalysis
                        )
                        if (disposed.get() || !currentCanBind()) {
                            imageAnalysis.clearAnalyzer()
                            cameraProvider.unbind(preview, imageAnalysis)
                        } else {
                            val observer = Observer<CameraState> { state ->
                                if (!disposed.get() && currentCanBind()) {
                                    if (state.type == CameraState.Type.OPEN) {
                                        currentReady()
                                        if (currentCanBind() && analyzerStarted.compareAndSet(false, true)) {
                                            imageAnalysis.setAnalyzer(analysisExecutor, analyzer)
                                        }
                                    }
                                    if (state.error?.type == CameraState.ErrorType.CRITICAL && failureReported.compareAndSet(false, true)) {
                                        currentFailure?.invoke("Unable to open the camera")
                                            ?: Toast.makeText(ctx, ctx.getString(R.string.scanner_camera_failed, "Camera unavailable"), Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                            observedState = camera.cameraInfo.cameraState
                            stateObserver = observer
                            observedState?.observe(lifecycleOwner, observer)
                        }
                    } catch (e: Exception) {
                        boundAnalysis?.clearAnalyzer()
                        val owned = listOfNotNull(boundPreview, boundAnalysis).toTypedArray()
                        if (owned.isNotEmpty()) runCatching { boundCameraProvider?.unbind(*owned) }
                        if (!disposed.get() && failureReported.compareAndSet(false, true)) {
                            currentFailure?.invoke("Unable to initialize camera scanner")
                                ?: Toast.makeText(ctx, ctx.getString(R.string.scanner_camera_failed, e.message), Toast.LENGTH_LONG).show()
                        }
                    }
                }, ContextCompat.getMainExecutor(ctx))

                previewView
            },
            modifier = Modifier.fillMaxSize()
        ) }

        // Scan overlay — corner brackets centered on screen
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            ScanOverlayFrame(
                size = 240.dp,
                color = MaterialTheme.colorScheme.primary
            )
        }

        // Bottom hint text
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(bottom = 48.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                stringResource(R.string.scanner_frame_hint),
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .background(
                        Color.Black.copy(alpha = 0.5f),
                        RoundedCornerShape(16.dp)
                    )
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }
    }
}

/**
 * Scan frame overlay — just corner brackets.
 */
@Composable
private fun ScanOverlayFrame(size: androidx.compose.ui.unit.Dp, color: Color) {
    val cornerLength = 24.dp
    val cornerWidth = 3.dp
    Box(
        modifier = Modifier
            .size(size)
            .border(1.dp, color.copy(alpha = 0.3f))
    ) {
        // Top-left corner
        Box(modifier = Modifier.align(Alignment.TopStart).size(cornerLength, cornerWidth).background(color))
        Box(modifier = Modifier.align(Alignment.TopStart).size(cornerWidth, cornerLength).background(color))
        // Top-right corner
        Box(modifier = Modifier.align(Alignment.TopEnd).size(cornerLength, cornerWidth).background(color))
        Box(modifier = Modifier.align(Alignment.TopEnd).size(cornerWidth, cornerLength).background(color))
        // Bottom-left corner
        Box(modifier = Modifier.align(Alignment.BottomStart).size(cornerLength, cornerWidth).background(color))
        Box(modifier = Modifier.align(Alignment.BottomStart).size(cornerWidth, cornerLength).background(color))
        // Bottom-right corner
        Box(modifier = Modifier.align(Alignment.BottomEnd).size(cornerLength, cornerWidth).background(color))
        Box(modifier = Modifier.align(Alignment.BottomEnd).size(cornerWidth, cornerLength).background(color))
    }
}

/**
 * Display scan result with copy/open/send actions.
 */
@Composable
private fun ScanResultView(
    result: QrScannerViewModel.ScanResult,
    onCopy: () -> Unit,
    onOpenUrl: () -> Unit,
    onSendToAgent: () -> Unit,
    workflowAction: String?,
    isWorkflowRunning: Boolean,
    workflowResult: com.alipay.pi.workflow.SoloPiWorkflowResult?,
    onExecuteWorkflow: () -> Unit,
    onScanAgain: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Success icon
        Icon(
            Icons.Filled.QrCodeScanner,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.primary
        )

        Text(
            stringResource(R.string.scanner_result),
            style = MaterialTheme.typography.titleLarge
        )

        // Format badge
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
        ) {
            Text(
                result.formatName,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium
            )
        }

        // Content card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    result.content,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Action buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onCopy,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.scanner_copy))
            }

            val isUrl = result.content.startsWith("http://") || result.content.startsWith("https://")
            if (isUrl) {
                OutlinedButton(
                    onClick = onOpenUrl,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.scanner_open))
                }
            }

            OutlinedButton(
                onClick = onSendToAgent,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.scanner_send_agent))
            }
        }

        if (workflowAction != null) {
            Button(
                onClick = onExecuteWorkflow,
                enabled = !isWorkflowRunning,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    if (isWorkflowRunning) {
                        stringResource(R.string.scanner_workflow_running)
                    } else {
                        stringResource(R.string.scanner_execute_workflow, workflowAction)
                    }
                )
            }
        }

        workflowResult?.let { result ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (result.success) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    }
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        if (result.success) {
                            stringResource(R.string.scanner_workflow_success)
                        } else {
                            stringResource(R.string.scanner_workflow_failed)
                        },
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        result.message,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (result.success && result.action == "status") {
                        when (result.data.get("controllerStatus")?.asString) {
                            "none" -> Text(stringResource(R.string.scanner_status_idle))
                            "recording" -> Text(stringResource(R.string.scanner_status_recording,
                                result.data.get("recordedSteps")?.asInt ?: 0))
                            "performance" -> Text(stringResource(R.string.scanner_status_performance))
                        }
                        (result.data.get("pageText") ?: result.data.get("page"))?.takeIf { it.isJsonPrimitive }?.asString?.let { page ->
                            Text(page, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (result.success && result.action == "performance") {
                        if (result.data.get("queryMode")?.asString == "listItems") {
                            val items = result.data.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
                                ?.mapNotNull { item -> when {
                                    item.isJsonObject -> item.asJsonObject.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                                    item.isJsonPrimitive && item.asJsonPrimitive.isString -> item.asString
                                    else -> null
                                } }.orEmpty()
                            Text(stringResource(R.string.scanner_perf_items, items.joinToString(", ")),
                                style = MaterialTheme.typography.bodySmall)
                        } else if (result.status in setOf("running", "idle")) {
                            PerformanceWorkflowStatus(result)
                        }
                    }
                    if (result.success && result.action == "record") {
                        RecordingWorkflowStatus(result)
                    }
                    if (result.action == "replay") {
                        ReplayWorkflowStatus(result)
                    }
                    if (result.success && result.action == "config") {
                        ConfigWorkflowStatus(result)
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Scan again
        Button(
            onClick = onScanAgain,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.scanner_again))
        }
    }
}

@Composable
private fun ConfigWorkflowStatus(result: SoloPiWorkflowResult) {
    val configs = result.data.get("configs")?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { value -> value.isJsonObject }?.asJsonObject }
        ?: listOfNotNull(result.data.get("config")?.takeIf { it.isJsonObject }?.asJsonObject)
    configs.forEach { config ->
        val key = config.get("key")?.asString.orEmpty()
        val labelId = when (key) {
            "KEY_USE_LANGUAGE" -> R.string.solopi_language
            "KEY_ALLOW_REPLAY_DIFFERENT_APP" -> R.string.solopi_allow_cross_app
            "KEY_RESTART_APP_ON_PLAY" -> R.string.solopi_restart_before_replay
            "KEY_MAX_WAIT_TIME" -> R.string.solopi_max_wait
            "KEY_MAX_SCROLL_FIND_COUNT" -> R.string.solopi_max_scroll
            "KEY_HIGHLIGHT_REPLAY_NODE" -> R.string.solopi_highlight_node
            "KEY_DISPLAY_SYSTEM_APP" -> R.string.solopi_display_system_apps
            "KEY_SCREENSHOT_RESOLUTION" -> R.string.solopi_screenshot_resolution
            "KEY_AUTO_CLEAR_FILES_DAYS" -> R.string.solopi_auto_clear_days
            "KEY_GLOBAL_SETTINGS" -> R.string.solopi_global_parameters
            "KEY_ADB_SERVER" -> R.string.solopi_adb_server
            "KEY_PERFORMANCE_UPLOAD" -> R.string.solopi_performance_upload
            "KEY_RECORD_SCREEN_UPLOAD" -> R.string.solopi_screen_record_upload
            else -> null
        }
        val label = labelId?.let { stringResource(it) } ?: key
        val value = config.get("value")?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
        val display = when {
            config.get("redacted")?.asBoolean == true -> stringResource(R.string.scanner_config_redacted)
            key == "KEY_USE_LANGUAGE" && value != null -> stringResource(when (value.asInt) {
                0 -> R.string.solopi_language_system
                1 -> R.string.solopi_language_chinese
                2 -> R.string.solopi_language_english
                3 -> R.string.solopi_language_traditional_chinese
                else -> R.string.scanner_config_unknown
            })
            value?.isBoolean == true -> stringResource(if (value.asBoolean) R.string.scanner_config_enabled else R.string.scanner_config_disabled)
            value == null -> stringResource(R.string.scanner_config_unknown)
            value.asString.isBlank() -> stringResource(R.string.common_not_configured)
            else -> value.asString
        }
        Text(stringResource(R.string.scanner_config_value, label, display), style = MaterialTheme.typography.bodySmall)
        if (config.get("writable")?.asBoolean == false) {
            Text(stringResource(R.string.scanner_config_settings_only), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ReplayWorkflowStatus(result: SoloPiWorkflowResult) {
    result.data.get("caseName")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        Text(stringResource(R.string.scanner_replay_case_name, it), style = MaterialTheme.typography.bodySmall)
    }
    result.data.get("caseId")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        SelectionContainer { Text(stringResource(R.string.scanner_replay_case_id, it), style = MaterialTheme.typography.bodySmall) }
    }
    result.data.get("runId")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        SelectionContainer { Text(stringResource(R.string.scanner_replay_run_id, it), style = MaterialTheme.typography.bodySmall) }
    }
    result.data.get("requestId")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        SelectionContainer { Text(stringResource(R.string.scanner_replay_request_id, it), style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun RecordingWorkflowStatus(result: SoloPiWorkflowResult) {
    val statusLabel = when (result.status) {
        "recording" -> R.string.scanner_record_active
        "draft" -> R.string.scanner_record_draft
        "stopped" -> R.string.scanner_record_saved
        "idle" -> R.string.scanner_record_idle
        else -> null
    }
    statusLabel?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
    result.data.get("sessionId")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        SelectionContainer { Text(stringResource(R.string.scanner_record_session_id, it), style = MaterialTheme.typography.bodySmall) }
    }
    result.data.get("targetApp")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        Text(stringResource(R.string.scanner_record_target, it), style = MaterialTheme.typography.bodySmall)
    }
    result.data.get("stepCount")?.takeIf { it.isJsonPrimitive }?.asInt?.let {
        Text(stringResource(R.string.scanner_record_steps, it), style = MaterialTheme.typography.bodySmall)
    }
    result.data.get("caseId")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        SelectionContainer { Text(stringResource(R.string.scanner_record_case_id, it), style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun PerformanceWorkflowStatus(result: SoloPiWorkflowResult) {
    val queryMode = result.data.get("queryMode")?.takeIf { it.isJsonPrimitive }?.asString
    if (result.status == "idle") {
        Text(stringResource(if (queryMode == null) R.string.scanner_perf_idle else R.string.scanner_perf_query_idle), style = MaterialTheme.typography.bodyMedium)
        result.data.get("session")?.takeIf { it.isJsonObject }?.asJsonObject?.let { last ->
            last.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                SelectionContainer { Text(stringResource(R.string.scanner_perf_session_id, it), style = MaterialTheme.typography.bodySmall) }
            }
            last.get("status")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                Text(stringResource(R.string.scanner_perf_last_status, it), style = MaterialTheme.typography.bodySmall)
            }
        }
        return
    }
    val session = result.data.get("session")?.takeIf { it.isJsonObject }?.asJsonObject
    Text(stringResource(if (queryMode == null) R.string.scanner_perf_running else R.string.scanner_perf_query_running), style = MaterialTheme.typography.bodyMedium)
    session?.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        SelectionContainer {
            Text(stringResource(R.string.scanner_perf_session_id, it), style = MaterialTheme.typography.bodySmall)
        }
    }
    session?.get("targetPackage")?.takeIf { it.isJsonPrimitive }?.asString?.let {
        Text(stringResource(R.string.scanner_perf_target, it), style = MaterialTheme.typography.bodySmall)
    }
    session?.get("sampleCount")?.takeIf { it.isJsonPrimitive }?.asInt?.let {
        Text(stringResource(R.string.scanner_perf_samples, it), style = MaterialTheme.typography.bodySmall)
    }
    if (queryMode == "status") {
        val items = result.data.get("runningItems")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { item -> item.isJsonPrimitive }?.asString }.orEmpty()
        Text(stringResource(R.string.scanner_perf_running_items, items.joinToString(", ")), style = MaterialTheme.typography.bodySmall)
        return
    }
    val latest = result.data.get("samples")?.takeIf { it.isJsonArray }?.asJsonArray?.lastOrNull()
    val snapshot = remember(latest) { runCatching { Gson().fromJson(latest, PerformanceSnapshot::class.java) }.getOrNull() }
    val response = (result.data.get("structuredValues") ?: result.data.get("values"))?.takeIf { it.isJsonObject }?.asJsonObject
        ?.get("Response")?.takeIf { it.isJsonObject }?.asJsonObject
    response?.get("responseTimeMs")?.takeIf { it.isJsonPrimitive }?.asLong?.let {
        Text(stringResource(R.string.scanner_perf_response, it), style = MaterialTheme.typography.bodySmall)
    }
    response?.get("refreshTimeMs")?.takeIf { it.isJsonPrimitive }?.asLong?.let {
        Text(stringResource(R.string.scanner_perf_refresh, it), style = MaterialTheme.typography.bodySmall)
    }
    if (snapshot == null) {
        Text(stringResource(R.string.scanner_perf_no_sample), style = MaterialTheme.typography.bodySmall)
        return
    }
    Text(stringResource(R.string.scanner_perf_sample_time,
        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(snapshot.timestampMs))), style = MaterialTheme.typography.bodySmall)
    snapshot.appCpuPercent?.let { Text(stringResource(R.string.scanner_perf_app_cpu, it), style = MaterialTheme.typography.bodySmall) }
    snapshot.totalCpuPercent?.let { Text(stringResource(R.string.scanner_perf_device_cpu, it), style = MaterialTheme.typography.bodySmall) }
    snapshot.appPssMb?.let { Text(stringResource(R.string.scanner_perf_app_memory, it), style = MaterialTheme.typography.bodySmall) }
    snapshot.availMemMb?.let { Text(stringResource(R.string.scanner_perf_available_memory, it), style = MaterialTheme.typography.bodySmall) }
    snapshot.fps?.let { Text(stringResource(R.string.scanner_perf_fps, it), style = MaterialTheme.typography.bodySmall) }
    if (snapshot.fps != null || snapshot.windowJankyFrames != null || snapshot.windowMaxFrameMs != null) {
        val frameTime = snapshot.frameSampledAtMs
        Text(if (frameTime == null) stringResource(R.string.perf_frame_time_unknown) else
            stringResource(R.string.perf_frame_sampled, DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(frameTime))),
            style = MaterialTheme.typography.bodySmall)
        snapshot.frameActivity?.let { Text(stringResource(R.string.perf_frame_activity, it), style = MaterialTheme.typography.bodySmall) }
    }
    snapshot.rxSpeedKbS?.let { Text(stringResource(R.string.scanner_perf_rx, it), style = MaterialTheme.typography.bodySmall) }
    snapshot.txSpeedKbS?.let { Text(stringResource(R.string.scanner_perf_tx, it), style = MaterialTheme.typography.bodySmall) }
    if (snapshot.appUidTrafficSource in setOf("adb_uid", "adb_uid_stats")) {
        Text(stringResource(if (snapshot.appUidTrafficSource == "adb_uid") R.string.perf_app_traffic_realtime else R.string.perf_app_traffic_shell_stats), style = MaterialTheme.typography.bodySmall)
        snapshot.appUidRxSpeedKbS?.let { Text("${stringResource(R.string.perf_app_traffic_receive_speed)}: ${"%.1f".format(it)} KB/s", style = MaterialTheme.typography.bodySmall) }
        snapshot.appUidTxSpeedKbS?.let { Text("${stringResource(R.string.perf_app_traffic_send_speed)}: ${"%.1f".format(it)} KB/s", style = MaterialTheme.typography.bodySmall) }
    } else if (snapshot.appUidTrafficSource == "usage_stats") {
        Text(stringResource(R.string.perf_app_traffic_delayed), style = MaterialTheme.typography.bodySmall)
    }
    snapshot.batteryPowerMw?.let { Text(stringResource(R.string.scanner_perf_power, it), style = MaterialTheme.typography.bodySmall) }
    snapshot.batteryTemperatureC?.let { Text(stringResource(R.string.scanner_perf_temperature, it), style = MaterialTheme.typography.bodySmall) }
    snapshot.cpuTemperatureC?.let { Text(stringResource(R.string.scanner_perf_cpu_temperature, it), style = MaterialTheme.typography.bodySmall) }
    if (queryMode == "current" && result.data.get("values")?.asJsonObject?.size() == 0) {
        Text(stringResource(R.string.scanner_perf_no_values), style = MaterialTheme.typography.bodySmall)
    }
}
