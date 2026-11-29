package com.alipay.pi.ui.settings

import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alipay.pi.a2a.A2AEndpointConfig
import com.alipay.pi.BuildConfig
import dagger.hilt.android.AndroidEntryPoint

/**
 * Manage remote A2A agent endpoints (add / edit / delete / test connectivity).
 * Endpoints are persisted via [A2AEndpointRepository] and auto-synced into the
 * [com.alipay.pi.a2a.A2ARegistry] by [com.alipay.pi.a2a.A2ARemoteWiring].
 */
@AndroidEntryPoint
class A2AEndpointActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val viewModel: A2AEndpointViewModel by viewModels()
        setContent {
            MaterialTheme {
                A2AEndpointScreen(viewModel = viewModel, onBack = { finish() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun A2AEndpointScreen(viewModel: A2AEndpointViewModel, onBack: () -> Unit) {
    val endpoints by viewModel.endpoints.collectAsStateWithLifecycle()
    val toast by viewModel.toast.collectAsStateWithLifecycle()
    val testResult by viewModel.testResult.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var showAddDialog by remember { mutableStateOf(false) }
    var editingEndpoint by remember { mutableStateOf<A2AEndpointConfig?>(null) }
    var deletingEndpoint by remember { mutableStateOf<A2AEndpointConfig?>(null) }

    LaunchedEffect(toast) {
        toast?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("远程 Agent 管理") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showAddDialog = true }) {
                Icon(Icons.Filled.Add, contentDescription = "添加端点")
            }
        }
    ) { padding ->
        if (endpoints.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    Icons.Filled.Computer,
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    "暂无远程端点",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "点击 + 添加 CodeFuse 或其他远程 A2A Agent",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    Text(
                        "远程 A2A Agent 端点，手机可通过聊天向远程 Agent 发送任务。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                }
                items(endpoints, key = { it.agentId }) { ep ->
                    EndpointCard(
                        endpoint = ep,
                        onEdit = { editingEndpoint = ep },
                        onDelete = { deletingEndpoint = ep }
                    )
                }
            }
        }
    }

    // Add dialog
    if (showAddDialog) {
        EndpointEditDialog(
            initial = null,
            onDismiss = { showAddDialog = false },
            onSave = { cfg, token ->
                viewModel.addEndpoint(cfg, token)
                showAddDialog = false
            },
            onTest = { agentId, url, headers, token ->
                viewModel.testConnection(agentId, url, headers, token)
            },
            testResult = testResult,
            onClearTest = { viewModel.clearTestResult() }
        )
    }

    // Edit dialog
    editingEndpoint?.let { ep ->
        EndpointEditDialog(
            initial = ep,
            onDismiss = { editingEndpoint = null },
            onSave = { cfg, token ->
                viewModel.updateEndpoint(cfg, token)
                editingEndpoint = null
            },
            onTest = { agentId, url, headers, token ->
                viewModel.testConnection(agentId, url, headers, token)
            },
            testResult = testResult,
            onClearTest = { viewModel.clearTestResult() },
            onClearCredential = {
                viewModel.clearCredential(ep.agentId)
                editingEndpoint = null
            }
        )
    }

    // Delete confirm
    deletingEndpoint?.let { ep ->
        AlertDialog(
            onDismissRequest = { deletingEndpoint = null },
            title = { Text("删除端点") },
            text = { Text("确定要删除「${ep.name}」吗？") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removeEndpoint(ep.agentId)
                    deletingEndpoint = null
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deletingEndpoint = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun EndpointCard(
    endpoint: A2AEndpointConfig,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Computer, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    endpoint.name,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                AssistChip(
                    onClick = {},
                    label = { Text(endpoint.role, style = MaterialTheme.typography.labelSmall) }
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                endpoint.url,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            if (endpoint.agentId.isNotBlank()) {
                Text(
                    "ID: ${endpoint.agentId}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                IconButton(onClick = onEdit) {
                    Icon(Icons.Filled.Edit, contentDescription = "编辑", modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Filled.Delete, contentDescription = "删除", modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun EndpointEditDialog(
    initial: A2AEndpointConfig?,
    onDismiss: () -> Unit,
    onSave: (A2AEndpointConfig, developmentBearer: String) -> Unit,
    onTest: (agentId: String, url: String, headers: Map<String, String>, developmentBearer: String) -> Unit,
    testResult: A2AEndpointViewModel.TestResult?,
    onClearTest: () -> Unit,
    onClearCredential: (() -> Unit)? = null
) {
    var agentId by remember { mutableStateOf(initial?.agentId ?: "") }
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var url by remember { mutableStateOf(initial?.url ?: "") }
    var role by remember { mutableStateOf(initial?.role ?: "orchestrator") }
    var desc by remember { mutableStateOf(initial?.description ?: "") }
    var token by remember { mutableStateOf("") }

    LaunchedEffect(Unit) { onClearTest() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "添加远程端点" else "编辑端点") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = agentId,
                    onValueChange = { agentId = it },
                    label = { Text("Agent ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = initial == null  // can't change id after creation
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; onClearTest() },
                    label = { Text("URL（如 https://agent.example.com/a2a）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it; onClearTest() },
                    label = {
                        Text(
                            when {
                                !BuildConfig.DEBUG -> "生产凭据由设备配对下发"
                                initial?.hasCredential == true -> "开发 Bearer（留空保留）"
                                else -> "开发 Bearer（可选）"
                            }
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = BuildConfig.DEBUG,
                    visualTransformation = PasswordVisualTransformation()
                )
                OutlinedTextField(
                    value = role,
                    onValueChange = { role = it },
                    label = { Text("角色") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = desc,
                    onValueChange = { desc = it },
                    label = { Text("描述 (可选)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // Test connection result
                testResult?.let { result ->
                    Spacer(Modifier.height(4.dp))
                    if (result.success) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.CheckCircle, contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(4.dp))
                            Column {
                                Text("连接成功！", style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary)
                                Text("${result.agentName} (${result.agentId})",
                                    style = MaterialTheme.typography.bodySmall)
                                if (result.capabilities.isNotEmpty()) {
                                    Text("能力: ${result.capabilities.joinToString()}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Error, contentDescription = null,
                                tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(4.dp))
                            Text("连接失败: ${result.error}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row {
                if (BuildConfig.DEBUG && initial?.hasCredential == true && onClearCredential != null) {
                    TextButton(onClick = onClearCredential) {
                        Text("清除凭据")
                    }
                }
                TextButton(onClick = { onTest(agentId, url, initial?.headers.orEmpty(), token) }) {
                    Text("测试连接")
                }
                TextButton(
                    onClick = {
                        val id = agentId.ifBlank { name.lowercase().replace(" ", "-") }
                        onSave(
                            A2AEndpointConfig(
                                agentId = id,
                                name = name.ifBlank { id },
                                url = url,
                                role = role.ifBlank { "orchestrator" },
                                description = desc,
                                headers = initial?.headers.orEmpty(),
                                hasCredential = initial?.hasCredential ?: false
                            ),
                            token
                        )
                    },
                    enabled = url.isNotBlank()
                ) { Text("保存") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
