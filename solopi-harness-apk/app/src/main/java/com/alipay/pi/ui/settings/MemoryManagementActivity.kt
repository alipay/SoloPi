package com.alipay.pi.ui.settings

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alipay.pi.R
import androidx.compose.ui.unit.dp
import com.alipay.pi.data.db.MemoryEntity
import dagger.hilt.android.AndroidEntryPoint
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@AndroidEntryPoint
class MemoryManagementActivity : AppCompatActivity() {

    private val viewModel: MemoryManagementViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                MemoryManagementScreen(
                    viewModel = viewModel,
                    onBack = { finish() }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryManagementScreen(
    viewModel: MemoryManagementViewModel,
    onBack: () -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val models by viewModel.extractionModels.collectAsStateWithLifecycle()
    val error by viewModel.actionError.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(error) {
        error?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.clearActionError()
        }
    }
    var showExtractionModels by remember { mutableStateOf(false) }
    var showAddDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf<String?>(null) }
    var showDeleteAllConfirm by remember { mutableStateOf(false) }
    var expandedAgentMenu by remember { mutableStateOf(false) }

    // Edit dialog state
    var editTopic by remember { mutableStateOf("") }
    var editContent by remember { mutableStateOf("") }
    var editKeywords by remember { mutableStateOf("") }
    var editScope by remember { mutableStateOf("user") }
    var editType by remember { mutableStateOf("reference") }

