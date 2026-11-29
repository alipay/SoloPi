package com.alipay.pi.ui.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alipay.pi.data.model.AgentConfig
import com.alipay.pi.R
import com.alipay.pi.wechat.WechatReplyRule
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class AgentConfigActivity : AppCompatActivity() {

    private val viewModel: AgentConfigViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                AgentConfigScreen(
                    viewModel = viewModel,
                    onBack = { finish() },
                    onAddAgent = {
                        startActivity(Intent(this, AgentConfigEditActivity::class.java))
                    },
                    onEditAgent = { agent ->
                        startActivity(
                            Intent(this, AgentConfigEditActivity::class.java).apply {
                                putExtra(AgentConfigEditActivity.EXTRA_AGENT_ID, agent.id)
                            }
                        )
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentConfigScreen(
    viewModel: AgentConfigViewModel,
    onBack: () -> Unit,
    onAddAgent: () -> Unit,
    onEditAgent: (AgentConfig) -> Unit
) {
    val agents by viewModel.agents.collectAsState()
    val activeAgentId by viewModel.activeAgentId.collectAsState()
    val orphanRules by viewModel.orphanRules.collectAsState()
    val operationError by viewModel.operationError.collectAsState()
    var assigning by remember { mutableStateOf<WechatReplyRule?>(null) }
    var deletingOrphan by remember { mutableStateOf<WechatReplyRule?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_agent_config)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onAddAgent) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.agent_add_title))
            }
        }
    ) { padding ->
        if (agents.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Text(stringResource(R.string.agent_list_empty), style = MaterialTheme.typography.bodyLarge)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Entry to the A2A specialist config (per独立配置模型与身份).
                item {
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    Card(onClick = {
                        ctx.startActivity(android.content.Intent(ctx, A2AAgentConfigActivity::class.java))
                    }, modifier = Modifier.fillMaxWidth(),
                        colors = androidx.compose.material3.CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        )) {
                        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.SmartToy, contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(22.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.agent_a2a_title), style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer)
                                Text(stringResource(R.string.agent_a2a_description),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer)
                            }
                        }
                    }
                }
                orphanRules?.takeIf { it.isNotEmpty() }?.let { orphans ->
                    item {
                        Text(stringResource(R.string.agent_orphan_rules_title), style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 12.dp))
                    }
                    items(orphans, key = { "orphan-${it.id}" }) { rule ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(rule.displayName, style = MaterialTheme.typography.bodyLarge)
                                Text(stringResource(R.string.agent_orphan_rule_detail), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(onClick = { assigning = rule }) {
                                Icon(Icons.Filled.Link, stringResource(R.string.agent_orphan_reassign))
                            }
                            IconButton(onClick = { deletingOrphan = rule }) {
                                Icon(Icons.Filled.Delete, stringResource(R.string.agent_orphan_delete))
                            }
                        }
                        HorizontalDivider()
                    }
                }
                items(agents, key = { it.id }) { agent ->
                    AgentConfigItem(
                        agent = agent,
                        isActive = agent.id == activeAgentId,
                        onSetActive = { viewModel.setActiveAgent(agent.id) },
                        onEdit = { onEditAgent(agent) },
                        onDelete = { viewModel.deleteAgent(agent) }
                    )
                }
            }
        }
    }
    assigning?.let { rule ->
        AlertDialog(onDismissRequest = { assigning = null },
            title = { Text(stringResource(R.string.agent_orphan_choose_agent)) },
            text = {
                Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    Text(stringResource(R.string.agent_orphan_reassign_notice), style = MaterialTheme.typography.bodySmall)
                    agents.forEach { agent ->
                        Row(Modifier.fillMaxWidth().clickable {
                            viewModel.reassignOrphan(rule, agent.id)
                            assigning = null
                        }.padding(vertical = 12.dp)) { Text(agent.name) }
                    }
                }
            }, confirmButton = {}, dismissButton = {
                TextButton(onClick = { assigning = null }) { Text(stringResource(R.string.agent_orphan_cancel)) }
            })
    }
    deletingOrphan?.let { rule ->
        AlertDialog(onDismissRequest = { deletingOrphan = null },
            title = { Text(stringResource(R.string.agent_orphan_delete_title)) },
            text = { Text(rule.displayName) }, confirmButton = {
                TextButton(onClick = { viewModel.deleteOrphan(rule); deletingOrphan = null }) {
                    Text(stringResource(R.string.agent_orphan_delete))
                }
            }, dismissButton = {
                TextButton(onClick = { deletingOrphan = null }) { Text(stringResource(R.string.agent_orphan_cancel)) }
            })
    }
    operationError?.let { error ->
        AlertDialog(onDismissRequest = viewModel::clearError,
            title = { Text(stringResource(R.string.agent_operation_error_title)) },
            text = { Text(stringResource(if (error == AgentConfigError.HAS_RULES) R.string.agent_delete_has_rules else R.string.agent_operation_failed)) },
            confirmButton = { TextButton(onClick = viewModel::clearError) { Text(stringResource(R.string.agent_orphan_ok)) } })
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AgentConfigItem(
    agent: AgentConfig,
    isActive: Boolean,
    onSetActive: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var showDeleteDialog by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isActive)
                MaterialTheme.colorScheme.primaryContainer
            else
                MaterialTheme.colorScheme.surface
        )
    ) {
        Row(
            modifier = Modifier
                .combinedClickable(onClick = onSetActive, onLongClick = onEdit)
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Filled.SmartToy,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (isActive) MaterialTheme.colorScheme.primary
                               else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = agent.name,
                        style = MaterialTheme.typography.titleMedium
                    )
                    if (isActive) {
                        Spacer(modifier = Modifier.width(6.dp))
                        AssistChip(
                            onClick = {},
                            label = { Text(stringResource(R.string.model_profile_active), style = MaterialTheme.typography.labelSmall) },
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = Color(0xFF4CAF50).copy(alpha = 0.15f),
                                labelColor = Color(0xFF2E7D32)
                            ),
                            modifier = Modifier.height(24.dp)
                        )
                    }
                }
                if (agent.description.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = agent.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                // Preview of MD sections
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (agent.agentsMd.isNotBlank()) {
                        SuggestionChip(
                            onClick = {},
                            label = { Text("AGENTS", style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.height(24.dp)
                        )
                    }
                    if (agent.soulMd.isNotBlank()) {
                        SuggestionChip(
                            onClick = {},
                            label = { Text("SOUL", style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.height(24.dp)
                        )
                    }
                    if (agent.profileMd.isNotBlank()) {
                        SuggestionChip(
                            onClick = {},
                            label = { Text("PROFILE", style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.height(24.dp)
                        )
                    }
                }
            }

            IconButton(onClick = onEdit) {
                Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.skill_edit))
            }
            IconButton(onClick = { showDeleteDialog = true }) {
                Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.common_delete))
            }
        }
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(stringResource(R.string.agent_delete_title)) },
            text = { Text(stringResource(R.string.agent_delete_notice, agent.name)) },
            confirmButton = {
                TextButton(onClick = {
                    onDelete()
                    showDeleteDialog = false
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}
