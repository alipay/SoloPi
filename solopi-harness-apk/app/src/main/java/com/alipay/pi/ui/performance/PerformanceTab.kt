package com.alipay.pi.ui.performance

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.R
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.deviceUsedMemoryMb
import com.alipay.pi.testing.AppUidNetworkStats
import com.alipay.pi.testing.PerformanceMetrics
import com.alipay.pi.testing.PerformancePreviewPhase
import com.alipay.pi.ui.UiMessage
import com.alipay.pi.ui.test.chart.ChartMode
import com.alipay.pi.ui.test.chart.PerformanceChartsCard
import com.alipay.pi.ui.test.LegacyHistoryActivity
import com.alipay.pi.ui.resolve
import com.alipay.pi.ui.live.LocalAdbSetup
import com.alipay.pi.ui.live.LiveControlViewModel
import com.alipay.pi.testing.LiveControlPhase
import java.text.DateFormat
import java.util.Date

private enum class MonitoringMode(@StringRes val label: Int) {
    DIRECT(R.string.perf_monitor_direct),
    PREVIEW(R.string.perf_preview_start)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PerformanceTab(
    viewModel: PerformanceViewModel = hiltViewModel(),
    onOpenDrawer: (() -> Unit)? = null
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var usageAccess by remember { mutableStateOf(AppUidNetworkStats.hasUsageAccess(context)) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) usageAccess = AppUidNetworkStats.hasUsageAccess(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var confirmDelete by remember { mutableStateOf(false) }
    var chooseExportFormat by remember { mutableStateOf(false) }
    var monitoringMode by rememberSaveable { mutableStateOf(MonitoringMode.DIRECT) }
    var showLocalAdb by remember { mutableStateOf(false) }
    var showTargetPicker by remember { mutableStateOf(false) }
    var targetQuery by remember { mutableStateOf("") }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri?.let { viewModel.exportSelectedSession(it) }
    }
    val csvExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        uri?.let { viewModel.exportSelectedSession(it, csvZip = true) }
    }

