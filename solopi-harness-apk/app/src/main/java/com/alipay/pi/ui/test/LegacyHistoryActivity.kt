package com.alipay.pi.ui.test

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alipay.pi.R
import com.alipay.pi.testing.LegacyHistoryStore
import com.alipay.pi.testing.LegacyHistoryFormat
import com.alipay.pi.testing.HistoryWorkflowCoordinator
import com.alipay.pi.testing.LegacyPerformanceChart
import com.alipay.pi.ui.test.chart.PerformanceLineChart
import com.google.gson.JsonObject
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.UUID

@AndroidEntryPoint
class LegacyHistoryActivity : AppCompatActivity() {
    private val viewModel: LegacyHistoryViewModel by viewModels()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val kind = if (intent.getStringExtra(EXTRA_KIND) == "performance") "performance" else "replay"
        viewModel.start(kind)
        setContent { MaterialTheme { LegacyHistoryScreen(viewModel, ::finish) } }
    }
    companion object {
        private const val EXTRA_KIND = "kind"
        fun intent(context: Context, kind: String) = Intent(context, LegacyHistoryActivity::class.java).putExtra(EXTRA_KIND, kind)
    }
}

@HiltViewModel
internal class LegacyHistoryViewModel @Inject constructor(@ApplicationContext context: Context, private val history: HistoryWorkflowCoordinator) : ViewModel() {
    data class State(val loading: Boolean = true, val configured: Boolean = false,
        val records: List<LegacyHistoryStore.Record> = emptyList(), val detail: JsonObject? = null,
        val error: Boolean = false, val openingDetail: Boolean = false, val screenshotOffset: Int = 0,
        val deleting: Boolean = false, val deleteError: String? = null, val deletedFiles: Int = 0,
        val chartFile: String? = null, val chartLoading: Boolean = false, val chartError: Boolean = false,
        val chart: LegacyPerformanceChart? = null, val performanceFiles: List<String> = emptyList())
    private val store = LegacyHistoryStore(context)
    private val mutable = MutableStateFlow(State())
    val state = mutable.asStateFlow()
    private var kind = "replay"
    private var request: Job? = null
    private var selected: LegacyHistoryStore.Record? = null
    private var started = false
    fun start(kind: String) {
        if (!started) { started = true; load(kind) }
    }
    fun load(kind: String = this.kind) {
        request?.cancel()
        selected = null
        this.kind = kind
        mutable.value = State()
        request = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                store.configured() to store.records(kind).sortedByDescending { recordTime(it) ?: 0L }
            } }
            mutable.value = result.fold({ State(loading = false, configured = it.first, records = it.second) },
                { State(loading = false, configured = store.configured(), error = true) })
        }
    }
    fun open(record: LegacyHistoryStore.Record) {
        request?.cancel()
        selected = record
        mutable.value = mutable.value.copy(loading = true, error = false, openingDetail = true, screenshotOffset = 0,
            chartFile = null, chartLoading = false, chartError = false, chart = null,
            performanceFiles = if (record.kind == "performance") record.files.map { it.name }.sorted() else emptyList())
        request = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { store.detail(record) } }
            mutable.value = result.fold({ mutable.value.copy(loading = false, detail = it) },
                { mutable.value.copy(loading = false, error = true) })
        }
    }
    fun backToList() {
        request?.cancel()
        selected = null
        mutable.value = mutable.value.copy(loading = false, detail = null, error = false, openingDetail = false,
            chartFile = null, chartLoading = false, chartError = false, chart = null, performanceFiles = emptyList())
    }
    fun openChart(fileName: String) {
        val record = selected ?: return
        request?.cancel()
        mutable.value = mutable.value.copy(chartFile = fileName, chartLoading = true, chartError = false, chart = null)
        request = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val job = coroutineContext[kotlinx.coroutines.Job]
                runCatching { store.performanceChart(record, fileName) { job?.ensureActive() } }
            }
            mutable.value = result.fold({ mutable.value.copy(chartLoading = false, chart = it) },
                { mutable.value.copy(chartLoading = false, chartError = true) })
        }
    }
    fun retry() {
        val record = selected
        if (record == null) load() else open(record)
    }
    fun clearDeleteError() { load() }
    fun delete(record: LegacyHistoryStore.Record) {
        if (mutable.value.deleting) return
        mutable.value = mutable.value.copy(deleting = true, deleteError = null)
        viewModelScope.launch {
            val action = if (record.kind == "replay") "deleteReplay" else "deletePerformance"
            val result = history.execute(mapOf("action" to action, "id" to record.id, "confirmId" to record.id,
                "requestId" to UUID.randomUUID().toString()), true)
            if (result.success) load() else mutable.value = mutable.value.copy(deleting = false,
                deleteError = result.errorCode ?: "delete_failed", deletedFiles = result.data.get("deletedFiles")?.asInt ?: 0)
        }
    }
    suspend fun screenshot(index: Int): android.graphics.Bitmap? {
        val record = selected ?: return null
        var result: android.graphics.Bitmap? = null
        try {
            withContext(Dispatchers.IO) { result = store.screenshot(record, index) }
            return result
        } catch (error: kotlinx.coroutines.CancellationException) {
            result?.recycle()
            throw error
        }
    }
    fun screenshotPage(offset: Int) {
        val record = selected ?: return
        val detail = mutable.value.detail ?: return
        request?.cancel()
        mutable.value = mutable.value.copy(loading = true)
        request = viewModelScope.launch {
            val page = withContext(Dispatchers.IO) { runCatching { store.screenshotPage(record, offset) } }
            mutable.value = page.fold({ images ->
                val updated = detail.deepCopy().apply { add("screenshots", images) }
                mutable.value.copy(loading = false, detail = updated, screenshotOffset = offset)
            }, { mutable.value.copy(loading = false, error = true) })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LegacyHistoryScreen(viewModel: LegacyHistoryViewModel, close: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var metricFilter by remember(state.openingDetail) { mutableStateOf("") }
    var deleteCandidate by remember { mutableStateOf<LegacyHistoryStore.Record?>(null) }
    deleteCandidate?.let { record ->
        val name = record.info?.get("caseName")?.takeIf { it.isJsonPrimitive }?.asString ?: record.folder.name
        AlertDialog(onDismissRequest = { deleteCandidate = null },
            title = { Text(stringResource(R.string.legacy_history_delete_title)) },
            text = { Text(stringResource(R.string.legacy_history_delete_confirm, name)) },
            confirmButton = { TextButton(onClick = { deleteCandidate = null; viewModel.delete(record) }) { Text(stringResource(R.string.common_delete)) } },
            dismissButton = { TextButton(onClick = { deleteCandidate = null }) { Text(stringResource(R.string.common_cancel)) } })
    }
    state.deleteError?.let { code ->
        val message = when (code) {
            "legacy_write_permission_unavailable" -> stringResource(R.string.legacy_history_delete_permission)
            "performance_active", "replay_active" -> stringResource(R.string.legacy_history_delete_active)
            else -> stringResource(R.string.legacy_history_delete_failed, state.deletedFiles)
        }
        AlertDialog(onDismissRequest = viewModel::clearDeleteError, title = { Text(stringResource(R.string.legacy_history_delete_title)) },
            text = { Text(message) }, confirmButton = { TextButton(onClick = viewModel::clearDeleteError) { Text(stringResource(R.string.common_confirm)) } })
    }
    androidx.activity.compose.BackHandler(enabled = state.openingDetail) { viewModel.backToList() }
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.legacy_history_title)) },
        navigationIcon = { IconButton(onClick = { if (state.openingDetail) viewModel.backToList() else close() }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
        } }) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp)) {
            if (state.loading || state.deleting) item { CircularProgressIndicator() }
            else if (state.error) item {
                Text(stringResource(R.string.legacy_history_unavailable), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { viewModel.retry() }) { Text(stringResource(R.string.legacy_history_retry)) }
            }
            else if (!state.configured) item { Text(stringResource(R.string.legacy_history_not_selected)) }
            else if (state.detail != null) {
                val detail = state.detail!!
                val title = detail.get("caseName")?.takeIf { it.isJsonPrimitive }?.asString
                if (title != null) item { Text(title, style = MaterialTheme.typography.titleMedium) }
                detail.get("status")?.takeIf { it.isJsonPrimitive }?.let { status ->
                    item { Text(status.asString, style = MaterialTheme.typography.bodySmall) }
                }
                listOf("startTime" to R.string.legacy_history_started, "endTime" to R.string.legacy_history_ended).forEach { (key, label) ->
                    val timestamp = detail.get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() }
                    if (timestamp != null && timestamp > 0) item {
                        Text(stringResource(label, DateFormat.getDateTimeInstance().format(Date(timestamp))), style = MaterialTheme.typography.bodySmall)
                    }
                }
                detail.get("targetAppPkg")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }?.let { target ->
                    item { Text(target, style = MaterialTheme.typography.bodySmall) }
                }
                listOf("device", "steps", "actions", "log").forEach { key ->
                    detail.get(key)?.takeIf { it.isJsonObject }?.asJsonObject?.let { section ->
                        item { LegacyHistoryContent(section) }
                    }
                }
                detail.get("screenshots")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { element ->
                    if (element.isJsonObject) {
                        val screenshot = element.asJsonObject
                        val index = screenshot.get("index").asInt
                        item(key = "legacy-screenshot-$index") { LegacyScreenshot(screenshot, viewModel::screenshot) }
                    }
                }
                val screenshotCount = detail.getAsJsonObject("info")?.get("screenshots")?.takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0
                if (screenshotCount > 8) item {
                    Row {
                        TextButton(onClick = { viewModel.screenshotPage(maxOf(0, state.screenshotOffset - 8)) }, enabled = state.screenshotOffset > 0) { Text("‹") }
                        Text("${state.screenshotOffset + 1}–${minOf(state.screenshotOffset + 8, screenshotCount)} / $screenshotCount")
                        TextButton(onClick = { viewModel.screenshotPage(state.screenshotOffset + 8) }, enabled = state.screenshotOffset + 8 < screenshotCount) { Text("›") }
                    }
                }
                val previews = detail.get("files")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.filter { it.isJsonObject && it.asJsonObject.has("preview") }
                    ?.associate { it.asJsonObject.get("fileName").asString to it.asJsonObject }.orEmpty()
                if (state.performanceFiles.isNotEmpty()) item(key = "legacy-metric-search") {
                    OutlinedTextField(value = metricFilter, onValueChange = { metricFilter = it }, singleLine = true,
                        label = { Text(stringResource(R.string.legacy_history_metric_search)) }, modifier = Modifier.fillMaxWidth())
                }
                val visibleFiles = state.performanceFiles.filter { it.contains(metricFilter.trim(), ignoreCase = true) }
                if (state.performanceFiles.isNotEmpty() && visibleFiles.isEmpty()) item(key = "legacy-metric-empty") {
                    Text(stringResource(R.string.legacy_history_metric_no_match))
                }
                items(visibleFiles, key = { "legacy-file-$it" }) { fileName ->
                    val file = previews[fileName]
                    TextButton(onClick = { viewModel.openChart(fileName) }) { Text(stringResource(R.string.legacy_history_show_chart)) }
                    if (state.chartFile == fileName) {
                        if (state.chartLoading) CircularProgressIndicator()
                        else if (state.chartError) Text(stringResource(R.string.legacy_history_chart_error), color = MaterialTheme.colorScheme.error)
                        else state.chart?.let { chart -> LegacyPerformanceChartView(fileName, requireNotNull(LegacyHistoryFormat.performanceFile(fileName)).startTime, chart) }
                    }
                    if (file != null) LegacyHistoryContent(file)
                    else Text(fileName, style = MaterialTheme.typography.titleSmall)
                }
            } else if (state.records.isEmpty()) item { Text(stringResource(R.string.legacy_history_empty)) }
            else items(state.records, key = { it.id }) { record ->
                val name = record.info?.get("caseName")?.takeIf { it.isJsonPrimitive }?.asString ?: record.folder.name
                Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                    Column(Modifier.fillMaxWidth().clickable { viewModel.open(record) }) {
                    Text(name, style = MaterialTheme.typography.bodyLarge)
                    recordTime(record)?.takeIf { it > 0 }?.let { time ->
                        Text(DateFormat.getDateTimeInstance().format(Date(time)),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    }
                    TextButton(onClick = { deleteCandidate = record }) { Text(stringResource(R.string.common_delete)) }
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun LegacyPerformanceChartView(name: String, recordStart: Long, chart: LegacyPerformanceChart) {
    var selected by remember(name, chart) { mutableStateOf<Int?>(null) }
    val start = chart.points.first().timestamp
    val duration = chart.points.last().timestamp - start
    val positions = chart.points.map { if (duration == 0L) 0f else ((it.timestamp - start).toDouble() / duration).toFloat() }
    val labels = chart.points.map { "%.1fs".format((it.timestamp - recordStart) / 1000.0) }
    if (chart.sampleCount > chart.points.size) {
        Text(stringResource(R.string.legacy_history_chart_sampled, chart.points.size, chart.sampleCount), style = MaterialTheme.typography.bodySmall)
    }
    PerformanceLineChart(chart.points.map { it.value }, labels, name, chart.unit, xPositions = positions, onPointSelected = { selected = it })
    selected?.let { index ->
        val point = chart.points[index]
        Text(stringResource(R.string.legacy_history_chart_point, (point.timestamp - recordStart) / 1000.0, point.value, point.extra),
            style = MaterialTheme.typography.bodySmall)
    }
    Text(stringResource(R.string.legacy_history_chart_summary, chart.integral, chart.average, chart.min, chart.max), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun LegacyScreenshot(item: JsonObject, loadFull: suspend (Int) -> android.graphics.Bitmap?) {
    var expanded by remember { mutableStateOf(false) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    var full by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val encoded = item.get("image")?.takeIf { it.isJsonPrimitive }?.asString
    val bitmap = remember(encoded) {
        encoded?.let { runCatching {
            val bytes = android.util.Base64.decode(it, android.util.Base64.DEFAULT)
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }.getOrNull() }
    }
    LaunchedEffect(expanded) {
        if (expanded) {
            loading = true; failed = false
            full = loadFull(item.get("index").asInt)
            failed = full == null; loading = false
        } else {
            full?.recycle(); full = null
            scale = 1f; offsetX = 0f; offsetY = 0f
        }
    }
    DisposableEffect(Unit) { onDispose { full?.recycle() } }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(item.get("name")?.asString.orEmpty(), style = MaterialTheme.typography.titleSmall)
        if (bitmap != null) Image(bitmap, contentDescription = item.get("name")?.asString, modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).clickable { expanded = true })
        else Text(stringResource(R.string.legacy_history_content_incomplete), color = MaterialTheme.colorScheme.error)
    }
    if (expanded && bitmap != null) Dialog(onDismissRequest = { expanded = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().clickable { expanded = false }, contentAlignment = Alignment.Center) {
            if (loading) CircularProgressIndicator()
            else if (failed || full == null) Text(stringResource(R.string.legacy_history_content_incomplete), color = MaterialTheme.colorScheme.error)
            else Image(requireNotNull(full).asImageBitmap(), contentDescription = item.get("name")?.asString, modifier = Modifier.fillMaxWidth()
                .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offsetX; translationY = offsetY }
                .pointerInput(Unit) { detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(0.5f, 5f); offsetX += pan.x; offsetY += pan.y
                } })
        }
    }
}

private fun recordTime(record: LegacyHistoryStore.Record): Long? {
    val replayTime = record.info?.get("startTime")?.takeIf { it.isJsonPrimitive }
        ?.let { runCatching { it.asLong }.getOrNull() }
    val performanceTime = record.files.mapNotNull { LegacyHistoryFormat.performanceFile(it.name)?.endTime }.maxOrNull()
    return replayTime ?: performanceTime ?: record.folder.modifiedAt
}

@Composable
private fun LegacyHistoryContent(item: JsonObject) {
    val name = item.get("fileName")?.takeIf { it.isJsonPrimitive }?.asString ?: return
    val content = item.get("preview")?.takeIf { it.isJsonObject }?.asJsonObject ?: item
    val value = content.get("text")?.takeIf { it.isJsonPrimitive }?.asString ?: content.get("content")?.toString()
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(name, style = MaterialTheme.typography.titleSmall)
        if (value != null) SelectionContainer { Text(value, style = MaterialTheme.typography.bodySmall) }
        if (content.get("truncated")?.takeIf { it.isJsonPrimitive }?.asBoolean == true || content.has("reason") || content.has("errorCode")) {
            Text(stringResource(R.string.legacy_history_content_incomplete), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
        }
    }
}
