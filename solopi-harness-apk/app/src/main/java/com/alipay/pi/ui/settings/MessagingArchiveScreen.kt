package com.alipay.pi.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import com.alipay.pi.R
import com.alipay.pi.memory.MessagingArchive
import com.alipay.pi.memory.MessagingRecord
import com.alipay.pi.memory.MessagingRecordKind
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

@HiltViewModel
class MessagingArchiveViewModel @Inject constructor(private val archive: MessagingArchive) : ViewModel() {
    fun counts(agentId: String) = archive.observeCount(agentId)
    internal suspend fun contacts(agentId: String) = archive.contacts(agentId)
    internal suspend fun page(agentId: String, before: Long, app: String?, binding: String?, query: String) =
        archive.page(agentId, before, app, binding, query)
    suspend fun delete(agentId: String, sequence: Long) = archive.delete(agentId, sequence)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessagingArchiveScreen(agentId: String, onBack: () -> Unit, viewModel: MessagingArchiveViewModel = hiltViewModel()) {
    val counts = remember(agentId) { viewModel.counts(agentId) }
    val count by counts.collectAsState(initial = 0)
    var app by remember(agentId) { mutableStateOf<String?>(null) }
    var binding by remember(agentId) { mutableStateOf<String?>(null) }
    var query by remember(agentId) { mutableStateOf("") }
    var deleting by remember(agentId) { mutableStateOf<MessagingRecord?>(null) }
    var deleteRequested by remember(agentId) { mutableStateOf<Long?>(null) }
    var deleteFailed by remember(agentId) { mutableStateOf(false) }
    var pageCount by remember(agentId, app, binding, query) { mutableIntStateOf(1) }
    var hasMore by remember(agentId) { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var loadFailed by remember { mutableStateOf(false) }
    val contacts by produceState(emptyList(), agentId, count) {
        value = try { viewModel.contacts(agentId) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { emptyList() }
    }
    val apps = rememberMessagingApps(LocalContext.current, contacts.map { it.packageName })
    val appOptions = contacts.map { it.packageName }.distinct().map { pkg -> pkg to (apps.firstOrNull { it.packageName == pkg }?.label ?: pkg) }
    val records by produceState(emptyList<MessagingRecord>(), agentId, count, app, binding, query, pageCount) {
        loading = true
        loadFailed = false
        try {
            if (query.isNotBlank()) delay(250)
            value = viewModel.page(agentId, Long.MAX_VALUE, app, binding, query.trim()).let { first ->
                val all = first.toMutableList()
                repeat(pageCount - 1) {
                    val last = all.lastOrNull() ?: return@repeat
                    val next = viewModel.page(agentId, last.sequence, app, binding, query.trim())
                    all.addAll(next)
                }
                hasMore = all.size == pageCount * 40
                all
            }
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { loadFailed = true; value = emptyList() }
        finally { loading = false }
    }
    LaunchedEffect(agentId, deleteRequested) {
        val sequence = deleteRequested ?: return@LaunchedEffect
        deleteFailed = try { !viewModel.delete(agentId, sequence) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { true }
        deleteRequested = null
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.messaging_history)) }, navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, stringResource(R.string.wechat_reply_back)) }
        })
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                OutlinedTextField(query, { if (it.length <= 200) query = it }, Modifier.fillMaxWidth(),
                    singleLine = true, label = { Text(stringResource(R.string.messaging_search_history)) })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HistoryFilter(stringResource(R.string.messaging_all_apps), app, appOptions) { app = it; binding = null }
                    HistoryFilter(stringResource(R.string.messaging_all_contacts), binding,
                        contacts.filter { app == null || it.packageName == app }.map { it.bindingId to it.name }) { binding = it }
                }
            }
            if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (loadFailed || deleteFailed) item { Text(stringResource(R.string.wechat_knowledge_save_failed), color = MaterialTheme.colorScheme.error) }
            if (!loading && records.isEmpty()) item { Text(stringResource(R.string.messaging_history_empty)) }
            items(records, key = { it.sequence }) { entry ->
                val appLabel = apps.firstOrNull { it.packageName == entry.packageName }?.label ?: entry.packageName
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text("$appLabel · ${entry.contactName}", style = MaterialTheme.typography.titleSmall)
                        val kindLabel = when (entry.kind) {
                            MessagingRecordKind.INCOMING -> R.string.messaging_incoming
                            MessagingRecordKind.OBSERVED_OUTGOING -> R.string.messaging_outgoing
                            MessagingRecordKind.REPLY_SUBMITTED -> R.string.messaging_submitted
                            MessagingRecordKind.REPLY_CONFIRMED -> R.string.messaging_confirmed
                        }
                        val time = remember(entry.occurredAt) { DateFormat.getDateTimeInstance().format(Date(entry.occurredAt)) }
                        Text("${stringResource(kindLabel)} · $time", style = MaterialTheme.typography.bodySmall)
                        Text(entry.text, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
                    }
                    IconButton(onClick = { deleting = entry }) { Icon(Icons.Filled.Delete, stringResource(R.string.wechat_knowledge_delete)) }
                }
                HorizontalDivider()
            }
            if (hasMore && !loading) item {
                TextButton(onClick = { pageCount++ }) { Text(stringResource(R.string.messaging_more)) }
            }
        }
    }
    deleting?.let { record ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.messaging_delete_history)) },
            confirmButton = { TextButton(onClick = { deleteRequested = record.sequence; deleting = null }) {
                Text(stringResource(R.string.wechat_reply_delete_confirm))
            } }, dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.wechat_reply_cancel)) } })
    }
}

@Composable
private fun HistoryFilter(label: String, selected: String?, options: List<Pair<String, String>>, onSelect: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        TextButton(onClick = { open = true }) { Text(options.firstOrNull { it.first == selected }?.second ?: label) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(label) }, onClick = { onSelect(null); open = false })
            options.forEach { (key, text) ->
                DropdownMenuItem(text = { Text(text) }, onClick = { onSelect(key); open = false })
            }
        }
    }
}
