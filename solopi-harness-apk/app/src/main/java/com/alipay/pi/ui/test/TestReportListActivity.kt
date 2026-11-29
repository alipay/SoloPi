package com.alipay.pi.ui.test

import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.clickable
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.db.TestRunEntity
import com.alipay.pi.data.model.AggregatePerf
import com.alipay.pi.data.model.LogcatAnalysis
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.PostProcessStatus
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.model.TestStepResult
import com.alipay.pi.data.model.TestStatus
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.font.FontFamily
import com.alipay.pi.R
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.alipay.pi.ui.test.chart.PerformanceChartsCard
import com.alipay.pi.ui.test.chart.ChartMode
import com.alipay.pi.ui.test.chart.computeIterationPerf
import com.alipay.pi.ui.resolve

/**
 * Dedicated activity for viewing test reports.
 * Separated from TestCaseListActivity so cases and reports are independent.
 */
@AndroidEntryPoint
class TestReportListActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Redirect to MainActivity with the Record tab selected (reports sub-tab)
        startActivity(android.content.Intent(this, com.alipay.pi.ui.MainActivity::class.java).apply {
            putExtra(com.alipay.pi.ui.MainActivity.EXTRA_NAV_TAB, "record")
        })
        finish()
    }
}

@Composable
fun ReportListScreen(viewModel: TestViewModel) {
    val runs by viewModel.runs.collectAsStateWithLifecycle()
    val toast by viewModel.toast.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var openRunId by remember { mutableStateOf<String?>(null) }
    // Drilled-down iteration report inside a Run detail view.
    var openReportId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(toast) {
        if (toast != null) {
            Toast.makeText(context, toast?.resolve(context), Toast.LENGTH_LONG).show()
            viewModel.consumeToast()
        }
    }

    // Drilled-down single-iteration report (reuses the existing ReportDetailScreen).
    openReportId?.let { rid ->
        ReportDetailScreen(
            reportId = rid,
            viewModel = viewModel,
            onBack = { openReportId = null }
        )
        return
    }

    // Open run detail (聚合报告 — 压测/多用例合并).
    openRunId?.let { runId ->
        RunDetailScreen(
            runId = runId,
            viewModel = viewModel,
            onBack = { openRunId = null },
            onOpenReport = { openReportId = it }
        )
        return
    }

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.test_report_run_total, runs.size),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                IconButton(onClick = { context.startActivity(LegacyHistoryActivity.intent(context, "replay")) }) {
                    Icon(Icons.Filled.History, contentDescription = stringResource(R.string.legacy_history_title))
                }
            }
        }
    ) { padding ->
        if (runs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.Assessment, contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    )
                    Spacer(Modifier.height(16.dp))
                    Text(stringResource(R.string.test_report_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.test_report_empty_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(runs, key = { it.id }) { run ->
                    RunCard(
                        run = run,
                        onClick = { openRunId = run.id },
                        onDelete = { viewModel.deleteRun(run.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun RunCard(run: TestRunEntity, onClick: () -> Unit, onDelete: () -> Unit) {
    val (color, label) = statusVisual(run.status)
    val isStress = run.totalIterations > 1 || run.failedIterations > 0 && run.totalIterations > 1
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (run.status == TestStatus.FAILED)
                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f)
            else
                MaterialTheme.colorScheme.surface
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Filled.Assessment, contentDescription = null, tint = color)
            Spacer(Modifier.size(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(run.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val passInfo = stringResource(
                    R.string.test_report_run_summary,
                    run.passedIterations,
                    run.totalIterations,
                    run.totalCases,
                    label
                )
                Text(passInfo, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    stringResource(
                        R.string.test_report_post_process,
                        postProcessLabel(run.postProcessStatus)
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (run.postProcessStatus == PostProcessStatus.DEGRADED || run.postProcessStatus == PostProcessStatus.TIMED_OUT)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
                )
                val df = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                Text(df.format(Date(run.createdAt)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
            }
            IconButton(onClick = { onDelete() }) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.test_report_delete_run),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RunDetailScreen(
    runId: String,
    viewModel: TestViewModel,
    onBack: () -> Unit,
    onOpenReport: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var run by remember { mutableStateOf<com.alipay.pi.data.model.TestRun?>(null) }
    var reports by remember { mutableStateOf<List<TestReportEntity>>(emptyList()) }
    var iterationPerfPoints by remember { mutableStateOf<List<com.alipay.pi.ui.test.chart.IterationPerfPoint>>(emptyList()) }

    LaunchedEffect(runId) {
        scope.launch {
            run = viewModel.getRun(runId)
            reports = viewModel.getReportsByRun(runId)
            // Compute per-iteration performance for charts
            iterationPerfPoints = computeIterationPerf(reports, viewModel.testRepository)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(run?.name ?: stringResource(R.string.test_report_run_fallback)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                }
            )
        }
    ) { padding ->
        val r = run
        if (r == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            Column(modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
                RunOverviewHeader(r)
                r.aggregateLogcat?.let {
                    HorizontalDivider()
                    LogcatAnalysisCard(it, r.aggregateLogcatPath, viewModel, runId = runId, persistedSummary = r.logcatSummary)
                }
                r.aggregatePerf?.let {
                    HorizontalDivider()
                    AggregatePerfCard(it, reports.sumOf { rep -> rep.durationMs })
                    if (iterationPerfPoints.isNotEmpty()) {
                        PerformanceChartsCard(
                            mode = ChartMode.RUN_AGGREGATE,
                            iterationPerfPoints = iterationPerfPoints,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                HorizontalDivider()
                // Group iterations by case.
                val byCase = reports.groupBy { it.caseId }
                byCase.forEach { (caseId, iters) ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(
                            R.string.test_report_case_iterations,
                            iters.firstOrNull()?.caseName ?: caseId,
                            iters.size
                        ),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    iters.sortedBy { it.iterationIndex }.forEach { rep ->
                        IterationCard(report = rep, onClick = { onOpenReport(rep.id) })
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun RunOverviewHeader(r: com.alipay.pi.data.model.TestRun) {
    val (color, label) = statusVisual(r.status)
    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(color = color.copy(alpha = 0.15f), shape = MaterialTheme.shapes.small, modifier = Modifier.padding(end = 8.dp)) {
                Text("  $label  ", color = color, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(4.dp))
            }
            Text(
                stringResource(
                    R.string.test_report_iterations_passed,
                    r.passedIterations,
                    r.totalIterations
                ),
                style = MaterialTheme.typography.titleMedium
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(
                R.string.test_report_run_overview,
                r.totalCases,
                r.totalIterations,
                r.durationMs
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            stringResource(R.string.test_report_post_process, postProcessLabel(r.postProcessStatus)),
            style = MaterialTheme.typography.bodySmall,
            color = if (r.postProcessStatus == PostProcessStatus.DEGRADED || r.postProcessStatus == PostProcessStatus.TIMED_OUT)
                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        )
        val passRate = if (r.totalIterations > 0) r.passedIterations.toFloat() / r.totalIterations else 0f
        Text(
            stringResource(R.string.test_report_pass_rate, passRate * 100),
            style = MaterialTheme.typography.bodySmall,
            color = if (passRate == 1f) color else MaterialTheme.colorScheme.error
        )
        r.errorMsg?.let {
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.test_report_first_error, it),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(4.dp))
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        Text(df.format(Date(r.createdAt)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun postProcessLabel(status: String): String = when (status) {
    PostProcessStatus.PENDING -> stringResource(R.string.test_post_process_pending)
    PostProcessStatus.RUNNING -> stringResource(R.string.test_post_process_running)
    PostProcessStatus.COMPLETED -> stringResource(R.string.test_post_process_completed)
    PostProcessStatus.SKIPPED -> stringResource(R.string.test_post_process_skipped)
    PostProcessStatus.DEGRADED -> stringResource(R.string.test_post_process_degraded)
    PostProcessStatus.TIMED_OUT -> stringResource(R.string.test_post_process_timed_out)
    else -> status
}

@Composable
private fun AggregatePerfCard(perf: AggregatePerf, totalDurationMs: Long) {
    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Text(stringResource(R.string.test_report_aggregate_performance), style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        perf.appPssMbPeak?.let {
            PerformanceRow(
                stringResource(R.string.test_report_memory_peak),
                "%.1f MB".format(it),
                stringResource(R.string.test_report_mean_mb, perf.appPssMbMean ?: 0f)
            )
        }
        perf.appCpuPercentPeak?.let {
            PerformanceRow(
                stringResource(R.string.test_report_cpu_peak),
                "%.1f%%".format(it),
                stringResource(R.string.test_report_mean_percent, perf.appCpuPercentMean ?: 0f)
            )
        }
        perf.fpsMean?.let {
            PerformanceRow(
                stringResource(R.string.test_report_fps_mean),
                "%.1f".format(it),
                stringResource(R.string.test_report_min_value, (perf.fpsMin ?: 0).toString())
            )
        }
        perf.rxSpeedKbSPeak?.let {
            PerformanceRow(
                stringResource(R.string.test_report_rx_peak),
                "%.2f KB/s".format(it),
                stringResource(R.string.test_report_mean_kbs, perf.rxSpeedKbSMean ?: 0f)
            )
        }
        perf.batteryPowerMwMean?.let {
            PerformanceRow(
                stringResource(R.string.test_report_power_mean),
                "%.0f mW".format(it),
                stringResource(R.string.test_report_min_mw, perf.batteryPowerMwMin ?: 0f)
            )
        }
        perf.jankyFramesTotal?.let { observedJankyFrames ->
            PerformanceRow(
                stringResource(R.string.test_report_janky_total),
                observedJankyFrames.toString(),
                stringResource(R.string.test_report_across_iterations)
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.test_report_sample_total_duration, perf.sampleCount, totalDurationMs),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline
        )
    }
}

@Composable
private fun IterationCard(report: TestReportEntity, onClick: () -> Unit) {
    val (color, label) = statusVisual(report.status)
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)) {
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("#${report.iterationIndex + 1}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(end = 10.dp))
            Text(
                stringResource(R.string.test_report_step_summary, report.passedSteps, report.totalSteps),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            Text("${report.durationMs}ms", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 8.dp))
            Surface(color = color.copy(alpha = 0.15f), shape = MaterialTheme.shapes.small) {
                Text(" $label ", color = color, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(2.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReportDetailScreen(reportId: String, viewModel: TestViewModel, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<TestReportEntity?>(null) }
    var steps by remember { mutableStateOf<List<TestStep>>(emptyList()) }
    var results by remember { mutableStateOf<List<TestStepResult>>(emptyList()) }
    var perfSnapshots by remember { mutableStateOf<List<PerformanceSnapshot>>(emptyList()) }
    var logcatAnalysis by remember { mutableStateOf<LogcatAnalysis?>(null) }
    var logcatPath by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(reportId) {
        scope.launch {
            report = viewModel.getReport(reportId)
            report?.caseId?.let { steps = viewModel.getSteps(it) }
            results = viewModel.getStepResults(reportId)
            perfSnapshots = viewModel.getPerformanceSnapshots(reportId)
            logcatAnalysis = viewModel.getLogcatAnalysis(reportId)
            logcatPath = viewModel.getLogcatPath(reportId)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(report?.caseName ?: stringResource(R.string.test_report_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back)
                        )
                    }
                }
            )
        }
    ) { padding ->
        val r = report
        if (r == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            Column(modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
                ReportHeader(r)
                if (logcatAnalysis != null) {
                    HorizontalDivider()
                    LogcatAnalysisCard(logcatAnalysis!!, logcatPath, viewModel, reportId = reportId, persistedSummary = r.logcatSummary)
                }
                if (perfSnapshots.isNotEmpty()) {
                    HorizontalDivider()
                    PerformanceSummaryCard(perfSnapshots)
                    PerformanceChartsCard(
                        mode = ChartMode.SINGLE_REPORT,
                        snapshots = perfSnapshots,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
                HorizontalDivider()
                results.forEachIndexed { idx, res ->
                    StepResultItem(idx + 1, res, steps.singleOrNull { it.id == res.stepId })
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun ReportHeader(r: TestReportEntity) {
    val (color, label) = statusVisual(r.status)
    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(color = color.copy(alpha = 0.15f), shape = MaterialTheme.shapes.small, modifier = Modifier.padding(end = 8.dp)) {
                Text("  $label  ", color = color, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(4.dp))
            }
            Text(
                stringResource(R.string.test_report_steps_passed, r.passedSteps, r.totalSteps),
                style = MaterialTheme.typography.titleMedium
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.test_report_duration, r.durationMs),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        r.errorMsg?.let {
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.test_report_first_error, it),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
        r.evidenceManifestPath?.let {
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.test_report_evidence_index, it),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(4.dp))
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        Text(df.format(Date(r.createdAt)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun StepResultItem(index: Int, res: TestStepResult, step: TestStep?) {
    val (color, label) = when (res.status) {
        TestStepResult.STATUS_PASSED -> MaterialTheme.colorScheme.primary to stringResource(R.string.test_status_passed)
        TestStepResult.STATUS_FAILED -> MaterialTheme.colorScheme.error to stringResource(R.string.test_status_failed)
        else -> MaterialTheme.colorScheme.outline to stringResource(R.string.test_status_skipped)
    }
    var fullscreenPath by remember { mutableStateOf<String?>(null) }
    var showUiTree by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("#$index", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(end = 8.dp))
            Text(res.toolName, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Surface(color = color.copy(alpha = 0.15f), shape = MaterialTheme.shapes.small) {
                Text(" $label ", color = color, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(2.dp))
            }
        }
        step?.expected?.takeIf { it.isNotBlank() }?.let {
            Text(
                stringResource(R.string.test_report_expected, it),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        res.error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        res.observed?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        res.uiTreePath?.let {
            TextButton(onClick = { showUiTree = true }) {
                Icon(Icons.Filled.Description, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(4.dp))
                Text(stringResource(R.string.test_report_view_ui_tree))
            }
        }
        res.screenshotPath?.let { path ->
            Spacer(Modifier.height(6.dp))
            AsyncImage(
                model = File(path),
                contentDescription = stringResource(R.string.test_report_step_screenshot),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .clickable { fullscreenPath = path }
            )
        }
    }
    HorizontalDivider()

    // Fullscreen screenshot viewer
    fullscreenPath?.let { path ->
        ScreenshotDialog(path = path, onDismiss = { fullscreenPath = null })
    }
    if (showUiTree) {
        res.uiTreePath?.let { path ->
            TextFileDialog(path = path, title = "UI Tree", onDismiss = { showUiTree = false })
        }
    }
}

@Composable
private fun PerformanceSummaryCard(snapshots: List<PerformanceSnapshot>) {
    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Text(stringResource(R.string.test_report_performance_data), style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))

        // Compute summary stats
        val pssValues = snapshots.mapNotNull { it.appPssMb }
        val cpuValues = snapshots.mapNotNull { it.totalCpuPercent }
        val jankyValues = snapshots.mapNotNull { it.jankyFrames }
        val availMemValues = snapshots.mapNotNull { it.availMemMb }
        val powerValues = snapshots.mapNotNull { it.batteryPowerMw }
        val tempValues = snapshots.mapNotNull { it.batteryTemperatureC }

        // Memory row
        if (pssValues.isNotEmpty()) {
            PerformanceRow(
                label = stringResource(R.string.test_report_memory_pss),
                value = "%.1f".format(pssValues.max()) + " MB",
                detail = stringResource(R.string.test_report_peak_mean_mb, pssValues.average())
            )
        }
        if (availMemValues.isNotEmpty()) {
            PerformanceRow(
                label = stringResource(R.string.test_report_available_memory),
                value = availMemValues.min().toString() + " MB",
                detail = stringResource(R.string.test_report_min_mean_mb, availMemValues.average().toLong())
            )
        }

        // CPU row
        if (cpuValues.isNotEmpty()) {
            PerformanceRow(
                label = stringResource(R.string.test_report_system_load),
                value = "%.1f".format(cpuValues.max()),
                detail = stringResource(R.string.test_report_peak_mean_value, cpuValues.average())
            )
        }

        // Graphics row
        if (jankyValues.isNotEmpty()) {
            val totalJanky = jankyValues.last()
            PerformanceRow(
                label = stringResource(R.string.test_report_janky_frames),
                value = totalJanky.toString(),
                detail = stringResource(R.string.test_report_system_counter)
            )
        }
        snapshots.lastOrNull { it.windowJankyFrames != null }?.let { snapshot ->
            Text(
                stringResource(R.string.perf_frame_window,
                    snapshot.windowJankyFrames?.toString() ?: "--",
                    snapshot.windowMaxFrameMs?.let { "%.1f".format(it) } ?: "--",
                    snapshot.windowJankPercent?.let { "%.1f".format(it) } ?: "--"),
                style = MaterialTheme.typography.bodySmall
            )
            Text(snapshot.frameSampledAtMs?.let {
                stringResource(R.string.perf_frame_sampled, SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(it)))
            } ?: stringResource(R.string.perf_frame_time_unknown), style = MaterialTheme.typography.bodySmall)
            snapshot.frameActivity?.let { Text(stringResource(R.string.perf_frame_activity, it), style = MaterialTheme.typography.bodySmall) }
        }
        snapshots.lastOrNull { !it.processes.isNullOrEmpty() }?.processes?.forEach { process ->
            Text(
                "${process.name} (${process.pid})  CPU ${process.cpuPercent?.let { "%.1f%%".format(it) } ?: "--"}  " +
                    "PSS ${process.pssMb?.let { "%.1f MB".format(it) } ?: "--"}  " +
                    "VmRSS ${process.vmRssMb?.let { "%.1f MB".format(it) } ?: "--"}  " +
                    "${stringResource(R.string.perf_threads)} ${process.threadCount ?: "--"}",
                style = MaterialTheme.typography.bodySmall
            )
        }

        // Battery row
        if (powerValues.isNotEmpty()) {
            PerformanceRow(
                label = stringResource(R.string.test_report_power),
                value = "%.0f".format(powerValues.max()) + " mW",
                detail = stringResource(R.string.test_report_peak_mean_mw, powerValues.average())
            )
        }
        if (tempValues.isNotEmpty()) {
            PerformanceRow(
                label = stringResource(R.string.test_report_battery_temperature),
                value = "%.1f".format(tempValues.max()) + " °C",
                detail = stringResource(R.string.test_report_peak_mean_celsius, tempValues.average())
            )
        }

        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.test_report_sample_count, snapshots.size),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline
        )
    }
}

@Composable
private fun PerformanceRow(label: String, value: String, detail: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.size(8.dp))
        Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Displays a summary of the logcat analysis: error/warning counts, crashes,
 * ANRs, and top error/warning tags. Tap to view the raw logcat file.
 */
@Composable
private fun LogcatAnalysisCard(
    analysis: LogcatAnalysis,
    logcatPath: String?,
    viewModel: TestViewModel,
    reportId: String? = null,
    runId: String? = null,
    persistedSummary: String? = null
) {
    var showFullLog by remember { mutableStateOf(false) }
    val logcatSummary by viewModel.logcatSummary.collectAsStateWithLifecycle()
    val logcatSummaryLoading by viewModel.logcatSummaryLoading.collectAsStateWithLifecycle()

    // Display persisted summary by default, override with manually triggered summary if any
    val displaySummary = logcatSummary ?: persistedSummary

    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.test_report_logcat_analysis),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = {
                if (reportId != null) viewModel.requestLogcatSummary(reportId)
                else if (runId != null) viewModel.requestLogcatSummaryForRun(runId)
            }, enabled = !logcatSummaryLoading) {
                if (logcatSummaryLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(4.dp))
                }
                Text(stringResource(R.string.test_report_ai_summary), style = MaterialTheme.typography.labelMedium)
            }
            if (logcatPath != null) {
                TextButton(onClick = { showFullLog = true }) {
                    Text(stringResource(R.string.test_report_view_source), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        Spacer(Modifier.height(8.dp))

        // Log level summary
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            LogLevelBadge("Error", analysis.errorCount, MaterialTheme.colorScheme.error)
            LogLevelBadge("Warn", analysis.warningCount, Color(0xFFF57F17))
            LogLevelBadge("Info", analysis.infoCount, MaterialTheme.colorScheme.primary)
            LogLevelBadge("Debug", analysis.debugCount, MaterialTheme.colorScheme.outline)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.test_report_line_count, analysis.totalLines),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline
        )

        // Crashes
        if (analysis.crashes.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.test_report_crash),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelLarge
            )
            for (crash in analysis.crashes.take(3)) {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.size(4.dp))
                    Text(crash.exception, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
            }
        }

        // ANRs
        if (analysis.anrs.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("ANR", color = Color(0xFFF57F17), style = MaterialTheme.typography.labelLarge)
            for (anr in analysis.anrs.take(2)) {
                Text(anr, style = MaterialTheme.typography.bodySmall, color = Color(0xFFF57F17), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }

        // Top error tags
        if (analysis.topErrorTags.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.test_report_frequent_error_tags),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            for (tag in analysis.topErrorTags.take(5)) {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tag.tag, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("×${tag.count}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }

        // Top warning tags
        if (analysis.topWarningTags.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.test_report_frequent_warning_tags),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            for (tag in analysis.topWarningTags.take(5)) {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tag.tag, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("×${tag.count}", style = MaterialTheme.typography.labelSmall, color = Color(0xFFF57F17))
                }
            }
        }

        // AI summary section (auto-triggered after execution, or re-triggered via button)
        if (logcatSummaryLoading) {
            Spacer(Modifier.height(12.dp))
            HorizontalDivider()
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
                Text(
                    stringResource(R.string.test_report_ai_analyzing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else if (displaySummary != null) {
            Spacer(Modifier.height(12.dp))
            HorizontalDivider()
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.test_report_ai_summary),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(4.dp))
            Text(displaySummary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    // Full logcat viewer dialog
    if (showFullLog && logcatPath != null) {
        TextFileDialog(
            path = logcatPath,
            title = stringResource(R.string.test_report_logcat_log),
            onDismiss = { showFullLog = false }
        )
    }
}

@Composable
private fun LogLevelBadge(label: String, count: Int, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(count.toString(), style = MaterialTheme.typography.titleMedium, color = color)
        Text(label, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

/**
 * Full-screen dialog to view raw logcat file content.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TextFileDialog(path: String, title: String, onDismiss: () -> Unit) {
    var logContent by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    LaunchedEffect(path) {
        scope.launch(Dispatchers.IO) {
            logContent = try {
                val file = File(path)
                if (file.exists()) {
                    // Read last 2000 lines to avoid OOM on huge files
                    val lines = file.readLines()
                    val start = maxOf(0, lines.size - 2000)
                    lines.subList(start, lines.size).joinToString("\n")
                } else context.getString(R.string.test_report_file_missing, path)
            } catch (e: Exception) {
                context.getString(R.string.test_report_load_failed, e.message.orEmpty())
            }
        }
    }

    BackHandler(onBack = onDismiss)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(title, style = MaterialTheme.typography.titleSmall) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.test_report_close)
                            )
                        }
                    }
                )
            }
        ) { padding ->
            if (logContent.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                SelectionContainer {
                    Text(
                        logContent,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 8.dp).verticalScroll(rememberScrollState())
                    )
                }
            }
        }
    }
}

/**
 * Full-screen screenshot viewer Dialog. Shows the image centered on a dark scrim,
 * supports pinch-to-zoom / pan. Single tap dismisses.
 */
@Composable
private fun ScreenshotDialog(path: String, onDismiss: () -> Unit) {
    var scale by remember { mutableStateOf(1f) }
    var offsetX by remember { mutableStateOf(0f) }
    var offsetY by remember { mutableStateOf(0f) }

    BackHandler(onBack = onDismiss)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center
        ) {
            // Dark scrim
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = 0.92f }
            )
            AsyncImage(
                model = File(path),
                contentDescription = stringResource(R.string.test_report_fullscreen_screenshot),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offsetX
                        translationY = offsetY
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(0.5f, 5f)
                            offsetX += pan.x
                            offsetY += pan.y
                        }
                    }
            )
            // Hint text
            Text(
                stringResource(R.string.test_report_zoom_hint),
                color = Color.White.copy(alpha = 0.6f),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 48.dp)
            )
        }
    }
}

@Composable
private fun statusVisual(status: String): Pair<Color, String> {
    return when (status) {
        TestStatus.PASSED -> Color(0xFF2E7D32) to stringResource(R.string.test_status_passed)
        TestStatus.FAILED -> Color(0xFFC62828) to stringResource(R.string.test_status_failed)
        TestStatus.ABORTED -> Color(0xFFEF6C00) to stringResource(R.string.test_status_aborted)
        TestStatus.RUNNING -> Color(0xFF1565C0) to stringResource(R.string.test_status_running)
        else -> Color.Gray to status
    }
}
