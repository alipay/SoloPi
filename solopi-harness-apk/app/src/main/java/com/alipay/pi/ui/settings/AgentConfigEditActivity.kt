package com.alipay.pi.ui.settings

import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import com.alipay.pi.ui.navigation.SoloPiTheme
import com.alipay.pi.ui.navigation.WorkspaceTopBar
import com.alipay.pi.ui.navigation.WorkspacePanel
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Message
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.alipay.pi.R
import dagger.hilt.android.AndroidEntryPoint

internal enum class AgentEditorSection(val title: Int, val fileName: String = "") {
    BASICS(R.string.agent_basics),
    RULES(R.string.agent_rules_tab, "AGENTS.md"),
    SOUL(R.string.agent_soul_tab, "SOUL.md"),
    PROFILE(R.string.agent_profile_tab, "PROFILE.md");

    companion object {
        val files = listOf(RULES, SOUL, PROFILE)
    }
}

@AndroidEntryPoint
class AgentConfigEditActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_AGENT_ID = "agent_id"
        internal const val EXTRA_SECTION = "agent_editor_section"
    }

    private val viewModel: AgentConfigEditViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val agentId = intent.getStringExtra(EXTRA_AGENT_ID)
        val initialSection = AgentEditorSection.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_SECTION) }
            ?: AgentEditorSection.BASICS
        viewModel.loadAgent(agentId)

        setContent {
            SoloPiTheme {
                AgentConfigEditScreen(
                    viewModel = viewModel,
                    isEditing = agentId != null,
                    initialSection = initialSection,
                    onBack = { finish() }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AgentConfigEditScreen(
    viewModel: AgentConfigEditViewModel,
    isEditing: Boolean,
    initialSection: AgentEditorSection,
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

    var selectedSection by rememberSaveable(initialSection) { mutableStateOf(initialSection) }

    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            WorkspaceTopBar(stringResource(if (isEditing) R.string.agent_edit_title else R.string.agent_add_title), onBack = onBack)
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Button(onClick = viewModel::save, enabled = name.isNotBlank() && (!isEditing || agentId != null),
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(stringResource(R.string.common_save))
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
        ) {
            PrimaryScrollableTabRow(
                selectedTabIndex = selectedSection.ordinal,
                modifier = Modifier.fillMaxWidth(),
                edgePadding = 12.dp
            ) {
                AgentEditorSection.entries.forEach { section ->
                    Tab(
                        selected = selectedSection == section,
                        onClick = { selectedSection = section },
                        text = { Text(stringResource(section.title)) }
                    )
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                when (selectedSection) {
                    AgentEditorSection.BASICS -> BasicInfoTab(
                        name = name,
                        description = description,
                        onNameChanged = viewModel::onNameChanged,
                        onDescriptionChanged = viewModel::onDescriptionChanged,
                        showAgentSettings = agentId != null,
                        onKnowledge = { subpage = "knowledge" },
                        onWechatReplies = { subpage = "replies" },
                    )
                    AgentEditorSection.RULES -> MarkdownEditTab(
                        title = selectedSection.fileName,
                        description = stringResource(R.string.agent_rules_description),
                        value = agentsMd,
                        onValueChange = viewModel::onAgentsMdChanged
                    )
                    AgentEditorSection.SOUL -> MarkdownEditTab(
                        title = selectedSection.fileName,
                        description = stringResource(R.string.agent_soul_description),
                        value = soulMd,
                        onValueChange = viewModel::onSoulMdChanged
                    )
                    AgentEditorSection.PROFILE -> MarkdownEditTab(
                        title = selectedSection.fileName,
                        description = stringResource(R.string.agent_profile_description),
                        value = profileMd,
                        onValueChange = viewModel::onProfileMdChanged
                    )
                }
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
        WorkspacePanel {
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
                minLines = 3,
                maxLines = 8
            )
        }

        if (showAgentSettings) {
            OutlinedCard(colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.agent_settings_knowledge)) },
                    supportingContent = { Text(stringResource(R.string.agent_settings_knowledge_summary)) },
                    leadingContent = { Icon(Icons.Filled.Description, contentDescription = null) },
                    trailingContent = { Icon(Icons.Filled.ChevronRight, contentDescription = null) },
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onKnowledge),
                )
                HorizontalDivider()
                ListItem(
                    headlineContent = { Text(stringResource(R.string.messaging_entry)) },
                    leadingContent = { Icon(Icons.Filled.Message, contentDescription = null) },
                    trailingContent = { Icon(Icons.Filled.ChevronRight, contentDescription = null) },
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onWechatReplies),
                )
            }
        }

        Text(stringResource(R.string.agent_prompt_sections), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        WorkspacePanel(title) {
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            minLines = 8,
            maxLines = 18,
            placeholder = { Text(stringResource(R.string.agent_markdown_hint)) },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
        )
    }
}