    if (showTargetPicker) {
        val filtered = remember(state.targetApps, targetQuery) {
            state.targetApps.filter { it.label.contains(targetQuery, ignoreCase = true) || it.packageName.contains(targetQuery, ignoreCase = true) }
        }
        AlertDialog(
            onDismissRequest = { showTargetPicker = false },
            title = { Text(stringResource(R.string.perf_choose_target)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = targetQuery, onValueChange = { targetQuery = it },
                        label = { Text(stringResource(R.string.record_target_search)) }, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    TextButton(onClick = {
                        viewModel.setTargetPackage(PerformanceMetrics.DEVICE_TARGET)
                        showTargetPicker = false
                    }) { Text(stringResource(R.string.perf_device_target)) }
                    when {
                        state.targetAppsLoading -> Text(stringResource(R.string.record_target_loading))
                        state.targetAppsFailed -> {
                            Text(stringResource(R.string.record_target_load_failed))
                            TextButton(onClick = viewModel::loadTargetApps) { Text(stringResource(R.string.record_target_retry)) }
                        }
                        filtered.isEmpty() -> Text(stringResource(R.string.record_target_empty))
                        else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                            items(filtered, key = { it.packageName }) { target ->
                                Column(Modifier.fillMaxWidth().clickable {
                                    viewModel.setTargetPackage(target.packageName)
                                    showTargetPicker = false
                                }.padding(vertical = 8.dp)) {
                                    Text(target.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(target.packageName, style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showTargetPicker = false }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    if (showLocalAdb) {
        val adbViewModel: LiveControlViewModel = hiltViewModel()
        val liveState by adbViewModel.state.collectAsStateWithLifecycle()
        val busy = liveState.phase in setOf(LiveControlPhase.STARTING, LiveControlPhase.PREPARING, LiveControlPhase.RUNNING, LiveControlPhase.STOPPING)
        AlertDialog(
            onDismissRequest = { showLocalAdb = false },
            title = { Text(stringResource(R.string.perf_setup_local_adb)) },
            text = { Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) { LocalAdbSetup(adbViewModel, busy) } },
            confirmButton = { TextButton(onClick = { showLocalAdb = false }) { Text(stringResource(R.string.test_report_close)) } }
        )
    }

    if (chooseExportFormat) {
        AlertDialog(
            onDismissRequest = { chooseExportFormat = false },
            title = { Text(stringResource(R.string.perf_export_format)) },
            confirmButton = {
                TextButton(onClick = {
                    chooseExportFormat = false
                    csvExportLauncher.launch(viewModel.suggestedExportName(csvZip = true))
                }) { Text(stringResource(R.string.perf_export_csv_zip)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    chooseExportFormat = false
                    exportLauncher.launch(viewModel.suggestedExportName())
                }) { Text(stringResource(R.string.perf_export_json)) }
            }
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.perf_delete_session)) },
            text = { Text(stringResource(R.string.perf_delete_session_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    viewModel.deleteSelectedSession()
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(stringResource(R.string.perf_title)) },
            navigationIcon = {
                onOpenDrawer?.let { open ->
                    IconButton(onClick = open) {
                        Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.nav_open_drawer))
                    }
                }
            },
            actions = {
                val preview = state.preview?.takeIf { it.active }
                if (preview?.phase == PerformancePreviewPhase.RECORDING || (preview == null && state.isCollecting)) {
                    val label = if (preview == null) R.string.perf_stop_collection else R.string.perf_preview_stop_record
                    IconButton(onClick = viewModel::stopCollection, enabled = !state.isBusy) {
                        Icon(Icons.Filled.Stop, contentDescription = stringResource(label))
                    }
                }
            }
        )
    }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            PerformanceSection {
                Text(stringResource(R.string.perf_new_session), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = state.sessionName,
                    onValueChange = viewModel::setSessionName,
                    label = { Text(stringResource(R.string.perf_session_name)) },
                    singleLine = true,
                    enabled = state.formEnabled,
                    modifier = Modifier.fillMaxWidth()
                )
                val target = state.targetApps.firstOrNull { it.packageName == state.targetPackage }
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clickable(enabled = state.formEnabled, role = Role.Button) {
                            targetQuery = ""
                            viewModel.loadTargetApps()
                            showTargetPicker = true
                        },
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.target_app_label), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        when {
                            state.deviceScope -> stringResource(R.string.perf_device_target)
                            target != null -> target.label
                            else -> state.targetPackage.ifBlank { stringResource(R.string.perf_choose_target) }
                        },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.End,
                        color = if (state.formEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val preview = state.preview?.takeIf { it.active }
                if (preview != null) {
                    val phase = requireNotNull(preview.phase)
                    Text(
                        stringResource(R.string.perf_preview_target_phase, stringResource(phase.label),
                            if (preview.targetPackage == PerformanceMetrics.DEVICE_TARGET) stringResource(R.string.perf_device_target)
                            else preview.targetPackage),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    TextButton(onClick = viewModel::showRunningOverlay, enabled = !preview.busy && !state.isBusy) {
                        Text(stringResource(R.string.perf_overlay_show))
                    }
                    if (phase == PerformancePreviewPhase.OBSERVING) {
                        Button(onClick = viewModel::beginPreviewRecording, enabled = !state.isBusy,
                            modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.perf_preview_begin_record)) }
                        OutlinedButton(onClick = viewModel::endPreview, enabled = !state.isBusy,
                            modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.perf_preview_end)) }
                    } else if (phase == PerformancePreviewPhase.RECORDING) {
                        Button(onClick = viewModel::stopCollection, enabled = !state.isBusy,
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.perf_preview_stop_record)) }
                    }
                } else if (state.isCollecting) {
                    TextButton(onClick = viewModel::showRunningOverlay, enabled = !state.isBusy) {
                        Text(stringResource(R.string.perf_overlay_show))
                    }
                    Button(
                        onClick = viewModel::stopCollection,
                        enabled = !state.isBusy,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.perf_stop_collection))
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = when (monitoringMode) {
                                MonitoringMode.DIRECT -> viewModel::startCollection
                                MonitoringMode.PREVIEW -> viewModel::startPreview
                            },
                            enabled = state.targetPackage.isNotBlank() && state.formEnabled,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.perf_start_collection), textAlign = TextAlign.Center)
                        }
                        PerformanceModeMenu(
                            mode = monitoringMode,
                            modes = MonitoringMode.entries,
                            label = MonitoringMode::label,
                            onModeChange = { monitoringMode = it },
                            enabled = state.formEnabled,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                state.error?.let {
                    Text(it.resolve(context), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if ((state.error as? UiMessage.Resource)?.resId == R.string.perf_overlay_permission_required) {
                    TextButton(onClick = {
                        val appUri = Uri.fromParts("package", context.packageName, null)
                        runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, appUri)) }
                            .recoverCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appUri)) }
                    }) { Text(stringResource(R.string.perf_grant_overlay)) }
                }
                state.message?.let {
                    Text(it.resolve(context), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                }

                HorizontalDivider()
                Text(
                    stringResource(R.string.perf_collection_options),
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.labelLarge
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.perf_sample_interval), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.width(8.dp))
                    Slider(
                        value = state.sampleIntervalMs / 1_000f,
                        onValueChange = { viewModel.setInterval((it * 1_000).toLong()) },
                        enabled = state.formEnabled,
                        valueRange = 1f..30f,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        "${state.sampleIntervalMs / 1_000}s",
                        style = MaterialTheme.typography.labelMedium,
                        textAlign = TextAlign.End,
                        modifier = Modifier.width(36.dp)
                    )
                }

                Text(stringResource(R.string.perf_metrics_label), style = MaterialTheme.typography.titleSmall)
                state.metricOptions.chunked(2).forEach { pair ->
                    Row(modifier = Modifier.fillMaxWidth()) {
                        pair.forEach { item ->
                            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                                androidx.compose.material3.Checkbox(
                                    checked = item in state.selectedItems,
                                    onCheckedChange = { viewModel.setMetric(item, it) },
                                    enabled = state.formEnabled
                                )
                                Text(item, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                if (!state.deviceScope && "Network" in state.selectedItems) {
                    Text(stringResource(R.string.perf_app_traffic_hint), style = MaterialTheme.typography.bodySmall)
                    if (usageAccess) Text(stringResource(R.string.perf_app_traffic_authorized), style = MaterialTheme.typography.labelMedium)
                    else TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }) {
                        Text(stringResource(R.string.perf_app_traffic_permission))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.perf_overlay_label), modifier = Modifier.weight(1f))
                    androidx.compose.material3.Switch(
                        checked = state.showOverlay,
                        onCheckedChange = viewModel::setShowOverlay,
                        enabled = state.formEnabled
                    )
                }
            }

            state.selectedSession?.let { session ->
                PerformanceSection {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                session.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                stringResource(R.string.perf_status_samples, statusLabel(session.status), session.sampleCount),
                                style = MaterialTheme.typography.bodySmall,
                                color = statusColor(session.status)
                            )
                        }
                        IconButton(
                            onClick = viewModel::uploadSelectedSession,
                            enabled = session.status != PerformanceSessionStatus.RUNNING && !state.isBusy
                        ) {
                            Icon(Icons.Filled.CloudUpload, contentDescription = stringResource(R.string.perf_upload))
                        }
                        IconButton(
                            onClick = { chooseExportFormat = true },
                            enabled = !state.isBusy
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = stringResource(R.string.perf_export))
                        }
                        IconButton(
                            onClick = { confirmDelete = true },
                            enabled = session.status != PerformanceSessionStatus.RUNNING && !state.isBusy
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.perf_delete_session))
                        }
                    }

                    if (state.snapshots.isNotEmpty()) {
                        LatestMetrics(state.snapshots, session.sampleCount, state.resetEvents,
                            deviceScope = session.targetPackage == PerformanceMetrics.DEVICE_TARGET)
                        val otherAppHint = showLocalAdbHint(session, state.snapshots, context.packageName)
                        val fpsHint = showFpsAdbHint(session, state.snapshots)
                        if (otherAppHint) {
                            Text(stringResource(if (session.targetPackage == PerformanceMetrics.DEVICE_TARGET)
                                R.string.perf_device_cpu_adb_hint else R.string.perf_other_app_adb_hint),
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (fpsHint) {
                            Text(stringResource(R.string.perf_fps_adb_hint), style = MaterialTheme.typography.bodySmall)
                        }
                        if (showFpsForegroundHint(session, state.snapshots)) {
                            Text(stringResource(R.string.perf_fps_foreground_hint), style = MaterialTheme.typography.bodySmall)
                        }
                        if (otherAppHint || fpsHint) {
                            TextButton(onClick = { showLocalAdb = true }) { Text(stringResource(R.string.perf_setup_local_adb)) }
                        }
                    }
                    if (!session.responseTrackingAvailableAtStart && session.targetPackage != PerformanceMetrics.DEVICE_TARGET) {
                        Text(
                            stringResource(R.string.perf_response_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    if (state.responseEvents.isNotEmpty()) {
                        ResponseSummary(
                            count = state.responseEvents.size,
                            averageResponseMs = state.responseEvents.map { it.responseTimeMs }.average(),
                            averageRefreshMs = state.responseEvents.map { it.refreshTimeMs }.average()
                        )
                        com.alipay.pi.ui.test.chart.ResponseHistoryCharts(state.responseEvents)
                    }
                    if (state.snapshots.size >= 2) {
                        PerformanceChartsCard(
                            mode = ChartMode.SINGLE_REPORT,
                            snapshots = state.snapshots,
                            sessionTimeline = true,
                            resetEvents = state.resetEvents,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else if (state.responseEvents.isEmpty() && session.status != PerformanceSessionStatus.RUNNING) {
                        Text(
                            stringResource(R.string.perf_no_chart),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            PerformanceSection {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.perf_history), modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = { context.startActivity(LegacyHistoryActivity.intent(context, "performance")) }) {
                        Icon(Icons.Filled.History, contentDescription = stringResource(R.string.legacy_history_title))
                    }
                }
                if (state.sessions.isEmpty()) {
                    Text(
                        stringResource(R.string.perf_no_sessions),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    state.sessions.forEachIndexed { index, session ->
                        SessionRow(
                            session = session,
                            selected = session.id == state.selectedSessionId,
                            onClick = { viewModel.selectSession(session.id) }
                        )
                        if (index != state.sessions.lastIndex) HorizontalDivider()
                    }
                }
            }

            val selectedApp = state.targetPackage.takeUnless { state.deviceScope }.orEmpty()
            PerformanceSection {
                ScreenRecordingSection(targetPackage = selectedApp, allowColdStart = !state.performanceActive && !state.isBusy)
            }

            PerformanceSection {
                Text(
                    stringResource(R.string.perf_stress),
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (state.stress.active) {
                    val stressConfig = state.stress.config
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.perf_running), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                            val cpuConfig = stressConfig?.takeIf { it.cpuWorkers > 0 }?.let {
                                stringResource(R.string.perf_cpu_config, it.cpuWorkers, it.cpuPercent)
                            }
                            val memoryConfig = state.stress.allocatedMemoryMb.takeIf { it > 0 }?.let {
                                stringResource(R.string.perf_memory_config, it)
                            }
                            Text(
                                listOfNotNull(cpuConfig, memoryConfig).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            state.stress.endsAtMs?.let {
                                DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it))
                            } ?: "-",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    Button(
                        onClick = viewModel::stopStress,
                        enabled = !state.isStressBusy,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.perf_stop_release))
                    }
                } else {
                    StressSlider(
                        label = stringResource(R.string.perf_cpu_load),
                        value = state.stressCpuPercent,
                        valueLabel = "${state.stressCpuPercent}%",
                        minimum = 0,
                        maximum = 100,
                        enabled = !state.isStressBusy,
                        onValueChange = viewModel::setStressCpuPercent
                    )
                    StressSlider(
                        label = stringResource(R.string.perf_cpu_workers),
                        value = state.stressCpuWorkers,
                        valueLabel = "${state.stressCpuWorkers}",
                        minimum = 1,
                        maximum = state.stress.limits.maxCpuWorkers,
                        enabled = !state.isStressBusy && state.stressCpuPercent > 0,
                        onValueChange = viewModel::setStressCpuWorkers
                    )
                    StressSlider(
                        label = stringResource(R.string.perf_memory_usage),
                        value = state.stressMemoryMb,
                        valueLabel = "${state.stressMemoryMb} MiB",
                        minimum = 0,
                        maximum = state.stress.limits.maxMemoryMb,
                        enabled = !state.isStressBusy,
                        onValueChange = viewModel::setStressMemoryMb
                    )
                    StressSlider(
                        label = stringResource(R.string.perf_auto_stop),
                        value = state.stressDurationSeconds,
                        valueLabel = "${state.stressDurationSeconds}s",
                        minimum = 1,
                        maximum = state.stress.limits.maxDurationSeconds,
                        enabled = !state.isStressBusy,
                        onValueChange = viewModel::setStressDurationSeconds
                    )
                    Text(
                        stringResource(
                            R.string.perf_device_limits,
                            state.stress.limits.maxCpuWorkers,
                            state.stress.limits.maxMemoryMb,
                            state.stress.limits.maxDurationSeconds
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = viewModel::startStress,
                        enabled = !state.isStressBusy &&
                            (state.stressCpuPercent > 0 || state.stressMemoryMb > 0),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.perf_start_stress))
                    }
                }
                state.stressError?.let {
                    Text(it.resolve(context), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                state.stressMessage?.let {
                    Text(it.resolve(context), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                }
                state.stress.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }

            PerformanceSection {
                Text(stringResource(R.string.perf_network_restriction), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(stringResource(R.string.perf_network_explanation), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { showLocalAdb = true }) { Text(stringResource(R.string.perf_setup_local_adb)) }
                if (state.network.active || state.network.restorePending || state.networkUnconfirmed) {
                    Text(stringResource(if (state.network.restorePending || state.networkUnconfirmed) R.string.perf_network_restore_pending else R.string.perf_network_active),
                        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                    Button(onClick = viewModel::stopNetworkRestriction, enabled = !state.networkBusy,
                        modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.perf_network_stop)) }
                } else {
                    StressSlider(label = stringResource(R.string.perf_auto_stop), value = state.networkDurationSeconds,
                        valueLabel = "${state.networkDurationSeconds}s", minimum = 1,
                        maximum = com.alipay.pi.testing.NetworkRestrictionController.MAX_DURATION_SECONDS,
                        enabled = !state.networkBusy, onValueChange = viewModel::setNetworkDuration)
                    Button(onClick = viewModel::startNetworkRestriction,
                        enabled = !state.networkBusy && selectedApp.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.perf_network_start))
                    }
                }
                val networkFeedback = state.networkMessage ?: state.network.error?.takeUnless { state.network.restorePending }?.let(::networkErrorMessage)
                networkFeedback?.let { Text(it.resolve(context), style = MaterialTheme.typography.bodySmall) }
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
internal fun <Mode> PerformanceModeMenu(
    mode: Mode,
    modes: List<Mode>,
    label: (Mode) -> Int,
    onModeChange: (Mode) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
        ) {
            Text(stringResource(label(mode)), textAlign = TextAlign.Center, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(4.dp))
            Icon(Icons.Filled.ExpandMore, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            modes.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(label(option))) },
                    onClick = {
                        expanded = false
                        onModeChange(option)
                    },
                    modifier = Modifier.semantics { selected = option == mode },
                    trailingIcon = if (option == mode) {
                        { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                    } else null
                )
            }
        }
    }
}

@Composable
private fun PerformanceSection(content: @Composable () -> Unit) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) { content() }
    }
}

