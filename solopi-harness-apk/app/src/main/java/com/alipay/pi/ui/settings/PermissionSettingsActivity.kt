package com.alipay.pi.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle

@AndroidEntryPoint
class PermissionSettingsActivity : AppCompatActivity() {

    private val viewModel: PermissionSettingsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                PermissionSettingsScreen(
                    viewModel = viewModel,
                    onBack = { finish() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Refresh is handled by Compose LifecycleResumeEffect
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionSettingsScreen(
    viewModel: PermissionSettingsViewModel,
    onBack: () -> Unit
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val storageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        scope.launch { viewModel.refreshAll() }
    }

    // 每次 resume 时刷新（从系统设置返回后自动更新权限状态）
    LifecycleResumeEffect(Unit) {
        scope.launch { viewModel.refreshAll() }
        onPauseOrDispose { /* no-op */ }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("权限管理") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            scope.launch { viewModel.refreshAll() }
                        },
                        enabled = !state.isRefreshing
                    ) {
                        if (state.isRefreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "刷新")
                        }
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
            // 顶部状态摘要
            PermissionSummaryCard(permissions = state.permissions)

            // 各权限项
            ConfigSection(title = "自动化权限") {
                for (perm in state.permissions) {
                    PermissionItemRow(
                        item = perm,
                        onAction = {
                            if (perm.id == PermissionSettingsViewModel.PERMISSION_LEGACY_STORAGE && perm.status != PermissionStatus.GRANTED) {
                                storageLauncher.launch(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE))
                            } else if (perm.id == PermissionSettingsViewModel.PERMISSION_LEGACY_STORAGE) {
                                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                            } else handlePermissionAction(context, perm, viewModel, scope)
                        }
                    )
                    if (perm.id == PermissionSettingsViewModel.PERMISSION_LEGACY_STORAGE && perm.status == PermissionStatus.DENIED) {
                        TextButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                        }) { Text("打开应用权限设置") }
                    }
                }
            }

            // Shell 功能测试
            ConfigSection(title = "Shell 功能测试") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "检测 Shell 命令可用性",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "验证 input/uiautomator/screencap 等命令是否可用",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(
                        onClick = {
                            scope.launch { viewModel.runShellTest() }
                        }
                    ) {
                        Text("开始测试")
                    }
                }

                // 显示测试结果
                state.shellTestResult?.let { result ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        )
                    ) {
                        Text(
                            text = result,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                        )
                    }
                }
            }

            // 使用说明
            ConfigSection(title = "说明") {
                Text(
                    text = """
                        |• 无障碍服务：核心权限，提供手势操作、UI树读取和截图能力
                        |• 本地 ADB 连接：通过 localhost:5555 连接本地 adbd，提供 tap/swipe/install 等操作，需要先执行 setprop service.adb.tcp.port 5555 && start adbd
                        |• Shell 执行：作为无障碍的回退方案，需要 root 或 userdebug 系统构建
                        |• 获取全部应用信息：允许查询所有已安装应用，phone_open_app 依赖此权限
                        |• 通知监听：用于读取和管理设备通知
                        |• 悬浮窗：用于在其他应用上层显示辅助界面
                        |• 修改系统设置：用于调整亮度、铃声等系统参数
                        |
                        |优先级：无障碍 > ADB > Shell 命令。无障碍不可用时自动回退到 ADB，ADB 不可用时回退到 Shell。
                        |获取全部应用信息未授权时，phone_open_app 只能打开 <queries> 中声明的应用。
                    """.trimMargin(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
fun PermissionSummaryCard(permissions: List<PermissionItem>) {
    val granted = permissions.count { it.status == PermissionStatus.GRANTED }
    val total = permissions.size

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (granted == total)
                Color(0xFFE8F5E9) // green tint
            else if (granted > 0)
                Color(0xFFFFF8E1) // yellow tint
            else
                Color(0xFFFFEBEE) // red tint
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (granted == total) Icons.Filled.CheckCircle
                else if (granted > 0) Icons.Filled.Warning
                else Icons.Filled.Error,
                contentDescription = null,
                tint = if (granted == total) Color(0xFF4CAF50)
                else if (granted > 0) Color(0xFFFF9800)
                else Color(0xFFF44336),
                modifier = Modifier.size(36.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = "$granted/$total 项权限已授权",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (granted == total) "所有权限已就绪"
                    else "${total - granted} 项权限需要授权",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
fun PermissionItemRow(
    item: PermissionItem,
    onAction: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (item.isOpenSystemPage) Modifier.clickable { onAction() } else Modifier),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 状态指示灯
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(
                            when (item.status) {
                                PermissionStatus.GRANTED -> Color(0xFF4CAF50)
                                PermissionStatus.DENIED -> Color(0xFFF44336)
                                PermissionStatus.CHECKING -> Color(0xFFFF9800)
                                PermissionStatus.UNKNOWN -> Color(0xFF9E9E9E)
                            }
                        )
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = item.label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = item.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 操作按钮
            if (item.isOpenSystemPage) {
                TextButton(onClick = onAction) {
                    Text(
                        text = if (item.status == PermissionStatus.GRANTED) "查看" else "开启",
                        fontSize = 13.sp
                    )
                }
            } else if (item.id == PermissionSettingsViewModel.PERMISSION_ADB
                && item.status != PermissionStatus.GRANTED) {
                // ADB 未连接时显示重试按钮
                TextButton(onClick = onAction) {
                    Text("重试", fontSize = 13.sp)
                }
            } else {
                // Shell 权限只显示状态，不能跳转
                Text(
                    text = when (item.status) {
                        PermissionStatus.GRANTED -> "可用"
                        PermissionStatus.DENIED -> "不可用"
                        PermissionStatus.CHECKING -> "检测中"
                        PermissionStatus.UNKNOWN -> "未知"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = when (item.status) {
                        PermissionStatus.GRANTED -> Color(0xFF4CAF50)
                        PermissionStatus.DENIED -> Color(0xFFF44336)
                        else -> Color(0xFF9E9E9E)
                    }
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier.padding(top = 10.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
        )
    }
}

/**
 * 处理权限操作（跳转到系统设置页）
 */
private fun handlePermissionAction(
    context: android.content.Context,
    perm: PermissionItem,
    viewModel: PermissionSettingsViewModel,
    scope: kotlinx.coroutines.CoroutineScope
) {
    when (perm.id) {
        PermissionSettingsViewModel.PERMISSION_ACCESSIBILITY -> {
            // 跳转到无障碍设置
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (e: Exception) {
                // fallback
                context.startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        PermissionSettingsViewModel.PERMISSION_NOTIFICATION -> {
            // 跳转到通知监听设置
            try {
                val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (e: Exception) {
                context.startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        PermissionSettingsViewModel.PERMISSION_OVERLAY -> {
            // 跳转到悬浮窗设置
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (e: Exception) {
                // Fallback: 跳转到应用详情页（部分国产 ROM 不支持 ACTION_MANAGE_OVERLAY_PERMISSION）
                try {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")
                    )
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    Toast.makeText(
                        context,
                        "请在应用详情中找到「显示在其他应用上层」并开启",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e2: Exception) {
                    context.startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
        }

        PermissionSettingsViewModel.PERMISSION_WRITE_SETTINGS -> {
            // 跳转到修改系统设置
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                )
                context.startActivity(intent)
            } catch (e: Exception) {
                context.startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        PermissionSettingsViewModel.PERMISSION_SHELL -> {
            // Shell 权限无法通过系统设置开启，提示用户
            Toast.makeText(
                context,
                "Shell 权限需要 root 或 userdebug 系统构建",
                Toast.LENGTH_LONG
            ).show()
        }

        PermissionSettingsViewModel.PERMISSION_QUERY_ALL_PACKAGES -> {
            // QUERY_ALL_PACKAGES 需要在应用详情页手动授予
            // 引导用户到应用详情页 → 高级 → 安装未知应用/所有文件访问权限 附近
            try {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                )
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                Toast.makeText(
                    context,
                    "请在应用详情页中授予「获取全部应用信息」权限",
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                context.startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        PermissionSettingsViewModel.PERMISSION_ADB -> {
            // ADB 未连接时尝试重新连接
            scope.launch {
                Toast.makeText(context, "正在重新连接 ADB…", Toast.LENGTH_SHORT).show()
                val success = viewModel.reconnectAdb()
                if (success) {
                    Toast.makeText(context, "ADB 连接成功", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "ADB 连接失败，请确认 5555 端口已开启", Toast.LENGTH_LONG).show()
                }
                viewModel.refreshAll()
            }
        }
    }
}
