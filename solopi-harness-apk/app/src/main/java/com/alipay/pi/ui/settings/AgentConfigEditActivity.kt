package com.alipay.pi.ui.settings

import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Message
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.alipay.pi.R
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class AgentConfigEditActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_AGENT_ID = "agent_id"
    }

    private val viewModel: AgentConfigEditViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val agentId = intent.getStringExtra(EXTRA_AGENT_ID)
        viewModel.loadAgent(agentId)

        setContent {
            MaterialTheme {
                AgentConfigEditScreen(
                    viewModel = viewModel,
                    isEditing = agentId != null,
                    onBack = { finish() }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentConfigEditScreen(
    viewModel: AgentConfigEditViewModel,
    isEditing: Boolean,
    onBack: () -> Unit
) {
    val name by viewModel.name.collectAsState()
    val description by viewModel.description.collectAsState()
    val agentsMd by viewModel.agentsMd.collectAsState()
    val soulMd by viewModel.soulMd.collectAsState()
    val profileMd by viewModel.profileMd.collectAsState()
    val isSaved by viewModel.isSaved.collectAsState()
    val loadedAgentId by viewModel.loadedAgentId.collectAsState()
    val context = LocalContext.current
    var subpage by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(isSaved) {
        if (isSaved) {
            Toast.makeText(context, R.string.agent_saved, Toast.LENGTH_SHORT).show()
            onBack()
        }
    }

    val agentId = loadedAgentId
    if (agentId != null && subpage != null) {
        BackHandler { subpage = null }
        when (subpage) {
            "knowledge" -> WechatKnowledgeScreen(agentId, name, onBack = { subpage = null })
            "replies" -> WechatReplySettingsScreen(agentId, name, onBack = { subpage = null })
        }
        return
    }

    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf(stringResource(R.string.agent_basics), "AGENTS", "SOUL", "PROFILE")

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isEditing) stringResource(R.string.agent_edit_title) else stringResource(R.string.agent_add_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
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
            // Tab row
            ScrollableTabRow(
                selectedTabIndex = selectedTab,
                modifier = Modifier.fillMaxWidth(),
                edgePadding = 16.dp
            ) {
                tabs.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = { Text(title, style = MaterialTheme.typography.labelLarge) }
                    )
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                when (selectedTab) {
                    0 -> BasicInfoTab(
                        name = name,
                        description = description,
                        onNameChanged = viewModel::onNameChanged,
                        onDescriptionChanged = viewModel::onDescriptionChanged,
                        showAgentSettings = agentId != null,
                        onKnowledge = { subpage = "knowledge" },
                        onWechatReplies = { subpage = "replies" },
                    )
                    1 -> MarkdownEditTab(
                        title = "AGENTS.md",
                        description = stringResource(R.string.agent_rules_description),
                        value = agentsMd,
                        onValueChange = viewModel::onAgentsMdChanged
                    )
                    2 -> MarkdownEditTab(
                        title = "SOUL.md",
                        description = stringResource(R.string.agent_soul_description),
                        value = soulMd,
                        onValueChange = viewModel::onSoulMdChanged
                    )
                    3 -> MarkdownEditTab(
                        title = "PROFILE.md",
                        description = stringResource(R.string.agent_profile_description),
                        value = profileMd,
                        onValueChange = viewModel::onProfileMdChanged
                    )
                }
            }

            // Save button
            Button(
                onClick = viewModel::save,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                Text(stringResource(R.string.common_save))
            }
        }
    }
}

@Composable
private fun BasicInfoTab(
    name: String,
    description: String,
    onNameChanged: (String) -> Unit,
    onDescriptionChanged: (String) -> Unit,
    showAgentSettings: Boolean,
    onKnowledge: () -> Unit,
    onWechatReplies: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = onNameChanged,
            label = { Text(stringResource(R.string.agent_name)) },
            placeholder = { Text(stringResource(R.string.agent_name_hint)) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        OutlinedTextField(
            value = description,
            onValueChange = onDescriptionChanged,
            label = { Text(stringResource(R.string.agent_description)) },
            placeholder = { Text(stringResource(R.string.agent_description_hint)) },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 4
        )

        if (showAgentSettings) {
            HorizontalDivider()
            ListItem(
                headlineContent = { Text(stringResource(R.string.agent_settings_knowledge)) },
                supportingContent = { Text(stringResource(R.string.agent_settings_knowledge_summary)) },
                leadingContent = { Icon(Icons.Filled.Description, contentDescription = null) },
                trailingContent = { Icon(Icons.Filled.ChevronRight, contentDescription = null) },
                modifier = Modifier.fillMaxWidth().clickable(onClick = onKnowledge),
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.messaging_entry)) },
                leadingContent = { Icon(Icons.Filled.Message, contentDescription = null) },
                trailingContent = { Icon(Icons.Filled.ChevronRight, contentDescription = null) },
                modifier = Modifier.fillMaxWidth().clickable(onClick = onWechatReplies),
            )
            HorizontalDivider()
        }

        // Help text
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            )
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = stringResource(R.string.agent_about_sections),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.agent_prompt_sections),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.agent_section_rules),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.agent_section_soul),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.agent_section_profile),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.agent_section_edit),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun MarkdownEditTab(
    title: String,
    description: String,
    value: String,
    onValueChange: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .heightIn(min = 300.dp),
            placeholder = { Text(stringResource(R.string.agent_markdown_hint)) },
            textStyle = MaterialTheme.typography.bodyMedium
        )
    }
}