internal fun showLocalAdbHint(session: PerformanceSessionEntity, snapshots: List<PerformanceSnapshot>, ownPackage: String): Boolean {
    if (session.status != PerformanceSessionStatus.RUNNING || session.targetPackage == ownPackage || snapshots.isEmpty()) return false
    val items = runCatching { com.alipay.pi.testing.PerformanceMetrics.parse(session.selectedItems) }.getOrNull() ?: return false
    val latest = snapshots.last()
    fun sample(metric: String): PerformanceSnapshot? = if (latest.metricKey == null) latest
        else snapshots.lastOrNull { it.metricKey == metric }
    val cpu = sample("CPU")
    if (session.targetPackage == PerformanceMetrics.DEVICE_TARGET) {
        return "CPU" in items && cpu?.collectionMethod == "android_api" && cpu.totalCpuPercent == null
    }
    val memory = sample("Memory")
    return ("CPU" in items && cpu?.collectionMethod == "android_api" && cpu.appCpuPercent == null) ||
        ("Memory" in items && memory?.collectionMethod == "android_api" && memory.appPssMb == null)
}

internal fun showFpsAdbHint(session: PerformanceSessionEntity, snapshots: List<PerformanceSnapshot>): Boolean =
    showMissingFpsHint(session, snapshots, "android_api")

