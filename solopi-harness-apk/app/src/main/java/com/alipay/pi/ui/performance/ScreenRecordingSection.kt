package com.alipay.pi.ui.performance

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alipay.pi.data.model.ScreenRecordingAnalysisOutcome
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.R
import com.alipay.pi.data.model.ScreenRecordingSession
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.testing.ScreenVideoEncoder
import com.alipay.pi.ui.UiMessage
import com.alipay.pi.ui.resolve
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class ScreenMeasurementMode(@StringRes val label: Int) {
    VIDEO(R.string.perf_video_mode),
    RESPONSE(R.string.perf_response_mode),
    COLD_START(R.string.perf_cold_start_mode)
}

@Composable
fun ScreenRecordingSection(
    targetPackage: String,
    allowColdStart: Boolean = true,
    viewModel: ScreenRecordingViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val active = state.active
    val selected = state.selected
    val target = targetPackage.trim()
    var confirmDelete by remember { mutableStateOf(false) }
    var mode by rememberSaveable { mutableStateOf(ScreenMeasurementMode.VIDEO) }
    var coldStartTarget by remember { mutableStateOf<String?>(null) }
    var showVideoOptions by remember { mutableStateOf(false) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("video/mp4")
    ) { uri -> uri?.let(viewModel::exportSelected) }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.screen_record_delete)) },
            text = { Text(stringResource(R.string.screen_record_delete_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    viewModel.deleteSelected()
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
    coldStartTarget?.let { confirmedTarget ->
        AlertDialog(
            onDismissRequest = { coldStartTarget = null },
            title = { Text(stringResource(R.string.perf_cold_start)) },
            text = { Text(stringResource(R.string.perf_cold_start_confirm, confirmedTarget)) },
            confirmButton = {
                TextButton(onClick = {
                    coldStartTarget = null
                    if (allowColdStart && target == confirmedTarget) viewModel.start(coldStartTarget = confirmedTarget)
                }) { Text(stringResource(R.string.perf_cold_start_action)) }
            },
            dismissButton = { TextButton(onClick = { coldStartTarget = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
    if (showVideoOptions && active == null) {
        ScreenRecordingOptionsDialog(state.config, onDismiss = { showVideoOptions = false }) {
            viewModel.setVideoOptions(it)
            showVideoOptions = false
        }
    }

    Text(
        stringResource(R.string.screen_record_section),
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )

    if (active == null) {
        PerformanceModeMenu(
            mode = mode,
            modes = ScreenMeasurementMode.entries,
            label = ScreenMeasurementMode::label,
            onModeChange = { mode = it },
            enabled = !state.isBusy,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = state.config.name,
            onValueChange = viewModel::setName,
            label = { Text(stringResource(R.string.screen_record_name)) },
            singleLine = true,
            enabled = !state.isBusy,
            modifier = Modifier.fillMaxWidth()
        )
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.screen_record_threshold), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.width(8.dp))
            Slider(
                value = state.config.differenceThresholdPercent.toFloat(),
                onValueChange = { viewModel.setDifferenceThreshold(it.toDouble()) },
                valueRange = 0.05f..10f,
                enabled = !state.isBusy,
                modifier = Modifier.weight(1f)
            )
            Text(
                "%.2f%%".format(state.config.differenceThresholdPercent),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.width(62.dp)
            )
        }
        TextButton(onClick = { showVideoOptions = true }, enabled = !state.isBusy) {
            Text(stringResource(R.string.screen_record_video_options))
        }
        val hint = when (mode) {
            ScreenMeasurementMode.VIDEO -> null
            ScreenMeasurementMode.RESPONSE -> R.string.screen_record_manual_mode
            ScreenMeasurementMode.COLD_START -> when {
                target.isBlank() -> R.string.perf_cold_start_unavailable
                !allowColdStart -> R.string.perf_cold_start_stop_monitoring
                else -> null
            }
        }
        hint?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
        val modeAvailable = when (mode) {
            ScreenMeasurementMode.VIDEO -> true
            ScreenMeasurementMode.RESPONSE -> target.isNotBlank()
            ScreenMeasurementMode.COLD_START -> allowColdStart && target.isNotBlank()
        }
        Button(
            onClick = {
                when (mode) {
                    ScreenMeasurementMode.VIDEO -> viewModel.start()
                    ScreenMeasurementMode.RESPONSE -> viewModel.start(manualTarget = target)
                    ScreenMeasurementMode.COLD_START -> coldStartTarget = target
                }
            },
            enabled = modeAvailable && state.config.name.isNotBlank() && !state.isBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Filled.FiberManualRecord, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.screen_record_start))
        }
    } else if (active.status == ScreenRecordingStatus.PENDING_PERMISSION) {
        Text(stringResource(R.string.screen_record_wait_permission), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
    } else if (active.status == ScreenRecordingStatus.STARTING) {
        Text(stringResource(R.string.screen_record_status_starting), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
    } else {
        Text(stringResource(R.string.screen_record_status_recording), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (active.config.manualResponseTarget == null && active.config.coldStartTarget == null) {
                OutlinedButton(onClick = viewModel::markAction, enabled = !state.isBusy, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.Flag, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(
                        if (active.actionOffsetMs == null) R.string.screen_record_mark else R.string.screen_record_remark
                    ))
                }
            }
            Button(
                onClick = viewModel::stop,
                enabled = !state.isBusy,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Filled.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.screen_record_stop))
            }
        }
        active.actionOffsetMs?.let {
            Text(stringResource(R.string.screen_record_marker, it), style = MaterialTheme.typography.bodySmall)
        }
    }

    state.error?.let {
        Text(it.resolve(context), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    state.message?.takeUnless {
        (it as? UiMessage.Resource)?.resId == R.string.screen_record_permission_pending
    }?.let {
        Text(it.resolve(context), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
    }

    if (state.recordings.isNotEmpty()) {
        Text(stringResource(R.string.screen_record_history), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        state.recordings.take(8).forEachIndexed { index, recording ->
            RecordingRow(
                recording = recording,
                selected = recording.id == selected?.id,
                onClick = { viewModel.select(recording.id) }
            )
            if (index != minOf(7, state.recordings.lastIndex)) HorizontalDivider()
        }
    }

    selected?.takeIf { !it.status.isActive() }?.let { recording ->
        if (recording.errorCode == "recording_encoder_failed") {
            Text(stringResource(R.string.screen_record_encoder_unavailable), color = MaterialTheme.colorScheme.error)
        }
        if (recording.config.coldStartTarget != null || recording.config.manualResponseTarget != null) {
            val settings = recording.config.copy(name = "")
            val durations = remember(settings, state.recordings) {
                state.recordings.mapNotNull { item ->
                    val analysis = item.analysis ?: return@mapNotNull null
                    analysis.settledResponseTimeMs?.takeIf {
                        item.status == ScreenRecordingStatus.COMPLETED &&
                            analysis.outcome == ScreenRecordingAnalysisOutcome.COMPLETED &&
                            item.config.copy(name = "") == settings
                    }
                }
            }
            if (durations.isNotEmpty()) {
                Text(stringResource(R.string.screen_record_measurement_average, durations.average(), durations.size),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = viewModel::analyzeSelected,
                enabled = recording.actionOffsetMs != null && recording.videoSizeBytes != null && !state.isBusy
            ) {
                Icon(Icons.Filled.Analytics, contentDescription = stringResource(R.string.screen_record_analyze))
            }
            IconButton(
                onClick = { exportLauncher.launch("${recording.config.name}.mp4") },
                enabled = recording.videoSizeBytes != null && !state.isBusy
            ) {
                Icon(Icons.Filled.Download, contentDescription = stringResource(R.string.screen_record_export))
            }
            IconButton(
                onClick = viewModel::uploadSelected,
                enabled = recording.analysis != null && !state.isBusy
            ) {
                Icon(Icons.Filled.CloudUpload, contentDescription = stringResource(R.string.screen_record_upload))
            }
            IconButton(
                onClick = { confirmDelete = true },
                enabled = !state.isBusy
            ) {
                Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.screen_record_delete))
            }
        }
    }
}

@Composable
private fun ScreenRecordingOptionsDialog(
    config: ScreenRecordingConfig,
    onDismiss: () -> Unit,
    onConfirm: (ScreenRecordingConfig) -> Unit
) {
    var draft by remember { mutableStateOf(config) }
    var codecs by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(Unit) {
        codecs = withContext(Dispatchers.IO) { runCatching(ScreenVideoEncoder::availableEncoderNames).getOrDefault(emptyList()) }
    }
    val videoSize = draft.outputWidth?.let { it to requireNotNull(draft.outputHeight) }
    val adaptive = stringResource(R.string.screen_record_adaptive_size)
    val systemEncoder = stringResource(R.string.screen_record_default_encoder)
    val bitrate = draft.bitrateKbps ?: draft.bitrateMbps * 1_000
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.screen_record_video_options)) },
        text = {
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                RecordingOption(
                    stringResource(R.string.screen_record_resolution),
                    videoSize?.let { "${it.first}×${it.second}" } ?: adaptive,
                    listOf<Pair<Pair<Int, Int>?, String>>(null to adaptive) +
                        listOf(256 to 144, 480 to 360, 720 to 480, 1280 to 720, 1920 to 1080, 3860 to 2160)
                            .map { it to "${it.first}×${it.second}" }
                ) { draft = draft.copy(outputWidth = it?.first, outputHeight = it?.second) }
                RecordingOption(stringResource(R.string.screen_record_frame_rate), "${draft.frameRate}",
                    listOf(15, 25, 30, 60, 90, 120).map { it to it.toString() }) {
                    draft = draft.copy(frameRate = it)
                }
                RecordingOption(stringResource(R.string.screen_record_bitrate), "$bitrate",
                    listOf(800, 1200, 1600, 2000, 2500, 5000, 8000, 10000, 12000, 16000, 20000, 25000)
                        .map { it to it.toString() }) {
                    draft = draft.copy(bitrateKbps = it)
                }
                RecordingOption(stringResource(R.string.screen_record_encoder), draft.encoderName ?: systemEncoder,
                    listOf<Pair<String?, String>>(null to systemEncoder) + codecs.map { it to it }) {
                    draft = draft.copy(encoderName = it)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(draft.copy(bitrateKbps = bitrate)) }) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun <T> RecordingOption(label: String, value: String, items: List<Pair<T, String>>, onSelect: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                Text(label, style = MaterialTheme.typography.labelSmall)
                Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            items.forEach { (key, title) ->
                DropdownMenuItem(text = { Text(title) }, onClick = {
                    expanded = false
                    onSelect(key)
                })
            }
        }
    }
}

