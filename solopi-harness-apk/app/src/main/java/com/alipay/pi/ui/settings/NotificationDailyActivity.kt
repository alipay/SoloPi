package com.alipay.pi.ui.settings

import android.Manifest
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import com.alipay.pi.ui.navigation.SoloPiTheme
import com.alipay.pi.ui.navigation.WorkspaceTopBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.alipay.pi.R
import com.alipay.pi.notificationdaily.DailyNotificationRepository
import com.alipay.pi.notificationdaily.DailyNotificationSettings
import com.alipay.pi.notificationdaily.DailyNotificationSettingsRepository
import com.alipay.pi.notificationdaily.DailyReportEntity
import com.alipay.pi.notificationdaily.DailySummaryScheduler
import com.alipay.pi.service.notification.NotificationListenerService
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

@AndroidEntryPoint
class NotificationDailyActivity : AppCompatActivity() {
    companion object { const val EXTRA_DATE = "date" }

    private val viewModel: NotificationDailyViewModel by viewModels()
    private val requestedDate = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedDate.value = intent.getStringExtra(EXTRA_DATE)
        setContent {
            SoloPiTheme {
                val date by requestedDate.collectAsStateWithLifecycle()
                NotificationDailyScreen(viewModel, date, onBack = ::finish)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedDate.value = intent.getStringExtra(EXTRA_DATE)
    }
}

internal data class NotificationDailyApp(val packageName: String, val name: String)

@HiltViewModel
class NotificationDailyViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: DailyNotificationRepository,
    private val settingsRepository: DailyNotificationSettingsRepository,
    private val scheduler: DailySummaryScheduler,
) : ViewModel() {
    val reports = repository.reports.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val settings = settingsRepository.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DailyNotificationSettings())
    private val _apps = MutableStateFlow<List<NotificationDailyApp>>(emptyList())
    internal val apps = _apps.asStateFlow()
    private val settingsMutex = Mutex()
    var failed by mutableStateOf(false)
        private set

    init {
        viewModelScope.launch {
            val installed = withContext(Dispatchers.IO) {
                val pm = context.packageManager
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0).mapNotNull { info ->
                    if (info.packageName == context.packageName) null else NotificationDailyApp(
                        info.packageName, runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName)
                    )
                }
            }
            repository.apps.collect { observed ->
                _apps.value = (installed + observed.map { NotificationDailyApp(it.packageName, it.appName) })
                    .distinctBy { it.packageName }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            }
        }
    }

    fun update(transform: (DailyNotificationSettings) -> DailyNotificationSettings) = action {
        settingsMutex.withLock {
            settingsRepository.update(transform(settingsRepository.settings.first()))
            scheduler.reschedule()
        }
    }

    fun generateNow() = action { scheduler.requestNow() }
    fun retry(date: String) = action { scheduler.retry(date) }
    fun delete(date: String) = action { repository.deleteReport(date, settingsRepository.settings.first().excludedPackages) }
    fun clear() = action { repository.clearAll() }
    fun clearError() { failed = false }

    private fun action(block: suspend () -> Unit) {
        viewModelScope.launch {
            failed = false
            try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NotificationDailyScreen(viewModel: NotificationDailyViewModel, requestedDate: String?, onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reports by viewModel.reports.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val apps by viewModel.apps.collectAsStateWithLifecycle()
    val connected by NotificationListenerService.connectionState.collectAsStateWithLifecycle()
    var hasAccess by remember { mutableStateOf(NotificationListenerService.isNotificationListenerEnabled(context)) }
    var canNotify by remember { mutableStateOf(hasPostNotificationPermission(context)) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { canNotify = it }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAccess = NotificationListenerService.isNotificationListenerEnabled(context)
                canNotify = hasPostNotificationPermission(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var selectedDate by rememberSaveable { mutableStateOf<String?>(requestedDate) }
    LaunchedEffect(requestedDate) { if (requestedDate != null) selectedDate = requestedDate }
    var showApps by remember { mutableStateOf(false) }
    var clearConfirmation by remember { mutableStateOf(false) }
    var deleteDate by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = selectedDate != null) { selectedDate = null }

    Scaffold(topBar = {
        WorkspaceTopBar(title = selectedDate ?: stringResource(R.string.daily_notification_title),
            onBack = { if (selectedDate != null) selectedDate = null else onBack() },
            backLabel = R.string.daily_notification_back,
            actions = {
                selectedDate?.let { date ->
                    IconButton(onClick = { viewModel.retry(date) }) { Icon(Icons.Filled.Refresh, stringResource(R.string.daily_notification_retry)) }
                    IconButton(onClick = { deleteDate = date }) { Icon(Icons.Filled.Delete, stringResource(R.string.daily_notification_delete)) }
                }
            })
    }) { padding ->
        if (selectedDate != null) {
            val report = reports.firstOrNull { it.date == selectedDate }
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp)) {
                if (report == null) item { Text(stringResource(R.string.daily_notification_report_missing)) }
                else {
                    item { ReportMetadata(report) }
                    item { Spacer(Modifier.height(16.dp)); Text(report.content, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.daily_notification_enabled), modifier = Modifier.weight(1f))
                        Switch(checked = settings.enabled, onCheckedChange = { value -> viewModel.update { it.copy(enabled = value) } })
                    }
                    ListItem(headlineContent = { Text(stringResource(R.string.daily_notification_time)) },
                        supportingContent = { Text(String.format(Locale.ROOT, "%02d:%02d", settings.hour, settings.minute)) },
                        modifier = Modifier.clickable {
                            TimePickerDialog(context, { _, hour, minute -> viewModel.update { it.copy(hour = hour, minute = minute) } },
                                settings.hour, settings.minute, true).show()
                        })
                    ListItem(headlineContent = { Text(stringResource(R.string.daily_notification_apps)) },
                        supportingContent = { Text(stringResource(R.string.daily_notification_apps_count, settings.excludedPackages.size)) },
                        modifier = Modifier.clickable { showApps = true })
                    Text(stringResource(R.string.daily_notification_privacy), modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(if (!hasAccess) R.string.daily_notification_permission_missing else if (connected) R.string.daily_notification_permission_connected else R.string.daily_notification_permission_disconnected),
                            modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        if (!hasAccess) TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) {
                            Text(stringResource(R.string.daily_notification_permission_action))
                        }
                    }
                    if (!canNotify && Build.VERSION.SDK_INT >= 33) TextButton(onClick = { permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }, modifier = Modifier.padding(horizontal = 16.dp)) {
                        Text(stringResource(R.string.daily_notification_post_permission))
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = viewModel::generateNow) { Text(stringResource(R.string.daily_notification_generate)) }
                        TextButton(onClick = { clearConfirmation = true }) { Text(stringResource(R.string.daily_notification_clear)) }
                    }
                    HorizontalDivider()
                    Text(stringResource(R.string.daily_notification_reports), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(16.dp))
                }
                if (reports.isEmpty()) item { Text(stringResource(R.string.daily_notification_empty), modifier = Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(reports, key = { it.date }) { report ->
                    ListItem(headlineContent = { Text(report.date) }, supportingContent = {
                        Text("${reportStatus(report.status)} · ${stringResource(R.string.daily_notification_count, report.notificationCount)}")
                    }, modifier = Modifier.clickable { selectedDate = report.date })
                    HorizontalDivider()
                }
            }
        }
    }

    if (showApps) NotificationDailyAppPicker(apps, settings.excludedPackages,
        onToggle = { pkg, included -> viewModel.update { it.copy(excludedPackages = if (included) it.excludedPackages - pkg else it.excludedPackages + pkg) } },
        onDismiss = { showApps = false })
    if (clearConfirmation) AlertDialog(onDismissRequest = { clearConfirmation = false },
        title = { Text(stringResource(R.string.daily_notification_clear_title)) },
        text = { Text(stringResource(R.string.daily_notification_clear_body)) },
        confirmButton = { TextButton(onClick = { viewModel.clear(); clearConfirmation = false }) { Text(stringResource(R.string.daily_notification_delete)) } },
        dismissButton = { TextButton(onClick = { clearConfirmation = false }) { Text(stringResource(R.string.daily_notification_cancel)) } })
    deleteDate?.let { date -> AlertDialog(onDismissRequest = { deleteDate = null },
        title = { Text(stringResource(R.string.daily_notification_delete_title)) },
        confirmButton = { TextButton(onClick = { viewModel.delete(date); deleteDate = null; selectedDate = null }) { Text(stringResource(R.string.daily_notification_delete)) } },
        dismissButton = { TextButton(onClick = { deleteDate = null }) { Text(stringResource(R.string.daily_notification_cancel)) } }) }
    if (viewModel.failed) AlertDialog(onDismissRequest = viewModel::clearError,
        text = { Text(stringResource(R.string.daily_notification_error)) },
        confirmButton = { TextButton(onClick = viewModel::clearError) { Text(stringResource(android.R.string.ok)) } })
}