internal fun showFpsForegroundHint(session: PerformanceSessionEntity, snapshots: List<PerformanceSnapshot>): Boolean =
    showMissingFpsHint(session, snapshots, "adb")

internal fun latestNetworkTotal(
    snapshots: List<PerformanceSnapshot>, events: List<com.alipay.pi.data.db.PerformanceResetEventEntity>,
    value: (PerformanceSnapshot) -> Long?
): Double? {
    val resets = events.filter { it.metric == "Network" }
    val points = com.alipay.pi.testing.PerformanceResetSegments.split(snapshots, resets, "Network") ?: return null
    val latest = points.lastOrNull() ?: return null
    if (resets.isNotEmpty() && (latest.sample.sampleId ?: return null) <= resets.maxOf { it.afterSampleId }) return null
    return com.alipay.pi.testing.PerformanceResetSegments.cumulativeBytes(points, value).lastOrNull()?.value
}

private fun showMissingFpsHint(session: PerformanceSessionEntity, snapshots: List<PerformanceSnapshot>, method: String): Boolean {
    if (session.status != PerformanceSessionStatus.RUNNING || snapshots.isEmpty()) return false
    val items = runCatching { com.alipay.pi.testing.PerformanceMetrics.parse(session.selectedItems) }.getOrNull() ?: return false
    if ("FPS" !in items) return false
    val latest = snapshots.last()
    if (latest.collectionMethod != method) return false
    val fps = if (latest.metricKey == null) latest else snapshots.lastOrNull { it.metricKey == "FPS" }
    return fps?.collectionMethod == method && fps.fps == null
}

