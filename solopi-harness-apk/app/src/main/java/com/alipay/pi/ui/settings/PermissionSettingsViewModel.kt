package com.alipay.pi.ui.settings

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import androidx.lifecycle.ViewModel
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.ShellExecutor
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.notification.NotificationListenerService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * 权限项数据模型
 */
data class PermissionItem(
    val id: String,
    val label: String,
    val description: String,
    val status: PermissionStatus,
    val canToggle: Boolean = false,       // 是否可以在应用内直接切换
    val isOpenSystemPage: Boolean = true,  // 是否需要跳转系统设置页
)

enum class PermissionStatus {
    GRANTED,    // 已授权
    DENIED,     // 未授权
    CHECKING,   // 检测中
    UNKNOWN     // 无法检测
}

data class PermissionSettingsState(
    val permissions: List<PermissionItem> = emptyList(),
    val isRefreshing: Boolean = false,
    val shellTestResult: String? = null,
)

@HiltViewModel
class PermissionSettingsViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context
) : ViewModel() {

    companion object {
        private const val TAG = "PermissionSettingsVM"
        const val PERMISSION_ACCESSIBILITY = "accessibility"
        const val PERMISSION_SHELL = "shell"
        const val PERMISSION_NOTIFICATION = "notification"
        const val PERMISSION_OVERLAY = "overlay"
        const val PERMISSION_WRITE_SETTINGS = "write_settings"
        const val PERMISSION_QUERY_ALL_PACKAGES = "query_all_packages"
        const val PERMISSION_ADB = "adb"
        const val PERMISSION_LEGACY_STORAGE = "legacy_storage"
    }

    private val _state = MutableStateFlow(PermissionSettingsState())
    val state: StateFlow<PermissionSettingsState> = _state.asStateFlow()

    @Inject lateinit var adbManager: AdbManager

    /**
     * 刷新所有权限状态
     */
    suspend fun refreshAll() {
        _state.value = _state.value.copy(isRefreshing = true)
        try {
            val permissions = listOf(
                checkAccessibility(),
                checkAdbConnection(),
                checkShellPermission(),
                checkQueryAllPackages(),
                checkNotificationPermission(),
                checkOverlayPermission(),
                checkWriteSettingsPermission(),
            ) + if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) listOf(checkLegacyStorage()) else emptyList()
            _state.value = _state.value.copy(permissions = permissions, isRefreshing = false)
        } catch (e: Exception) {
            Log.e(TAG, "refreshAll failed", e)
            _state.value = _state.value.copy(isRefreshing = false)
        }
    }

    private fun checkLegacyStorage(): PermissionItem {
        val granted = listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            .all { appContext.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        return PermissionItem(PERMISSION_LEGACY_STORAGE, "存储权限", "用于保存旧用例的截图、二维码和条码",
            if (granted) PermissionStatus.GRANTED else PermissionStatus.DENIED)
    }

    /**
     * 检测无障碍服务状态
     */
    private fun checkAccessibility(): PermissionItem {
        val running = AccessibilityCoreService.isRunning()
        return PermissionItem(
            id = PERMISSION_ACCESSIBILITY,
            label = "无障碍服务",
            description = if (running)
                "无障碍服务已开启，支持手势操作、UI树读取和截图"
            else
                "无障碍服务未开启，将使用 Shell 命令作为回退方案",
            status = if (running) PermissionStatus.GRANTED else PermissionStatus.DENIED,
            isOpenSystemPage = true,
        )
    }

    /**
     * 检测本地 ADB 连接状态（localhost:5555）
     */
    private fun checkAdbConnection(): PermissionItem {
        val state = adbManager.connectionState.value
        return when (state) {
            is AdbConnectionState.Connected -> PermissionItem(
                id = PERMISSION_ADB,
                label = "本地 ADB 连接",
                description = "ADB 已连接 localhost:5555，支持 tap/swipe/install 等操作",
                status = PermissionStatus.GRANTED,
                isOpenSystemPage = false,
            )
            is AdbConnectionState.Connecting -> PermissionItem(
                id = PERMISSION_ADB,
                label = "本地 ADB 连接",
                description = "正在连接 localhost:5555…",
                status = PermissionStatus.CHECKING,
                isOpenSystemPage = false,
            )
            is AdbConnectionState.Error -> PermissionItem(
                id = PERMISSION_ADB,
                label = "本地 ADB 连接",
                description = "ADB 连接失败: ${state.message}。请确认 adbd 已开启 5555 端口监听",
                status = PermissionStatus.DENIED,
                isOpenSystemPage = false,
            )
            is AdbConnectionState.Disconnected -> PermissionItem(
                id = PERMISSION_ADB,
                label = "本地 ADB 连接",
                description = "ADB 未连接 localhost:5555，部分自动化操作将回退到 Shell 模式。请确认 adbd 已开启 5555 端口监听",
                status = PermissionStatus.DENIED,
                isOpenSystemPage = false,
            )
        }
    }

    /**
     * 检测 Shell 执行权限（通过执行一个简单命令验证）
     */
    private suspend fun checkShellPermission(): PermissionItem {
        return try {
            val result = withContext(Dispatchers.IO) {
                ShellExecutor.execute("echo ok")
            }
            val granted = result.success && result.output.trim() == "ok"
            PermissionItem(
                id = PERMISSION_SHELL,
                label = "Shell 执行权限",
                description = if (granted)
                    "Shell 命令可用，支持 input tap/swipe/keyevent、screencap 等操作"
                else
                    "Shell 命令不可用，需要 root 或 userdebug 系统构建",
                status = if (granted) PermissionStatus.GRANTED else PermissionStatus.DENIED,
                isOpenSystemPage = false,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Shell permission check failed", e)
            PermissionItem(
                id = PERMISSION_SHELL,
                label = "Shell 执行权限",
                description = "无法检测 Shell 权限: ${e.message}",
                status = PermissionStatus.UNKNOWN,
                isOpenSystemPage = false,
            )
        }
    }

    /**
     * 检测通知权限 (Android 13+)
     */
    private fun checkNotificationPermission(): PermissionItem {
        return try {
            val notificationListenerEnabled = isNotificationListenerEnabled()
            Log.d(TAG, "checkNotificationPermission: enabled=$notificationListenerEnabled, isConnected=${NotificationListenerService.isConnected}")
            PermissionItem(
                id = PERMISSION_NOTIFICATION,
                label = "通知监听权限",
                description = if (notificationListenerEnabled)
                    "通知监听已开启，可以读取和操作通知"
                else
                    "通知监听未开启，无法读取通知内容",
                status = if (notificationListenerEnabled) PermissionStatus.GRANTED else PermissionStatus.DENIED,
                isOpenSystemPage = true,
            )
        } catch (e: Exception) {
            PermissionItem(
                id = PERMISSION_NOTIFICATION,
                label = "通知监听权限",
                description = "无法检测通知权限",
                status = PermissionStatus.UNKNOWN,
                isOpenSystemPage = true,
            )
        }
    }

    /**
     * 检测悬浮窗权限
     */
    private fun checkOverlayPermission(): PermissionItem {
        val granted = Settings.canDrawOverlays(appContext)
        return PermissionItem(
            id = PERMISSION_OVERLAY,
            label = "悬浮窗权限",
            description = if (granted)
                "已授权显示悬浮窗"
            else
                "未授权，无法在其他应用上层显示窗口",
            status = if (granted) PermissionStatus.GRANTED else PermissionStatus.DENIED,
            isOpenSystemPage = true,
        )
    }

    /**
     * 检测修改系统设置权限
     */
    private fun checkWriteSettingsPermission(): PermissionItem {
        val granted = Settings.System.canWrite(appContext)
        return PermissionItem(
            id = PERMISSION_WRITE_SETTINGS,
            label = "修改系统设置",
            description = if (granted)
                "已授权修改系统设置"
            else
                "未授权，无法修改系统亮度、铃声等设置",
            status = if (granted) PermissionStatus.GRANTED else PermissionStatus.DENIED,
            isOpenSystemPage = true,
        )
    }

    /**
     * 检测 QUERY_ALL_PACKAGES 权限（Android 11+ 包可见性）
     *
     * 此权限允许应用查询所有已安装应用，否则 PackageManager 的
     * getLaunchIntentForPackage / queryIntentActivities 等方法对未声明的包
     * 会返回 null / 空列表，导致 phone_open_app 无法打开其他应用。
     *
     * 检测方式：尝试查询一个已知存在但未在 <queries> 中声明的第三方应用包名，
     * 如果能查到说明权限已授予。
     */
    private fun checkQueryAllPackages(): PermissionItem {
        return try {
            // 使用一个常见但不常在 <queries> 中声明的包来检测
            // com.eg.android.AlipayGphone 是支付宝，通常不会在 queries 中
            val testPackages = listOf(
                "com.eg.android.AlipayGphone",  // 支付宝
                "com.tencent.mm",                // 微信
                "com.taobao.taobao",             // 淘宝
            )
            val pm = appContext.packageManager
            val canQuery = testPackages.any { pkg ->
                try {
                    // getApplicationInfo 在无 QUERY_ALL_PACKAGES 时会抛 NameNotFoundException
                    pm.getApplicationInfo(pkg, 0)
                    true
                } catch (e: Exception) {
                    false
                }
            }
            PermissionItem(
                id = PERMISSION_QUERY_ALL_PACKAGES,
                label = "获取全部应用信息",
                description = if (canQuery)
                    "已授权，可以查询和打开所有已安装应用"
                else
                    "未授权，无法查询其他应用（phone_open_app 将无法正常工作）",
                status = if (canQuery) PermissionStatus.GRANTED else PermissionStatus.DENIED,
                isOpenSystemPage = true,
            )
        } catch (e: Exception) {
            Log.w(TAG, "QUERY_ALL_PACKAGES check failed", e)
            PermissionItem(
                id = PERMISSION_QUERY_ALL_PACKAGES,
                label = "获取全部应用信息",
                description = "无法检测权限状态: ${e.message}",
                status = PermissionStatus.UNKNOWN,
                isOpenSystemPage = true,
            )
        }
    }

    /**
     * 检查通知监听器是否已启用
     */
    private fun isNotificationListenerEnabled(): Boolean {
        return NotificationListenerService.isNotificationListenerEnabled(appContext)
    }

    /**
     * 重新连接本地 ADB（用户手动触发）
     */
    suspend fun reconnectAdb(): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                Log.i(TAG, "Manual ADB reconnect triggered from permission settings")
                adbManager.connect(AdbManager.DEFAULT_HOST, AdbManager.DEFAULT_PORT)
                adbManager.isConnected
            } catch (e: Exception) {
                Log.e(TAG, "ADB reconnect failed", e)
                false
            }
        }
    }

    /**
     * 运行 Shell 功能测试（执行一组 shell 命令验证各功能是否可用）
     */
    suspend fun runShellTest(): String {
        _state.value = _state.value.copy(shellTestResult = null)
        return withContext(Dispatchers.IO) {
            val sb = StringBuilder()
            val tests = listOf(
                "input" to "echo 'input test ok'",           // 输入命令是否可用
                "uiautomator" to "which uiautomator",        // UI 自动化
                "screencap" to "which screencap",             // 截图
                "am" to "which am",                           // Activity Manager
                "pm" to "which pm",                           // Package Manager
                "settings" to "which settings",               // 系统设置读写
            )

            for ((name, cmd) in tests) {
                val result = ShellExecutor.execute(cmd)
                sb.append("$name: ${if (result.success) "可用" else "不可用"}\n")
            }

            // 测试实际功能
            val dumpResult = ShellExecutor.execute("uiautomator dump /dev/tty 2>/dev/null | head -c 200")
            sb.append("UI dump: ${if (dumpResult.success && dumpResult.output.startsWith("<")) "可用" else "不可用"}\n")

            val screenResult = ShellExecutor.execute("screencap -p /dev/null 2>&1; echo \$?")
            sb.append("截屏: ${if (screenResult.success && screenResult.output.trim() == "0") "可用" else "不可用"}\n")

            val result = sb.toString().trim()
            _state.value = _state.value.copy(shellTestResult = result)
            result
        }
    }
}
