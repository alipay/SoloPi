package com.alipay.pi.ui.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alipay.pi.R
import com.alipay.pi.ui.navigation.WorkspacePanel
import com.alipay.pi.ui.navigation.WorkspaceTopBar
import com.alipay.pi.testing.LiveControlPhase
import com.alipay.pi.service.adb.AdbConnectionState

internal fun liveFailureMessage(error: String?): Int = when (error) {
    "touch_device_unavailable", "touch_stream_failed" -> R.string.live_error_touch
    "peer_connect_failed" -> R.string.live_error_peer
    "peer_failed" -> R.string.live_error_peer_activity
    "activity_probe_failed" -> R.string.live_error_activity_probe
    "target_unconfirmed" -> R.string.live_error_target
    "preparation_failed" -> R.string.live_error_preparation
    "accessibility_unavailable" -> R.string.live_error_accessibility_lost
    "window_changed", "unsafe_or_changed_window" -> R.string.live_error_window_changed
    "display_unavailable" -> R.string.live_error_display
    "session_unavailable" -> R.string.live_error_session_unavailable
    else -> R.string.live_status_failed
}

internal fun localAdbStatus(state: AdbConnectionState, localConnected: Boolean): Int = when {
    localConnected -> R.string.live_local_connected
    state is AdbConnectionState.Connecting -> R.string.live_local_connecting
    state is AdbConnectionState.Error -> R.string.live_local_connect_failed
    else -> R.string.live_local_not_connected
}

