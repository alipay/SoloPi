package com.alipay.pi.ui.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.alipay.pi.R
import com.alipay.pi.data.repository.SkillConfigRepository
import com.alipay.pi.skill.CustomSkill
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.SkillLoader
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.ui.navigation.SoloPiTheme
import com.alipay.pi.ui.navigation.WorkspacePanel
import com.alipay.pi.ui.navigation.WorkspaceTopBar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class SkillListActivity : AppCompatActivity() {

    @Inject lateinit var skillRegistry: SkillRegistry
    @Inject lateinit var skillConfigRepository: SkillConfigRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SoloPiTheme {
                SkillListScreen()
            }
        }
    }

    @Composable
    private fun SkillListScreen() {
        val skills by skillRegistry.skillListFlow.collectAsStateWithLifecycle()
        val disabledIds by skillConfigRepository.disabledSkillIdsFlow.collectAsStateWithLifecycle(initialValue = null)
        val groups = remember(skills) { skills.groupBy { it.category } }
        val categories = listOf("builtin", "mcp", "custom")
        var showAddMenu by remember { mutableStateOf(false) }
        var importing by remember { mutableStateOf(false) }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            topBar = {
                WorkspaceTopBar(
                    title = stringResource(R.string.skill_management_title),
                    onBack = { finish() },
                    actions = {
                        Box {
                            IconButton(onClick = { showAddMenu = true }, enabled = !importing) {
                                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.skill_add))
                            }
                            DropdownMenu(expanded = showAddMenu, onDismissRequest = { showAddMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.skill_add)) },
                                    onClick = { showAddMenu = false; openEditor() }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.skill_import_from_adb)) },
                                    onClick = {
                                        showAddMenu = false
                                        importing = true
                                        lifecycleScope.launch {
                                            try {
                                                importSkillsFromAdb()
                                            } finally {
                                                importing = false
                                            }
                                        }
                                    }
                                )
                            }
                        }
                    }
                )
            }
        ) { padding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item {
                    Text(
                        stringResource(R.string.skill_list_intro),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (skills.isEmpty()) {
                    item { Text(stringResource(R.string.skill_empty_list)) }
                }
                for (category in (categories + groups.keys).distinct()) {
                    val group = groups[category] ?: continue
                    item(key = category) {
                        val title = when (category) {
                            "builtin" -> stringResource(R.string.skill_category_builtin)
                            "mcp" -> stringResource(R.string.skill_category_mcp)
                            "custom" -> stringResource(R.string.skill_category_custom)
                            else -> category
                        }
                        WorkspacePanel(title = title) {
                            group.forEachIndexed { index, skill ->
                                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                key(skill.id) {
                                    SkillRow(
                                        skill = skill,
                                        enabled = disabledIds?.let { skill.id !in it },
                                        onToggle = { enabled ->
                                            lifecycleScope.launch { skillRegistry.setSkillEnabled(skill.id, enabled) }
                                        },
                                        onEdit = { openEditor(skill.id) },
                                        onDelete = { confirmDeleteSkill(skill) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun openEditor(skillId: String? = null) {
        startActivity(Intent(this, SkillEditActivity::class.java).apply {
            skillId?.let { putExtra(SkillEditActivity.EXTRA_SKILL_ID, it) }
        })
    }

    private fun confirmDeleteSkill(skill: Skill) {
        val managed = skill !is CustomSkill
        val message = if (managed) R.string.skill_disable_confirm_message else R.string.skill_delete_confirm_message
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.skill_delete_confirm_title)
            .setMessage(getString(message, skill.displayName))
            .setPositiveButton(R.string.skill_delete) { _, _ ->
                lifecycleScope.launch {
                    if (managed) {
                        skillRegistry.setSkillEnabled(skill.id, false)
                    } else {
                        skillRegistry.deleteCustomSkill(skill.id)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private suspend fun importSkillsFromAdb() {
        val count = skillRegistry.loadFromAdbImport(this)
        val dialog = MaterialAlertDialogBuilder(this).setPositiveButton(android.R.string.ok, null)
        if (count > 0) {
            dialog.setTitle(R.string.skill_import_success).setMessage(getString(R.string.skill_import_count, count))
        } else {
            val importPath = SkillLoader.getImportPath(this)
            val externalPath = SkillLoader.getExternalImportPath(this)
            dialog.setTitle(R.string.skill_import_none)
                .setMessage(getString(R.string.skill_import_instructions, importPath, externalPath))
        }
        dialog.show()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SkillRow(
    skill: Skill,
    enabled: Boolean?,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val toggleLabel = stringResource(R.string.skill_toggle_named, skill.displayName)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.weight(1f)
                    .heightIn(min = 48.dp)
                    .clickable(
                        onClickLabel = stringResource(if (expanded) R.string.skill_hide_details else R.string.skill_show_details)
                    ) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    skill.displayName,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleSmall
                )
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = enabled == true,
                enabled = enabled != null,
                onCheckedChange = onToggle,
                modifier = Modifier.semantics { contentDescription = toggleLabel }
            )
        }
        if (skill.description.isNotBlank()) {
            Text(
                skill.description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                Text(
                    stringResource(R.string.skill_details_id, skill.id),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val tools = remember(skill) { skill.getToolDefinitions().joinToString("\n") { it.name } }
                if (tools.isNotEmpty()) {
                    Text(
                        stringResource(R.string.skill_tools_label, "\n$tools"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (skill.isEditable || skill.isDeletable) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (skill.isEditable) TextButton(onClick = onEdit) { Text(stringResource(R.string.skill_edit)) }
                        if (skill.isDeletable) TextButton(onClick = onDelete) { Text(stringResource(R.string.skill_delete)) }
                    }
                }
            }
        }
    }
}
