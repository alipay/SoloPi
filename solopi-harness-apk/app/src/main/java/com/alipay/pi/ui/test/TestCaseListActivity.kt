package com.alipay.pi.ui.test

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.alipay.pi.R
import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.model.TestCaseParameterConfig
import com.alipay.pi.data.model.TestCaseParameterDefinition
import com.alipay.pi.data.model.TestCaseParameterMode
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.testing.ImageTemplateAction
import com.alipay.pi.testing.ImageTemplateStepFactory
import com.alipay.pi.testing.LegacySoloPiCrypto
import com.alipay.pi.testing.ReplayParameterSets
import com.alipay.pi.testing.ScanStepMode
import com.alipay.pi.testing.ScannedResultStepFactory
import com.alipay.pi.testing.TestCaseParameterConfigs
import com.alipay.pi.ui.scanner.ScanCaptureActivity
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID

/**
 * Entry activity for the test-case UI: lists saved test cases with run/delete actions.
 * Test reports are shown separately in TestReportListActivity.
 */
@AndroidEntryPoint
class TestCaseListActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Redirect to MainActivity with the Record tab selected
        startActivity(android.content.Intent(this, com.alipay.pi.ui.MainActivity::class.java).apply {
            putExtra(com.alipay.pi.ui.MainActivity.EXTRA_NAV_TAB, "record")
            // Forward auto_run_case_id if present
            intent.getStringExtra("auto_run_case_id")?.let {
                putExtra("auto_run_case_id", it)
            }
        })
        finish()
    }
}