@Composable
internal fun LocalAdbSetup(viewModel: LiveControlViewModel, busy: Boolean) {
    val adbState by viewModel.adbState.collectAsStateWithLifecycle()
    val pairing by viewModel.pairing.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val localConnected = remember(adbState) { viewModel.localConnected }
    var port by remember { mutableStateOf("") }
    var pairingPort by remember { mutableStateOf("") }
    var pairingCode by remember { mutableStateOf("") }
    val messageRes = when (message) {
        "invalid_local_port" -> R.string.live_message_invalid_local_port
        "local_invalid_pairing" -> R.string.live_message_invalid_local_pairing
        "local_paired" -> R.string.live_message_paired
        "local_pair_failed" -> R.string.live_message_pair_failed
        "local_endpoint_save_failed" -> R.string.live_message_local_endpoint_save_failed
        else -> null
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.live_local_pair_hint), style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(pairingPort, { pairingPort = it.take(5) }, label = { Text(stringResource(R.string.live_local_pair_port)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), enabled = !busy && !pairing,
            singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(pairingCode, { pairingCode = it.take(6) }, label = { Text(stringResource(R.string.live_pair_code)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), visualTransformation = PasswordVisualTransformation(),
            enabled = !busy && !pairing, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = { viewModel.pairLocal(pairingPort, pairingCode); pairingCode = "" }, enabled = !busy && !pairing) {
            Text(stringResource(R.string.live_local_pair_action))
        }
        messageRes?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.primary) }
        OutlinedTextField(port, { port = it.take(5) }, label = { Text(stringResource(R.string.live_local_port)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = { viewModel.connectLocal(port) }, enabled = !busy) { Text(stringResource(R.string.live_connect_local)) }
        Text(stringResource(localAdbStatus(adbState, localConnected)))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LiveControlTab(onOpenDrawer: () -> Unit, viewModel: LiveControlViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val adbState by viewModel.adbState.collectAsStateWithLifecycle()
    val localConnected = remember(adbState) { viewModel.localConnected }
    val targets by viewModel.targets.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val pairing by viewModel.pairing.collectAsStateWithLifecycle()
    var pairAddress by remember { mutableStateOf("") }
    var pairCode by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var addresses by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    var localSetupExpanded by rememberSaveable(localConnected) { mutableStateOf(!localConnected) }
    var pairingExpanded by rememberSaveable { mutableStateOf(false) }
    val busy = state.phase in setOf(LiveControlPhase.STARTING, LiveControlPhase.PREPARING, LiveControlPhase.RUNNING, LiveControlPhase.STOPPING)
    val status = when (state.phase) {
        LiveControlPhase.IDLE -> stringResource(R.string.live_status_idle)
        LiveControlPhase.STARTING -> stringResource(R.string.live_status_starting)
        LiveControlPhase.PREPARING -> stringResource(R.string.live_status_preparing)
        LiveControlPhase.RUNNING -> stringResource(R.string.live_status_running, state.peerCount)
        LiveControlPhase.STOPPING -> stringResource(R.string.live_status_stopping)
        LiveControlPhase.STOPPED -> stringResource(R.string.live_status_stopped)
        LiveControlPhase.FAILED -> stringResource(liveFailureMessage(state.error))
    }
    val messageRes = when (message) {
        "invalid_local_port" -> R.string.live_message_invalid_local_port
        "local_invalid_pairing" -> R.string.live_message_invalid_local_pairing
        "peer_invalid_pairing" -> R.string.live_message_invalid_pairing
        "local_paired", "peer_paired" -> R.string.live_message_paired
        "local_pair_failed", "peer_pair_failed" -> R.string.live_message_pair_failed
        "start_rejected" -> R.string.live_message_start_rejected
        "target_unavailable" -> R.string.live_message_target_unavailable
        "invalid_peers" -> R.string.live_message_invalid_peers
        "accessibility_unavailable" -> R.string.live_message_accessibility
        "busy" -> R.string.live_message_busy
        "release_unconfirmed" -> R.string.live_release_unconfirmed
        else -> null
    }
    if (state.phase == LiveControlPhase.PREPARING) {
        AlertDialog(
            onDismissRequest = viewModel::stop,
            title = { Text(stringResource(R.string.live_prepare_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.live_prepare_hint))
                    Box(
                        modifier = Modifier.fillMaxWidth().height(160.dp).border(1.dp, MaterialTheme.colorScheme.primary)
                            .pointerInput(Unit) { detectDragGestures { change, _ -> change.consume() } },
                        contentAlignment = Alignment.Center
                    ) { Text(stringResource(R.string.live_prepare_area)) }
                }
            },
            confirmButton = { OutlinedButton(onClick = viewModel::stop) { Text(stringResource(R.string.live_stop)) } }
        )
    }
    Scaffold(topBar = {
        WorkspaceTopBar(title = stringResource(R.string.nav_live_control), onOpenDrawer = onOpenDrawer)
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            WorkspacePanel(stringResource(R.string.live_group_session)) {
                Text(stringResource(localAdbStatus(adbState, localConnected)), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(status, style = MaterialTheme.typography.labelLarge,
                    color = if (state.phase == LiveControlPhase.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                if (state.releaseConfirmed == false) {
                    Text(stringResource(R.string.live_release_unconfirmed), color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = viewModel::acknowledgeReleaseChecked) { Text(stringResource(R.string.live_release_checked)) }
                }
                if (message != "invalid_local_port" && message?.startsWith("local_") != true && message?.startsWith("peer_") != true) {
                    messageRes?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.primary) }
                }
                OutlinedTextField(target, { target = it.take(255) }, label = { Text(stringResource(R.string.live_target)) },
                    enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth(), trailingIcon = {
                        IconButton(onClick = { expanded = true }, enabled = !busy) {
                            Icon(Icons.Default.ArrowDropDown, stringResource(R.string.live_choose_target))
                        }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            targets.filter { target.isBlank() || it.packageName.contains(target, true) || it.label.contains(target, true) }
                                .take(50).forEach { item ->
                                    DropdownMenuItem(text = { Text("${item.label} (${item.packageName})") }, onClick = {
                                        target = item.packageName
                                        expanded = false
                                    })
                                }
                        }
                    })
                OutlinedTextField(addresses, { addresses = it.take(4096) }, label = { Text(stringResource(R.string.live_peer_addresses)) },
                    supportingText = { Text(stringResource(R.string.live_peer_hint)) }, enabled = !busy, minLines = 2, maxLines = 8,
                    modifier = Modifier.fillMaxWidth())
                if (busy) {
                    Button(onClick = viewModel::stop, enabled = state.phase != LiveControlPhase.STOPPING, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.live_stop))
                    }
                } else {
                    Button(onClick = { viewModel.start(target, addresses) }, enabled = state.releaseConfirmed != false && localConnected && target.isNotBlank() && addresses.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.live_start)) }
                }
            }
            LiveSetupSection(
                title = stringResource(R.string.perf_setup_local_adb),
                expanded = localSetupExpanded,
                onToggle = { localSetupExpanded = !localSetupExpanded },
            ) { LocalAdbSetup(viewModel, busy) }

            LiveSetupSection(
                title = stringResource(R.string.live_group_pairing),
                expanded = pairingExpanded,
                onToggle = { pairingExpanded = !pairingExpanded },
            ) {
                Text(stringResource(R.string.live_pair_hint), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(pairAddress, { pairAddress = it.take(500) }, label = { Text(stringResource(R.string.live_pair_address)) },
                    enabled = !busy && !pairing, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(pairCode, { pairCode = it.take(6) }, label = { Text(stringResource(R.string.live_pair_code)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), visualTransformation = PasswordVisualTransformation(),
                    enabled = !busy && !pairing, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = { viewModel.pair(pairAddress, pairCode); pairCode = "" }, enabled = !busy && !pairing) {
                    Text(stringResource(R.string.live_pair_action))
                }
                if (message?.startsWith("peer_") == true) messageRes?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.primary) }
            }
            Text(stringResource(R.string.live_control_intro), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.live_control_limit), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun LiveSetupSection(title: String, expanded: Boolean, onToggle: () -> Unit, content: @Composable () -> Unit) {
    WorkspacePanel {
        TextButton(onClick = onToggle, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, modifier = Modifier.weight(1f))
                Icon(
                    if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = stringResource(if (expanded) R.string.live_setup_collapse else R.string.live_setup_expand),
                )
            }
        }
        if (expanded) content()
    }
}