@Composable
private fun StressSlider(
    label: String,
    value: Int,
    valueLabel: String,
    minimum: Int,
    maximum: Int,
    enabled: Boolean,
    onValueChange: (Int) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(112.dp))
        if (maximum > minimum) {
            Slider(
                value = value.coerceIn(minimum, maximum).toFloat(),
                onValueChange = { onValueChange(it.toInt()) },
                enabled = enabled,
                valueRange = minimum.toFloat()..maximum.toFloat(),
                modifier = Modifier.weight(1f)
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        Text(
            valueLabel,
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.End,
            modifier = Modifier.width(72.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ResponseSummary(count: Int, averageResponseMs: Double, averageRefreshMs: Double) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        MetricItem(stringResource(R.string.perf_interactions), count.toString())
        MetricItem(stringResource(R.string.perf_average_response), "%.0f ms".format(averageResponseMs))
        MetricItem(stringResource(R.string.perf_average_refresh), "%.0f ms".format(averageRefreshMs))
    }
}

@Composable
internal fun LatestMetrics(snapshots: List<PerformanceSnapshot>, sampleCount: Int,
                           resetEvents: List<com.alipay.pi.data.db.PerformanceResetEventEntity> = emptyList(),
                           deviceScope: Boolean = false) {
    val latest = snapshots.last()
    val sparse = latest.metricKey != null
    val byMetric = if (sparse) snapshots.filter { it.metricKey != null }.associateBy { it.metricKey!! } else emptyMap()
    fun sample(metric: String) = if (sparse) byMetric[metric] else latest
    val memory = sample("Memory")
    val cpu = sample("CPU")
    val fps = sample("FPS")
    val network = sample("Network")
    val battery = sample("Battery")
    val status = sample("Status")
    val networkResets = resetEvents.filter { it.metric == "Network" }
    val deviceRx = latestNetworkTotal(snapshots, networkResets) { it.deviceRxBytes }
    val deviceTx = latestNetworkTotal(snapshots, networkResets) { it.deviceTxBytes }
    val appRx = latestNetworkTotal(snapshots, networkResets) { it.appUidRxBytes }
    val appTx = latestNetworkTotal(snapshots, networkResets) { it.appUidTxBytes }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.perf_live_data, sampleCount), style = MaterialTheme.typography.titleSmall)
            if (deviceScope) {
                MetricItem(stringResource(R.string.perf_overlay_device_cpu), cpu?.totalCpuPercent?.let { "%.1f%%".format(it) })
            } else {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetricItem(stringResource(R.string.perf_memory_pss), memory?.appPssMb?.let { "%.1f MB".format(it) })
                    MetricItem(stringResource(R.string.perf_cpu_per_core), cpu?.appCpuPercent?.let { "%.1f%%".format(it) })
                    MetricItem(stringResource(R.string.perf_window_fps), fps?.fps?.toString())
                }
                Text("${stringResource(R.string.perf_memory_private_dirty)}: " +
                    (memory?.appPrivateDirtyMb?.takeIf(Float::isFinite)?.let { "%.1f MB".format(it) } ?: "--"),
                    style = MaterialTheme.typography.bodySmall)
            }
            Text("${stringResource(R.string.perf_device_used_memory)}: " +
                (memory?.deviceUsedMemoryMb()?.let { "$it MB" } ?: "--"), style = MaterialTheme.typography.bodySmall)
            if (fps?.fps != null || fps?.windowJankyFrames != null || fps?.windowMaxFrameMs != null) {
                val frameTime = fps?.frameSampledAtMs
                Text(if (frameTime == null) stringResource(R.string.perf_frame_time_unknown) else
                    stringResource(R.string.perf_frame_sampled, DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(frameTime))),
                    style = MaterialTheme.typography.labelSmall)
                fps?.frameActivity?.let { Text(stringResource(R.string.perf_frame_activity, it), style = MaterialTheme.typography.labelSmall) }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                MetricItem(stringResource(R.string.perf_receive), network?.rxSpeedKbS?.let { "%.1f KB/s".format(it) })
                MetricItem(stringResource(R.string.perf_send), network?.txSpeedKbS?.let { "%.1f KB/s".format(it) })
                MetricItem(stringResource(R.string.perf_power), battery?.batteryPowerMw?.let { "%.0f mW".format(it) })
            }
            Text("${stringResource(R.string.perf_overlay_battery_current)}: " +
                (battery?.batteryCurrentMa?.takeIf(Float::isFinite)?.let { "%.1f mA".format(it) } ?: "--") +
                "  ·  ${stringResource(R.string.perf_battery_voltage_history)}: " +
                (battery?.batteryVoltageMv?.let { "$it mV" } ?: "--"),
                style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.perf_reset_device_total), style = MaterialTheme.typography.labelSmall)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                MetricItem(stringResource(R.string.perf_device_rx_total), deviceRx?.let { "%.2f MB".format(it / 1048576.0) })
                MetricItem(stringResource(R.string.perf_device_tx_total), deviceTx?.let { "%.2f MB".format(it / 1048576.0) })
            }
            if (!deviceScope) {
                Text(stringResource(R.string.perf_reset_app_total), style = MaterialTheme.typography.labelSmall)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetricItem(stringResource(R.string.perf_app_traffic_receive), appRx?.let { "%.2f MB".format(it / 1048576.0) })
                    MetricItem(stringResource(R.string.perf_app_traffic_send), appTx?.let { "%.2f MB".format(it / 1048576.0) })
                }
            }
            if (networkResets.isNotEmpty()) {
                Text(stringResource(R.string.perf_reset_traffic_note), style = MaterialTheme.typography.labelSmall)
            } else if ((network?.deviceRxBytes != null && deviceRx == null) || (network?.deviceTxBytes != null && deviceTx == null) ||
                (network?.appUidRxBytes != null && appRx == null) || (network?.appUidTxBytes != null && appTx == null)) {
                Text(stringResource(R.string.perf_reset_traffic_interrupted), style = MaterialTheme.typography.labelSmall)
            }
            if (network?.appUidTrafficSource in setOf("adb_uid", "adb_uid_stats")) {
                Text(stringResource(if (network?.appUidTrafficSource == "adb_uid") R.string.perf_app_traffic_realtime else R.string.perf_app_traffic_shell_stats), style = MaterialTheme.typography.labelSmall)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetricItem(stringResource(R.string.perf_app_traffic_receive_speed), network?.appUidRxSpeedKbS?.let { "%.1f KB/s".format(it) })
                    MetricItem(stringResource(R.string.perf_app_traffic_send_speed), network?.appUidTxSpeedKbS?.let { "%.1f KB/s".format(it) })
                }
            } else if (network?.appUidTrafficSource == "usage_stats") {
                Text(stringResource(R.string.perf_app_traffic_delayed), style = MaterialTheme.typography.labelSmall)
            }
            network?.appUidTrafficSampledAtMs?.let { timestamp ->
                Text(stringResource(R.string.perf_app_traffic_sampled, DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(timestamp))),
                    style = MaterialTheme.typography.labelSmall)
            }
            if (network?.appUidTrafficPartial == true) Text(stringResource(R.string.perf_app_traffic_partial), style = MaterialTheme.typography.labelSmall)
            if (!deviceScope) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetricItem("VmSize", status?.processVmSizeMb?.let { "%.1f MB".format(it) })
                    MetricItem("VmRSS", status?.processVmRssMb?.let { "%.1f MB".format(it) })
                    MetricItem(stringResource(R.string.perf_threads), status?.processThreadCount?.toString())
                }
                Text(
                    stringResource(R.string.perf_frame_window,
                        fps?.windowJankyFrames?.toString() ?: "--",
                        fps?.windowMaxFrameMs?.let { "%.1f".format(it) } ?: "--",
                        fps?.windowJankPercent?.let { "%.1f".format(it) } ?: "--"),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (fps?.legacyFpsEstimate != null) {
                Text(stringResource(R.string.perf_frame_legacy_estimate,
                    fps.legacyFpsEstimate.toString(), fps.legacyJankyFrames?.toString() ?: "--",
                    fps.legacyMaxFrameMs?.toString() ?: "--",
                    fps.legacyJankPercent?.let { "%.1f".format(it) } ?: "--"),
                    style = MaterialTheme.typography.bodySmall)
            }
            val processSamples = if (sparse) listOfNotNull(cpu, memory, status, network) else listOf(latest)
            processSamples.forEach { processSample ->
              if (sparse && !processSample.processes.isNullOrEmpty()) Text(processSample.metricKey.orEmpty(), style = MaterialTheme.typography.labelSmall)
              processSample.processes?.forEach { process ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("${process.name} (${process.pid})", style = MaterialTheme.typography.bodySmall)
                    if (!sparse || processSample.metricKey != "Network") {
                    Text(
                        "${stringResource(R.string.perf_cpu_per_core)} ${process.cpuPercent?.let { "%.1f%%".format(it) } ?: "--"}  " +
                            "${stringResource(R.string.perf_cpu_device_share)} ${process.cpuDeviceSharePercent?.let { "%.1f%%".format(it) } ?: "--"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text("${stringResource(R.string.perf_cpu_with_children)} ${process.cpuDeviceShareWithChildrenPercent?.let { "%.1f%%".format(it) } ?: "--"}",
                        style = MaterialTheme.typography.bodySmall)
                    }
                    if (process.wlanNamespaceRxKb != null || process.wlanNamespaceTxKb != null) {
                        Text(stringResource(R.string.perf_wlan_namespace_scope), style = MaterialTheme.typography.labelSmall)
                        Text(stringResource(R.string.perf_wlan_namespace_values,
                            process.wlanNamespaceRxKb?.let { "%.1f".format(it) } ?: "--",
                            process.wlanNamespaceTxKb?.let { "%.1f".format(it) } ?: "--",
                            process.wlanNamespaceRxKbS?.let { "%.1f".format(it) } ?: "--",
                            process.wlanNamespaceTxKbS?.let { "%.1f".format(it) } ?: "--"), style = MaterialTheme.typography.bodySmall)
                    }
                    if (!sparse || processSample.metricKey != "Network") Text(
                        "PSS ${process.pssMb?.let { "%.1f MB".format(it) } ?: "--"}  " +
                            "${stringResource(R.string.perf_memory_private_dirty)} ${process.privateDirtyMb?.takeIf(Float::isFinite)?.let { "%.1f MB".format(it) } ?: "--"}  " +
                            "VmRSS ${process.vmRssMb?.let { "%.1f MB".format(it) } ?: "--"}  " +
                            "${stringResource(R.string.perf_threads)} ${process.threadCount ?: "--"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
              }
            }
            if (sparse) byMetric.forEach { (metric, sample) ->
                Text("$metric: ${DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(sample.timestampMs))}", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun SessionRow(session: PerformanceSessionEntity, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                session.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                if (session.targetPackage == PerformanceMetrics.DEVICE_TARGET) stringResource(R.string.perf_device_target)
                else session.targetPackage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(statusLabel(session.status), style = MaterialTheme.typography.labelMedium, color = statusColor(session.status))
            Text(
                stringResource(
                    R.string.perf_sample_date,
                    session.sampleCount,
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(session.startedAt))
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun statusColor(status: String) = when (status) {
    PerformanceSessionStatus.RUNNING -> MaterialTheme.colorScheme.primary
    PerformanceSessionStatus.COMPLETED -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.error
}

@Composable
private fun statusLabel(status: String) = when (status) {
    PerformanceSessionStatus.RUNNING -> stringResource(R.string.perf_status_collecting)
    PerformanceSessionStatus.COMPLETED -> stringResource(R.string.perf_status_completed)
    PerformanceSessionStatus.FAILED -> stringResource(R.string.perf_status_failed)
    PerformanceSessionStatus.INTERRUPTED -> stringResource(R.string.perf_status_interrupted)
    else -> status
}

@Composable
private fun MetricItem(label: String, value: String?) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(96.dp)) {
        Text(
            text = value ?: "-",
            style = MaterialTheme.typography.titleMedium,
            color = if (value != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