@Composable
private fun RecordingRow(recording: ScreenRecordingSession, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                recording.config.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
            Text(
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                    .format(Date(recording.createdAtMs)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(recording.status.label(), style = MaterialTheme.typography.labelMedium)
            val analysis = recording.analysis
            if (analysis != null) {
                val settledResponseTimeMs = analysis.settledResponseTimeMs
                Text(
                    when {
                        analysis.outcome == ScreenRecordingAnalysisOutcome.COMPLETED && settledResponseTimeMs != null ->
                            stringResource(R.string.screen_record_stable, settledResponseTimeMs)
                        analysis.firstResponseTimeMs != null -> stringResource(R.string.screen_record_changed, analysis.firstResponseTimeMs)
                        else -> stringResource(R.string.screen_record_no_change)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ScreenRecordingStatus.label(): String = when (this) {
    ScreenRecordingStatus.PENDING_PERMISSION -> stringResource(R.string.screen_record_status_permission)
    ScreenRecordingStatus.STARTING -> stringResource(R.string.screen_record_status_starting)
    ScreenRecordingStatus.RECORDING -> stringResource(R.string.screen_record_status_recording)
    ScreenRecordingStatus.COMPLETED -> stringResource(R.string.perf_status_completed)
    ScreenRecordingStatus.CANCELLED -> stringResource(R.string.screen_record_status_cancelled)
    ScreenRecordingStatus.FAILED -> stringResource(R.string.perf_status_failed)
    ScreenRecordingStatus.INTERRUPTED -> stringResource(R.string.perf_status_interrupted)
}

private fun ScreenRecordingStatus.isActive(): Boolean =
    this == ScreenRecordingStatus.PENDING_PERMISSION || this == ScreenRecordingStatus.STARTING || this == ScreenRecordingStatus.RECORDING