@Composable
fun TestScreen(viewModel: TestViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cases by viewModel.cases.collectAsStateWithLifecycle()
    val runningCaseId by viewModel.runningCaseId.collectAsStateWithLifecycle()
    val runningRunId by viewModel.runningRunId.collectAsStateWithLifecycle()
    val allowReplayDifferentApp by viewModel.allowReplayDifferentApp.collectAsStateWithLifecycle()
    val availableTargets by viewModel.recordingTargets.collectAsStateWithLifecycle()

    var openCaseId by remember { mutableStateOf<String?>(null) }
    var pendingReplayCase by remember { mutableStateOf<com.alipay.pi.data.db.TestCaseSummary?>(null) }
    // Multi-select + stress-test UI state.
    val selected = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    var selectionMode by remember { mutableStateOf(false) }
    var showStressDialog by remember { mutableStateOf(false) }
    var stressIterations by remember { mutableStateOf("10") }
    var parameterSetsJson by remember { mutableStateOf("") }
    var parameterSetsError by remember { mutableStateOf<String?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }
    var legacyAesSeed by remember { mutableStateOf(LegacySoloPiCrypto.DEFAULT_SEED) }
    var pendingExportIds by remember { mutableStateOf<List<String>?>(null) }
    var pendingExportName by remember { mutableStateOf("") }
    var omittedExportSnapshots by remember { mutableStateOf(0) }
    var oversizedExport by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val seed = viewModel.pendingCaseImportSeed
        viewModel.pendingCaseImportSeed = null
        if (uri != null) {
            if (seed == null) {
                viewModel.showMessage(context.getString(R.string.test_case_import_failed, context.getString(R.string.test_case_import_storage_failed)))
                return@rememberLauncherForActivityResult
            }
            scope.launch {
                val json = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use {
                            readLimitedUtf8(
                                it,
                                context.getString(R.string.test_case_file_too_large, MAX_IMPORT_BYTES / 1024 / 1024)
                            )
                        } ?: error(context.getString(R.string.test_case_file_open_failed))
                    }
                }.getOrElse {
                    viewModel.showMessage(
                        context.getString(R.string.test_case_read_failed, it.message.orEmpty())
                    )
                    return@launch
                }
                viewModel.importCases(json, seed)
            }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val json = viewModel.pendingCaseExportJson
        viewModel.pendingCaseExportJson = null
        if (uri != null && json == null) viewModel.showMessage(context.getString(R.string.test_case_export_prepare_failed))
        if (uri != null && json != null) {
            scope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri, "wt")?.bufferedWriter()?.use { it.write(json) }
                            ?: error(context.getString(R.string.test_case_file_write_failed))
                    }
                }
                viewModel.showMessage(
                    if (result.isSuccess) {
                        context.getString(R.string.test_case_export_success)
                    } else {
                        context.getString(
                            R.string.test_case_export_failed,
                            result.exceptionOrNull()?.message.orEmpty()
                        )
                    }
                )
            }
        }
    }

    val selectedIds = cases.map { it.id }.filter { selected[it] == true }
    val isBusy = runningCaseId != null || runningRunId != null

    suspend fun prepareReplay(targets: List<String?>) {
        if (targets.any { !it.isNullOrBlank() && it != context.packageName } && !viewModel.restartAppBeforeReplay()) {
            (context as? Activity)?.moveTaskToBack(true)
        }
    }

    fun runSingle(caseId: String, target: String?, override: String? = null) {
        scope.launch {
            prepareReplay(listOf(target))
            viewModel.runCase(caseId, override)
        }
    }

    fun startReplay(caseId: String) {
        val case = cases.firstOrNull { it.id == caseId }
        if (allowReplayDifferentApp && !case?.targetPackage.isNullOrBlank()) {
            viewModel.loadRecordingTargets()
            pendingReplayCase = case
        } else {
            runSingle(caseId, case?.targetPackage)
        }
    }

    pendingReplayCase?.let { case ->
        var selectedPackage by remember(case.id) { mutableStateOf(case.targetPackage.orEmpty()) }
        var query by remember(case.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pendingReplayCase = null },
            title = { Text(stringResource(R.string.replay_target_title)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.replay_target_search)) }
                    )
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable { selectedPackage = case.targetPackage.orEmpty() },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                androidx.compose.material3.RadioButton(
                                    selected = selectedPackage == case.targetPackage,
                                    onClick = { selectedPackage = case.targetPackage.orEmpty() }
                                )
                                Text(stringResource(R.string.replay_target_original, case.targetPackage.orEmpty()))
                            }
                        }
                        items(availableTargets.filter {
                            it.packageName != case.targetPackage &&
                                (it.label.contains(query, true) || it.packageName.contains(query, true))
                        }, key = { it.packageName }) { target ->
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable { selectedPackage = target.packageName },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                androidx.compose.material3.RadioButton(
                                    selected = selectedPackage == target.packageName,
                                    onClick = { selectedPackage = target.packageName }
                                )
                                Column {
                                    Text(target.label)
                                    Text(target.packageName, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingReplayCase = null
                    runSingle(case.id, selectedPackage, selectedPackage.takeIf { it != case.targetPackage })
                }) { Text(stringResource(R.string.test_case_run)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingReplayCase = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    openCaseId?.let { cid ->
        CaseDetailScreen(
            caseId = cid,
            viewModel = viewModel,
            isBusy = isBusy,
            onBack = { openCaseId = null },
            onRun = {
                openCaseId = null
                startReplay(cid)
            }
        )
        return
    }

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (selectionMode) {
                    IconButton(onClick = {
                        selectionMode = false
                        selected.clear()
                    }) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.test_case_exit_selection))
                    }
                }
                Text(
                    if (selectionMode) stringResource(R.string.test_case_selected_count, selectedIds.size)
                    else stringResource(R.string.test_case_total, cases.size),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (selectionMode) {
                    IconButton(
                        onClick = { pendingExportIds = selectedIds.toList(); pendingExportName = "solopi-ai-selected-cases.json" },
                        enabled = selectedIds.isNotEmpty()
                    ) {
                        Icon(Icons.Filled.FileDownload, contentDescription = stringResource(R.string.test_case_export_selected))
                    }
                    IconButton(onClick = {
                        if (selected.size == cases.size) selected.clear() else cases.forEach { selected[it.id] = true }
                    }) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = stringResource(R.string.test_case_select_all))
                    }
                } else {
                    IconButton(onClick = { showImportDialog = true }) {
                        Icon(Icons.Filled.FileUpload, contentDescription = stringResource(R.string.test_case_import))
                    }
                    IconButton(
                        onClick = { pendingExportIds = cases.map { it.id }; pendingExportName = "solopi-ai-cases.json" },
                        enabled = cases.isNotEmpty()
                    ) {
                        Icon(Icons.Filled.FileDownload, contentDescription = stringResource(R.string.test_case_export_all))
                    }
                    IconButton(onClick = { selectionMode = true }) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = stringResource(R.string.test_case_multi_select))
                    }
                }
            }
        }
    ) { padding ->
        if (cases.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.Science, contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    )
                    Spacer(Modifier.height(16.dp))
                    Text(stringResource(R.string.test_case_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.test_case_empty_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                // Multi-select action bar: run merged report / stress test.
                if (selectionMode && selectedIds.isNotEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.test_case_merge_summary, selectedIds.size),
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.weight(1f)
                            )
                            FilledTonalButton(
                                onClick = {
                                    val ids = selectedIds.toList()
                                    val targets = cases.filter { it.id in ids }.map { it.targetPackage }
                                    scope.launch { prepareReplay(targets); viewModel.runCases(ids, 1, null) }
                                    selectionMode = false
                                    selected.clear()
                                },
                                enabled = !isBusy
                            ) { Text(stringResource(R.string.test_case_run)) }
                            Spacer(Modifier.size(6.dp))
                            Button(
                                onClick = { showStressDialog = true },
                                enabled = !isBusy
                            ) {
                                Icon(Icons.Filled.Speed, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.size(4.dp))
                                Text(stringResource(R.string.test_case_stress))
                            }
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 8.dp)
                ) {
                    items(cases, key = { it.id }) { c ->
                        val isChecked = selected[c.id] == true
                        CaseRow(
                            caseEntity = c,
                            isRunning = runningCaseId == c.id,
                            isBusy = isBusy,
                            selectionMode = selectionMode,
                            isChecked = isChecked,
                            onToggleSelect = {
                                if (isChecked) selected.remove(c.id) else selected[c.id] = true
                            },
                            onRun = { startReplay(c.id) },
                            onDelete = { viewModel.deleteCase(c.id) },
                            onClick = {
                                if (selectionMode) {
                                    if (isChecked) selected.remove(c.id) else selected[c.id] = true
                                } else openCaseId = c.id
                            }
                        )
                        if (c.id != cases.last().id) {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
        }
    }

    // Stress-test (压测) iteration-count dialog.
    if (showStressDialog) {
        AlertDialog(
            onDismissRequest = { showStressDialog = false },
            title = { Text(stringResource(R.string.test_case_stress_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.test_case_stress_desc, selectedIds.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = stressIterations,
                        onValueChange = { stressIterations = it.filter { ch -> ch.isDigit() }.take(4) },
                        label = { Text(stringResource(R.string.test_case_iterations)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = parameterSetsJson,
                        onValueChange = {
                            parameterSetsJson = it.take(MAX_ARGUMENT_JSON_CHARS)
                            parameterSetsError = null
                        },
                        label = { Text(stringResource(R.string.test_case_parameter_variants_json)) },
                        minLines = 3,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth()
                    )
                    parameterSetsError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val n = stressIterations.toIntOrNull()?.coerceAtLeast(1) ?: 1
                        val parsed = ReplayParameterSets.parse(parameterSetsJson)
                        if (!parsed.isSuccess) {
                            parameterSetsError = parsed.error
                            return@TextButton
                        }
                        val ids = selectedIds.toList()
                        val targets = cases.filter { it.id in ids }.map { it.targetPackage }
                        scope.launch { prepareReplay(targets); viewModel.runCases(ids, n, null, parsed.variants) }
                        parameterSetsJson = ""
                        parameterSetsError = null
                        showStressDialog = false
                        selectionMode = false
                        selected.clear()
                    },
                    enabled = stressIterations.toIntOrNull()?.let { it > 0 } == true
                ) { Text(stringResource(R.string.test_case_start_stress)) }
            },
            dismissButton = {
                TextButton(onClick = { showStressDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (pendingExportIds != null) {
        AlertDialog(
            onDismissRequest = { pendingExportIds = null },
            title = { Text(stringResource(R.string.test_case_export_seed_title)) },
            text = {
                OutlinedTextField(value = legacyAesSeed, onValueChange = { legacyAesSeed = it.take(256) },
                    label = { Text(stringResource(R.string.test_case_legacy_seed)) },
                    supportingText = { Text(stringResource(R.string.test_case_export_seed_desc)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
            },
            confirmButton = {
                TextButton(onClick = {
                    val ids = pendingExportIds.orEmpty()
                    val name = pendingExportName
                    val seed = legacyAesSeed
                    pendingExportIds = null
                    scope.launch {
                        val result = try {
                            viewModel.exportCasesWithDiagnostics(ids, seed)
                        } catch (error: kotlinx.coroutines.CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            viewModel.showMessage(context.getString(R.string.test_case_export_prepare_failed))
                            return@launch
                        }
                        viewModel.pendingCaseExportJson = result.json
                        omittedExportSnapshots = result.omittedLegacySnapshots
                        oversizedExport = withContext(Dispatchers.Default) { result.json.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES }
                        if (omittedExportSnapshots == 0 && !oversizedExport) exportLauncher.launch(name)
                    }
                }) { Text(stringResource(R.string.test_case_choose_file)) }
            },
            dismissButton = { TextButton(onClick = { pendingExportIds = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    if (omittedExportSnapshots > 0 || oversizedExport) {
        AlertDialog(
            onDismissRequest = { omittedExportSnapshots = 0; oversizedExport = false; viewModel.pendingCaseExportJson = null },
            title = { Text(stringResource(if (omittedExportSnapshots > 0) R.string.test_case_export_snapshot_warning_title else R.string.test_case_export_size_warning_title)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (omittedExportSnapshots > 0) Text(stringResource(R.string.test_case_export_snapshot_warning, omittedExportSnapshots))
                if (oversizedExport) Text(stringResource(R.string.test_case_export_size_warning, MAX_IMPORT_BYTES / 1024 / 1024))
            } },
            confirmButton = { TextButton(onClick = { omittedExportSnapshots = 0; oversizedExport = false; exportLauncher.launch(pendingExportName) }) {
                Text(stringResource(R.string.test_case_choose_file))
            } },
            dismissButton = { TextButton(onClick = { omittedExportSnapshots = 0; oversizedExport = false; viewModel.pendingCaseExportJson = null }) {
                Text(stringResource(R.string.common_cancel))
            } }
        )
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text(stringResource(R.string.test_case_import_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.test_case_import_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = legacyAesSeed,
                        onValueChange = { legacyAesSeed = it.take(256) },
                        label = { Text(stringResource(R.string.test_case_legacy_seed)) },
                        supportingText = { Text(stringResource(R.string.test_case_legacy_seed_desc)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showImportDialog = false
                    viewModel.pendingCaseImportSeed = legacyAesSeed
                    importLauncher.launch(arrayOf("application/json", "text/json", "text/plain"))
                }) { Text(stringResource(R.string.test_case_choose_file)) }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun CaseRow(
    caseEntity: com.alipay.pi.data.db.TestCaseSummary,
    isRunning: Boolean,
    isBusy: Boolean = false,
    selectionMode: Boolean,
    isChecked: Boolean,
    onToggleSelect: () -> Unit,
    onRun: () -> Unit,
    onDelete: () -> Unit,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        color = if (isChecked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selectionMode) {
                Checkbox(checked = isChecked, onCheckedChange = { onToggleSelect() })
            }
            Text(
                caseEntity.name,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                sourceLabel(caseEntity.source),
                modifier = Modifier.padding(horizontal = 8.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!selectionMode) {
                if (isRunning) {
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                } else {
                    IconButton(
                        onClick = onRun,
                        enabled = !isBusy,
                        modifier = Modifier.testTag("btn_run_case"),
                        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.primary)
                    ) {
                        Icon(
                            Icons.Filled.PlayArrow,
                            contentDescription = stringResource(R.string.test_case_run)
                        )
                    }
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Filled.Delete,
                        contentDescription = stringResource(R.string.test_case_delete),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CaseDetailScreen(
    caseId: String,
    viewModel: TestViewModel,
    isBusy: Boolean = false,
    onBack: () -> Unit,
    onRun: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var caseEntity by remember { mutableStateOf<TestCaseEntity?>(null) }
    var steps by remember { mutableStateOf<List<TestStep>>(emptyList()) }
    var parameterConfig by remember { mutableStateOf(TestCaseParameterConfig()) }
    var showMetadataEditor by remember { mutableStateOf(false) }
    var showParameterEditor by remember { mutableStateOf(false) }
    var editingStep by remember { mutableStateOf<TestStep?>(null) }
    var creatingStep by remember { mutableStateOf(false) }
    var assertionStepId by remember { mutableStateOf<String?>(null) }
    var assertionText by remember { mutableStateOf("") }
    var showScanModeChooser by remember { mutableStateOf(false) }

    suspend fun reloadCase() {
        caseEntity = viewModel.getCase(caseId)
        steps = viewModel.getSteps(caseId)
        parameterConfig = viewModel.getCaseParameterConfig(caseId)
    }

    val scanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val data = result.data
        val mode = ScanStepMode.fromWireValue(data?.getStringExtra(ScanCaptureActivity.EXTRA_MODE))
        val content = data?.getStringExtra(ScanCaptureActivity.EXTRA_CONTENT)
        val format = data?.getStringExtra(ScanCaptureActivity.EXTRA_FORMAT)
        if (mode == null || content == null || format == null) {
            viewModel.showMessage(context.getString(R.string.test_case_scan_incomplete))
            return@rememberLauncherForActivityResult
        }
        val converted = ScannedResultStepFactory.create(mode, content, format)
        val step = converted.step
        if (step == null) {
            viewModel.showMessage(
                converted.error ?: context.getString(R.string.test_case_scan_step_failed)
            )
            return@rememberLauncherForActivityResult
        }
        val updated = steps + step
        steps = updated
        viewModel.updateSteps(caseId, updated) {
            scope.launch { reloadCase() }
        }
        viewModel.showMessage(context.getString(R.string.test_case_scan_step_added))
    }

    LaunchedEffect(caseId) { reloadCase() }

    DisposableEffect(lifecycleOwner, caseId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch { reloadCase() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun persist(updated: List<TestStep>) {
        steps = updated
        viewModel.updateSteps(caseId, updated)
    }

    fun captureImageTemplate(step: TestStep? = null) {
        val service = AccessibilityCoreService.instance
        if (service == null) {
            viewModel.showMessage(context.getString(R.string.test_case_accessibility_required))
            return
        }
        val action = ImageTemplateAction.fromToolName(step?.toolName) ?: ImageTemplateAction.CLICK
        val shown = service.showImageTemplateCapture(
            caseId = caseId,
            stepId = step?.id,
            action = action,
            threshold = ImageTemplateStepFactory.thresholdFrom(step)
        )
        if (shown) {
            activity?.moveTaskToBack(true)
        } else {
            viewModel.showMessage(context.getString(R.string.test_case_image_capture_failed))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(caseEntity?.name ?: stringResource(R.string.test_case_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showMetadataEditor = true }) {
                        Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.test_case_edit_metadata))
                    }
                    IconButton(onClick = { showParameterEditor = true }) {
                        Icon(Icons.Filled.Science, contentDescription = stringResource(R.string.test_case_edit_parameters))
                    }
                    IconButton(onClick = { captureImageTemplate() }) {
                        Icon(Icons.Filled.AddAPhoto, contentDescription = stringResource(R.string.test_case_capture_image))
                    }
                    IconButton(onClick = { showScanModeChooser = true }) {
                        Icon(Icons.Filled.QrCodeScanner, contentDescription = stringResource(R.string.test_case_scan_add_step))
                    }
                    IconButton(onClick = onRun, enabled = !isBusy) {
                        Icon(
                            Icons.Filled.PlayArrow,
                            contentDescription = stringResource(R.string.test_case_run),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { creatingStep = true }) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.test_case_new_step))
            }
        }
    ) { padding ->
        val c = caseEntity
        if (c == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            Column(modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.test_case_intent),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, top = 12.dp)
                )
                Text(
                    c.intent.ifBlank { stringResource(R.string.test_case_not_filled) },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.test_case_target_app),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Text(
                    c.targetPackage ?: stringResource(R.string.test_case_not_specified),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(Modifier.height(8.dp))
                val parameterResult = TestCaseParameterConfigs.evaluate(parameterConfig)
                Text(
                    stringResource(R.string.test_case_parameters),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Text(
                    if (parameterConfig.definitions.isEmpty()) {
                        stringResource(R.string.test_case_not_configured)
                    } else {
                        stringResource(
                            R.string.test_case_parameter_summary,
                            parameterConfig.definitions.size,
                            parameterResult.variants.size
                        )
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.test_case_steps, steps.size),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
                steps.forEachIndexed { idx, step ->
                    StepEditItem(
                        index = idx + 1,
                        total = steps.size,
                        step = step,
                        onEdit = { editingStep = step },
                        onCaptureTemplate = if (ImageTemplateAction.fromToolName(step.toolName) != null) {
                            { captureImageTemplate(step) }
                        } else {
                            null
                        },
                        onDuplicate = {
                            val copy = step.copy(id = UUID.randomUUID().toString())
                            persist(steps.toMutableList().apply { add(idx + 1, copy) })
                        },
                        onMove = { delta ->
                            val target = idx + delta
                            if (target in steps.indices) {
                                persist(steps.toMutableList().apply {
                                    val moved = removeAt(idx)
                                    add(target, moved)
                                })
                            }
                        },
                        onDelete = { persist(steps.filterNot { it.id == step.id }) },
                        onAddAssertion = {
                            assertionStepId = step.id
                            assertionText = (step.assertion?.params?.get("expectation")?.toString() ?: step.expected) ?: ""
                        },
                        onClearAssertion = {
                            persist(steps.map { current ->
                                if (current.id == step.id) current.copy(assertion = null) else current
                            })
                        }
                    )
                }
                Spacer(Modifier.height(88.dp))
            }
        }
    }

    if (showMetadataEditor) {
        caseEntity?.let { current ->
            CaseMetadataEditorDialog(
                initial = current,
                onDismiss = { showMetadataEditor = false },
                onSave = { name, intent, targetPackage ->
                    viewModel.updateCaseMetadata(caseId, name, intent, targetPackage) {
                        scope.launch { reloadCase() }
                    }
                    showMetadataEditor = false
                }
            )
        }
    }

    if (showParameterEditor) {
        CaseParameterConfigDialog(
            initial = parameterConfig,
            onDismiss = { showParameterEditor = false },
            onSave = { config ->
                viewModel.updateCaseParameterConfig(caseId, config) {
                    scope.launch { reloadCase() }
                }
                showParameterEditor = false
            }
        )
    }

    if (showScanModeChooser) {
        ScanStepModeDialog(
            onDismiss = { showScanModeChooser = false },
            onSelect = { mode ->
                showScanModeChooser = false
                scanLauncher.launch(
                    Intent(context, ScanCaptureActivity::class.java)
                        .putExtra(ScanCaptureActivity.EXTRA_MODE, mode.wireValue)
                )
            }
        )
    }

    if (creatingStep) {
        StepEditorDialog(
            title = stringResource(R.string.test_case_new_step),
            initial = TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 1)),
            onDismiss = { creatingStep = false },
            onSave = { newStep ->
                persist(steps + newStep.copy(id = UUID.randomUUID().toString()))
                creatingStep = false
            }
        )
    }

    editingStep?.let { current ->
        StepEditorDialog(
            title = stringResource(R.string.test_case_edit_step),
            initial = current,
            onDismiss = { editingStep = null },
            onSave = { updated ->
                persist(steps.map { if (it.id == current.id) updated.copy(id = current.id) else it })
                editingStep = null
            }
        )
    }

    assertionStepId?.let { sid ->
        AlertDialog(
            onDismissRequest = { assertionStepId = null },
            title = { Text(stringResource(R.string.test_case_screenshot_assertion)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.test_case_screenshot_assertion_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = assertionText,
                        onValueChange = { assertionText = it },
                        label = { Text(stringResource(R.string.test_case_expectation_hint)) },
                        minLines = 2, maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (assertionText.isNotBlank()) {
                            persist(steps.map { step ->
                                if (step.id == sid) step.copy(
                                    assertion = com.alipay.pi.data.model.TestAssertion(
                                        type = "screenshot_judge",
                                        params = mapOf("expectation" to assertionText.trim())
                                    )
                                ) else step
                            })
                        }
                        assertionStepId = null
                    },
                    enabled = assertionText.isNotBlank()
                ) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(onClick = { assertionStepId = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun ScanStepModeDialog(
    onDismiss: () -> Unit,
    onSelect: (ScanStepMode) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.test_case_scan_add_step)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ScanStepMode.entries.forEach { mode ->
                    TextButton(
                        onClick = { onSelect(mode) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            when (mode) {
                                ScanStepMode.SCHEME -> stringResource(R.string.test_case_scan_scheme)
                                ScanStepMode.REMOTE_PARAMETERS -> stringResource(R.string.test_case_scan_remote_parameters)
                                ScanStepMode.QR_CODE -> stringResource(R.string.test_case_scan_qr)
                                ScanStepMode.BARCODE -> stringResource(R.string.test_case_scan_barcode)
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun CaseMetadataEditorDialog(
    initial: TestCaseEntity,
    onDismiss: () -> Unit,
    onSave: (String, String, String?) -> Unit
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var intent by remember(initial.id) { mutableStateOf(initial.intent) }
    var targetPackage by remember(initial.id) { mutableStateOf(initial.targetPackage.orEmpty()) }
    var error by remember(initial.id) { mutableStateOf<String?>(null) }
    val packageName = remember { Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$") }
    val nameRequired = stringResource(R.string.test_case_name_required)
    val targetPackageInvalid = stringResource(R.string.test_case_target_package_invalid)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.test_case_edit_metadata)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(200); error = null },
                    label = { Text(stringResource(R.string.test_case_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = intent,
                    onValueChange = { intent = it.take(2_000); error = null },
                    label = { Text(stringResource(R.string.test_case_intent)) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = targetPackage,
                    onValueChange = { targetPackage = it.take(255); error = null },
                    label = { Text(stringResource(R.string.test_case_target_package_optional)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val normalizedPackage = targetPackage.trim().takeIf { it.isNotEmpty() }
                when {
                    name.isBlank() -> error = nameRequired
                    normalizedPackage != null && !packageName.matches(normalizedPackage) ->
                        error = targetPackageInvalid
                    else -> onSave(name, intent, normalizedPackage)
                }
            }) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun CaseParameterConfigDialog(
    initial: TestCaseParameterConfig,
    onDismiss: () -> Unit,
    onSave: (TestCaseParameterConfig) -> Unit
) {
    var definitions by remember(initial) { mutableStateOf(initial.definitions) }
    var mode by remember(initial) { mutableStateOf(initial.mode) }
    var separateValues by remember(initial) { mutableStateOf(initial.separateValues) }
    var unionValues by remember(initial) { mutableStateOf(initial.unionValues) }
    var error by remember(initial) { mutableStateOf<String?>(null) }

    fun updateDefinition(index: Int, updated: TestCaseParameterDefinition) {
        val previous = definitions[index]
        definitions = definitions.toMutableList().apply { set(index, updated) }
        if (previous.name != updated.name) {
            separateValues = linkedMapOf<String, List<String>>().apply {
                separateValues.forEach { (key, values) ->
                    put(if (key == previous.name) updated.name else key, values)
                }
            }
            unionValues = unionValues.map { row ->
                linkedMapOf<String, String>().apply {
                    row.forEach { (key, value) ->
                        put(if (key == previous.name) updated.name else key, value)
                    }
                }
            }
        }
        error = null
    }

    fun removeDefinition(index: Int) {
        val removed = definitions[index].name
        definitions = definitions.filterIndexed { current, _ -> current != index }
        separateValues = separateValues - removed
        unionValues = unionValues.map { it - removed }
        error = null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.test_case_parameters)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = mode == TestCaseParameterMode.DEFAULT,
                        onClick = { mode = TestCaseParameterMode.DEFAULT; error = null },
                        label = { Text(stringResource(R.string.test_case_parameter_default)) }
                    )
                    FilterChip(
                        selected = mode == TestCaseParameterMode.SEPARATE,
                        onClick = { mode = TestCaseParameterMode.SEPARATE; error = null },
                        label = { Text(stringResource(R.string.test_case_parameter_separate)) }
                    )
                    FilterChip(
                        selected = mode == TestCaseParameterMode.UNION,
                        onClick = { mode = TestCaseParameterMode.UNION; error = null },
                        label = { Text(stringResource(R.string.test_case_parameter_union)) }
                    )
                }

                Text(stringResource(R.string.test_case_parameter_definitions), style = MaterialTheme.typography.titleSmall)
                definitions.forEachIndexed { index, definition ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.test_case_parameter_number, index + 1),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { removeDefinition(index) }) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = stringResource(R.string.test_case_delete_parameter)
                            )
                        }
                    }
                    OutlinedTextField(
                        value = definition.name,
                        onValueChange = { updateDefinition(index, definition.copy(name = it.take(80))) },
                        label = { Text(stringResource(R.string.test_case_parameter_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = definition.description,
                        onValueChange = { updateDefinition(index, definition.copy(description = it.take(500))) },
                        label = { Text(stringResource(R.string.test_case_parameter_description)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = definition.defaultValue,
                        onValueChange = { updateDefinition(index, definition.copy(defaultValue = it.take(10_000))) },
                        label = { Text(stringResource(R.string.test_case_parameter_default)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    HorizontalDivider()
                }
                TextButton(
                    onClick = {
                        var suffix = definitions.size + 1
                        var name = "param$suffix"
                        val existing = definitions.mapTo(mutableSetOf()) { it.name }
                        while (name in existing) {
                            suffix++
                            name = "param$suffix"
                        }
                        definitions = definitions + TestCaseParameterDefinition(name)
                        error = null
                    },
                    enabled = definitions.size < 100
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text(stringResource(R.string.test_case_add_parameter))
                }

                if (mode == TestCaseParameterMode.SEPARATE) {
                    Text(stringResource(R.string.test_case_separate_values), style = MaterialTheme.typography.titleSmall)
                    definitions.forEach { definition ->
                        OutlinedTextField(
                            value = separateValues[definition.name].orEmpty().joinToString(","),
                            onValueChange = { raw ->
                                separateValues = separateValues + (
                                    definition.name to raw.take(100_000)
                                        .takeIf { it.isNotEmpty() }
                                        ?.split(',')
                                        ?.map(String::trim)
                                        .orEmpty()
                                    )
                                error = null
                            },
                            label = { Text(definition.description.ifBlank { definition.name }) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                if (mode == TestCaseParameterMode.UNION) {
                    Text(stringResource(R.string.test_case_union_groups), style = MaterialTheme.typography.titleSmall)
                    unionValues.forEachIndexed { rowIndex, row ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.test_case_parameter_group, rowIndex + 1),
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = {
                                unionValues = unionValues.filterIndexed { index, _ -> index != rowIndex }
                                error = null
                            }) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = stringResource(R.string.test_case_delete_parameter_group)
                                )
                            }
                        }
                        definitions.forEach { definition ->
                            OutlinedTextField(
                                value = row[definition.name] ?: definition.defaultValue,
                                onValueChange = { value ->
                                    unionValues = unionValues.mapIndexed { index, existing ->
                                        if (index == rowIndex) existing + (definition.name to value.take(10_000)) else existing
                                    }
                                    error = null
                                },
                                label = { Text(definition.description.ifBlank { definition.name }) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        HorizontalDivider()
                    }
                    TextButton(
                        onClick = {
                            unionValues = unionValues + definitions.associate { it.name to it.defaultValue }
                            error = null
                        },
                        enabled = definitions.isNotEmpty() && unionValues.size < 100
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(stringResource(R.string.test_case_add_parameter_group))
                    }
                }

                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val evaluated = TestCaseParameterConfigs.evaluate(
                    TestCaseParameterConfig(definitions, mode, separateValues, unionValues)
                )
                if (!evaluated.isSuccess) {
                    error = evaluated.error
                } else {
                    onSave(evaluated.config)
                }
            }) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
fun StepEditItem(
    index: Int,
    total: Int,
    step: TestStep,
    onEdit: () -> Unit,
    onCaptureTemplate: (() -> Unit)?,
    onDuplicate: () -> Unit,
    onMove: (Int) -> Unit,
    onDelete: () -> Unit,
    onAddAssertion: () -> Unit,
    onClearAssertion: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("#$index", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(end = 8.dp))
            Text(step.toolName, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = onEdit) {
                Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.test_case_edit_step))
            }
            if (onCaptureTemplate != null) {
                IconButton(onClick = onCaptureTemplate) {
                    Icon(
                        Icons.Filled.AddAPhoto,
                        contentDescription = stringResource(R.string.test_case_recapture_image)
                    )
                }
            }
            IconButton(onClick = onDuplicate) {
                Icon(Icons.Filled.ContentCopy, contentDescription = stringResource(R.string.test_case_duplicate_step))
            }
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.test_case_delete_step),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
        Text(
            prettyArguments(step.arguments),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth()
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            val hasAssertion = step.assertion != null
            TextButton(onClick = onAddAssertion) {
                Text(
                    stringResource(
                        if (hasAssertion) R.string.test_case_edit_assertion else R.string.test_case_add_assertion
                    )
                )
            }
            if (hasAssertion) {
                TextButton(onClick = onClearAssertion) {
                    Text(stringResource(R.string.test_case_clear_assertion))
                }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { onMove(-1) }, enabled = index > 1) {
                Icon(Icons.Filled.ArrowUpward, contentDescription = stringResource(R.string.record_move_up))
            }
            IconButton(onClick = { onMove(1) }, enabled = index < total) {
                Icon(Icons.Filled.ArrowDownward, contentDescription = stringResource(R.string.record_move_down))
            }
        }
        step.assertion?.let { a ->
            val exp = a.params["expectation"]?.toString() ?: a.type
            Text(
                stringResource(R.string.test_case_assertion_summary, exp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
    HorizontalDivider()
}

@Composable
private fun StepEditorDialog(
    title: String,
    initial: TestStep,
    onDismiss: () -> Unit,
    onSave: (TestStep) -> Unit
) {
    val context = LocalContext.current
    val gson = remember { GsonBuilder().setPrettyPrinting().create() }
    var toolName by remember(initial.id) { mutableStateOf(initial.toolName) }
    var argumentsJson by remember(initial.id) { mutableStateOf(gson.toJson(initial.arguments)) }
    var expected by remember(initial.id) { mutableStateOf(initial.expected.orEmpty()) }
    var waitBeforeMs by remember(initial.id) { mutableStateOf(initial.waitBeforeMs.toString()) }
    var maxRetries by remember(initial.id) { mutableStateOf(initial.maxRetries.toString()) }
    var retryDelayMs by remember(initial.id) { mutableStateOf(initial.retryDelayMs.toString()) }
    var continueOnFailure by remember(initial.id) { mutableStateOf(initial.continueOnFailure) }
    var keepRecordedDisplay by remember(initial.id) { mutableStateOf(initial.recordedDisplay != null) }
    var error by remember(initial.id) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = toolName,
                    onValueChange = { toolName = it.take(120) },
                    label = { Text(stringResource(R.string.test_case_tool_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = argumentsJson,
                    onValueChange = {
                        // Existing imported or recorded steps may already exceed the input limit.
                        // Reject growth rather than silently truncating their JSON.
                        argumentsJson = ArgumentTextLimit.update(argumentsJson, it, MAX_ARGUMENT_JSON_CHARS)
                    },
                    label = { Text(stringResource(R.string.test_case_arguments_json)) },
                    minLines = 4,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth()
                )
                initial.recordedDisplay?.let { display ->
                    Text(
                        stringResource(R.string.recorded_display_hint, display.width ?: 0, display.height ?: 0, (display.rotation ?: -1) * 90),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = keepRecordedDisplay, onCheckedChange = { keepRecordedDisplay = it })
                        Text(stringResource(R.string.recorded_display_keep))
                    }
                }
                OutlinedTextField(
                    value = expected,
                    onValueChange = { expected = it.take(500) },
                    label = { Text(stringResource(R.string.test_case_expected_optional)) },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = waitBeforeMs,
                        onValueChange = { waitBeforeMs = it.filter(Char::isDigit).take(8) },
                        label = { Text(stringResource(R.string.test_case_wait_before_ms)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = maxRetries,
                        onValueChange = { maxRetries = it.filter(Char::isDigit).take(3) },
                        label = { Text(stringResource(R.string.test_case_retry_count)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = retryDelayMs,
                    onValueChange = { retryDelayMs = it.filter(Char::isDigit).take(8) },
                    label = { Text(stringResource(R.string.test_case_retry_delay_ms)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = continueOnFailure, onCheckedChange = { continueOnFailure = it })
                    Text(stringResource(R.string.test_case_continue_on_failure))
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsedArguments = runCatching {
                    val root = JsonParser.parseString(argumentsJson)
                    require(root.isJsonObject) {
                        context.getString(R.string.test_case_arguments_must_object)
                    }
                    val type = object : TypeToken<Map<String, Any?>>() {}.type
                    gson.fromJson<Map<String, Any?>>(root, type)
                }.getOrElse {
                    error = context.getString(R.string.test_case_arguments_invalid, it.message.orEmpty())
                    return@TextButton
                }
                val wait = waitBeforeMs.toLongOrNull()
                val retries = maxRetries.toIntOrNull()
                val retryDelay = retryDelayMs.toLongOrNull()
                if (toolName.isBlank() || wait == null || retries == null || retryDelay == null) {
                    error = context.getString(R.string.test_case_editor_invalid)
                    return@TextButton
                }
                onSave(
                    initial.copy(
                        toolName = toolName.trim(),
                        arguments = parsedArguments,
                        expected = expected.trim().ifBlank { null },
                        waitBeforeMs = wait.coerceIn(0L, 60_000L),
                        continueOnFailure = continueOnFailure,
                        maxRetries = retries.coerceIn(0, 20),
                        retryDelayMs = retryDelay.coerceIn(0L, 60_000L),
                        recordedDisplay = initial.recordedDisplay.takeIf { keepRecordedDisplay && toolName.trim() == initial.toolName }
                    )
                )
            }) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun prettyArguments(arguments: Map<String, Any?>): String = if (arguments.isEmpty()) {
    stringResource(R.string.test_case_no_arguments)
} else {
    arguments.entries.take(10).joinToString(postfix = if (arguments.size > 10) ", …" else "") { (key, value) ->
        if (key == "template_base64") {
            "$key=<image ${(value as? String)?.length ?: 0} chars>"
        } else {
            val text = value.toString()
            val preview = if (text.length > 256) text.take(256) + "…" else text
            "${key.take(128)}=$preview"
        }
    }
}

private fun readLimitedUtf8(input: InputStream, tooLargeMessage: String): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        require(total <= MAX_IMPORT_BYTES) { tooLargeMessage }
        output.write(buffer, 0, count)
    }
    return output.toString(Charsets.UTF_8.name())
}

private const val MAX_IMPORT_BYTES = 5 * 1024 * 1024
private const val MAX_ARGUMENT_JSON_CHARS = 100_000

@Composable
private fun sourceLabel(s: String): String = when (s) {
    "recorded" -> stringResource(R.string.test_case_source_recorded)
    "manual" -> stringResource(R.string.test_case_source_manual)
    "imported" -> stringResource(R.string.test_case_source_imported)
    "generated" -> stringResource(R.string.test_case_source_generated)
    else -> s
}
