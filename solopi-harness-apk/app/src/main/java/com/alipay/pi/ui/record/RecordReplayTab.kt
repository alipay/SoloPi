package com.alipay.pi.ui.record

import android.widget.Toast
import android.widget.ImageView
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.R
import com.alipay.pi.testing.DirectRecordingState
import com.alipay.pi.testing.DirectRecordingNotification
import com.alipay.pi.testing.ReplayNotification
import com.alipay.pi.testing.RecordingTarget
import com.alipay.pi.testing.LiveControlPhase
import com.alipay.pi.ui.live.LocalAdbSetup
import com.alipay.pi.ui.live.LiveControlViewModel
import com.alipay.pi.ui.resolve
import com.alipay.pi.ui.test.ReportListScreen
import com.alipay.pi.ui.test.TestScreen
import com.alipay.pi.ui.test.TestViewModel

/**
 * Record & Replay tab — combines TestCaseList and TestReportList
 * as internal sub-tabs ("用例" / "报告").
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordReplayTab(
    onSwitchToChat: () -> Unit = {},
    contentPadding: PaddingValues = PaddingValues(0.dp),
    onOpenDrawer: (() -> Unit)? = null
) {
    var selectedTabIndex by rememberSaveable { mutableIntStateOf(0) }
    val tabTitles = listOf(stringResource(R.string.record_cases), stringResource(R.string.record_reports))
    val viewModel: TestViewModel = hiltViewModel()
    val recordingState by viewModel.directRecordingState.collectAsStateWithLifecycle()
    val floatingControls by viewModel.automationFloatingControls.collectAsStateWithLifecycle()
    val runningCaseId by viewModel.runningCaseId.collectAsStateWithLifecycle()
    val runningRunId by viewModel.runningRunId.collectAsStateWithLifecycle()
    val targets by viewModel.recordingTargets.collectAsStateWithLifecycle()
    val targetsLoading by viewModel.recordingTargetsLoading.collectAsStateWithLifecycle()
    val targetsLoadFailed by viewModel.recordingTargetsLoadFailed.collectAsStateWithLifecycle()
    val startingRecording by viewModel.startingRecording.collectAsStateWithLifecycle()
    val toast by viewModel.toast.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var recordingNotificationAvailable by remember(context) { mutableStateOf(DirectRecordingNotification.isAvailable(context)) }
    var replayNotificationAvailable by remember(context) { mutableStateOf(ReplayNotification.isAvailable(context)) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                recordingNotificationAvailable = DirectRecordingNotification.isAvailable(context)
                replayNotificationAvailable = ReplayNotification.isAvailable(context)
                if (replayNotificationAvailable) viewModel.refreshReplayNotification()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(recordingNotificationAvailable, recordingState.recordingId, recordingState.isRecording) {
        if (recordingState.isRecording && recordingNotificationAvailable) {
            DirectRecordingNotification.update(context, recordingState.recordingId)
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val compactWindow = LocalConfiguration.current.screenHeightDp < 600
    var showDraft by rememberSaveable { mutableStateOf(false) }
    var showLocalAdb by rememberSaveable { mutableStateOf(false) }
    var compactFormExpanded by rememberSaveable { mutableStateOf(false) }
    val formStateHolder = rememberSaveableStateHolder()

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

    LaunchedEffect(Unit) { viewModel.loadRecordingTargets() }

    LaunchedEffect(recordingState.isRecording, recordingState.hasDraft) {
        if (!recordingState.isRecording && recordingState.hasDraft) showDraft = true
        if (recordingState.isRecording) compactFormExpanded = true
    }

    LaunchedEffect(toast) {
        toast?.let {
            Toast.makeText(context, it.resolve(context), Toast.LENGTH_LONG).show()
            viewModel.consumeToast()
        }
    }

    Scaffold(
        modifier = Modifier.padding(bottom = contentPadding.calculateBottomPadding()).imePadding(),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    onOpenDrawer?.let { open ->
                        IconButton(onClick = open) {
                            Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.nav_open_drawer))
                        }
                    }
                },
                title = {
                    Text(stringResource(R.string.record_title))
                },
                actions = {
                    if (runningCaseId != null || runningRunId != null) {
                        IconButton(onClick = viewModel::cancelReplay) {
                            Icon(Icons.Filled.StopCircle, contentDescription = stringResource(R.string.test_case_cancel_run))
                        }
                    }
                    if (recordingState.hasDraft && !recordingState.isRecording && !showDraft) {
                        IconButton(onClick = { showDraft = true }) {
                            Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.record_edit_draft))
                        }
                    }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            // Window configuration is stable while the keyboard temporarily resizes the content.
            val compact = compactWindow
            val formMaxHeight = maxHeight * if (compact) 0.33f else 0.55f
            if (showDraft && recordingState.hasDraft && !recordingState.isRecording) {
                RecordingDraftEditor(
                    state = recordingState,
                    onMove = viewModel::moveDraftStep,
                    onRemove = viewModel::removeDraftStep,
                    onAddScroll = viewModel::addDraftScroll,
                    onDiscard = {
                        viewModel.discardDirectRecording()
                        showDraft = false
                    },
                    onSave = { name, intent ->
                        viewModel.saveDirectRecording(name, intent)
                    }
                )
            } else {
                Column(Modifier.fillMaxSize()) {
                    if (compact) {
                        TextButton(onClick = { compactFormExpanded = !compactFormExpanded }, modifier = Modifier.fillMaxWidth()) {
                            Text(if (recordingState.isRecording) stringResource(R.string.record_recording_title, recordingState.steps.size)
                                else stringResource(R.string.record_form_title))
                            Icon(if (compactFormExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = stringResource(if (compactFormExpanded) R.string.record_form_collapse else R.string.record_form_expand))
                        }
                    }
                    if (!compact || compactFormExpanded) formStateHolder.SaveableStateProvider("recording-form") {
                        RecordingForm(
                            targets = targets,
                            loading = targetsLoading,
                            loadFailed = targetsLoadFailed,
                            lastPackage = viewModel.lastRecordingTarget,
                            recording = recordingState.isRecording,
                            floatingControls = if (recordingState.isRecording) recordingState.floatingControlsEnabled else floatingControls,
                            stepCount = recordingState.steps.size,
                            hasDraft = recordingState.hasDraft,
                            starting = startingRecording,
                            busy = runningCaseId != null || runningRunId != null,
                            recordingError = recordingState.recordingError,
                            rawSkippedCount = recordingState.rawSkippedCount,
                            unknownScrollCount = recordingState.unknownScrollCount,
                            inputTooLong = recordingState.inputTooLong,
                            notificationAvailable = recordingNotificationAvailable,
                            onNotificationSettings = { context.startActivity(DirectRecordingNotification.settingsIntent(context)) },
                            replayNotificationAvailable = replayNotificationAvailable,
                            onReplayNotificationSettings = { context.startActivity(ReplayNotification.settingsIntent(context)) },
                            onStart = { packageName, name, rawMode, multiMode ->
                                viewModel.startDirectRecording(packageName, name, rawMode, multiMode) { showDraft = false }
                            },
                            onStop = viewModel::stopDirectRecording,
                            onRetry = viewModel::loadRecordingTargets,
                            onConfigureLocalAdb = { showLocalAdb = true },
                            modifier = Modifier.fillMaxWidth().heightIn(max = formMaxHeight)
                        )
                    }
                    PrimaryTabRow(selectedTabIndex = selectedTabIndex) {
                        tabTitles.forEachIndexed { index, title ->
                            Tab(
                                selected = selectedTabIndex == index,
                                onClick = {
                                    focusManager.clearFocus()
                                    keyboard?.hide()
                                    selectedTabIndex = index
                                },
                                text = { Text(title) }
                            )
                        }
                    }
                    Box(Modifier.weight(1f)) {
                        when (selectedTabIndex) {
                            0 -> TestScreen(viewModel = viewModel)
                            1 -> ReportListScreen(viewModel = viewModel)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingForm(
    targets: List<RecordingTarget>,
    loading: Boolean,
    loadFailed: Boolean,
    starting: Boolean,
    lastPackage: String?,
    recording: Boolean,
    floatingControls: Boolean,
    stepCount: Int,
    hasDraft: Boolean,
    busy: Boolean,
    recordingError: Boolean,
    rawSkippedCount: Int,
    unknownScrollCount: Int,
    inputTooLong: Boolean,
    notificationAvailable: Boolean,
    onNotificationSettings: () -> Unit,
    replayNotificationAvailable: Boolean,
    onReplayNotificationSettings: () -> Unit,
    onStart: (String, String, Boolean, Boolean) -> Unit,
    onStop: () -> Unit,
    onRetry: () -> Unit,
    onConfigureLocalAdb: () -> Unit,
    modifier: Modifier = Modifier
) {
    var query by rememberSaveable { mutableStateOf("") }
    var selectedPackage by rememberSaveable { mutableStateOf(lastPackage) }
    var name by rememberSaveable { mutableStateOf("") }
    var showTargetPicker by rememberSaveable { mutableStateOf(false) }
    var showModeDetails by rememberSaveable { mutableStateOf(false) }
    var rawTouchMode by rememberSaveable { mutableStateOf(false) }
    var rawMultiTouchMode by rememberSaveable { mutableStateOf(false) }
    val modeLabel = stringResource(if (floatingControls) R.string.record_mode_floating else R.string.record_mode_direct)
    val canEdit = !recording && !starting
    val filtered = remember(targets, query) {
        targets.filter { it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true) }
    }
    val selected = targets.firstOrNull { it.packageName == selectedPackage }
    if (showTargetPicker && canEdit) AlertDialog(
        onDismissRequest = { showTargetPicker = false },
        title = { Text(stringResource(R.string.record_target_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = query, onValueChange = { query = it },
                    label = { Text(stringResource(R.string.record_target_search)) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                when {
                    loading -> Text(stringResource(R.string.record_target_loading))
                    loadFailed -> {
                        Text(stringResource(R.string.record_target_load_failed))
                        TextButton(onClick = onRetry) { Text(stringResource(R.string.record_target_retry)) }
                    }
                    filtered.isEmpty() -> Text(stringResource(R.string.record_target_empty))
                    else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                        items(filtered, key = { it.packageName }) { target ->
                            Row(Modifier.fillMaxWidth().clickable {
                                selectedPackage = target.packageName
                                showTargetPicker = false
                            }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                AndroidView(factory = { ImageView(it) }, update = { it.setImageDrawable(target.icon) },
                                    modifier = Modifier.size(36.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(target.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(target.packageName, style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showTargetPicker = false }) { Text(stringResource(R.string.common_cancel)) } }
    )
    if (showModeDetails) {
        AlertDialog(
            onDismissRequest = { showModeDetails = false },
            title = { Text(modeLabel) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(stringResource(if (floatingControls) R.string.record_mode_floating_hint else R.string.record_mode_direct_hint))
                    if (!floatingControls) {
                        val rawModeLabel = stringResource(R.string.record_raw_mode)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(rawModeLabel, modifier = Modifier.weight(1f))
                            Switch(
                                checked = rawTouchMode,
                                onCheckedChange = { rawTouchMode = it },
                                enabled = canEdit,
                                modifier = Modifier.semantics { contentDescription = rawModeLabel }
                            )
                        }
                        Text(
                            stringResource(if (rawTouchMode) R.string.record_raw_warning else R.string.record_touch_unavailable),
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (rawTouchMode && canEdit) {
                            val multiLabel = stringResource(R.string.record_multi_mode)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(multiLabel, modifier = Modifier.weight(1f))
                                Switch(
                                    checked = rawMultiTouchMode,
                                    onCheckedChange = { rawMultiTouchMode = it },
                                    modifier = Modifier.semantics { contentDescription = multiLabel }
                                )
                            }
                            if (rawMultiTouchMode) {
                                Text(stringResource(R.string.record_multi_warning), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (canEdit) {
                        TextButton(onClick = {
                            showModeDetails = false
                            onConfigureLocalAdb()
                        }) { Text(stringResource(R.string.record_setup_local_adb)) }
                    }
                    if (!notificationAvailable) {
                        Text(stringResource(R.string.record_notification_unavailable), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = onNotificationSettings) { Text(stringResource(R.string.record_notification_settings)) }
                    }
                    if (!replayNotificationAvailable && androidx.core.app.NotificationManagerCompat.from(LocalContext.current).areNotificationsEnabled()) {
                        Text(stringResource(R.string.replay_notification_unavailable), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = onReplayNotificationSettings) { Text(stringResource(R.string.record_notification_settings)) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModeDetails = false }) { Text(stringResource(R.string.test_report_close)) }
            }
        )
    }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val buttonMaxWidth = maxWidth * 0.55f
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (recording) {
                    Text(
                        stringResource(R.string.record_recording_title, stepCount),
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(120) },
                        label = { Text(stringResource(R.string.record_case_name), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        enabled = canEdit,
                        modifier = Modifier.weight(1f)
                    )
                }
                Button(
                    onClick = {
                        if (recording) onStop()
                        else if (selected != null) {
                            val rawMode = !floatingControls && rawTouchMode
                            onStart(selected.packageName, name, rawMode, rawMode && rawMultiTouchMode)
                        }
                    },
                    enabled = !starting && (recording || (!loading && !loadFailed && !hasDraft && !busy &&
                        selected != null && name.isNotBlank())),
                    modifier = Modifier
                        .padding(top = if (recording) 0.dp else 8.dp)
                        .widthIn(max = buttonMaxWidth),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(stringResource(if (recording) R.string.record_stop else R.string.record_start))
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = canEdit, role = Role.Button) {
                query = ""
                showTargetPicker = true
            },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.target_app_label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                selected?.label ?: stringResource(R.string.perf_choose_target),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = if (canEdit) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) { showModeDetails = true },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                modeLabel,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(Icons.Filled.ExpandMore, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (recordingError) Text(stringResource(R.string.record_raw_stopped_error), color = MaterialTheme.colorScheme.error)
        if (rawSkippedCount > 0) Text(stringResource(R.string.record_raw_skipped, rawSkippedCount), color = MaterialTheme.colorScheme.error)
        if (unknownScrollCount > 0) Text(stringResource(R.string.record_unknown_scroll_skipped, unknownScrollCount), color = MaterialTheme.colorScheme.error)
        if (inputTooLong) Text(stringResource(R.string.record_input_too_long), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
internal fun RecordingDraftEditor(
    state: DirectRecordingState,
    onMove: (String, Int) -> Unit,
    onRemove: (String) -> Unit,
    onAddScroll: (String) -> Unit,
    onDiscard: () -> Unit,
    onSave: (String, String) -> Unit
) {
    val context = LocalContext.current
    var name by remember(state.startedAtMs) { mutableStateOf(state.suggestedName ?: context.getString(R.string.record_default_case_name)) }
    var intent by remember(state.startedAtMs) { mutableStateOf(state.suggestedIntent.orEmpty()) }
    var addScrollMenu by remember { mutableStateOf(false) }
    var confirmIncomplete by remember(state.startedAtMs) { mutableStateOf(false) }

    if (confirmIncomplete) AlertDialog(
        onDismissRequest = { confirmIncomplete = false },
        title = { Text(stringResource(R.string.record_incomplete_title)) },
        text = { Text(stringResource(R.string.record_incomplete_message)) },
        confirmButton = { TextButton(onClick = { confirmIncomplete = false; onSave(name, intent) }) {
            Text(stringResource(R.string.record_incomplete_save))
        } },
        dismissButton = { TextButton(onClick = { confirmIncomplete = false }) { Text(stringResource(R.string.common_cancel)) } }
    )

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(12.dp))
        if (state.recordingError) {
            Text(stringResource(R.string.record_raw_stopped_error), color = MaterialTheme.colorScheme.error)
        }
        if (state.rawSkippedCount > 0) {
            Text(stringResource(R.string.record_raw_skipped, state.rawSkippedCount), color = MaterialTheme.colorScheme.error)
        }
        if (state.unknownScrollCount > 0) {
            Text(stringResource(R.string.record_unknown_scroll_skipped, state.unknownScrollCount), color = MaterialTheme.colorScheme.error)
        }
        if (state.inputTooLong) Text(stringResource(R.string.record_input_too_long), color = MaterialTheme.colorScheme.error)
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(120) },
            label = { Text(stringResource(R.string.record_case_name)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = intent,
            onValueChange = { intent = it.take(500) },
            label = { Text(stringResource(R.string.record_test_intent)) },
            minLines = 2,
            maxLines = 3,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = buildString {
                append(context.getString(R.string.record_step_count, state.steps.size))
                state.targetPackage?.let { append(" · $it") }
                if (state.limitReached) append(" · ${context.getString(R.string.record_limit_reached)}")
            },
            style = MaterialTheme.typography.labelLarge,
            color = if (state.limitReached) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(4.dp))

        Box {
            IconButton(onClick = { addScrollMenu = true }) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.record_add_scroll))
            }
            DropdownMenu(expanded = addScrollMenu, onDismissRequest = { addScrollMenu = false }) {
                listOf(
                    Triple("up", R.string.record_scroll_up, Icons.Filled.ArrowUpward),
                    Triple("down", R.string.record_scroll_down, Icons.Filled.ArrowDownward),
                    Triple("left", R.string.record_scroll_left, Icons.Filled.ArrowBack),
                    Triple("right", R.string.record_scroll_right, Icons.Filled.ArrowForward)
                ).forEach { (direction, label, icon) ->
                    DropdownMenuItem(text = { Text(stringResource(label)) }, leadingIcon = { Icon(icon, contentDescription = null) },
                        onClick = { addScrollMenu = false; onAddScroll(direction) })
                }
            }
        }

        LazyColumn(modifier = Modifier.weight(1f)) {
            itemsIndexed(state.steps, key = { _, step -> step.id }) { index, step ->
                DraftStepRow(
                    index = index,
                    total = state.steps.size,
                    step = step,
                    onMove = onMove,
                    onRemove = onRemove
                )
                HorizontalDivider()
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = onDiscard, modifier = Modifier.weight(1f)) {
                Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(6.dp))
                Text(stringResource(R.string.record_discard))
            }
            Button(
                onClick = { if (state.inputTooLong) confirmIncomplete = true else onSave(name, intent) },
                enabled = name.isNotBlank() && state.steps.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Filled.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(6.dp))
                Text(stringResource(R.string.common_save))
            }
        }
    }
}

@Composable
private fun DraftStepRow(
    index: Int,
    total: Int,
    step: TestStep,
    onMove: (String, Int) -> Unit,
    onRemove: (String) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("${index + 1}. ${step.toolName}", style = MaterialTheme.typography.bodyMedium)
            Text(
                draftArgumentSummary(step.arguments),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = { onMove(step.id, -1) }, enabled = index > 0) {
            Icon(Icons.Filled.ArrowUpward, contentDescription = stringResource(R.string.record_move_up))
        }
        IconButton(onClick = { onMove(step.id, 1) }, enabled = index < total - 1) {
            Icon(Icons.Filled.ArrowDownward, contentDescription = stringResource(R.string.record_move_down))
        }
        IconButton(onClick = { onRemove(step.id) }) {
            Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.record_delete_step), tint = MaterialTheme.colorScheme.error)
        }
    }
}

/** Bounds only the visible summary; the step retains its complete arguments. */
internal fun draftArgumentSummary(arguments: Map<String, Any?>): String =
    arguments.entries.take(10).joinToString(postfix = if (arguments.size > 10) ", …" else "") { (key, value) ->
        if (key == "template_base64") "$key=<image ${(value as? String)?.length ?: 0} chars>"
        else {
            val text = value.toString()
            val preview = if (text.length > 256) text.take(256) + "…" else text
            "${key.take(128)}=$preview"
        }
    }
