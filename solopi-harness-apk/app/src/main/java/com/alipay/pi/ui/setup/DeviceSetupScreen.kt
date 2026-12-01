package com.alipay.pi.ui.setup

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.RadioButtonChecked
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alipay.pi.R
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.WirelessAdbPairing
import com.alipay.pi.service.adb.WirelessPairingStatus
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class DeviceSetupActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val adbOnly = intent.getBooleanExtra(EXTRA_ADB_ONLY, false)
        setContent { SetupTheme { DeviceSetupScreen(onClose = ::finish, adbOnly = adbOnly) } }
    }

    companion object {
        private const val EXTRA_ADB_ONLY = "local_adb_only"

        internal fun intent(context: Context, adbOnly: Boolean) =
            Intent(context, DeviceSetupActivity::class.java).putExtra(EXTRA_ADB_ONLY, adbOnly)
    }
}

@Composable
internal fun DeviceSetupScreen(
    onClose: () -> Unit,
    firstRun: Boolean = false,
    adbOnly: Boolean = false,
    viewModel: DeviceSetupViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val permissions by viewModel.permissions.collectAsStateWithLifecycle()
    val pairing by viewModel.pairingStatus.collectAsStateWithLifecycle()
    val connection by viewModel.connectionState.collectAsStateWithLifecycle()
    val connecting by viewModel.connecting.collectAsStateWithLifecycle()
    val failed by viewModel.connectionFailed.collectAsStateWithLifecycle()
    var confirmed by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var accessibilitySkipped by rememberSaveable { mutableStateOf(false) }
    var useLegacy by rememberSaveable { mutableStateOf(!viewModel.supportsWireless) }
    var alreadyPaired by rememberSaveable { mutableStateOf(false) }
    var pairingAgain by rememberSaveable { mutableStateOf(false) }
    var manualPair by rememberSaveable { mutableStateOf(false) }
    var manualPort by rememberSaveable { mutableStateOf(false) }
    val pairingOrConnecting = pairing in setOf(WirelessPairingStatus.PAIRING, WirelessPairingStatus.CONNECTING)
    val busy = connecting || pairingOrConnecting
    val connected = connection == AdbConnectionState.Connected &&
        if (useLegacy) viewModel.localConnected && !viewModel.wirelessConnected
        else viewModel.wirelessConnected && (!pairingAgain || pairing == WirelessPairingStatus.PAIRED)
    val current = currentDeviceSetupStep(
        permissions, DeviceSetupStep.entries.filter { it.name in confirmed }.toSet(),
        adbOnly || accessibilitySkipped, useLegacy,
        alreadyPaired || pairing == WirelessPairingStatus.PAIRED || pairing == WirelessPairingStatus.CONNECTING, connected,
    )
    val steps = DeviceSetupStep.entries.filterNot {
        (adbOnly && it == DeviceSetupStep.ACCESSIBILITY) ||
            (useLegacy && (it == DeviceSetupStep.WIRELESS || it == DeviceSetupStep.PAIR))
    }
    val scrollState = rememberScrollState()
    LaunchedEffect(current) { scrollState.scrollTo(0) }
    val close = {
        viewModel.close()
        onClose()
    }
    BackHandler(onBack = close)
    LifecycleResumeEffect(Unit) {
        viewModel.refreshPermissions()
        onPauseOrDispose { }
    }

    fun launchPairing(notify: Boolean) {
        viewModel.beginPairing(automatic = !notify && permissions.accessibility, notify = notify)
        context.openSetupSettings(debugSettings("toggle_adb_wireless"))
    }

    val requestNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchPairing(notify = true)
        else Toast.makeText(context, R.string.setup_pair_notification_unavailable, Toast.LENGTH_SHORT).show()
    }

    SetupPage(
        title = R.string.setup_device_title,
        step = if (firstRun) 3 else null,
        onBack = close,
        scrollState = scrollState,
        footer = {
            if (current == null) {
                SetupButton(R.string.setup_finish, close)
            } else {
                TextButton(onClick = close, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.setup_later), textAlign = TextAlign.Center)
                }
            }
        },
    ) {
        if (current == null) {
            SetupCard {
                Row(
                    modifier = Modifier.padding(18.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(
                        stringResource(if (useLegacy) R.string.setup_legacy_ready else R.string.setup_wireless_ready),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        if (current != null) DeviceActionCard(current, steps.indexOf(current) + 1, steps.size) { step ->
            when (step) {
                DeviceSetupStep.DEVELOPER, DeviceSetupStep.USB, DeviceSetupStep.WIRELESS -> {
                    val body = when (step) {
                        DeviceSetupStep.DEVELOPER -> R.string.setup_developer_body
                        DeviceSetupStep.USB -> R.string.setup_usb_body
                        else -> R.string.setup_wireless_body
                    }
                    SetupDescription(stringResource(body))
                    SetupButton(R.string.setup_open_settings, onClick = {
                        val intent = when (step) {
                            DeviceSetupStep.DEVELOPER -> Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
                            DeviceSetupStep.USB -> debugSettings("enable_adb")
                            else -> debugSettings("toggle_adb_wireless")
                        }
                        context.openSetupSettings(intent)
                    })
                    TextButton(onClick = {
                        confirmed = ArrayList(confirmed).apply { add(step.name) }
                        viewModel.refreshPermissions()
                    }) { Text(stringResource(R.string.setup_confirm_enabled), textAlign = TextAlign.Center) }
                }
                DeviceSetupStep.ACCESSIBILITY -> {
                    SetupDescription(stringResource(R.string.setup_accessibility_body, stringResource(R.string.accessibility_service_label)))
                    SetupButton(R.string.setup_open_accessibility, onClick = {
                        context.openPermissionSettings(com.alipay.pi.service.permission.CapabilityPermission.ACCESSIBILITY)
                    })
                    TextButton(onClick = {
                        context.openSetupSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)))
                    }) { Text(stringResource(R.string.setup_restricted_settings), textAlign = TextAlign.Center) }
                    TextButton(onClick = { accessibilitySkipped = true }) { Text(stringResource(R.string.setup_accessibility_skip)) }
                }
                DeviceSetupStep.PAIR -> {
                    val note = when (pairing) {
                        WirelessPairingStatus.WAITING -> R.string.setup_pair_waiting
                        WirelessPairingStatus.PAIRING -> R.string.setup_pair_working
                        WirelessPairingStatus.FAILED -> R.string.setup_pair_failed
                        WirelessPairingStatus.EXPIRED -> R.string.setup_pair_expired
                        else -> R.string.setup_pair_body
                    }
                    SetupDescription(stringResource(note))
                    val pairUsingNotification: () -> Unit = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) {
                            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                            context.openSetupSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                        } else if (context.getSystemService(NotificationManager::class.java)
                                .getNotificationChannel(WirelessAdbPairing.CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) {
                            context.openSetupSettings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                .putExtra(Settings.EXTRA_CHANNEL_ID, WirelessAdbPairing.CHANNEL_ID))
                        } else launchPairing(notify = true)
                    }
                    if (permissions.accessibility) {
                        SetupButton(R.string.setup_pair_open, enabled = !busy, onClick = { launchPairing(notify = false) })
                        SetupSecondaryButton(R.string.setup_pair_by_notification, pairUsingNotification, enabled = !busy)
                    } else {
                        SetupButton(R.string.setup_pair_by_notification, pairUsingNotification, enabled = !busy)
                    }
                    TextButton(onClick = { manualPair = !manualPair }, enabled = !busy) {
                        Text(stringResource(R.string.setup_pair_manually), textAlign = TextAlign.Center)
                    }
                    if (manualPair) {
                        SetupDescription(stringResource(R.string.setup_pair_manual_help))
                        PairingFields(busy, onPair = viewModel::submitPairing)
                    }
                    TextButton(enabled = !busy, onClick = {
                        viewModel.cancelPairing()
                        alreadyPaired = true
                        pairingAgain = false
                        viewModel.connectWireless()
                    }) { Text(stringResource(R.string.setup_already_paired)) }
                }
                DeviceSetupStep.CONNECT -> {
                    val message = when {
                        busy || connection == AdbConnectionState.Connecting -> R.string.setup_connecting
                        failed || (!useLegacy && pairing == WirelessPairingStatus.PAIRED) -> R.string.setup_connect_failed
                        useLegacy -> R.string.setup_legacy_body
                        else -> R.string.setup_connect_body
                    }
                    SetupDescription(stringResource(message))
                    if (useLegacy || manualPort) {
                        var port by rememberSaveable(useLegacy) { mutableStateOf(if (useLegacy) "5555" else "") }
                        PortField(port, { port = it }, R.string.setup_connect_port, !busy)
                        val valid = port.toIntOrNull()?.takeIf { it in 1..65535 }
                        SetupButton(R.string.setup_connect, enabled = valid != null && !busy, onClick = {
                            valid?.let { if (useLegacy) viewModel.connectLegacy(it) else viewModel.connectWireless(it) }
                        })
                    } else {
                        SetupButton(R.string.setup_connect_auto, enabled = !busy, onClick = { viewModel.connectWireless() })
                        TextButton(onClick = { manualPort = true }, enabled = !busy) {
                            Text(stringResource(R.string.setup_enter_connect_port))
                        }
                    }
                    if (!useLegacy) TextButton(enabled = !busy, onClick = {
                        viewModel.cancelPairing()
                        alreadyPaired = false
                    }) { Text(stringResource(R.string.setup_retry_pair)) }
                }
            }
            if (viewModel.supportsWireless && (useLegacy || step >= DeviceSetupStep.WIRELESS)) {
                TextButton(enabled = !busy, onClick = {
                    viewModel.cancelPairing()
                    useLegacy = !useLegacy
                }) {
                    Text(
                        stringResource(if (useLegacy) R.string.setup_use_wireless else R.string.setup_use_legacy),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        DeviceChecklist(steps, current, permissions.accessibility)
        if (current == null && !useLegacy) TextButton(onClick = {
            viewModel.cancelPairing()
            alreadyPaired = false
            pairingAgain = true
        }) { Text(stringResource(R.string.setup_retry_pair)) }
    }
}

@Composable
private fun DeviceActionCard(
    step: DeviceSetupStep,
    index: Int,
    total: Int,
    actions: @Composable (DeviceSetupStep) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val stepIcon = when (step) {
        DeviceSetupStep.DEVELOPER -> Icons.Outlined.Settings
        DeviceSetupStep.USB -> Icons.Outlined.Usb
        DeviceSetupStep.ACCESSIBILITY -> Icons.Outlined.AccessibilityNew
        DeviceSetupStep.WIRELESS -> Icons.Outlined.Wifi
        DeviceSetupStep.PAIR -> Icons.Outlined.Link
        DeviceSetupStep.CONNECT -> Icons.Outlined.PhoneAndroid
    }
    SetupCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.size(44.dp).background(colors.primaryContainer, RoundedCornerShape(14.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(stepIcon, contentDescription = null, tint = colors.onPrimaryContainer)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.setup_progress, index, total),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                    Text(
                        stringResource(step.title),
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { actions(step) }
        }
    }
}

@Composable
private fun DeviceChecklist(
    steps: List<DeviceSetupStep>,
    current: DeviceSetupStep?,
    accessibility: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    SetupCard {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(
                stringResource(R.string.setup_device_progress),
                modifier = Modifier.padding(top = 2.dp, bottom = 6.dp).semantics { heading() },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            steps.forEachIndexed { index, step ->
                val active = step == current
                val reached = current == null || step < current
                val skipped = reached && step == DeviceSetupStep.ACCESSIBILITY && !accessibility
                val done = reached && !skipped
                val icon = when {
                    done -> Icons.Filled.Check
                    active -> Icons.Outlined.RadioButtonChecked
                    skipped -> Icons.Outlined.Remove
                    else -> Icons.Outlined.RadioButtonUnchecked
                }
                if (index > 0) HorizontalDivider(color = colors.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 38.dp).padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        icon,
                        contentDescription = when {
                            done -> stringResource(R.string.setup_step_done)
                            !active && !skipped -> stringResource(R.string.setup_step_pending)
                            else -> null
                        },
                        modifier = Modifier.size(18.dp),
                        tint = if (active || done) colors.primary else colors.onSurfaceVariant,
                    )
                    Text(
                        stringResource(step.title),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active || done) colors.onSurface else colors.onSurfaceVariant,
                    )
                    if (active || skipped) {
                        Text(
                            stringResource(if (active) R.string.setup_step_current else R.string.setup_step_skipped),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (active) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PairingFields(busy: Boolean, onPair: (Int, String) -> Unit) {
    var port by rememberSaveable { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    PortField(port, { port = it }, R.string.setup_pair_port, !busy)
    OutlinedTextField(code, { code = it.asciiDigits(6) }, singleLine = true, enabled = !busy,
        label = { Text(stringResource(R.string.setup_pair_code)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
    val valid = port.toIntOrNull()?.takeIf { it in 1..65535 }
    SetupButton(R.string.setup_pair_action, enabled = valid != null && code.length == 6 && !busy, onClick = {
        valid?.let { onPair(it, code) }
        code = ""
    })
}

@Composable
private fun PortField(port: String, onChange: (String) -> Unit, label: Int, enabled: Boolean) {
    OutlinedTextField(port, { onChange(it.asciiDigits(5)) }, singleLine = true, enabled = enabled,
        label = { Text(stringResource(label)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth())
}

private fun String.asciiDigits(limit: Int) = filter { it in '0'..'9' }.take(limit)

private val DeviceSetupStep.title: Int
    get() = when (this) {
        DeviceSetupStep.DEVELOPER -> R.string.setup_developer_title
        DeviceSetupStep.USB -> R.string.setup_usb_title
        DeviceSetupStep.ACCESSIBILITY -> R.string.setup_accessibility_title
        DeviceSetupStep.WIRELESS -> R.string.setup_wireless_title
        DeviceSetupStep.PAIR -> R.string.setup_pair_title
        DeviceSetupStep.CONNECT -> R.string.setup_connect_title
    }

private fun debugSettings(highlight: String) = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
    .putExtra(":settings:fragment_args_key", highlight)
    .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", highlight) })

internal fun Context.openSetupSettings(vararg intents: Intent) {
    for (candidate in intents.toList() + Intent(Settings.ACTION_SETTINGS)) {
        try {
            startActivity(candidate)
            return
        } catch (_: ActivityNotFoundException) {
        } catch (_: SecurityException) {
        }
    }
    Toast.makeText(this, R.string.setup_settings_unavailable, Toast.LENGTH_SHORT).show()
}
