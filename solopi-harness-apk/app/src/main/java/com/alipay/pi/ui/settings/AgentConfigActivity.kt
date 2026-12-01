package com.alipay.pi.ui.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import com.alipay.pi.ui.navigation.SoloPiTheme
import com.alipay.pi.ui.navigation.WorkspaceTopBar
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
            SoloPiTheme {
                AgentConfigScreen(
                    viewModel = viewModel,
                    onBack = { finish() },
                    onAddAgent = {
                        startActivity(Intent(this, AgentConfigEditActivity::class.java))
                    },
                    onEditAgent = { agent, section ->
                        startActivity(
                            Intent(this, AgentConfigEditActivity::class.java).apply {
                                putExtra(AgentConfigEditActivity.EXTRA_AGENT_ID, agent.id)
                                putExtra(AgentConfigEditActivity.EXTRA_SECTION, section.name)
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
private fun AgentConfigScreen(
    viewModel: AgentConfigViewModel,
    onBack: () -> Unit,
    onAddAgent: () -> Unit,
    onEditAgent: (AgentConfig, AgentEditorSection) -> Unit
) {
    val agents by viewModel.agents.collectAsState()
    val activeAgentId by viewModel.activeAgentId.collectAsState()
    val orphanRules by viewModel.orphanRules.collectAsState()
    val operationError by viewModel.operationError.collectAsState()
    val context = LocalContext.current
    var assigning by remember { mutableStateOf<WechatReplyRule?>(null) }
    var deletingOrphan by remember { mutableStateOf<WechatReplyRule?>(null) }

    Scaffold(
        topBar = {
            WorkspaceTopBar(stringResource(R.string.settings_agent_config), onBack = onBack)
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Button(onClick = onAddAgent, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Add, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.agent_add_title))
                }
            }
            orphanRules?.takeIf { it.isNotEmpty() }?.let { orphans ->
                item {
                    Text(stringResource(R.string.agent_orphan_rules_title), style = MaterialTheme.typography.titleSmall)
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
            if (agents.isEmpty()) item {
                Text(stringResource(R.string.agent_list_empty), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(agents, key = { it.id }) { agent ->
                AgentConfigItem(
                    agent = agent,
                    isActive = agent.id == activeAgentId,
                    onSetActive = { viewModel.setActiveAgent(agent.id) },
                    onEdit = { section -> onEditAgent(agent, section) },
                    onDelete = { viewModel.deleteAgent(agent) }
                )
            }
            item {
                OutlinedCard(
                    onClick = { context.startActivity(Intent(context, A2AAgentConfigActivity::class.java)) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.agent_a2a_title), style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(R.string.agent_a2a_description), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(Icons.Filled.ChevronRight, contentDescription = null)
                    }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentConfigItem(
    agent: AgentConfig,
    isActive: Boolean,
    onSetActive: () -> Unit,
    onEdit: (AgentEditorSection) -> Unit,
    onDelete: () -> Unit
) {
    var showDeleteDialog by rememberSaveable { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }

    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surface,
        border = BorderStroke(1.dp, if (isActive) colors.primary else colors.outlineVariant),
    ) {
        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(shape = MaterialTheme.shapes.small, color = if (isActive) colors.primaryContainer else colors.surfaceContainerLow) {
                    Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.SmartToy, contentDescription = null, Modifier.size(20.dp),
                            tint = if (isActive) colors.primary else colors.onSurfaceVariant)
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(agent.name, style = MaterialTheme.typography.titleMedium)
                    if (isActive) {
                        Text(stringResource(R.string.model_profile_active), style = MaterialTheme.typography.labelMedium,
                            color = colors.primary)
                    }
                }
                Box {
                    IconButton(onClick = { showMenu = true }) {
                        Icon(Icons.Filled.MoreVert, stringResource(R.string.agent_more_actions, agent.name))
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.agent_delete_title), color = colors.error) },
                            onClick = { showMenu = false; showDeleteDialog = true },
                        )
                    }
                }
            }
            if (agent.description.isNotBlank()) {
                Text(agent.description, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (section in AgentEditorSection.files) {
                    OutlinedButton(
                        onClick = { onEdit(section) },
                        shape = MaterialTheme.shapes.small,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Text(section.fileName, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { onEdit(AgentEditorSection.BASICS) }) {
                    Text(stringResource(R.string.agent_edit_title))
                }
                if (!isActive) {
                    TextButton(onClick = onSetActive) { Text(stringResource(R.string.agent_make_active)) }
                }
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