@Composable
private fun ReportMetadata(report: DailyReportEntity) {
    Text(reportStatus(report.status), style = MaterialTheme.typography.titleSmall)
    if (report.status == "failed") Text(stringResource(when (report.error) {
        "MODEL_UNAVAILABLE" -> R.string.daily_notification_model_unavailable
        "TOO_MANY_NOTIFICATIONS" -> R.string.daily_notification_too_many
        else -> R.string.daily_notification_summary_failed
    }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    Text(stringResource(R.string.daily_notification_count, report.notificationCount), style = MaterialTheme.typography.bodySmall)
    if (report.coverageEnd > 0) Text(stringResource(R.string.daily_notification_coverage, formatDailyTime(report.coverageEnd)), style = MaterialTheme.typography.bodySmall)
    if (report.generatedAt > 0) Text(stringResource(R.string.daily_notification_generated, formatDailyTime(report.generatedAt)), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun reportStatus(status: String): String = stringResource(when (status) {
    "running" -> R.string.daily_notification_running
    "failed" -> R.string.daily_notification_failed
    else -> R.string.daily_notification_completed
})

private fun formatDailyTime(timestamp: Long): String = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

private fun hasPostNotificationPermission(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

@Composable
private fun NotificationDailyAppPicker(apps: List<NotificationDailyApp>, excluded: Set<String>,
                                       onToggle: (String, Boolean) -> Unit, onDismiss: () -> Unit) {
    var search by remember { mutableStateOf("") }
    val visible = remember(apps, search) { apps.filter { it.name.contains(search, true) || it.packageName.contains(search, true) } }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.daily_notification_apps)) },
        text = {
            Column {
                OutlinedTextField(value = search, onValueChange = { search = it }, singleLine = true,
                    label = { Text(stringResource(R.string.daily_notification_apps_search)) })
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(visible, key = { it.packageName }) { app ->
                        val checked = app.packageName !in excluded
                        Row(Modifier.fillMaxWidth().clickable { onToggle(app.packageName, !checked) }.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = checked, onCheckedChange = { onToggle(app.packageName, it) })
                            Column(Modifier.weight(1f)) {
                                Text(app.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(app.packageName, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) } })
}
