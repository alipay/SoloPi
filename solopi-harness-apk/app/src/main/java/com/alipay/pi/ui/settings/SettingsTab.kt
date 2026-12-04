package com.alipay.pi.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.alipay.pi.data.model.AppLanguage
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.DisplaySettings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.alipay.pi.R
import com.alipay.pi.data.model.GlobalReplayParameters
import com.alipay.pi.BuildConfig
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.alipay.pi.testing.LegacyScreenshotStorage
import com.alipay.pi.testing.LegacyHistoryStore
import com.alipay.pi.ui.navigation.WorkspaceTopBar

/**
 * Settings overview with a consistent entry for each settings page.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsTab(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var hasScreenshotBackups by remember { mutableStateOf(false) }
    var exportedScreenshotBackups by remember { mutableStateOf<LegacyScreenshotStorage.ExportedBackups?>(null) }
    var hasLegacyHistory by remember { mutableStateOf(LegacyHistoryStore(context).configured()) }
    var showLegacyCharset by remember { mutableStateOf(false) }
    var legacyCharset by remember { mutableStateOf(LegacyHistoryStore.csvCharset(context)) }
    var invalidLegacyCharset by remember { mutableStateOf(false) }
    if (showLegacyCharset) {
        AlertDialog(
            onDismissRequest = { showLegacyCharset = false },
            title = { Text(stringResource(R.string.legacy_history_charset)) },
            text = { OutlinedTextField(value = legacyCharset, onValueChange = { legacyCharset = it; invalidLegacyCharset = false },
                singleLine = true, isError = invalidLegacyCharset,
                supportingText = { if (invalidLegacyCharset) Text(stringResource(R.string.legacy_history_charset_invalid)) }) },
            confirmButton = { TextButton(onClick = {
                if (runCatching { LegacyHistoryStore.setCsvCharset(context, legacyCharset) }.isSuccess) {
                    legacyCharset = LegacyHistoryStore.csvCharset(context)
                    showLegacyCharset = false
                } else invalidLegacyCharset = true
            }) { Text(stringResource(R.string.legacy_history_charset_save)) } },
            dismissButton = { TextButton(onClick = { showLegacyCharset = false }) { Text(stringResource(R.string.legacy_history_charset_cancel)) } }
        )
    }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch { hasScreenshotBackups = withContext(Dispatchers.IO) { runCatching { LegacyScreenshotStorage.hasBackups(context) }.getOrDefault(false) } }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val backupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            val exported = withContext(Dispatchers.IO) {
                runCatching {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { LegacyScreenshotStorage.exportBackups(context, it) }
                }.getOrNull()
            }
            if (exported == null) Toast.makeText(context, R.string.screenshot_backup_export_failed, Toast.LENGTH_LONG).show()
            else exportedScreenshotBackups = exported
        }
    }
    exportedScreenshotBackups?.let { exported ->
        AlertDialog(
            onDismissRequest = { exportedScreenshotBackups = null },
            title = { Text(stringResource(R.string.screenshot_backup_discard_title)) },
            text = { Text(stringResource(R.string.screenshot_backup_discard_desc, exported.files.size)) },
            confirmButton = { TextButton(onClick = {
                exportedScreenshotBackups = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { LegacyScreenshotStorage.discardExportedBackups(context, exported) }.getOrNull()
                    }
                    hasScreenshotBackups = withContext(Dispatchers.IO) { runCatching { LegacyScreenshotStorage.hasBackups(context) }.getOrDefault(true) }
                    val message = if (result?.complete == true) context.getString(R.string.screenshot_backup_discarded)
                        else context.getString(R.string.screenshot_backup_discard_failed, result?.deleted ?: 0)
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
            }) { Text(stringResource(R.string.screenshot_backup_discard_confirm)) } },
            dismissButton = { TextButton(onClick = { exportedScreenshotBackups = null }) { Text(stringResource(R.string.screenshot_backup_keep)) } }
        )
    }
    val legacyHistoryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            val success = withContext(Dispatchers.IO) {
                runCatching { LegacyHistoryStore.setTree(context, uri) }.isSuccess
            }
            hasLegacyHistory = LegacyHistoryStore(context).configured()
            Toast.makeText(context, if (success) R.string.legacy_history_selected else R.string.legacy_history_select_failed, Toast.LENGTH_LONG).show()
        }
    }
    val legacyWriteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            val success = withContext(Dispatchers.IO) { runCatching { LegacyHistoryStore.grantWrite(context, uri) }.isSuccess }
            Toast.makeText(context, if (success) R.string.legacy_history_write_granted else R.string.legacy_history_select_failed, Toast.LENGTH_LONG).show()
        }
    }

    val commonEntries = listOf(
        SettingEntry(stringResource(R.string.solopi_settings_model), stringResource(R.string.solopi_settings_model_desc), Icons.Filled.Tune, ModelConfigActivity::class.java),
        SettingEntry(stringResource(R.string.solopi_settings_permissions), stringResource(R.string.solopi_settings_permissions_desc), Icons.Filled.HealthAndSafety, PermissionSettingsActivity::class.java),
    )
    val agentEntries = listOf(
        SettingEntry(stringResource(R.string.solopi_settings_agent), stringResource(R.string.solopi_settings_agent_desc), Icons.Filled.SmartToy, AgentConfigActivity::class.java),
        SettingEntry(stringResource(R.string.solopi_settings_memory), stringResource(R.string.solopi_settings_memory_desc), Icons.Filled.Memory, MemoryManagementActivity::class.java),
        SettingEntry(stringResource(R.string.daily_notification_title), stringResource(R.string.daily_notification_settings_desc), Icons.Filled.Notifications, NotificationDailyActivity::class.java),
        SettingEntry(stringResource(R.string.solopi_settings_runtime), stringResource(R.string.solopi_settings_runtime_desc), Icons.Filled.Settings, RunningConfigActivity::class.java),
        SettingEntry(stringResource(R.string.solopi_settings_skill), stringResource(R.string.solopi_settings_skill_desc), Icons.Filled.Extension, SkillListActivity::class.java),
    )
    val integrationEntries = listOf(
        SettingEntry(stringResource(R.string.solopi_settings_a2a), stringResource(R.string.solopi_settings_a2a_desc), Icons.Filled.Wifi, A2AEndpointActivity::class.java),
        SettingEntry(stringResource(R.string.solopi_settings_mcp), stringResource(R.string.solopi_settings_mcp_desc), Icons.Filled.Build, McpServerListActivity::class.java)
    )
    val deviceCompatibility = SettingEntry(stringResource(R.string.solopi_settings_compatibility), stringResource(R.string.solopi_settings_compatibility_desc), Icons.Filled.PlayCircle, SoloPiCompatibilityActivity::class.java)
    val openSection: (SoloPiSettingsSection) -> Unit = { section ->
        context.startActivity(Intent(context, SoloPiSettingsDetailActivity::class.java).apply {
            putExtra(SoloPiSettingsDetailActivity.EXTRA_SECTION, section.name)
        })
    }

    Scaffold(
        topBar = {
            WorkspaceTopBar(title = stringResource(R.string.solopi_settings_title), onBack = onBack)
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                SettingEntryGroup(stringResource(R.string.settings_group_common), commonEntries)
            }
            item {
                SettingEntryGroup(stringResource(R.string.settings_group_agent), agentEntries)
            }
            item {
                SettingGroup(stringResource(R.string.settings_group_device)) {
                    SettingActivityLink(deviceCompatibility)
                    SettingRowDivider()
                    SoloPiSettingsSection.entries.filter { it != SoloPiSettingsSection.DATA_STORAGE }
                        .forEachIndexed { index, section ->
                            if (index > 0) SettingRowDivider()
                            SettingLink(stringResource(section.titleResource), stringResource(section.summaryResource), section.icon) {
                                openSection(section)
                            }
                        }
                }
            }
            item {
                SettingEntryGroup(stringResource(R.string.settings_group_integrations), integrationEntries)
            }
            item {
                val section = SoloPiSettingsSection.DATA_STORAGE
                SettingGroup(stringResource(section.titleResource)) {
                    SettingLink(stringResource(section.titleResource), stringResource(section.summaryResource), section.icon) {
                        openSection(section)
                    }
                }
            }
            if (hasScreenshotBackups) item {
                SettingCard(stringResource(R.string.screenshot_backup_export), stringResource(R.string.screenshot_backup_export_desc), Icons.Filled.Storage) {
                    backupLauncher.launch("solopi-screenshot-backups.zip")
                }
            }
            item {
                SettingCard(stringResource(R.string.legacy_history_select), stringResource(R.string.legacy_history_select_desc), Icons.Filled.Storage) {
                    legacyHistoryLauncher.launch(null)
                }
            }
            if (hasLegacyHistory) item {
                SettingCard(stringResource(R.string.legacy_history_write), stringResource(R.string.legacy_history_write_desc), Icons.Filled.Storage) {
                    legacyWriteLauncher.launch(null)
                }
            }
            if (hasLegacyHistory) item {
                SettingCard(stringResource(R.string.legacy_history_disconnect), stringResource(R.string.legacy_history_disconnect_desc), Icons.Filled.Delete) {
                    scope.launch {
                        val success = withContext(Dispatchers.IO) { runCatching { LegacyHistoryStore.clearTree(context) }.isSuccess }
                        hasLegacyHistory = LegacyHistoryStore(context).configured()
                        if (!success) Toast.makeText(context, R.string.legacy_history_select_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }
            if (hasLegacyHistory) item {
                SettingCard(stringResource(R.string.legacy_history_charset), legacyCharset, Icons.Filled.Tune) {
                    legacyCharset = LegacyHistoryStore.csvCharset(context)
                    invalidLegacyCharset = false
                    showLegacyCharset = true
                }
            }
            item { SectionHeader(stringResource(R.string.solopi_section_about)) }
            item {
                Surface(shape = MaterialTheme.shapes.large) {
                    TextRow(stringResource(R.string.solopi_about_product_name), stringResource(R.string.solopi_about_desc), BuildConfig.VERSION_NAME) {
                        context.startActivity(Intent(context, SoloPiAboutActivity::class.java))
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

internal enum class SoloPiSettingsSection(
    val titleResource: Int,
    val summaryResource: Int,
    val icon: ImageVector
) {
    RECORD_REPLAY(R.string.solopi_section_record_replay, R.string.solopi_settings_automation_desc, Icons.Filled.PlayCircle),
    DISPLAY(R.string.solopi_section_display, R.string.solopi_settings_display_desc, Icons.Filled.DisplaySettings),
    DATA_STORAGE(R.string.solopi_section_data, R.string.solopi_settings_data_desc, Icons.Filled.Storage),
    COMPATIBILITY(R.string.solopi_section_compatibility, R.string.solopi_settings_status_desc, Icons.Filled.CheckCircle)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SoloPiSettingsDetailScreen(
    section: SoloPiSettingsSection,
    onBack: () -> Unit,
    soloPiViewModel: SoloPiSettingsViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val settings by soloPiViewModel.settings.collectAsStateWithLifecycle()
    var editDialog by remember { mutableStateOf<EditDialogData?>(null) }
    var infoDialog by remember { mutableStateOf<InfoDialogData?>(null) }
    var showGlobalParameters by remember { mutableStateOf(false) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var overlayGranted by remember { mutableStateOf(Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                overlayGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            WorkspaceTopBar(title = stringResource(section.titleResource), onBack = onBack)
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
        ) {
            when (section) {
                SoloPiSettingsSection.RECORD_REPLAY -> {
                    item { SwitchRow(stringResource(R.string.automation_floating_controls), stringResource(R.string.automation_floating_controls_desc), settings.automationFloatingControls) { soloPiViewModel.update { s -> s.copy(automationFloatingControls = it) } } }
                    item { SwitchRow(stringResource(R.string.solopi_allow_cross_app), stringResource(R.string.solopi_allow_cross_app_desc), settings.allowReplayDifferentApp) { soloPiViewModel.update { s -> s.copy(allowReplayDifferentApp = it) } } }
                    item { SwitchRow(stringResource(R.string.solopi_restart_before_replay), stringResource(R.string.solopi_restart_before_replay_desc), settings.restartAppOnPlay) { soloPiViewModel.update { s -> s.copy(restartAppOnPlay = it) } } }
                    item { TextRow(stringResource(R.string.solopi_max_wait), stringResource(R.string.solopi_max_wait_desc), "${settings.maxWaitTimeMs}ms") { editDialog = EditDialogData(context.getString(R.string.solopi_max_wait_edit), settings.maxWaitTimeMs.toString()) { soloPiViewModel.update { s -> s.copy(maxWaitTimeMs = it.toLongOrNull() ?: 10000L) } } } }
                    item { TextRow(stringResource(R.string.solopi_max_scroll), stringResource(R.string.solopi_max_scroll_desc), "${settings.maxScrollFindCount}") { editDialog = EditDialogData(context.getString(R.string.solopi_max_scroll), settings.maxScrollFindCount.toString()) { soloPiViewModel.update { s -> s.copy(maxScrollFindCount = it.toIntOrNull() ?: 2) } } } }
                    item { SwitchRow(stringResource(R.string.solopi_highlight_node), stringResource(R.string.solopi_highlight_node_desc), settings.highlightReplayNode) { soloPiViewModel.update { s -> s.copy(highlightReplayNode = it) } } }
                    item {
                        val count = GlobalReplayParameters.parse(settings.globalSettings).parameters.size
                        TextRow(stringResource(R.string.solopi_global_parameters), stringResource(R.string.solopi_global_parameters_desc), stringResource(R.string.solopi_parameter_count, count)) {
                            showGlobalParameters = true
                        }
                    }
                }
                SoloPiSettingsSection.DISPLAY -> {
                    item {
                        val tags = AppLanguage.selectedTags(context)
                        val label = when {
                            AppLanguage.code(tags) == 3 -> stringResource(R.string.solopi_language_traditional_chinese)
                            tags.startsWith("zh", ignoreCase = true) -> stringResource(R.string.solopi_language_chinese)
                            tags.startsWith("en", ignoreCase = true) -> stringResource(R.string.solopi_language_english)
                            else -> stringResource(R.string.solopi_language_system)
                        }
                        TextRow(stringResource(R.string.solopi_language), stringResource(R.string.solopi_language_desc), label) {
                            showLanguageDialog = true
                        }
                    }
                    item { SwitchRow(stringResource(R.string.solopi_display_system_apps), stringResource(R.string.solopi_display_system_apps_desc), settings.displaySystemApp) { soloPiViewModel.update { s -> s.copy(displaySystemApp = it) } } }
                    item { SwitchRow(stringResource(R.string.solopi_secondary_display_control), stringResource(R.string.solopi_secondary_display_control_desc), settings.secondaryDisplayControlEnabled) { soloPiViewModel.update { s -> s.copy(secondaryDisplayControlEnabled = it) } } }
                    item { SwitchRow(stringResource(R.string.secondary_display_interactive_focus), stringResource(R.string.secondary_display_interactive_focus_desc), settings.secondaryDisplayInteractiveFocusEnabled) { soloPiViewModel.update { s -> s.copy(secondaryDisplayInteractiveFocusEnabled = it) } } }
                    item { SwitchRow(stringResource(R.string.secondary_display_preview), stringResource(R.string.secondary_display_preview_desc), settings.secondaryDisplayPreviewEnabled) { soloPiViewModel.update { s -> s.copy(secondaryDisplayPreviewEnabled = it) } } }
                    item {
                        TextRow(
                            stringResource(R.string.secondary_display_preview_permission),
                            stringResource(R.string.secondary_display_preview_permission_desc),
                            stringResource(if (overlayGranted) R.string.secondary_display_preview_permission_granted else R.string.secondary_display_preview_permission_denied)
                        ) {
                            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                            runCatching { context.startActivity(intent) }
                                .onFailure { context.startActivity(Intent(context, PermissionSettingsActivity::class.java)) }
                        }
                    }
                }
                SoloPiSettingsSection.DATA_STORAGE -> {
                    item { TextRow(stringResource(R.string.solopi_screenshot_resolution), stringResource(R.string.solopi_screenshot_resolution_desc), "${settings.screenshotResolution}P") { editDialog = EditDialogData(context.getString(R.string.solopi_screenshot_resolution), settings.screenshotResolution.toString()) { soloPiViewModel.update { s -> s.copy(screenshotResolution = it.toIntOrNull() ?: 720) } } } }
                    item { TextRow(stringResource(R.string.solopi_adb_server), stringResource(R.string.solopi_adb_server_desc), settings.adbServer) { editDialog = EditDialogData(context.getString(R.string.solopi_adb_server), settings.adbServer) { soloPiViewModel.update { s -> s.copy(adbServer = it) } } } }
                    item { TextRow(stringResource(R.string.solopi_performance_upload), stringResource(R.string.solopi_performance_upload_desc), settings.performanceUploadUrl.ifBlank { context.getString(R.string.common_not_configured) }) { editDialog = EditDialogData(context.getString(R.string.solopi_performance_upload), settings.performanceUploadUrl) { soloPiViewModel.update { s -> s.copy(performanceUploadUrl = it) } } } }
                    item { TextRow(stringResource(R.string.solopi_screen_record_upload), stringResource(R.string.solopi_screen_record_upload_desc), settings.recordScreenUploadUrl.ifBlank { context.getString(R.string.common_not_configured) }) { editDialog = EditDialogData(context.getString(R.string.solopi_screen_record_upload), settings.recordScreenUploadUrl) { soloPiViewModel.update { s -> s.copy(recordScreenUploadUrl = it) } } } }
                    item { TextRow(stringResource(R.string.solopi_auto_clear_days), stringResource(R.string.solopi_auto_clear_days_desc), stringResource(R.string.solopi_days_value, settings.autoClearFilesDays)) { editDialog = EditDialogData(context.getString(R.string.solopi_auto_clear_days), settings.autoClearFilesDays.toString()) { soloPiViewModel.update { s -> s.copy(autoClearFilesDays = it.toIntOrNull() ?: 3) } } } }
                }
                SoloPiSettingsSection.COMPATIBILITY -> {
                    item {
                        TextRow(stringResource(R.string.solopi_rotation_adaptation), stringResource(R.string.solopi_rotation_adaptation_desc), stringResource(R.string.solopi_automatic)) {
                            infoDialog = InfoDialogData(
                                context.getString(R.string.solopi_rotation_adaptation),
                                context.getString(R.string.solopi_rotation_message)
                            )
                        }
                    }
                    item {
                        TextRow(stringResource(R.string.solopi_app_update), stringResource(R.string.solopi_app_update_desc), stringResource(R.string.solopi_distribution_channel)) {
                            infoDialog = InfoDialogData(
                                context.getString(R.string.solopi_app_update),
                                context.getString(R.string.solopi_update_message)
                            )
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    // Edit dialog
    editDialog?.let { dialog ->
        var text by remember { mutableStateOf(dialog.initialValue) }
        AlertDialog(
            onDismissRequest = { editDialog = null },
            title = { Text(dialog.title) },
            text = { OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = { dialog.onConfirm(text); editDialog = null }) { Text(stringResource(R.string.common_confirm)) } },
            dismissButton = { TextButton(onClick = { editDialog = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    infoDialog?.let { dialog ->
        AlertDialog(
            onDismissRequest = { infoDialog = null },
            title = { Text(dialog.title) },
            text = { Text(dialog.message) },
            confirmButton = { TextButton(onClick = { infoDialog = null }) { Text(stringResource(R.string.common_understood)) } }
        )
    }

    if (showGlobalParameters) {
        GlobalParametersDialog(
            initialJson = settings.globalSettings,
            onDismiss = { showGlobalParameters = false },
            onSave = { json ->
                soloPiViewModel.update { it.copy(globalSettings = json) }
                showGlobalParameters = false
            }
        )
    }

    if (showLanguageDialog) {
        LanguageSelectionDialog(
            onDismiss = { showLanguageDialog = false },
            onSelect = { languageTag ->
                showLanguageDialog = false
                AppLanguage.select(context, languageTag)
            }
        )
    }

}

@Composable
private fun LanguageSelectionDialog(onDismiss: () -> Unit, onSelect: (String) -> Unit) {
    val current = AppLanguage.selectedTags(LocalContext.current)
    val options = listOf(
        "" to stringResource(R.string.solopi_language_system),
        "zh-CN" to stringResource(R.string.solopi_language_chinese),
        "en" to stringResource(R.string.solopi_language_english),
        "zh-TW" to stringResource(R.string.solopi_language_traditional_chinese)
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.solopi_language)) },
        text = {
            Column {
                options.forEach { (tag, label) ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onSelect(tag) }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = current == tag, onClick = { onSelect(tag) })
                        Text(label, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

// === Dialog data ===
internal data class EditDialogData(val title: String, val initialValue: String, val onConfirm: (String) -> Unit)
private data class InfoDialogData(val title: String, val message: String)

private data class GlobalParameterDraft(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val value: String = ""
)

@Composable
private fun GlobalParametersDialog(
    initialJson: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    val context = LocalContext.current
    val initial = remember(initialJson) { GlobalReplayParameters.parse(initialJson) }
    var rows by remember(initialJson) {
        mutableStateOf(initial.parameters.map { (name, value) -> GlobalParameterDraft(name = name, value = value) })
    }
    var error by remember(initialJson) { mutableStateOf(initial.error) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.solopi_global_parameters)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (rows.isEmpty()) {
                    Text(stringResource(R.string.solopi_parameter_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                rows.forEachIndexed { index, row ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = row.name,
                            onValueChange = { value ->
                                rows = rows.toMutableList().apply {
                                    set(index, row.copy(name = value.take(GlobalReplayParameters.MAX_NAME_CHARS)))
                                }
                                error = null
                            },
                            label = { Text(stringResource(R.string.solopi_parameter_name)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = {
                            rows = rows.filterNot { it.id == row.id }
                            error = null
                        }) {
                            Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.common_delete))
                        }
                    }
                    OutlinedTextField(
                        value = row.value,
                        onValueChange = { value ->
                            rows = rows.toMutableList().apply {
                                set(index, row.copy(value = value.take(GlobalReplayParameters.MAX_VALUE_CHARS)))
                            }
                            error = null
                        },
                        label = { Text(stringResource(R.string.solopi_parameter_value)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    HorizontalDivider()
                }
                TextButton(
                    onClick = { rows = rows + GlobalParameterDraft(); error = null },
                    enabled = rows.size < GlobalReplayParameters.MAX_PARAMETERS
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(stringResource(R.string.solopi_parameter_add), modifier = Modifier.padding(start = 6.dp))
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val names = rows.map { it.name.trim() }
                when {
                    names.any(String::isBlank) -> error = context.getString(R.string.solopi_parameter_name_required)
                    names.distinct().size != names.size -> error = context.getString(R.string.solopi_parameter_name_duplicate)
                    else -> {
                        val parameters = linkedMapOf<String, String>()
                        rows.forEachIndexed { index, row -> parameters[names[index]] = row.value }
                        val validation = GlobalReplayParameters.validate(parameters)
                        if (validation.isSuccess) {
                            onSave(GlobalReplayParameters.serialize(validation.parameters))
                        } else {
                            error = validation.error
                        }
                    }
                }
            }) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun SettingCard(title: String, description: String, icon: ImageVector, onClick: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large) { SettingLink(title, description, icon, onClick) }
}

@Composable
private fun SettingGroup(title: String, content: @Composable () -> Unit) {
    Column {
        SectionHeader(title)
        Surface(shape = MaterialTheme.shapes.large) { Column { content() } }
    }
}

@Composable
private fun SettingEntryGroup(title: String, entries: List<SettingEntry>) {
    SettingGroup(title) {
        entries.forEachIndexed { index, entry ->
            if (index > 0) SettingRowDivider()
            SettingActivityLink(entry)
        }
    }
}

@Composable
private fun SettingActivityLink(entry: SettingEntry) {
    val context = LocalContext.current
    SettingLink(entry.title, entry.description, entry.icon) {
        context.startActivity(Intent(context, entry.targetActivity))
    }
}

@Composable
private fun SettingRowDivider() {
    HorizontalDivider(Modifier.padding(start = 60.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun SettingLink(title: String, description: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer) {
            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Filled.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// === Section Header ===
@Composable
fun SectionHeader(title: String) {
    Column(modifier = Modifier.padding(start = 4.dp, top = 14.dp, bottom = 8.dp, end = 4.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// === Switch Row ===
@Composable
fun SwitchRow(title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clickable { onCheckedChange(!checked) }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
}

// === Text Row ===
@Composable
fun TextRow(title: String, subtitle: String, value: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
}

private data class SettingEntry(val title: String, val description: String, val icon: ImageVector, val targetActivity: Class<*>)
