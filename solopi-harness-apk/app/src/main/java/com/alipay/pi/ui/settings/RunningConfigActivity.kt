package com.alipay.pi.ui.settings

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.alipay.pi.data.model.*
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class RunningConfigActivity : AppCompatActivity() {

    private val viewModel: RunningConfigViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                RunningConfigScreen(
                    viewModel = viewModel,
                    onBack = { finish() }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RunningConfigScreen(
    viewModel: RunningConfigViewModel,
    onBack: () -> Unit
) {
    val config by viewModel.runningConfig.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("运行配置") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // ReAct Agent
            ConfigSection(title = "ReAct Agent") {
                ConfigIntItem(label = "最大迭代次数", value = config.maxIters, onValueChange = { viewModel.updateConfig { c -> c.copy(maxIters = it) } })
                ConfigSwitchItem(label = "文本自动续写", description = "模型返回纯文本时自动注入续写提示", checked = config.autoContinueOnTextOnly, onCheckedChange = { viewModel.updateConfig { c -> c.copy(autoContinueOnTextOnly = it) } })
                ConfigFloatItem(label = "Shell 命令超时 (秒)", value = config.shellCommandTimeout, onValueChange = { viewModel.updateConfig { c -> c.copy(shellCommandTimeout = it) } })
                ConfigTextItem(label = "Shell 可执行文件路径", value = config.shellCommandExecutable, onValueChange = { viewModel.updateConfig { c -> c.copy(shellCommandExecutable = it) } })
            }

            // LLM Auto-Retry
            ConfigSection(title = "LLM 自动重试") {
                ConfigSwitchItem(label = "启用自动重试", checked = config.llmRetryEnabled, onCheckedChange = { viewModel.updateConfig { c -> c.copy(llmRetryEnabled = it) } })
                ConfigIntItem(label = "最大重试次数", value = config.llmMaxRetries, onValueChange = { viewModel.updateConfig { c -> c.copy(llmMaxRetries = it) } })
                ConfigFloatItem(label = "退避基数 (秒)", value = config.llmBackoffBase, onValueChange = { viewModel.updateConfig { c -> c.copy(llmBackoffBase = it) } })
                ConfigFloatItem(label = "退避上限 (秒)", value = config.llmBackoffCap, onValueChange = { viewModel.updateConfig { c -> c.copy(llmBackoffCap = it) } })
            }

            // LLM Rate Limiter
            ConfigSection(title = "LLM 速率限制") {
                ConfigIntItem(label = "最大并发数", value = config.llmMaxConcurrent, onValueChange = { viewModel.updateConfig { c -> c.copy(llmMaxConcurrent = it) } })
                ConfigIntItem(label = "每分钟最大查询数", description = "0 = 不限制", value = config.llmMaxQpm, onValueChange = { viewModel.updateConfig { c -> c.copy(llmMaxQpm = it) } })
                ConfigFloatItem(label = "429 暂停 (秒)", value = config.llmRateLimitPause, onValueChange = { viewModel.updateConfig { c -> c.copy(llmRateLimitPause = it) } })
                ConfigFloatItem(label = "速率抖动 (秒)", value = config.llmRateLimitJitter, onValueChange = { viewModel.updateConfig { c -> c.copy(llmRateLimitJitter = it) } })
                ConfigFloatItem(label = "获取槽位超时 (秒)", value = config.llmAcquireTimeout, onValueChange = { viewModel.updateConfig { c -> c.copy(llmAcquireTimeout = it) } })
            }

            // Context Management
            ConfigSection(title = "上下文管理") {
                ConfigIntItem(label = "最大输入长度", value = config.maxInputLength, onValueChange = { viewModel.updateConfig { c -> c.copy(maxInputLength = it) } })
                ConfigIntItem(label = "历史最大长度", value = config.historyMaxLength, onValueChange = { viewModel.updateConfig { c -> c.copy(historyMaxLength = it) } })
                ConfigTextItem(label = "上下文管理后端", value = config.contextManagerBackend, onValueChange = { viewModel.updateConfig { c -> c.copy(contextManagerBackend = it) } })

                // Light Context Config
                ConfigSection(title = "Light 上下文配置") {
                    ConfigTextItem(label = "对话路径", value = config.lightContextConfig.dialogPath, onValueChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(dialogPath = it)) } })
                    ConfigFloatItem(label = "Token 估计除数", value = config.lightContextConfig.tokenCountEstimateDivisor, onValueChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(tokenCountEstimateDivisor = it)) } })

                    ConfigSection(title = "上下文压缩") {
                        ConfigSwitchItem(label = "启用压缩", checked = config.lightContextConfig.contextCompactConfig.enabled, onCheckedChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(contextCompactConfig = c.lightContextConfig.contextCompactConfig.copy(enabled = it))) } })
                        ConfigFloatItem(label = "压缩触发比例", value = config.lightContextConfig.contextCompactConfig.compactThresholdRatio, onValueChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(contextCompactConfig = c.lightContextConfig.contextCompactConfig.copy(compactThresholdRatio = it))) } })
                        ConfigFloatItem(label = "保留比例", value = config.lightContextConfig.contextCompactConfig.reserveThresholdRatio, onValueChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(contextCompactConfig = c.lightContextConfig.contextCompactConfig.copy(reserveThresholdRatio = it))) } })
                        ConfigSwitchItem(label = "压缩时含思考块", checked = config.lightContextConfig.contextCompactConfig.compactWithThinkingBlock, onCheckedChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(contextCompactConfig = c.lightContextConfig.contextCompactConfig.copy(compactWithThinkingBlock = it))) } })
                    }

                    ConfigSection(title = "工具结果裁剪") {
                        ConfigSwitchItem(label = "启用裁剪", checked = config.lightContextConfig.toolResultPruningConfig.enabled, onCheckedChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(toolResultPruningConfig = c.lightContextConfig.toolResultPruningConfig.copy(enabled = it))) } })
                        ConfigIntItem(label = "保留最近 N 条", value = config.lightContextConfig.toolResultPruningConfig.pruningRecentN, onValueChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(toolResultPruningConfig = c.lightContextConfig.toolResultPruningConfig.copy(pruningRecentN = it))) } })
                        ConfigIntItem(label = "旧消息最大字节数", value = config.lightContextConfig.toolResultPruningConfig.pruningOldMsgMaxBytes, onValueChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(toolResultPruningConfig = c.lightContextConfig.toolResultPruningConfig.copy(pruningOldMsgMaxBytes = it))) } })
                        ConfigIntItem(label = "新消息最大字节数", value = config.lightContextConfig.toolResultPruningConfig.pruningRecentMsgMaxBytes, onValueChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(toolResultPruningConfig = c.lightContextConfig.toolResultPruningConfig.copy(pruningRecentMsgMaxBytes = it))) } })
                        ConfigIntItem(label = "离线保留天数", value = config.lightContextConfig.toolResultPruningConfig.offloadRetentionDays, onValueChange = { viewModel.updateConfig { c -> c.copy(lightContextConfig = c.lightContextConfig.copy(toolResultPruningConfig = c.lightContextConfig.toolResultPruningConfig.copy(offloadRetentionDays = it))) } })
                    }
                }
            }

            // Auto Title
            ConfigSection(title = "自动标题") {
                ConfigSwitchItem(label = "启用自动标题", checked = config.autoTitleConfig.enabled, onCheckedChange = { viewModel.updateConfig { c -> c.copy(autoTitleConfig = c.autoTitleConfig.copy(enabled = it)) } })
                ConfigFloatItem(label = "超时 (秒)", value = config.autoTitleConfig.timeoutSeconds, onValueChange = { viewModel.updateConfig { c -> c.copy(autoTitleConfig = c.autoTitleConfig.copy(timeoutSeconds = it)) } })
            }

            // Long-term Memory
            ConfigSection(title = "长期记忆") {
                ConfigTextItem(label = "记忆管理后端", value = config.memoryManagerBackend, onValueChange = { viewModel.updateConfig { c -> c.copy(memoryManagerBackend = it) } })
                ConfigTextItem(label = "每日记忆目录", value = config.dailyMemoryDir, onValueChange = { viewModel.updateConfig { c -> c.copy(dailyMemoryDir = it) } })

                ConfigSection(title = "RemeLight 记忆配置") {
                    ConfigSwitchItem(label = "压缩时摘要", checked = config.remeLightMemoryConfig.summarizeWhenCompact, onCheckedChange = { viewModel.updateConfig { c -> c.copy(remeLightMemoryConfig = c.remeLightMemoryConfig.copy(summarizeWhenCompact = it)) } })
                    ConfigTextItem(label = "Dream Cron", value = config.remeLightMemoryConfig.dreamCron, onValueChange = { viewModel.updateConfig { c -> c.copy(remeLightMemoryConfig = c.remeLightMemoryConfig.copy(dreamCron = it)) } })
                    ConfigSwitchItem(label = "启动时重建索引", checked = config.remeLightMemoryConfig.rebuildMemoryIndexOnStart, onCheckedChange = { viewModel.updateConfig { c -> c.copy(remeLightMemoryConfig = c.remeLightMemoryConfig.copy(rebuildMemoryIndexOnStart = it)) } })
                    ConfigSwitchItem(label = "递归文件监控", checked = config.remeLightMemoryConfig.recursiveFileWatcher, onCheckedChange = { viewModel.updateConfig { c -> c.copy(remeLightMemoryConfig = c.remeLightMemoryConfig.copy(recursiveFileWatcher = it)) } })

                    ConfigSection(title = "自动记忆搜索") {
                        ConfigSwitchItem(label = "启用", checked = config.remeLightMemoryConfig.autoMemorySearchConfig.enabled, onCheckedChange = { viewModel.updateConfig { c -> c.copy(remeLightMemoryConfig = c.remeLightMemoryConfig.copy(autoMemorySearchConfig = c.remeLightMemoryConfig.autoMemorySearchConfig.copy(enabled = it))) } })
                        ConfigIntItem(label = "最大结果数", value = config.remeLightMemoryConfig.autoMemorySearchConfig.maxResults, onValueChange = { viewModel.updateConfig { c -> c.copy(remeLightMemoryConfig = c.remeLightMemoryConfig.copy(autoMemorySearchConfig = c.remeLightMemoryConfig.autoMemorySearchConfig.copy(maxResults = it))) } })
                        ConfigFloatItem(label = "最低分数", value = config.remeLightMemoryConfig.autoMemorySearchConfig.minScore, onValueChange = { viewModel.updateConfig { c -> c.copy(remeLightMemoryConfig = c.remeLightMemoryConfig.copy(autoMemorySearchConfig = c.remeLightMemoryConfig.autoMemorySearchConfig.copy(minScore = it))) } })
                    }
                }
            }

            // Tool Execution
            ConfigSection(title = "工具执行级别") {
                ConfigTextItem(label = "审批级别", description = "可选: STRICT, SMART, AUTO, OFF", value = config.approvalLevel, onValueChange = { viewModel.updateConfig { c -> c.copy(approvalLevel = it) } })
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
fun ConfigSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
fun ConfigSwitchItem(
    label: String,
    description: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = label, style = MaterialTheme.typography.bodyMedium)
                if (description != null) {
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
        Divider(modifier = Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

@Composable
fun ConfigIntItem(
    label: String,
    description: String? = null,
    value: Int,
    onValueChange: (Int) -> Unit
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        if (description != null) {
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        OutlinedTextField(
            value = text,
            onValueChange = { newText ->
                text = newText
                newText.toIntOrNull()?.let { onValueChange(it) }
            },
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium
        )
        Divider(modifier = Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

@Composable
fun ConfigFloatItem(
    label: String,
    description: String? = null,
    value: Float,
    onValueChange: (Float) -> Unit
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        if (description != null) {
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        OutlinedTextField(
            value = text,
            onValueChange = { newText ->
                text = newText
                newText.toFloatOrNull()?.let { onValueChange(it) }
            },
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium
        )
        Divider(modifier = Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

@Composable
fun ConfigTextItem(
    label: String,
    description: String? = null,
    value: String,
    onValueChange: (String) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        if (description != null) {
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium
        )
        Divider(modifier = Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}
