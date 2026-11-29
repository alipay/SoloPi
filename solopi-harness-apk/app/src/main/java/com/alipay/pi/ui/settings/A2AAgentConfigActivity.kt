package com.alipay.pi.ui.settings

import android.os.Bundle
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
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alipay.pi.a2a.A2AAgentCard
import com.alipay.pi.data.model.ModelProfile
import dagger.hilt.android.AndroidEntryPoint

/**
 * Configure the 6 A2A specialist agents independently: each can pin its own model profile and
 * edit its identity prompt. Non-LLM agents (Executor/Performance) only show identity (no model
 * knob, since they never call the LLM). Edits persist via [A2AAgentConfigViewModel] →
 * [com.alipay.pi.a2a.A2AAgentConfigStore].
 */
@AndroidEntryPoint
class A2AAgentConfigActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val viewModel: A2AAgentConfigViewModel by viewModels()
        setContent {
            MaterialTheme {
                A2AAgentConfigScreen(viewModel = viewModel, onBack = { finish() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun A2AAgentConfigScreen(viewModel: A2AAgentConfigViewModel, onBack: () -> Unit) {
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val toast by viewModel.toast.collectAsStateWithLifecycle()

    var editing by remember { mutableStateOf<Pair<A2AAgentCard, com.alipay.pi.a2a.A2AAgentConfigStore.Overrides>?>(null) }

    LaunchedEffect(toast) { if (toast != null) viewModel.consumeToast() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("多 Agent 配置") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text(
                    "A2A 专家 Agent 各自独立配置模型与身份。非 LLM Agent 不显示模型项。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
            }
            items(rows, key = { it.card.id }) { row ->
                SpecialistCard(
                    row = row,
                    usesLlm = viewModel.usesLlm(row.card.id),
                    onEdit = { editing = row.card to row.overrides }
                )
            }
        }
    }

    editing?.let { (card, ov) ->
        EditAgentDialog(
            card = card,
            profiles = profiles,
            usesLlm = viewModel.usesLlm(card.id),
            currentModelId = ov.modelProfileId,
            currentPrompt = ov.systemPrompt ?: "",
            onDismiss = { editing = null },
            onSave = { pid, prompt ->
                viewModel.setModel(card.id, pid)
                viewModel.setPrompt(card.id, prompt)
                editing = null
            }
        )
    }
}

@Composable
private fun SpecialistCard(
    row: A2AAgentConfigViewModel.AgentRow,
    usesLlm: Boolean,
    onEdit: () -> Unit
) {
    Card(onClick = onEdit, modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.SmartToy, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.size(8.dp))
                Text(row.card.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (usesLlm) {
                    AssistChip(onClick = {}, label = { Text("LLM", style = MaterialTheme.typography.labelSmall) })
                } else {
                    AssistChip(onClick = {}, label = { Text("确定性", style = MaterialTheme.typography.labelSmall) })
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(row.card.description, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(8.dp))
            // Model line
            val modelLine = if (!usesLlm) "模型：—（不调用 LLM）"
                else "模型：" + (row.profileName ?: "跟随全局")
            Text(modelLine, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
            // Identity line
            val idLine = if (row.overrides.systemPrompt.isNullOrBlank()) "身份：内置默认"
                else "身份：自定义提示词（${row.overrides.systemPrompt!!.length} 字）"
            Text(idLine, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun EditAgentDialog(
    card: A2AAgentCard,
    profiles: List<ModelProfile>,
    usesLlm: Boolean,
    currentModelId: String?,
    currentPrompt: String,
    onDismiss: () -> Unit,
    onSave: (profileId: String?, prompt: String) -> Unit
) {
    var selectedModelId by remember {
        mutableStateOf(currentModelId ?: "")  // "" = follow global
    }
    var prompt by remember { mutableStateOf(currentPrompt) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(card.name) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(card.description, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)

                if (usesLlm) {
                    Text("模型", style = MaterialTheme.typography.labelLarge)
                    // Follow-global chip
                    FilterChip(
                        selected = selectedModelId.isBlank(),
                        onClick = { selectedModelId = "" },
                        label = { Text("跟随全局") }
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        profiles.take(6).forEach { p ->
                            FilterChip(
                                selected = selectedModelId == p.id,
                                onClick = { selectedModelId = p.id },
                                label = { Text(p.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                Text("身份提示词", style = MaterialTheme.typography.labelLarge)
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("留空 = 使用内置默认身份") },
                    minLines = 3, maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(if (usesLlm && selectedModelId.isNotBlank()) selectedModelId else null, prompt)
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