    LaunchedEffect(state.editingMemory) {
        state.editingMemory?.let { mem ->
            editTopic = mem.topic
            editContent = mem.content
            editKeywords = mem.keywords
            editScope = mem.scope
            editType = mem.type
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_memory_management)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = { showDeleteAllConfirm = true }) {
                        Icon(Icons.Filled.DeleteSweep, contentDescription = stringResource(R.string.memory_clear_all))
                    }
                    IconButton(onClick = { showAddDialog = true }) {
                        Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.memory_add))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            MemorySwitch(R.string.memory_use, R.string.memory_use_description, settings?.useMemory == true,
                settings != null, viewModel::setUseMemory)
            MemorySwitch(R.string.memory_auto, R.string.memory_auto_description, settings?.autoRemember == true,
                settings?.useMemory == true, viewModel::setAutoRemember)
            if (settings?.let { it.useMemory && it.autoRemember } == true) {
                val current = settings?.extractionModelId
                val modelName = if (current == null) stringResource(R.string.memory_current_model)
                    else models[current] ?: stringResource(R.string.memory_model_unavailable)
                TextButton(onClick = { showExtractionModels = true }, modifier = Modifier.padding(horizontal = 12.dp)) {
                    Text(stringResource(R.string.memory_model_label, modelName))
                }
            }
            // Search bar
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = { viewModel.setSearchQuery(it) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                placeholder = { Text(stringResource(R.string.memory_search)) },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (state.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { viewModel.setSearchQuery("") }) {
                            Icon(Icons.Filled.Clear, contentDescription = stringResource(R.string.common_clear))
                        }
                    }
                },
                singleLine = true
            )

            // Agent filter chips
            if (state.agentIds.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = state.selectedAgentId == null,
                        onClick = { viewModel.selectAgent(null) },
                        label = { Text(stringResource(R.string.memory_all_count, state.totalCount)) }
                    )
                    state.agentIds.forEach { agentId ->
                        FilterChip(
                            selected = state.selectedAgentId == agentId,
                            onClick = { viewModel.selectAgent(agentId) },
                            label = { Text(agentId) }
                        )
                    }
                }
            }

            // Memory count
            Text(
                text = stringResource(R.string.memory_result_count, state.memories.size),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Memory list
            if (state.isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (state.memories.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Filled.Psychology,
                            contentDescription = null,
                            modifier = Modifier.size(64.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            if (state.searchQuery.isNotEmpty()) stringResource(R.string.memory_search_empty)
                            else stringResource(R.string.memory_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(state.memories, key = { it.id }) { memory ->
                        MemoryCard(
                            memory = memory,
                            onEdit = {
                                editTopic = memory.topic
                                editContent = memory.content
                                editKeywords = memory.keywords
                                editScope = memory.scope
                                editType = memory.type
                                viewModel.startEditing(memory)
                            },
                            onDelete = { showDeleteConfirm = memory.id },
                            onPin = { viewModel.pinMemory(memory) },
                            onApprove = { viewModel.approveMemory(memory) },
                            onDiscard = { viewModel.discardMemory(memory) }
                        )
                    }
                    item { Spacer(modifier = Modifier.height(16.dp)) }
                }
            }
        }
    }

    if (showExtractionModels) {
        AlertDialog(
            onDismissRequest = { showExtractionModels = false },
            title = { Text(stringResource(R.string.memory_model_title)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    item {
                        TextButton(onClick = {
                            viewModel.setExtractionModel(null)
                            showExtractionModels = false
                        }) { Text(stringResource(R.string.memory_current_model)) }
                    }
                    items(models.entries.toList(), key = { it.key }) { (id, label) ->
                        TextButton(onClick = {
                            viewModel.setExtractionModel(id)
                            showExtractionModels = false
                        }) { Text(label) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showExtractionModels = false }) { Text(stringResource(android.R.string.cancel)) } }
        )
    }

    // Edit dialog
    if (state.isEditing) {
        MemoryEditDialog(
            topic = editTopic,
            content = editContent,
            keywords = editKeywords,
            scope = editScope,
            type = editType,
            onTopicChange = { editTopic = it },
            onContentChange = { editContent = it },
            onKeywordsChange = { editKeywords = it },
            onScopeChange = { editScope = it },
            onTypeChange = { editType = it },
            onConfirm = {
                viewModel.saveEditing(editTopic, editContent, editKeywords, editScope, editType)
            },
            onDismiss = { viewModel.cancelEditing() }
        )
    }

    // Add dialog
    if (showAddDialog) {
        MemoryAddDialog(
            onConfirm = { topic, content, keywords, scope, type, agentId ->
                viewModel.addMemory(topic, content, keywords, scope, type, agentId)
                showAddDialog = false
            },
            onDismiss = { showAddDialog = false }
        )
    }

    // Delete single confirm
    showDeleteConfirm?.let { memoryId ->
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = null },
            title = { Text(stringResource(R.string.memory_delete)) },
            text = { Text(stringResource(R.string.memory_delete_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteMemory(memoryId)
                    showDeleteConfirm = null
                }) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    // Delete all confirm
    if (showDeleteAllConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteAllConfirm = false },
            title = { Text(stringResource(R.string.memory_clear_title)) },
            text = { Text(stringResource(R.string.memory_clear_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteAllMemories()
                    showDeleteAllConfirm = false
                }) {
                    Text(stringResource(R.string.common_clear), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteAllConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun MemorySwitch(label: Int, description: Int, checked: Boolean, enabled: Boolean, onChecked: (Boolean) -> Unit) {
    val title = stringResource(label)
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(stringResource(description)) },
        trailingContent = {
            Switch(checked, onCheckedChange = onChecked, enabled = enabled,
                modifier = Modifier.semantics { contentDescription = title })
        }
    )
}

@Composable
private fun MemoryCard(
    memory: MemoryEntity,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onPin: () -> Unit,
    onApprove: () -> Unit,
    onDiscard: () -> Unit
) {
    val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    val typeLabel = when (memory.type) {
        "identity" -> stringResource(R.string.memory_kind_identity)
        "preference" -> stringResource(R.string.memory_kind_preference)
        "reference" -> stringResource(R.string.memory_kind_reference)
        "fact" -> stringResource(R.string.memory_kind_fact)
        "procedure" -> stringResource(R.string.memory_kind_procedure)
        else -> memory.type
    }
    val scopeLabel = when (memory.scope) {
        "user" -> stringResource(R.string.memory_scope_personal)
        "project" -> stringResource(R.string.memory_scope_project)
        else -> memory.scope
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Header row: topic + badges
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = memory.topic,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    AssistChip(
                        onClick = {},
                        label = { Text(typeLabel, style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier.height(24.dp)
                    )
                    AssistChip(
                        onClick = {},
                        label = { Text(scopeLabel, style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier.height(24.dp)
                    )
                }
                // Action buttons
                Row {
                    IconButton(onClick = onEdit, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Filled.Edit,
                            contentDescription = stringResource(R.string.skill_edit),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Filled.Delete,
                            contentDescription = stringResource(R.string.common_delete),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Content
            Text(
                text = memory.content,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )

            if (memory.pending) {
                Text(stringResource(R.string.memory_pending), color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onApprove) { Text(stringResource(R.string.memory_approve)) }
                    TextButton(onClick = onDiscard) { Text(stringResource(R.string.memory_discard)) }
                }
            } else {
                TextButton(onClick = onPin) { Text(stringResource(if (memory.pinned) R.string.memory_unpin else R.string.memory_pin)) }
            }
            memory.source?.quote?.let { quote ->
                Text(stringResource(R.string.memory_quote, quote), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall)
            }

            // Keywords
            if (memory.keywords.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.memory_keywords, memory.keywords),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Footer: agent + time
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Agent: ${memory.agentId}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
                Text(
                    text = dateFormat.format(Date(memory.updatedAt)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}

@Composable
fun MemoryEditDialog(
    topic: String,
    content: String,
    keywords: String,
    scope: String,
    type: String,
    onTopicChange: (String) -> Unit,
    onContentChange: (String) -> Unit,
    onKeywordsChange: (String) -> Unit,
    onScopeChange: (String) -> Unit,
    onTypeChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.memory_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = topic,
                    onValueChange = onTopicChange,
                    label = { Text(stringResource(R.string.memory_topic)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = onContentChange,
                    label = { Text(stringResource(R.string.memory_content)) },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = keywords,
                    onValueChange = onKeywordsChange,
                    label = { Text(stringResource(R.string.memory_keywords_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.memory_scope), style = MaterialTheme.typography.labelMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = scope == "user", onClick = { onScopeChange("user") })
                            Text(stringResource(R.string.memory_scope_personal))
                            RadioButton(selected = scope == "project", onClick = { onScopeChange("project") })
                            Text(stringResource(R.string.memory_scope_project))
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.memory_kind), style = MaterialTheme.typography.labelMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = type == "identity", onClick = { onTypeChange("identity") })
                            Text(stringResource(R.string.memory_kind_identity))
                            RadioButton(selected = type == "preference", onClick = { onTypeChange("preference") })
                            Text(stringResource(R.string.memory_kind_preference))
                            RadioButton(selected = type == "reference", onClick = { onTypeChange("reference") })
                            Text(stringResource(R.string.memory_kind_reference))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = topic.isNotBlank() && content.isNotBlank()
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

@Composable
fun MemoryAddDialog(
    onConfirm: (topic: String, content: String, keywords: String, scope: String, type: String, agentId: String) -> Unit,
    onDismiss: () -> Unit
) {
    var topic by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var keywords by remember { mutableStateOf("") }
    var scope by remember { mutableStateOf("user") }
    var type by remember { mutableStateOf("reference") }
    var agentId by remember { mutableStateOf("default") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.memory_add)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = topic,
                    onValueChange = { topic = it },
                    label = { Text(stringResource(R.string.memory_topic_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text(stringResource(R.string.memory_content)) },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = keywords,
                    onValueChange = { keywords = it },
                    label = { Text(stringResource(R.string.memory_keywords_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = agentId,
                    onValueChange = { agentId = it },
                    label = { Text("Agent ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.memory_scope), style = MaterialTheme.typography.labelMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = scope == "user", onClick = { scope = "user" })
                            Text(stringResource(R.string.memory_scope_personal))
                            RadioButton(selected = scope == "project", onClick = { scope = "project" })
                            Text(stringResource(R.string.memory_scope_project))
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.memory_kind), style = MaterialTheme.typography.labelMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = type == "identity", onClick = { type = "identity" })
                            Text(stringResource(R.string.memory_kind_identity))
                            RadioButton(selected = type == "preference", onClick = { type = "preference" })
                            Text(stringResource(R.string.memory_kind_preference))
                            RadioButton(selected = type == "reference", onClick = { type = "reference" })
                            Text(stringResource(R.string.memory_kind_reference))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(topic, content, keywords, scope, type, agentId) },
                enabled = topic.isNotBlank() && content.isNotBlank()
            ) {
                Text(stringResource(R.string.common_add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}