package com.alipay.pi.skill.builtin

import android.accessibilityservice.AccessibilityService
import android.content.pm.ApplicationInfo
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import com.alipay.pi.data.repository.ScreenRecordingRepository
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.AdbResult
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.GestureController
import com.alipay.pi.service.accessibility.GeneratedCodeSupport
import com.alipay.pi.service.accessibility.PhoneActionSupport
import com.alipay.pi.service.accessibility.ScreenCaptureService
import com.alipay.pi.service.accessibility.ShellExecutor
import com.alipay.pi.service.accessibility.ToastEventTracker
import com.alipay.pi.service.accessibility.ToastMatchMode
import com.alipay.pi.service.accessibility.UIQuerier
import com.alipay.pi.service.accessibility.UiClickMatcher
import com.alipay.pi.service.accessibility.SecondaryTextInputResult
import com.alipay.pi.service.accessibility.setSecondaryFocusedText
import com.alipay.pi.service.accessibility.UiTreeExtractor
import com.alipay.pi.service.accessibility.LocalScreenOcr
import com.alipay.pi.service.accessibility.OcrStatus
import com.alipay.pi.service.accessibility.observeOcrWindows
import com.alipay.pi.service.accessibility.inspectOcrWindows
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryCropObservation
import com.alipay.pi.service.display.SecondaryObservationKind
import com.alipay.pi.service.display.SecondaryPasteResult
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.skill.requiring
import com.alipay.pi.skill.requiringIfMissing
import com.alipay.pi.testing.LocalImageMatcher
import com.alipay.pi.testing.ImageTemplateLimits
import com.alipay.pi.testing.TestOperationGate
import com.alipay.pi.ui.MainActivity
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.zxing.MultiFormatWriter
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

/**
 * Built-in skill: Phone automation via accessibility service with ADB fallback.
 *
 * Execution strategy: **accessibility-first, ADB-fallback, shell-last-resort**.
 * - When the accessibility service is running, gestures and UI queries use
 *   the accessibility API (more reliable, no special permissions needed).
 * - When the accessibility service is NOT running but ADB is connected,
 *   ADB shell commands are used as fallback (works on production builds
 *   via WiFi ADB, no root required).
 * - When neither accessibility nor ADB is available, the local ShellExecutor
 *   is used as a last resort (requires root/shell or userdebug build).
 *
 * The `phone_shell` tool enforces a command allowlist and shell injection
 * detection to prevent unsafe command execution.
 */
internal fun permissionRootMatchesActiveWindow(rootWindowId: Int, activeWindowIds: List<Int>): Boolean =
    activeWindowIds.size <= 1 && (activeWindowIds.isEmpty() || activeWindowIds.single() == rootWindowId)

class PhoneAutomationSkill(
    private val context: Context,
    private val adbFallbackExecutor: AdbFallbackExecutor? = null,
    private val settingsRepository: SoloPiSettingsRepository? = null,
    private val toastEventTracker: ToastEventTracker = ToastEventTracker(),
    private val screenRecordingRepository: ScreenRecordingRepository? = null,
    private val gestureController: GestureController = GestureController(),
    private val operationGate: TestOperationGate? = null,
    private val swipeAccessibilityAvailable: () -> Boolean = AccessibilityCoreService::isRunning
) : Skill {

    override val id = "builtin_phone_automation"
    override val displayName = "手机自动化"
    override val description = "通过无障碍服务自动化手机操作，支持点击、滑动、输入、截图、打开应用、执行 shell 命令等。执行优先级：无障碍 → ADB → shell。需开启无障碍服务或连接 ADB 获得最佳体验。"

    private val uiQuerier = UIQuerier()
    private val uiTreeExtractor = UiTreeExtractor()
    private val screenCaptureService = ScreenCaptureService()
    private val localScreenOcr = LocalScreenOcr()
    private val secondaryActionMutex = Mutex()

    companion object {
        private const val TAG = "PhoneAutomationSkill"
        private val READ_ONLY_TOOLS = setOf(
            "check_accessibility_status", "phone_adb_status", "phone_wait_for_element",
            "phone_assert_toast", "phone_get_ui_tree", "phone_get_element", "phone_screenshot",
            "phone_read_screen_text", "phone_find_image", "phone_assert_image", "phone_wait_for_image", "phone_list_apps", "phone_wait"
        )
        private const val ADB_SHELL_TIMEOUT_MS = 30_000L
        private const val ADB_SHELL_MAX_OUTPUT = 8000
        private const val MAX_IMAGE_TEMPLATE_BASE64_CHARS = ImageTemplateLimits.MAX_BASE64_CHARS
        private const val MAX_IMAGE_TEMPLATE_BYTES = ImageTemplateLimits.MAX_ENCODED_BYTES
        private const val MAX_IMAGE_TEMPLATE_PIXELS = ImageTemplateLimits.MAX_TEMPLATE_PIXELS
        private const val MAX_IMAGE_SCREEN_PIXELS = ImageTemplateLimits.MAX_SCREEN_PIXELS
        private const val MAX_IMAGE_MATCH_EDGE = 1920
        private const val DEFAULT_IMAGE_MATCH_THRESHOLD = 0.95
        private const val IMAGE_SCREENSHOT_ATTEMPTS = 4
        private const val IMAGE_SCREENSHOT_RETRY_DELAY_MS = 600L
        private const val MAX_SCROLL_FIND_ATTEMPTS = 20
        private const val SCROLL_FIND_SETTLE_MS = 300L
        private const val LEGACY_SCROLL_FIND_SETTLE_MS = 1_500L
        private const val REPLAY_NODE_HIGHLIGHT_MS = 500L

        private val SECONDARY_TOOLS = setOf(
            "phone_click", "phone_long_click", "phone_swipe", "phone_multi_click", "phone_gesture", "phone_pinch",
            "phone_click_element", "phone_click_if_exists", "phone_wait_for_element", "phone_handle_alert",
            "phone_input_text", "phone_input_text_at", "phone_scroll", "phone_get_ui_tree", "phone_get_element", "phone_focus_element",
            "phone_screenshot", "phone_read_screen_text", "phone_find_image", "phone_assert_image", "phone_click_image", "phone_open_app",
            "phone_open_scheme", "phone_press_enter", "phone_press_back", "phone_hide_keyboard"
        )
        // Allowlist of safe command prefixes for phone_shell / ADB shell.
        private val ALLOWED_ADB_COMMANDS = listOf(
            // System info
            "dumpsys", "getprop", "cat /proc/", "cat /sys/", "df", "free", "top -", "ps",
            "id", "uname", "hostname", "uptime", "date",
            // Package management
            "pm list", "pm path", "pm dump", "pm resolve-activity", "pm clear", "install", "uninstall",
            // Activity & service management
            "am start", "am startservice", "am stopservice", "am force-stop",
            "am broadcast", "am send-trim-memory",
            // Input (key events, taps, swipes, text)
            "input keyevent", "input tap", "input swipe", "input text", "input press",
            // Settings
            "settings get", "settings list", "settings put",
            // Content provider queries
            "content query", "content read",
            // Network info
            "ip addr", "ip route", "ip link", "ifconfig", "netstat",
            // Screenshot / screen record
            "screencap", "screenrecord",
            // UI automation & testing
            "uiautomator", "monkey",
            // Clipboard (via our own broadcast)
            "am broadcast -a com.alipay.pi.SET_CLIPBOARD",
            // Logcat
            "logcat",
            // WM (display management)
            "wm",
            // Other safe reads
            "ls", "stat", "file", "head", "tail", "wc", "find", "which", "echo",
            "pwd", "whoami", "printenv", "env",
            // Service calls (read-only)
            "service call", "service list"
        )

        // Patterns that indicate shell metacharacters / injection attempts
        private val SHELL_INJECTION_PATTERNS = listOf(
            ";", "|", "&&", "||", "$(", "`", ">", ">>", "\${", "sh -c", "bash -c"
        )

        private val SCREEN_RECORDING_ACTION_TOOLS = setOf(
            "phone_click",
            "phone_long_click",
            "phone_long_click_element",
            "phone_multi_click_element",
            "phone_long_click_image",
            "phone_multi_click_image",
            "phone_click_element_at",
            "phone_click_image_at",
            "phone_click_element_if_exists_at",
            "phone_click_image_if_exists",
            "phone_swipe",
            "phone_multi_click",
            "phone_gesture",
            "phone_recorded_multi_touch",
            "phone_pinch",
            "phone_click_element",
            "phone_click_image",
            "phone_click_if_exists",
            "phone_handle_alert",
            "phone_press_back",
            "phone_press_home",
            "phone_press_recents",
            "phone_open_notifications",
            "phone_scroll"
        )
        private val PRIMARY_INPUT_TOOLS = SCREEN_RECORDING_ACTION_TOOLS + setOf(
            "phone_reveal_and_wait_for_element", "phone_input_text", "phone_input_text_at", "phone_legacy_replace_text",
            "phone_legacy_input_node", "phone_focus_element", "phone_press_enter", "phone_hide_keyboard",
            "phone_hide_keyboard_if_visible", "phone_open_app", "phone_force_stop_app", "phone_reload_app",
            "phone_clear_app_data", "phone_open_scheme", "phone_shell"
        )

        /** Check if a ToolResult indicates success by parsing its JSON content */
        private fun isSuccess(result: ToolResult): Boolean {
            return try {
                val json = com.google.gson.JsonParser.parseString(result.content).asJsonObject
                json.get("success")?.asBoolean == true
            } catch (_: Exception) {
                false
            }
        }
    }

    // ========================================================================
    // Tool Definitions
    // ========================================================================

    override fun getToolDefinitions(): List<ToolDefinition> {
        return listOf(
            // --- Status check ---
            ToolDefinition(
                name = "check_accessibility_status",
                description = "检查无障碍服务是否运行、ADB 降级是否连接、shell 降级是否可用。建议首先调用此工具了解当前执行方式。执行优先级：无障碍 → ADB → shell。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject())
                }
            ),

            // --- ADB connection management ---
            ToolDefinition(
                name = "phone_adb_connect",
                description = "通过 WiFi ADB（kadb 协议）连接 Android 设备。需要设备 IP 地址和 ADB 端口（通常为 5555），设备须开启无线调试。Android 11+ 可能需要先用 phone_adb_pair 配对。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("host", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "设备 IP 地址，如 '192.0.2.100'")
                        })
                        add("port", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "ADB 端口号，默认 5555")
                        })
                    })
                    add("required", JsonArray().apply { add("host"); add("port") })
                }
            ),

            ToolDefinition(
                name = "phone_adb_disconnect",
                description = "断开当前 ADB 设备连接。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject())
                }
            ),

            ToolDefinition(
                name = "phone_adb_status",
                description = "获取 ADB 连接详细状态，包括连接状态、设备信息和 mDNS 发现结果。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject())
                }
            ),

            ToolDefinition(
                name = "phone_adb_pair",
                description = "与 Android 11+ 设备配对以进行无线调试。需要设备 IP、配对端口和配对码（在设备的无线调试设置中显示）。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("host", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "设备 IP 地址")
                        })
                        add("port", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "配对端口号（设备上显示）")
                        })
                        add("code", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "配对码（设备上显示的 6 位数字）")
                        })
                    })
                    add("required", JsonArray().apply { add("host"); add("port"); add("code") })
                }
            ),

            // --- Gesture operations ---
            ToolDefinition(
                name = "phone_click",
                description = "点击坐标。OCR 返回原始屏幕坐标，不传截图尺寸；全屏截图坐标须传同一截图的四项尺寸。若 OCR 或全屏截图返回 observation_id，点击时须原样传入。副屏局部截图坐标还须原样传入截图返回的 crop_id、crop_left、crop_top、crop_right、crop_bottom。坐标来源不明或目标不明确时不要猜测；点击后重新观察。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("x", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "X 像素坐标：OCR 使用原始屏幕坐标且不传尺寸；截图使用图片坐标并传入四项尺寸")
                        })
                        add("y", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "Y 像素坐标：OCR 使用原始屏幕坐标且不传尺寸；截图使用图片坐标并传入四项尺寸")
                        })
                        listOf("image_width", "image_height", "screen_width", "screen_height").forEach { name ->
                            add(name, JsonObject().apply {
                                addProperty("type", "integer")
                                addProperty("description", "截图坐标转换参数，使用 phone_screenshot 返回的 $name；四项必须同时提供")
                            })
                        }
                        add("crop_id", JsonObject().apply { addProperty("type", "string"); addProperty("description", "副屏局部截图返回的 crop_id；使用局部坐标时必须提供") })
                        add("observation_id", JsonObject().apply { addProperty("type", "string"); addProperty("description", "使用 OCR 或全屏截图坐标时，原样传入最新观察返回的 observation_id（如有）") })
                        listOf("crop_left", "crop_top", "crop_right", "crop_bottom").forEach { name ->
                            add(name, JsonObject().apply { addProperty("type", "integer"); addProperty("description", "副屏局部截图返回的 $name；使用局部坐标时必须全部提供") })
                        }
                    })
                    add("required", JsonArray().apply { add("x"); add("y") })
                }
            ),

            ToolDefinition(
                name = "phone_long_click_element",
                description = "按当前唯一匹配节点的边界及相对位置长按。",
                parameters = elementLocatorParameters().apply {
                    getAsJsonObject("properties").add("legacy_xpath", JsonObject().apply { addProperty("type", "string"); addProperty("maxLength", 2048) })
                    getAsJsonArray("anyOf").add(JsonObject().apply { add("required", JsonArray().apply { add("legacy_xpath") }) })
                    getAsJsonObject("properties").add("duration_ms", JsonObject().apply { addProperty("type", "integer") })
                    listOf("fraction_x", "fraction_y").forEach { key ->
                        getAsJsonObject("properties").add(key, JsonObject().apply {
                            addProperty("type", "number"); addProperty("minimum", 0); addProperty("maximum", 1)
                        })
                    }
                }
            ),
            ToolDefinition(
                name = "phone_click_element_at",
                description = "按唯一节点当前边界内的相对位置点击。",
                parameters = elementLocatorParameters().apply {
                    getAsJsonObject("properties").add("legacy_xpath", JsonObject().apply { addProperty("type", "string"); addProperty("maxLength", 2048) })
                    getAsJsonArray("anyOf").add(JsonObject().apply { add("required", JsonArray().apply { add("legacy_xpath") }) })
                    listOf("fraction_x", "fraction_y").forEach { key -> getAsJsonObject("properties").add(key,
                        JsonObject().apply { addProperty("type", "number"); addProperty("minimum", 0); addProperty("maximum", 1) }) }
                }
            ),
            ToolDefinition(
                name = "phone_click_element_if_exists_at",
                description = "按唯一节点的相对位置点击；确认不存在时跳过。",
                parameters = elementLocatorParameters().apply {
                    getAsJsonObject("properties").add("legacy_xpath", JsonObject().apply { addProperty("type", "string"); addProperty("maxLength", 2048) })
                    getAsJsonArray("anyOf").add(JsonObject().apply { add("required", JsonArray().apply { add("legacy_xpath") }) })
                    listOf("fraction_x", "fraction_y").forEach { key -> getAsJsonObject("properties").add(key,
                        JsonObject().apply { addProperty("type", "number"); addProperty("minimum", 0); addProperty("maximum", 1) }) }
                }
            ),
            ToolDefinition(
                name = "phone_multi_click_element",
                description = "按当前唯一匹配节点的边界及相对位置多次点击。",
                parameters = elementLocatorParameters().apply {
                    getAsJsonObject("properties").add("legacy_xpath", JsonObject().apply { addProperty("type", "string"); addProperty("maxLength", 2048) })
                    getAsJsonArray("anyOf").add(JsonObject().apply { add("required", JsonArray().apply { add("legacy_xpath") }) })
                    getAsJsonObject("properties").add("count", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 1); addProperty("maximum", 99) })
                    listOf("fraction_x", "fraction_y").forEach { key ->
                        getAsJsonObject("properties").add(key, JsonObject().apply {
                            addProperty("type", "number"); addProperty("minimum", 0); addProperty("maximum", 1)
                        })
                    }
                }
            ),
            ToolDefinition(
                name = "phone_long_click",
                description = "长按指定屏幕坐标（像素），可指定按压时长（毫秒）。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("x", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "屏幕 X 坐标（像素）")
                        })
                        add("y", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "屏幕 Y 坐标（像素）")
                        })
                        add("duration_ms", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "按压时长（毫秒），默认 500")
                        })
                    })
                    add("required", JsonArray().apply { add("x"); add("y") })
                }
            ),

            ToolDefinition(
                name = "phone_swipe",
                description = "在屏幕上从起点滑动到终点（坐标单位为像素）。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("start_x", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "起点 X 坐标（像素）")
                        })
                        add("start_y", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "起点 Y 坐标（像素）")
                        })
                        add("end_x", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "终点 X 坐标（像素）")
                        })
                        add("end_y", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "终点 Y 坐标（像素）")
                        })
                        add("duration_ms", JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "滑动时长（毫秒），默认 300")
                        })
                    })
                    add("required", JsonArray().apply { add("start_x"); add("start_y"); add("end_x"); add("end_y") })
                }
            ),

            ToolDefinition(
                name = "phone_multi_click",
                description = "在同一坐标连续点击 1-99 次，对应 SoloPi 的 multiClick。次数和间隔有边界限制。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("x", JsonObject().apply { addProperty("type", "integer") })
                        add("y", JsonObject().apply { addProperty("type", "integer") })
                        add("count", JsonObject().apply {
                            addProperty("type", "integer"); addProperty("minimum", 1); addProperty("maximum", 99)
                        })
                        add("interval_ms", JsonObject().apply {
                            addProperty("type", "integer"); addProperty("minimum", 20); addProperty("maximum", 2000)
                        })
                    })
                    add("required", JsonArray().apply { add("x"); add("y"); add("count") })
                }
            ),

            ToolDefinition(
                name = "phone_gesture",
                description = "沿 2-32 个坐标点执行连续手势，替代 SoloPi/minitouch 的自定义轨迹操作。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("points", JsonObject().apply {
                            addProperty("type", "array")
                            addProperty("minItems", 2)
                            addProperty("maxItems", 32)
                            add("items", JsonObject().apply {
                                addProperty("type", "object")
                                add("properties", JsonObject().apply {
                                    add("x", JsonObject().apply { addProperty("type", "integer") })
                                    add("y", JsonObject().apply { addProperty("type", "integer") })
                                })
                                add("required", JsonArray().apply { add("x"); add("y") })
                            })
                        })
                        add("legacy_screen_points", JsonObject().apply {
                            addProperty("type", "array"); addProperty("minItems", 2); addProperty("maxItems", PhoneActionSupport.MAX_LEGACY_GESTURE_POINTS)
                            addProperty("description", "旧全局手势的归一化屏幕坐标，执行时按当前屏幕映射")
                            add("items", JsonObject().apply {
                                addProperty("type", "object")
                                add("properties", JsonObject().apply {
                                    listOf("x", "y").forEach { name -> add(name, JsonObject().apply {
                                        addProperty("type", "number"); addProperty("minimum", 0); addProperty("exclusiveMaximum", 1)
                                    }) }
                                })
                                add("required", JsonArray().apply { add("x"); add("y") })
                            })
                        })
                        add("legacy_node_points", getAsJsonObject("legacy_screen_points").deepCopy())
                        elementLocatorParameters().getAsJsonObject("properties").entrySet().forEach { (key, value) -> add(key, value.deepCopy()) }
                        imageMatchParameters().getAsJsonObject("properties").entrySet().forEach { (key, value) -> add(key, value.deepCopy()) }
                        add("duration_ms", JsonObject().apply {
                            addProperty("type", "integer"); addProperty("minimum", 1); addProperty("maximum", 30000)
                        })
                        add("offsets_ms", JsonObject().apply {
                            addProperty("type", "array"); addProperty("minItems", 2); addProperty("maxItems", 32)
                            addProperty("description", "各坐标点相对按下时刻的毫秒数")
                            add("items", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 0); addProperty("maximum", 30000) })
                        })
                        add("legacy_equal_segment_time", JsonObject().apply {
                            addProperty("type", "boolean"); addProperty("description", "旧手势每段使用相同时长")
                        })
                    })
                }
            ),

            ToolDefinition(
                name = "phone_recorded_multi_touch",
                description = "回放已录制的双指轨迹，需连接本机 ADB。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("plan", JsonObject().apply { addProperty("type", "object") })
                    })
                    add("required", JsonArray().apply { add("plan") })
                }
            ),

            ToolDefinition(
                name = "phone_pinch",
                description = "执行双指缩放。end_radius 大于 start_radius 为放大，小于则为缩小；需要无障碍服务。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        listOf("center_x", "center_y", "start_radius", "end_radius").forEach { key ->
                            add(key, JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 0) })
                        }
                        add("duration_ms", JsonObject().apply {
                            addProperty("type", "integer"); addProperty("minimum", 50); addProperty("maximum", 30000)
                        })
                        add("legacy_pinch_direction", JsonObject().apply {
                            addProperty("type", "string"); add("enum", JsonArray().apply { add("in"); add("out") })
                        })
                    })
                }
            ),

            // --- Element operations ---
            ToolDefinition(
                name = "phone_click_element",
                description = "优先按无障碍树中已确认的文本、资源 ID 或内容描述点击唯一节点。多个条件须匹配同一节点，多项匹配时返回歧义。副屏自绘界面可能没有节点，可用 phone_read_screen_text 确认目标。页面其他区域持续变化时，用 phone_screenshot 的 region 单独截取唯一目标，再用新截图的坐标和 crop_id 点击；不要重复查找或猜测。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("text", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "元素文本内容（模糊匹配）")
                        })
                        add("exact_text", JsonObject().apply {
                            addProperty("type", "boolean")
                            addProperty("description", "精确匹配完整文本或描述，默认 false；仍要求唯一节点")
                        })
                        add("recorded_stable_fallback", JsonObject().apply {
                            addProperty("type", "boolean")
                            addProperty("description", "录制点击专用：文字不再匹配时使用其他标识重新确认唯一目标")
                        })
                        add("exact_desc", JsonObject().apply {
                            addProperty("type", "boolean")
                            addProperty("description", "精确匹配完整内容描述，默认 false")
                        })
                        add("resource_id", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "元素资源 ID，如 'submit_button'（id= 后的部分）")
                        })
                        add("desc", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "元素 contentDescription（模糊匹配）")
                        })
                    })
                }
            ),

            ToolDefinition(
                name = "phone_click_if_exists",
                description = "元素存在时点击，不存在时也返回成功并标记 clicked=false，对应 SoloPi 的 clickIfExists。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("text", JsonObject().apply { addProperty("type", "string") })
                        add("resource_id", JsonObject().apply { addProperty("type", "string") })
                        add("desc", JsonObject().apply { addProperty("type", "string") })
                    })
                }
            ),

            ToolDefinition(
                name = "phone_reveal_and_wait_for_element",
                description = "等待元素出现；已定位到屏幕外的目标时，按目标方向滚动后重新查询。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("text", JsonObject().apply { addProperty("type", "string") })
                        add("resource_id", JsonObject().apply { addProperty("type", "string") })
                        add("desc", JsonObject().apply { addProperty("type", "string") })
                        add("legacy_xpath", JsonObject().apply { addProperty("type", "string"); addProperty("maxLength", 2048) })
                        add("legacy_class_name", JsonObject().apply { addProperty("type", "string") })
                        add("legacy_assistant_nodes", JsonObject().apply { addProperty("type", "array"); addProperty("maxItems", 100) })
                        add("legacy_extra_fields", JsonObject().apply { addProperty("type", "object"); addProperty("maxProperties", 6) })
                        add("legacy_reference", JsonObject().apply { addProperty("type", "object") })
                        add("legacy_node", JsonObject().apply { addProperty("type", "boolean") })
                        add("legacy_accessibility_node", JsonObject().apply { addProperty("type", "boolean") })
                        add("timeout_ms", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 0); addProperty("maximum", PhoneActionSupport.MAX_ELEMENT_WAIT_MS) })
                        add("legacy_timeout_ms", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 0) })
                    })
                }
            ),
            ToolDefinition(
                name = "phone_wait_for_element",
                description = "等待元素出现或消失，对应 SoloPi 的 sleepUntil；超时不会无限阻塞。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("text", JsonObject().apply { addProperty("type", "string") })
                        add("resource_id", JsonObject().apply { addProperty("type", "string") })
                        add("desc", JsonObject().apply { addProperty("type", "string") })
                        add("should_exist", JsonObject().apply { addProperty("type", "boolean") })
                        add("timeout_ms", JsonObject().apply {
                            addProperty("type", "integer"); addProperty("minimum", 0); addProperty("maximum", PhoneActionSupport.MAX_ELEMENT_WAIT_MS)
                        })
                        add("poll_interval_ms", JsonObject().apply {
                            addProperty("type", "integer"); addProperty("minimum", 100); addProperty("maximum", 2000)
                        })
                    })
                }
            ),

            ToolDefinition(
                name = "phone_assert_toast",
                description = "等待并断言最近出现的 Android Toast。支持按来源包过滤，以及精确、包含、正则和数值比较；对应 SoloPi 的 assertToast。需要无障碍服务。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("expected", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "期望的 Toast 文本或正则表达式")
                        })
                        add("mode", JsonObject().apply {
                            addProperty("type", "string")
                            add("enum", JsonArray().apply {
                                ToastMatchMode.entries.forEach { add(it.wireName) }
                            })
                        })
                        add("package_name", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "可选，仅匹配指定来源包")
                        })
                        add("timeout_ms", JsonObject().apply {
                            addProperty("type", "integer"); addProperty("minimum", 0); addProperty("maximum", 30000)
                        })
                        add("lookback_ms", JsonObject().apply {
                            addProperty("type", "integer"); addProperty("minimum", 0); addProperty("maximum", 30000)
                        })
                    })
                    add("required", JsonArray().apply { add("expected") })
                }
            ),

            ToolDefinition(
                name = "phone_handle_alert",
                description = "处理常见确认、允许或拒绝弹窗。可传精确按钮文本；自动模式只匹配有限白名单。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("action", JsonObject().apply {
                            addProperty("type", "string")
                            add("enum", JsonArray().apply { add("confirm"); add("allow"); add("deny") })
                        })
                        add("button_text", JsonObject().apply { addProperty("type", "string") })
                    })
                }
            ),

            ToolDefinition(
                name = "phone_input_text",
                description = "在当前聚焦的输入框中输入文本。主屏默认粘贴；clearFirst=true 时替换全部文本，要求无障碍可编辑焦点且失败时不降级。副屏对可确认的编辑框替换文本并核对显示内容。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("text", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "要输入的文本内容")
                        })
                        add("clearFirst", JsonObject().apply { addProperty("type", "boolean"); addProperty("description", "替换整个输入框内容，默认 false") })
                    })
                    add("required", JsonArray().apply { add("text") })
                }
            ),
            ToolDefinition(
                name = "phone_legacy_replace_text",
                description = "旧用例替换当前编辑框文本；无障碍不可用时仅对本机 ADB 确认的非密码焦点执行并复核。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("text", JsonObject().apply { addProperty("type", "string") })
                        add("legacy_global_input", JsonObject().apply { addProperty("type", "boolean") })
                    })
                    add("required", JsonArray().apply { add("text") })
                }
            ),

            ToolDefinition(
                name = "phone_input_text_at",
                description = "仅在聊天副屏对指定应用的坐标尝试输入非敏感文本。OCR 返回原始屏幕坐标，不传尺寸；截图坐标须原样传同一截图返回的四项尺寸。若 OCR 或全屏截图返回 observation_id，须原样传入；局部截图须传 crop_id、crop_left、crop_top、crop_right、crop_bottom。不要先换算。先点击并验证窗口；无可见输入节点时受限粘贴并观察屏幕文字，无法确认应用内焦点是否属于点击位置，可能改写其他字段。仅在确认页面和目标输入区域后使用，不用于秘密信息或无人值守回复。OCR 可见不代表目标字段读回或发送成功；结果不确定时不要重复输入。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        for (name in listOf("text", "package_name")) add(name, JsonObject().apply { addProperty("type", "string") })
                        for (name in listOf("x", "y")) add(name, JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "OCR 的原始屏幕坐标，或配合四个尺寸使用的截图坐标")
                        })
                        for (name in listOf("image_width", "image_height", "screen_width", "screen_height")) add(name, JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("description", "使用截图坐标时，原样填写同一截图返回的对应尺寸；使用 OCR 屏幕坐标时全部省略")
                        })
                        add("crop_id", JsonObject().apply { addProperty("type", "string"); addProperty("description", "局部截图返回的 crop_id") })
                        add("observation_id", JsonObject().apply { addProperty("type", "string"); addProperty("description", "使用 OCR 或全屏截图坐标时，原样传入最新观察返回的 observation_id（如有）") })
                        for (name in listOf("crop_left", "crop_top", "crop_right", "crop_bottom")) add(name, JsonObject().apply {
                            addProperty("type", "integer"); addProperty("description", "局部截图返回的 $name；须与 crop_id 一同提供")
                        })
                    })
                    add("required", JsonArray().apply { add("text"); add("package_name"); add("x"); add("y") })
                }
            ),

            // --- System keys ---
            ToolDefinition(
                name = "phone_press_enter",
                description = "按下 Enter/搜索键，对应 SoloPi INPUT_SEARCH 输入后提交。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply { add("legacy_editor_text", JsonObject().apply { addProperty("type", "string") }) })
                }
            ),

            ToolDefinition(
                name = "phone_hide_keyboard",
                description = "收起当前软键盘，对应 SoloPi HIDE_INPUT_METHOD 内部动作。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject())
                }
            ),
            ToolDefinition(
                name = "phone_hide_keyboard_if_visible",
                description = "仅在确认主屏输入法窗口可见时关闭键盘；不可观察时不发送返回键。",
                parameters = JsonObject().apply { addProperty("type", "object"); add("properties", JsonObject()) }
            ),

            ToolDefinition(
                name = "phone_press_back",
                description = "按下返回键。使用无障碍全局操作，降级到 shell input keyevent 4。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject())
                }
            ),

            ToolDefinition(
                name = "phone_press_home",
                description = "按下 Home 键返回桌面。降级到 shell input keyevent 3。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject())
                }
            ),

            ToolDefinition(
                name = "phone_press_recents",
                description = "按下最近任务键显示最近应用。降级到 shell input keyevent 187。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject())
                }
            ),

            ToolDefinition(
                name = "phone_open_notifications",
                description = "展开系统通知栏，对应 SoloPi 的 notification 设备操作。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject())
                }
            ),

            // --- Scroll ---
            ToolDefinition(
                name = "phone_scroll",
                description = "按指定方向滚动屏幕（上/下/左/右）。根据屏幕尺寸自动计算滑动坐标。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("direction", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "滚动方向：up（上）、down（下）、left（左）、right（右）")
                            add("enum", JsonArray().apply { add("up"); add("down"); add("left"); add("right") })
                        })
                        add("distance_percent", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 1); addProperty("maximum", 1000) })
                        add("duration_ms", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 50); addProperty("maximum", 30000) })
                        add("legacy_global_duration", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 1) })
                        add("node_scope", JsonObject().apply { addProperty("type", "boolean") })
                        add("recorded_node_scroll", JsonObject().apply { addProperty("type", "boolean") })
                        add("legacy_xpath", JsonObject().apply { addProperty("type", "string"); addProperty("maxLength", 2048) })
                        add("legacy_class_name", JsonObject().apply { addProperty("type", "string") })
                        add("legacy_assistant_nodes", JsonObject().apply { addProperty("type", "array"); addProperty("maxItems", 100) })
                        add("legacy_extra_fields", JsonObject().apply { addProperty("type", "object"); addProperty("maxProperties", 6) })
                        add("legacy_reference", JsonObject().apply { addProperty("type", "object") })
                        add("legacy_node", JsonObject().apply { addProperty("type", "boolean") })
                        add("legacy_accessibility_node", JsonObject().apply { addProperty("type", "boolean") })
                        listOf("text", "resource_id", "desc").forEach { key -> add(key, JsonObject().apply { addProperty("type", "string") }) }
                        listOf("node_fraction_x", "node_fraction_y").forEach { key -> add(key, JsonObject().apply { addProperty("type", "number"); addProperty("minimum", 0); addProperty("maximum", 1) }) }
                        imageMatchParameters().getAsJsonObject("properties").entrySet().forEach { (key, value) -> add(key, value.deepCopy()) }
                    })
                    add("required", JsonArray().apply { add("direction") })
                }
            ),

            // --- Screen information ---
            ToolDefinition(
                name = "phone_get_ui_tree",
                description = "获取当前屏幕的 UI 元素树结构。无障碍服务可用时使用无障碍树，否则降级到 shell uiautomator dump。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject())
                }
            ),

            ToolDefinition(
                name = "phone_get_element",
                description = "读取当前 UI 节点的文本、描述、资源 ID、类名和边界，用于 SoloPi 执行期变量与检查。",
                parameters = elementLocatorParameters().apply {
                    getAsJsonObject("properties").add("legacy_xpath", JsonObject().apply { addProperty("type", "string"); addProperty("maxLength", 2048) })
                    getAsJsonArray("anyOf").add(JsonObject().apply { add("required", JsonArray().apply { add("legacy_xpath") }) })
                }
            ),

            ToolDefinition(
                name = "phone_focus_element",
                description = "将无障碍输入焦点设置到指定 UI 节点，对应 SoloPi FOCUS 动作。",
                parameters = elementLocatorParameters().apply {
                    getAsJsonObject("properties").add("legacy_xpath", JsonObject().apply { addProperty("type", "string"); addProperty("maxLength", 2048) })
                    getAsJsonArray("anyOf").add(JsonObject().apply { add("required", JsonArray().apply { add("legacy_xpath") }) })
                }
            ),

            ToolDefinition(
                name = "phone_legacy_input_node",
                description = "旧用例定位唯一可编辑节点，设置并验证文本后尝试聚焦。",
                parameters = elementLocatorParameters().apply {
                    getAsJsonObject("properties").add("legacy_xpath", JsonObject().apply { addProperty("type", "string"); addProperty("maxLength", 2048) })
                    getAsJsonArray("anyOf").add(JsonObject().apply { add("required", JsonArray().apply { add("legacy_xpath") }) })
                    getAsJsonObject("properties").add("input_text", JsonObject().apply { addProperty("type", "string") })
                    add("required", JsonArray().apply { add("input_text") })
                }
            ),

            ToolDefinition(
                name = "phone_screenshot",
                description = "截屏并返回图片尺寸 image_width/image_height 与原始屏幕尺寸 screen_width/screen_height。仅副屏可用 region 指定原屏像素矩形获取局部图；使用局部坐标时须把截图的 crop_id、crop_left、crop_top、crop_right、crop_bottom 和四项尺寸原样传给 phone_click 或 phone_input_text_at。全屏截图坐标只传四项尺寸；OCR 坐标不传尺寸。截图和文字分别采集，页面可能发生变化。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("region", JsonObject().apply {
                            addProperty("type", "object")
                            addProperty("description", "仅聊天副屏：原始屏幕像素范围，right 和 bottom 为不含边界")
                            add("properties", JsonObject().apply {
                                for (name in listOf("left", "top", "right", "bottom")) add(name, JsonObject().apply { addProperty("type", "integer") })
                            })
                            add("required", JsonArray().apply { add("left"); add("top"); add("right"); add("bottom") })
                        })
                    })
                }
            ),

            ToolDefinition(
                name = "phone_read_screen_text",
                description = "在当前聊天任务副屏本机识别文字。可选 region 指定原屏像素矩形，对该局部放大识别，适合文字不清时核对候选；返回范围仍是原屏像素。确认唯一目标后可用 OCR 范围中心调用 phone_click，不能把 OCR 文字当作无障碍节点。页面变化或点击后须重新观察；识别失败、目标不明确或受保护画面不应猜测。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("region", JsonObject().apply {
                            addProperty("type", "object")
                            addProperty("description", "可选的原屏像素矩形：放大局部进行 OCR；坐标仍返回原屏像素")
                            add("properties", JsonObject().apply {
                                for (name in listOf("left", "top", "right", "bottom")) add(name, JsonObject().apply { addProperty("type", "integer") })
                            })
                            add("required", JsonArray().apply { add("left"); add("top"); add("right"); add("bottom") })
                        })
                    })
                }
            ),

            ToolDefinition(
                name = "phone_generate_barcode",
                description = "在控制器私有目录生成二维码或条码 PNG，返回文件摘要；Harness CLI 会将图片外置为受保护 artifact。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("content", JsonObject().apply { addProperty("type", "string"); addProperty("maxLength", GeneratedCodeSupport.MAX_CONTENT_CHARS) })
                        add("format", JsonObject().apply {
                            addProperty("type", "string")
                            add("enum", JsonArray().apply {
                                add("QR_CODE"); add("EAN_13"); add("EAN_8"); add("CODE_128")
                                add("CODE_39"); add("PDF_417"); add("DATA_MATRIX")
                            })
                        })
                        add("width", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 64); addProperty("maximum", 2048) })
                        add("height", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 64); addProperty("maximum", 2048) })
                        add("legacy_publish_gallery", JsonObject().apply { addProperty("type", "boolean") })
                    })
                    add("required", JsonArray().apply { add("content"); add("format") })
                }
            ),

            ToolDefinition(
                name = "phone_wait_for_image",
                description = "等待屏幕中出现指定图像模板，使用本地匹配，不执行点击或滚动。",
                parameters = imageMatchParameters().apply {
                    getAsJsonObject("properties").add("timeout_ms", JsonObject().apply {
                        addProperty("type", "integer"); addProperty("minimum", 0); addProperty("maximum", PhoneActionSupport.MAX_ELEMENT_WAIT_MS)
                    })
                    getAsJsonObject("properties").add("legacy_timeout_ms", JsonObject().apply {
                        addProperty("type", "integer"); addProperty("minimum", 0)
                    })
                }
            ),
            ToolDefinition(
                name = "phone_find_image",
                description = "在当前屏幕中使用本地模板匹配查找图像，返回相似度、矩形和中心坐标；不调用大模型，不猜测坐标。",
                parameters = imageMatchParameters()
            ),

            ToolDefinition(
                name = "phone_assert_image",
                description = "断言当前屏幕包含指定图像模板。相似度低于阈值时明确失败，对应 SoloPi 的 assertScreenshot。",
                parameters = imageMatchParameters()
            ),

            ToolDefinition(
                name = "phone_click_image",
                description = "在当前屏幕中本地定位图像模板并点击匹配矩形中心，对应 SoloPi 的 clickByScreenshot。低于阈值时不点击。",
                parameters = imageMatchParameters()
            ),
            ToolDefinition(
                name = "phone_long_click_image",
                description = "匹配当前图像模板后按相对位置长按。",
                parameters = imageMatchParameters().apply {
                    getAsJsonObject("properties").add("duration_ms", JsonObject().apply { addProperty("type", "integer") })
                    listOf("fraction_x", "fraction_y").forEach { key -> getAsJsonObject("properties").add(key,
                        JsonObject().apply { addProperty("type", "number"); addProperty("minimum", 0); addProperty("maximum", 1) }) }
                }
            ),
            ToolDefinition(
                name = "phone_click_image_at",
                description = "匹配当前图像模板后按区域内相对位置点击。",
                parameters = imageMatchParameters().apply {
                    listOf("fraction_x", "fraction_y").forEach { key -> getAsJsonObject("properties").add(key,
                        JsonObject().apply { addProperty("type", "number"); addProperty("minimum", 0); addProperty("maximum", 1) }) }
                }
            ),
            ToolDefinition(
                name = "phone_click_image_if_exists",
                description = "匹配截图后按相对位置点击；未匹配时跳过。",
                parameters = imageMatchParameters().apply {
                    listOf("fraction_x", "fraction_y").forEach { key -> getAsJsonObject("properties").add(key,
                        JsonObject().apply { addProperty("type", "number"); addProperty("minimum", 0); addProperty("maximum", 1) }) }
                }
            ),
            ToolDefinition(
                name = "phone_multi_click_image",
                description = "匹配当前图像模板后按相对位置多次点击。",
                parameters = imageMatchParameters().apply {
                    getAsJsonObject("properties").add("count", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 1); addProperty("maximum", 99) })
                    listOf("fraction_x", "fraction_y").forEach { key -> getAsJsonObject("properties").add(key,
                        JsonObject().apply { addProperty("type", "number"); addProperty("minimum", 0); addProperty("maximum", 1) }) }
                }
            ),

            // --- App management ---
            ToolDefinition(
                name = "phone_open_app",
                description = "通过包名打开已安装的应用（如 com.eg.android.AlipayGphone 为支付宝）。仅打开应用主页。如需跳转子页面，可先读屏，再根据可用无障碍节点或 OCR 坐标选择 phone_click_element 或 phone_click；页面变化后重新观察。不确定包名时先调用 phone_list_apps，不要猜测包名。常见包名：com.eg.android.AlipayGphone（支付宝）、com.tencent.mm（微信）、com.taobao.taobao（淘宝）。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("package_name", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "应用包名，如 com.eg.android.AlipayGphone。不确定时先调用 phone_list_apps")
                        })
                    })
                    add("required", JsonArray().apply { add("package_name") })
                }
            ),

            ToolDefinition(
                name = "phone_force_stop_app",
                description = "强制停止指定包名应用。该操作会改变目标应用状态并受审批门禁控制。",
                parameters = packageNameParameters()
            ),

            ToolDefinition(
                name = "phone_reload_app",
                description = "强制停止后重新打开指定应用，对应 SoloPi 的 reload。该操作受审批门禁控制。",
                parameters = packageNameParameters()
            ),

            ToolDefinition(
                name = "phone_clear_app_data",
                description = "清除指定应用的全部数据。不可恢复，仅在明确授权后执行。",
                parameters = packageNameParameters()
            ),

            ToolDefinition(
                name = "phone_open_scheme",
                description = "通过 URI scheme 跳转到应用内指定页面。这是跳转应用子页面的首选方式。支持 alipays://、weixin://、taobao://、http://、https:// 等自定义 scheme。支付宝常用 scheme：alipays://platformapi/startapp?appId=60000002（蚂蚁森林）、appId=66666674（蚂蚁庄园）、appId=20000003（账单）、appId=20000056（付款码）、appId=10000007（扫一扫）、appId=20000199（花呗）、appId=20000116（转账）、appId=20000118（芝麻信用）、appId=20000032（余额宝）、appId=20001003（搜索）。微信：weixin://。已知目标页面 scheme 时，优先使用 phone_open_scheme 而非 phone_open_app + phone_click_element，更可靠更快速。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("uri", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "URI scheme 字符串，如 'alipays://platformapi/startapp?appId=60000002' 打开蚂蚁森林，或 'https://www.example.com' 打开网页")
                        })
                    })
                    add("required", JsonArray().apply { add("uri") })
                }
            ),

            ToolDefinition(
                name = "phone_list_apps",
                description = "列出已安装的带有启动意图的应用。支持按关键词过滤。查找应用包名时请使用此工具而非 phone_shell 的 'pm list packages'（不区分大小写搜索）。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("filter", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "可选关键词过滤（应用名或包名子串）")
                        })
                    })
                }
            ),

            // --- Shell command ---
            ToolDefinition(
                name = "phone_shell",
                description = "直接执行 Android shell 命令。用于其他工具未覆盖的操作（如 dumpsys、pm list、settings get）。ADB 连接时，命令会经过安全白名单校验和注入检测。未连接 ADB 时需要 shell/root 权限。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("command", JsonObject().apply {
                            addProperty("type", "string")
                            addProperty("description", "要执行的 shell 命令，如 'dumpsys battery'")
                        })
                    })
                    add("required", JsonArray().apply { add("command") })
                }
            ),

            // --- Wait ---
            ToolDefinition(
                name = "phone_wait",
                description = "等待指定秒数。用于页面加载或动画播放时。",
                parameters = JsonObject().apply {
                    addProperty("type", "object")
                    add("properties", JsonObject().apply {
                        add("seconds", JsonObject().apply {
                            addProperty("type", "number")
                            addProperty("description", "等待秒数，默认 1")
                        })
                    })
                }
            )
        )
    }

    // ========================================================================
    // Execute Dispatch
    // ========================================================================

    private class ActiveDisplay(val id: Int) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ActiveDisplay>
    }

    private suspend fun secondaryDisplayId(): Int? = coroutineContext[ActiveDisplay]?.id

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        val primary = if (coroutineContext[DisplayControlContext] == null && toolCall.name in PRIMARY_INPUT_TOOLS) {
            PrimaryInputGate.tryAcquire() ?: return ToolResult(toolCall.id, "Primary screen input is busy", isError = true)
        } else null
        return try {
            val work: suspend () -> ToolResult = {
                val namedScreenshot = toolCall.name == "phone_screenshot" && toolCall.arguments.has("legacy_screenshot_name")
                if ((toolCall.name in READ_ONLY_TOOLS && !namedScreenshot) || operationGate == null) executeWithDisplay(toolCall)
                else {
                    val lease = operationGate.tryStartPhoneAction()
                    if (lease == null) ToolResult(toolCall.id, "Phone action unavailable while an Agent session or live control is active", isError = true)
                    else try { withContext(PhoneLeaseContext(lease)) { executeWithDisplay(toolCall) } } finally { lease.close() }
                }
            }
            if (primary == null) work() else withContext(PrimaryInputLeaseContext(primary)) { work() }
        } finally {
            primary?.close()
        }
    }

    private class PrimaryInputLeaseContext(val lease: PrimaryInputGate.Lease) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<PrimaryInputLeaseContext>
    }

    private class PhoneLeaseContext(val lease: TestOperationGate.PhoneActionLease) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<PhoneLeaseContext>
    }

    private suspend fun executeWithDisplay(toolCall: ToolCall): ToolResult {
        val control = coroutineContext[DisplayControlContext]
        if (control != null && SecondaryDisplayToolPolicy.isUnsupported(toolCall.name)) {
            return ToolResult(toolCall.id, "${toolCall.name} is not supported on a secondary display", isError = true)
        }
        if (control != null && toolCall.name in SECONDARY_TOOLS) {
            return secondaryActionMutex.withLock { executeSecondary(toolCall, control) }
        }
        return executeInternal(toolCall)
    }

    private suspend fun executeSecondary(toolCall: ToolCall, control: DisplayControlContext): ToolResult {
            val action = toolCall.name in SCREEN_RECORDING_ACTION_TOOLS || toolCall.name in setOf(
                "phone_input_text", "phone_input_text_at", "phone_open_app", "phone_open_scheme", "phone_focus_element",
                "phone_press_enter", "phone_press_back", "phone_hide_keyboard")
            var keepNewObservation = false
            return try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    if (!AccessibilityCoreService.isRunning()) {
                        return ToolResult(toolCall.id, "Accessibility service is required for secondary display control", isError = true)
                            .requiringIfMissing(CapabilityPermission.ACCESSIBILITY, context)
                    }
                    if (adbFallbackExecutor?.isLocalAvailable == false && control.activeDisplayId() == null) {
                        return localAdbRequired(toolCall.id, "Local ADB is required to create the secondary display")
                    }
                }
                val id = control.displayId()
                check(id != Display.DEFAULT_DISPLAY && context.getSystemService(DisplayManager::class.java).getDisplay(id) != null) {
                    "Secondary display is unavailable"
                }
                val keyCode = when (toolCall.name) {
                    "phone_press_enter" -> KeyEvent.KEYCODE_ENTER
                    "phone_press_back", "phone_hide_keyboard" -> KeyEvent.KEYCODE_BACK
                    else -> null
                }
                if (keyCode != null) {
                    val success = control.pressKey(keyCode)
                    return actionResult(toolCall.id, success, if (success) "Secondary display key sent" else "Secondary display key failed", "adb_display")
                }
                if (toolCall.name in SCREEN_RECORDING_ACTION_TOOLS || toolCall.name in setOf("phone_input_text", "phone_input_text_at", "phone_open_app", "phone_open_scheme")) {
                    control.invalidateFrame()
                }
                withContext(ActiveDisplay(id)) {
                    val result = executeInternal(toolCall)
                    if (!shouldObserveSecondaryAction(toolCall.name, result)) return@withContext result
                    val actionCompletedAt = System.nanoTime()
                    // Old crop/source coordinates cannot be used after an action. Invalidate them
                    // before OCR so the newly registered observation survives the action cleanup.
                    control.cropObservations.invalidate()
                    val observation = try {
                        withTimeoutOrNull(5_000L) {
                            // Give the target window time to begin drawing after dispatch.
                            delay(300L)
                            executeReadScreenText(toolCall, minFrameTimestampNanos = actionCompletedAt)
                        } ?: secondaryObservationFailure(toolCall.id, "Post-action OCR timed out")
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        secondaryObservationFailure(toolCall.id, "Post-action OCR failed")
                    }
                    val combined = attachSecondaryObservation(result, observation)
                    keepNewObservation = !observation.isError && isSuccess(observation)
                    combined
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                ToolResult(toolCall.id, "Secondary display operation failed: ${e.message}", isError = true)
            } finally {
                if (action && !keepNewObservation) control.cropObservations.invalidate()
            }
    }

    private suspend fun executeInternal(toolCall: ToolCall): ToolResult {
        val result = when (toolCall.name) {
            "check_accessibility_status" -> executeCheckStatus(toolCall)
            "phone_adb_connect" -> executeAdbConnect(toolCall)
            "phone_adb_disconnect" -> executeAdbDisconnect(toolCall)
            "phone_adb_status" -> executeAdbStatus(toolCall)
            "phone_adb_pair" -> executeAdbPair(toolCall)
            "phone_click" -> executeClick(toolCall)
            "phone_long_click" -> executeLongClick(toolCall)
            "phone_long_click_element", "phone_multi_click_element", "phone_click_element_at", "phone_click_element_if_exists_at" -> executeNodeClickAction(toolCall)
            "phone_swipe" -> executeSwipe(toolCall)
            "phone_multi_click" -> executeMultiClick(toolCall)
            "phone_gesture" -> executeGesture(toolCall)
            "phone_recorded_multi_touch" -> executeRecordedMultiTouch(toolCall)
            "phone_pinch" -> executePinch(toolCall)
            "phone_click_element" -> executeClickElement(toolCall)
            "phone_click_if_exists" -> executeClickIfExists(toolCall)
            "phone_wait_for_element", "phone_reveal_and_wait_for_element" -> executeWaitForElement(toolCall)
            "phone_assert_toast" -> executeAssertToast(toolCall)
            "phone_handle_alert" -> executeHandleAlert(toolCall)
            "phone_input_text" -> executeInputText(toolCall)
            "phone_legacy_replace_text" -> executeLegacyReplaceText(toolCall)
            "phone_legacy_input_node" -> executeLegacyInputNode(toolCall)
            "phone_input_text_at" -> executeInputTextAt(toolCall)
            "phone_press_enter" -> executePressEnter(toolCall)
            "phone_hide_keyboard" -> executeHideKeyboard(toolCall)
            "phone_hide_keyboard_if_visible" -> executeHideKeyboardIfVisible(toolCall)
            "phone_press_back" -> executePressBack(toolCall)
            "phone_press_home" -> executePressHome(toolCall)
            "phone_press_recents" -> executePressRecents(toolCall)
            "phone_open_notifications" -> executeOpenNotifications(toolCall)
            "phone_scroll" -> executeScroll(toolCall)
            "phone_get_ui_tree" -> executeGetUiTree(toolCall)
            "phone_get_element" -> executeGetElement(toolCall)
            "phone_focus_element" -> executeFocusElement(toolCall)
            "phone_screenshot" -> executeScreenshot(toolCall)
            "phone_read_screen_text" -> executeReadScreenText(toolCall)
            "phone_generate_barcode" -> executeGenerateBarcode(toolCall)
            "phone_find_image" -> executeFindImage(toolCall)
            "phone_wait_for_image" -> executeWaitForImage(toolCall)
            "phone_assert_image" -> executeAssertImage(toolCall)
            "phone_click_image" -> executeClickImage(toolCall)
            "phone_long_click_image", "phone_multi_click_image", "phone_click_image_at", "phone_click_image_if_exists" -> executeImageClickAction(toolCall)
            "phone_open_app" -> executeOpenApp(toolCall)
            "phone_force_stop_app" -> executeForceStopApp(toolCall)
            "phone_reload_app" -> executeReloadApp(toolCall)
            "phone_clear_app_data" -> executeClearAppData(toolCall)
            "phone_open_scheme" -> executeOpenScheme(toolCall)
            "phone_list_apps" -> executeListApps(toolCall)
            "phone_shell" -> executeShell(toolCall)
            "phone_wait" -> executeWait(toolCall)
            else -> ToolResult(toolCall.id, "Unknown tool: ${toolCall.name}", isError = true)
        }
        if (toolCall.name in SCREEN_RECORDING_ACTION_TOOLS && didPerformAction(result)) {
            val recordingRepository = screenRecordingRepository
            recordingRepository?.activeSession()?.takeIf { it.config.manualResponseTarget == null }?.let { session ->
                runCatching { recordingRepository.markAction(session.id, replaceExisting = false) }
                    .onFailure { Log.w(TAG, "Unable to mark screen recording action", it) }
            }
        }
        return result
    }

    private fun didPerformAction(result: ToolResult): Boolean {
        if (result.isError || !isSuccess(result)) return false
        return runCatching {
            val json = com.google.gson.JsonParser.parseString(result.content).asJsonObject
            json.get("clicked")?.asBoolean != false
        }.getOrDefault(true)
    }

    // ========================================================================
    // Status
    // ========================================================================

    private fun executeCheckStatus(toolCall: ToolCall): ToolResult {
        val a11yRunning = AccessibilityCoreService.isRunning()
        val adbAvailable = adbFallbackExecutor?.isAvailable == true
        val result = JsonObject()
        result.addProperty("accessibility_running", a11yRunning)
        result.addProperty("adb_connected", adbAvailable)
        val method = when {
            a11yRunning -> "accessibility"
            adbAvailable -> "adb"
            else -> "shell"
        }
        result.addProperty("method", method)
        val msg = when {
            a11yRunning && adbAvailable -> "Accessibility service running + ADB connected. Using accessibility API (ADB as backup)."
            a11yRunning -> "Accessibility service running. Using accessibility API (shell as fallback)."
            adbAvailable -> "Accessibility NOT running, ADB connected. Using ADB shell commands (shell as last resort)."
            else -> "Accessibility NOT running, ADB NOT connected. Using local shell as fallback (requires root/shell permissions). Enable accessibility or connect ADB for better reliability."
        }
        result.addProperty("message", msg)
        return ToolResult(toolCall.id, result.toString())
    }

    // ========================================================================
    // ADB Connection Management
    // ========================================================================

    private suspend fun executeAdbConnect(toolCall: ToolCall): ToolResult {
        val executor = adbFallbackExecutor
            ?: return ToolResult(toolCall.id, """{"success":false,"message":"ADB fallback executor not available (AdbManager not injected)"}""", isError = true)
        val host = toolCall.arguments.get("host")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: host", isError = true)
        val port = toolCall.arguments.get("port")?.asInt ?: 5555

        val result = executor.connect(host, port)
        return ToolResult(toolCall.id, result)
    }

    private suspend fun executeAdbDisconnect(toolCall: ToolCall): ToolResult {
        val executor = adbFallbackExecutor
            ?: return ToolResult(toolCall.id, """{"success":false,"message":"ADB fallback executor not available (AdbManager not injected)"}""", isError = true)
        val result = executor.disconnect()
        return ToolResult(toolCall.id, result)
    }

    private fun executeAdbStatus(toolCall: ToolCall): ToolResult {
        val executor = adbFallbackExecutor
        val result = if (executor != null) {
            executor.getStatus()
        } else {
            """{"connected":false,"state":"unavailable","message":"ADB fallback executor not available (AdbManager not injected)"}"""
        }
        return ToolResult(toolCall.id, result)
    }

    private suspend fun executeAdbPair(toolCall: ToolCall): ToolResult {
        val executor = adbFallbackExecutor
            ?: return ToolResult(toolCall.id, """{"success":false,"message":"ADB fallback executor not available (AdbManager not injected)"}""", isError = true)
        val host = toolCall.arguments.get("host")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: host", isError = true)
        val port = toolCall.arguments.get("port")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: port", isError = true)
        val code = toolCall.arguments.get("code")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: code", isError = true)

        val result = executor.pair(host, port, code)
        return ToolResult(toolCall.id, result)
    }

    // ========================================================================
    // Shell command validation for ADB path
    // ========================================================================

    /**
     * Validate a shell command against the allowlist when going through ADB.
     * Returns null if allowed, or an error message if blocked.
     */
    private fun validateAdbCommand(command: String): String? {
        val trimmed = command.trim()

        // Check for shell injection patterns
        for (pattern in SHELL_INJECTION_PATTERNS) {
            if (trimmed.contains(pattern)) {
                return "Command blocked: contains potentially dangerous pattern '$pattern'. Shell chaining/metacharacters are not allowed through ADB."
            }
        }

        // Check allowlist
        val allowed = ALLOWED_ADB_COMMANDS.any { prefix -> trimmed.startsWith(prefix) }
        if (!allowed) {
            return "Command blocked: '$trimmed' is not in the ADB command allowlist. Allowed prefixes: ${ALLOWED_ADB_COMMANDS.take(10).joinToString(", ")}, ... Use a more specific command."
        }

        return null // Command is allowed
    }

    /**
     * Execute a shell command with 3-tier fallback:
     * 1. If ADB is connected, use ADB (with allowlist validation)
     * 2. Fall back to local ShellExecutor
     */
    private suspend fun executeShellWithFallback(command: String, redactCommand: Boolean = false): Triple<Boolean, String, String> {
        // Try ADB first
        val executor = adbFallbackExecutor
        if (executor != null && executor.isAvailable) {
            val validationError = validateAdbCommand(command)
            if (validationError != null) {
                return Triple(false, validationError, "adb_blocked")
            }
            return try {
                val result = withTimeoutOrNull(ADB_SHELL_TIMEOUT_MS) {
                    executor.executeShellCommand(command)
                }
                if (result != null) {
                    val output = when (result) {
                        is AdbResult.Success -> result.output
                        is AdbResult.Error -> result.message
                    }
                    val success = result is AdbResult.Success
                    val truncated = if (output.length > ADB_SHELL_MAX_OUTPUT)
                        output.take(ADB_SHELL_MAX_OUTPUT) + "\n... (truncated, ${output.length} bytes total)"
                    else output
                    Triple(success, truncated, "adb")
                } else {
                    Triple(false, "ADB shell command timed out after ${ADB_SHELL_TIMEOUT_MS}ms", "adb_timeout")
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (redactCommand) Log.w(TAG, "ADB shell failed, falling back to local shell")
                else Log.w(TAG, "ADB shell failed, falling back to local shell", e)
                // Fall through to local shell
                val shellResult = ShellExecutor.execute(command, redactCommand)
                Triple(shellResult.success, if (shellResult.success) shellResult.output else shellResult.error, "shell")
            }
        }

        // Local shell fallback
        val shellResult = ShellExecutor.execute(command, redactCommand)
        return Triple(shellResult.success, if (shellResult.success) shellResult.output else shellResult.error, "shell")
    }

    // ========================================================================
    // Click — accessibility-first, ADB-fallback, shell-last-resort
    // ========================================================================

    private suspend fun executeClick(toolCall: ToolCall): ToolResult {
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        val control = coroutineContext[DisplayControlContext]
        val crop = control?.cropObservations?.current()
        val metrics = getScreenMetrics(displayId)
            ?: return ToolResult(toolCall.id, "Cannot determine current screen dimensions", isError = true)
        val (x, y) = try {
            if (control != null) requireCoordinateSource(control, toolCall.arguments)
            if (cropScreenshotId(toolCall.arguments) != null) requireCropCurrent(crop, displayId)
            mapScreenshotPoint(toolCall.arguments, metrics.widthPixels, metrics.heightPixels, displayId, crop,
                control?.cropObservations?.hasCrop() == true)
        } catch (e: IllegalArgumentException) {
            return ToolResult(toolCall.id, clickCoordinateError(e), isError = true)
        } catch (e: IllegalStateException) {
            return ToolResult(toolCall.id, e.message ?: "Invalid coordinates", isError = true)
        }
        if (!PhoneActionSupport.pointsWithinScreen(metrics.widthPixels, metrics.heightPixels, listOf(PhoneActionSupport.ScreenPoint(x, y)))) {
            return ToolResult(toolCall.id, "Click point is outside the current display", isError = true)
        }

        // Only an unaccepted dispatch can safely fall through to ADB.
        if (AccessibilityCoreService.isRunning()) {
            try {
                if (control != null) requireCoordinateSource(control, toolCall.arguments)
                if (cropScreenshotId(toolCall.arguments) != null) requireCurrentCropToken(control, crop)
            } catch (e: IllegalArgumentException) {
                return ToolResult(toolCall.id, e.message ?: "Coordinate source expired", isError = true)
            }
            val guard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
            val outcome = awaitAccessibilityGesture(5_000L) { callback ->
                if (guard != null && !guard.validate()) callback(GestureController.GestureOutcome.REJECTED)
                else gestureController.clickWithOutcome(x, y, callback, displayId)
            }
            when (outcome) {
                GestureController.GestureOutcome.COMPLETED -> return actionResult(toolCall.id, true, "Clicked ($x, $y)", "accessibility")
                GestureController.GestureOutcome.INTERRUPTED -> return actionResult(toolCall.id, false, "Click was interrupted and may be partially applied", "accessibility", retryable = false)
                GestureController.GestureOutcome.REJECTED -> {
                    if (coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext] != null)
                        return actionResult(toolCall.id, false, "Recording target changed or click was rejected", "accessibility", retryable = false)
                    Log.w(TAG, "Accessibility click was rejected, falling through to ADB/shell")
                }
            }
        }

        if (coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext] != null)
            return actionResult(toolCall.id, false, "Recording target is unavailable", "accessibility", retryable = false)

        if (secondaryDisplayId() != null) return actionResult(toolCall.id, false, "Secondary display click failed", "accessibility")
        // ADB fallback
        if (adbFallbackExecutor?.isAvailable == true) {
            val adbResult = adbFallbackExecutor!!.click(x, y)
            return ToolResult(toolCall.id, adbResult)
        }

        // Shell last resort
        val shellResult = ShellExecutor.click(x, y)
        return ToolResult(toolCall.id, shellResult).requiringUiPermissionAfterFallback()
    }

    // ========================================================================
    // Long Click
    // ========================================================================

    private suspend fun executeNodeClickAction(toolCall: ToolCall): ToolResult =
        executeWithLegacySearch(toolCall) { executeNodeClickActionOnce(toolCall) }

    private suspend fun executeWithLegacySearch(toolCall: ToolCall, operation: suspend () -> ToolResult): ToolResult {
        val searchArg = toolCall.arguments.get("legacy_search")
        if (searchArg != null && (!searchArg.isJsonPrimitive || !searchArg.asJsonPrimitive.isBoolean))
            return ToolResult(toolCall.id, "Invalid legacy search flag", isError = true)
        var result = operation()
        if (searchArg?.asBoolean != true || !isMissingNode(result) || secondaryDisplayId() != null) return result
        val maxScrolls = settingsRepository?.settingsFlow?.first()?.maxScrollFindCount?.coerceIn(0, MAX_SCROLL_FIND_ATTEMPTS) ?: 0
        repeat(maxScrolls * 3) { index ->
            val direction = if (index < maxScrolls) "down" else "up"
            if (!legacySearchScrollViewportAvailable(toolCall, direction)) return withScrollAttempts(result, index)
            val scroll = executeScroll(ToolCall(toolCall.id, "phone_scroll", JsonObject().apply {
                addProperty("direction", direction)
            }))
            if (!isSuccess(scroll)) return withScrollAttempts(scroll, index)
            delay(LEGACY_SCROLL_FIND_SETTLE_MS)
            result = operation()
            if (!isMissingNode(result)) return withScrollAttempts(result, index + 1)
        }
        return withScrollAttempts(result, maxScrolls * 3)
    }

    private suspend fun legacySearchScrollViewportAvailable(toolCall: ToolCall, direction: String): Boolean {
        val metrics = getScreenMetrics(Display.DEFAULT_DISPLAY) ?: return false
        val points = PhoneActionSupport.scrollPoints(metrics.widthPixels, metrics.heightPixels, direction, 40) ?: return false
        val (start, end) = points
        if (!AccessibilityCoreService.isRunning()) {
            val raw = fallbackUiTree(locatorFrom(toolCall))
            val xml = runCatching { JsonParser.parseString(raw).asJsonObject.takeIf { it.get("success")?.asBoolean == true }
                ?.get("message")?.asString }.getOrNull() ?: return false
            val root = com.alipay.pi.service.accessibility.UiLocator.parseXml(xml) ?: return false
            return com.alipay.pi.service.accessibility.UiLocator.legacyScrollViewportAvailable(root, start.x, start.y, end.x, end.y)
        }
        return withContext(Dispatchers.Main) {
            val root = AccessibilityCoreService.instance?.getActiveWindowRoot(Display.DEFAULT_DISPLAY) ?: return@withContext false
            var matches = 0
            var visited = 0
            fun visit(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int) {
                if (++visited > 10_000 || depth > 100) throw IllegalStateException("UI tree exceeds limits")
                val bounds = Rect().also(node::getBoundsInScreen)
                if (node.isScrollable && node.isVisibleToUser && node.isEnabled &&
                    bounds.contains(start.x, start.y) && bounds.contains(end.x, end.y)) matches++
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    try { visit(child, depth + 1) } finally { @Suppress("DEPRECATION") child.recycle() }
                }
            }
            try { runCatching { visit(root, 0); matches == 1 }.getOrDefault(false) }
            finally { @Suppress("DEPRECATION") root.recycle() }
        }
    }

    private fun isMissingNode(result: ToolResult): Boolean = runCatching {
        JsonParser.parseString(result.content).asJsonObject.get("code")?.asString == "element_not_found"
    }.getOrDefault(false)

    private suspend fun executeNodeClickActionOnce(toolCall: ToolCall): ToolResult {
        if (!validLegacyAssistants(toolCall)) return ToolResult(toolCall.id, "Invalid legacy locator metadata", isError = true)
        val recordingGuard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        if (recordingGuard != null && !withContext(Dispatchers.Main) { recordingGuard.validate() })
            return ToolResult(toolCall.id, "Recording target changed before node lookup", isError = true)
        if (coroutineContext[DisplayControlContext] != null) return ToolResult(toolCall.id,
            "Node click action is not available on a secondary display", isError = true)
        val xpath = toolCall.arguments.get("legacy_xpath")?.asString?.trim()?.takeIf { it.isNotEmpty() }
        val locator = locatorFrom(toolCall)
        if (locator == null && xpath == null) return ToolResult(toolCall.id, "A node locator is required", isError = true)
        if (xpath != null && xpath.length > 2048) return ToolResult(toolCall.id, "XPath exceeds the length limit", isError = true)
        if (xpath != null && !com.alipay.pi.service.accessibility.UiLocator.isValidXpath(xpath)) return ToolResult(toolCall.id, "Unsupported or invalid XPath", isError = true)
        val fractionX = toolCall.arguments.get("fraction_x")?.asDouble ?: 0.5
        val fractionY = toolCall.arguments.get("fraction_y")?.asDouble ?: 0.5
        if (!fractionX.isFinite() || !fractionY.isFinite() || fractionX !in 0.0..1.0 || fractionY !in 0.0..1.0) {
            return ToolResult(toolCall.id, "Node click fractions must be between 0 and 1", isError = true)
        }
        val explicitFractions = if (toolCall.arguments.has("fraction_x") && toolCall.arguments.has("fraction_y")) fractionX to fractionY else null
        val query = UiClickMatcher.Query(locator?.text, locator?.resourceId, locator?.desc)
        val legacyQuery = legacyNodeQuery(xpath, locator)
        var confirmedMissing = false
        var semanticOutcome: Boolean? = null
        val bounds = if (AccessibilityCoreService.isRunning()) {
            withContext(Dispatchers.Main) {
                val match = if (xpath != null || locator?.isLegacy == true) uiQuerier.findXpathMatch(xpath, Display.DEFAULT_DISPLAY, legacyQuery = legacyQuery) else uiQuerier.findClickMatch(query, Display.DEFAULT_DISPLAY)
                if (match.windowAvailable && match.count == 0) {
                    val all = if (xpath != null || locator?.isLegacy == true)
                        uiQuerier.findXpathMatch(xpath, Display.DEFAULT_DISPLAY, includeInvisible = true, requireEnabled = false, legacyQuery = legacyQuery)
                    else match
                    confirmedMissing = all.windowAvailable && (all.count == 0 ||
                        (toolCall.arguments.get("legacy_search")?.asBoolean == true && all.count == 1 &&
                            all.node?.let { !it.isVisibleToUser && it.isEnabled } == true))
                    @Suppress("DEPRECATION") all.node?.recycle()
                }
                val node = match.node ?: run {
                    if (recordingGuard != null) Log.i("RecordNodeDiagnostic", "stage=initial available=${match.windowAvailable} count=${match.count} reason=${match.reason ?: "none"}")
                    return@withContext null
                }
                try {
                    if (!match.windowAvailable || match.count != 1 || !node.refresh() || !node.isVisibleToUser || !node.isEnabled) {
                        if (recordingGuard != null) Log.i("RecordNodeDiagnostic", "stage=refresh result=unavailable")
                        return@withContext null
                    }
                    val original = Rect().also(node::getBoundsInScreen)
                    val current = if (xpath != null || locator?.isLegacy == true) uiQuerier.findXpathMatch(xpath, Display.DEFAULT_DISPLAY, legacyQuery = legacyQuery) else uiQuerier.findClickMatch(query, Display.DEFAULT_DISPLAY)
                    val currentNode = current.node
                    try {
                        val currentBounds = Rect().also { currentNode?.getBoundsInScreen(it) }
                        if (!current.windowAvailable || current.count != 1 || currentNode != node || currentBounds != original) {
                            if (recordingGuard != null) Log.i("RecordNodeDiagnostic", "stage=recheck available=${current.windowAvailable} count=${current.count} same_node=${currentNode == node} same_bounds=${currentBounds == original} reason=${current.reason ?: "none"}")
                            null
                        }
                        else if (xpath != null || locator?.isLegacy == true) {
                            val checked = uiQuerier.findXpathMatch(xpath, Display.DEFAULT_DISPLAY, legacyQuery = legacyQuery, requireUnobscured = true,
                                unobscuredFractions = explicitFractions)
                            try {
                                val checkedBounds = Rect().also { checked.node?.getBoundsInScreen(it) }
                                if (checked.windowAvailable && checked.count == 1 && checked.node == node && checkedBounds == original) original else {
                                    if (checked.reason == "passive_overlap" && explicitFractions != null && toolCall.name == "phone_click_element_at" &&
                                        toolCall.arguments.get("legacy_accessibility_node")?.asBoolean == true && !original.isEmpty &&
                                        (recordingGuard == null || recordingGuard.validate())) {
                                        val activeRoot = AccessibilityCoreService.instance?.getActiveWindowRoot(Display.DEFAULT_DISPLAY)
                                        try {
                                            if (activeRoot != null && activeRoot.windowId == node.windowId && activeRoot.packageName == node.packageName &&
                                                node.refresh() && Rect().also(node::getBoundsInScreen) == original) {
                                                @Suppress("DEPRECATION") var ancestor = android.view.accessibility.AccessibilityNodeInfo.obtain(node)
                                                try {
                                                    for (depth in 0 until 30) {
                                                        if (ancestor.windowId != node.windowId || ancestor.packageName != node.packageName ||
                                                            !ancestor.isVisibleToUser || !ancestor.isEnabled || ancestor.isPassword) break
                                                        val ancestorBounds = Rect().also(ancestor::getBoundsInScreen)
                                                        val px = (original.left + original.width() * fractionX).toInt().coerceIn(original.left, original.right - 1)
                                                        val py = (original.top + original.height() * fractionY).toInt().coerceIn(original.top, original.bottom - 1)
                                                        if (!ancestorBounds.contains(px, py)) break
                                                        if (ancestor.isClickable) {
                                                            val rootBeforeClick = AccessibilityCoreService.instance?.getActiveWindowRoot(Display.DEFAULT_DISPLAY)
                                                            val currentWindow = try { rootBeforeClick != null && rootBeforeClick.windowId == node.windowId && rootBeforeClick.packageName == node.packageName }
                                                            finally { @Suppress("DEPRECATION") rootBeforeClick?.recycle() }
                                                            if (!currentWindow || !node.refresh() || Rect().also(node::getBoundsInScreen) != original ||
                                                                (recordingGuard != null && !recordingGuard.validate())) break
                                                            semanticOutcome = try { ancestor.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
                                                            break
                                                        }
                                                        val parent = ancestor.parent ?: break
                                                        @Suppress("DEPRECATION") ancestor.recycle()
                                                        ancestor = parent
                                                    }
                                                } finally { @Suppress("DEPRECATION") ancestor.recycle() }
                                            }
                                        } finally { @Suppress("DEPRECATION") activeRoot?.recycle() }
                                    }
                                    if (recordingGuard != null) Log.i("RecordNodeDiagnostic", "stage=visibility available=${checked.windowAvailable} count=${checked.count} same_node=${checked.node == node} same_bounds=${checkedBounds == original} reason=${checked.reason ?: "none"}")
                                    null
                                }
                            }
                            finally { @Suppress("DEPRECATION") checked.node?.recycle() }
                        } else original
                    } finally { @Suppress("DEPRECATION") currentNode?.recycle() }
                } finally { @Suppress("DEPRECATION") node.recycle() }
            }
        } else {
            val raw = fallbackUiTree(locator)
            val unavailable = ToolResult(toolCall.id, raw).requiringUiPermissionAfterFallback()
            if (unavailable.requiredPermission != null) return unavailable
            val match = runCatching {
                val result = JsonParser.parseString(raw).asJsonObject
                if (result.get("success")?.asBoolean != true) null
                else if (xpath == null && locator?.isLegacy != true) UiClickMatcher.findInXml(result.get("message").asString, query)
                else {
                    val root = com.alipay.pi.service.accessibility.UiLocator.parseXml(result.get("message").asString)
                        ?: return@runCatching null
                    val candidates = legacyMatches(root, xpath, locator)
                    val matches = candidates
                        .filter { it.enabled && it.visible && it.bounds?.let { b -> b.width > 0 && b.height > 0 } == true }
                    when (matches.size) {
                        0 -> if (candidates.isEmpty()) UiClickMatcher.XmlResult.Missing else UiClickMatcher.XmlResult.Ambiguous
                        1 -> matches.single().let { selected ->
                            val b = requireNotNull(selected.bounds)
                            val point = explicitFractions?.let { f ->
                                (b.left + b.width * f.first).toInt().coerceIn(b.left, b.right - 1) to
                                    (b.top + b.height * f.second).toInt().coerceIn(b.top, b.bottom - 1)
                            }
                            if (!com.alipay.pi.service.accessibility.UiLocator.nodeUnobscured(root, selected, point)) UiClickMatcher.XmlResult.Ambiguous
                            else UiClickMatcher.XmlResult.Found(UiClickMatcher.Bounds(b.left, b.top, b.right, b.bottom))
                        }
                        else -> UiClickMatcher.XmlResult.Ambiguous
                    }
                }
            }.getOrNull()
            if (match is UiClickMatcher.XmlResult.Missing) confirmedMissing = true
            (match as? UiClickMatcher.XmlResult.Found)?.bounds?.let { Rect(it.left, it.top, it.right, it.bottom) }
        }
        if (semanticOutcome == true) return actionResult(toolCall.id, true, "Clicked accessibility target", "accessibility")
        if (semanticOutcome == false) return actionResult(toolCall.id, false, "Accessibility action result unavailable", "accessibility", retryable = false)
        if (bounds == null) {
            if (confirmedMissing && toolCall.name == "phone_click_element_if_exists_at") return optionalClickResult(toolCall.id, false)
            if (confirmedMissing) return ToolResult(toolCall.id, JsonObject().apply {
                addProperty("success", false); addProperty("code", "element_not_found")
                addProperty("message", "Node click target not found")
            }.toString(), isError = true)
            return ToolResult(toolCall.id, "Node click target not found, ambiguous or unavailable", isError = true)
        }
        if (bounds.isEmpty) return ToolResult(toolCall.id, "Node click target has empty bounds", isError = true)
        val x = (bounds.left + bounds.width() * fractionX).toInt().coerceIn(bounds.left, bounds.right - 1)
        val y = (bounds.top + bounds.height() * fractionY).toInt().coerceIn(bounds.top, bounds.bottom - 1)
        val arguments = JsonObject().apply {
            addProperty("x", x); addProperty("y", y)
            toolCall.arguments.get("duration_ms")?.let { add("duration_ms", it.deepCopy()) }
            toolCall.arguments.get("count")?.let { add("count", it.deepCopy()) }
            toolCall.arguments.get("interval_ms")?.let { add("interval_ms", it.deepCopy()) }
        }
        return when (toolCall.name) {
            "phone_multi_click_element" -> executeMultiClick(ToolCall(toolCall.id, "phone_multi_click", arguments))
            "phone_click_element_at", "phone_click_element_if_exists_at" -> {
                val result = executeClick(ToolCall(toolCall.id, "phone_click", arguments))
                if (toolCall.name == "phone_click_element_if_exists_at" && isSuccess(result)) optionalClickResult(toolCall.id, true) else result
            }
            else -> executeLongClick(ToolCall(toolCall.id, "phone_long_click", arguments))
        }
    }

    private suspend fun executeLongClick(toolCall: ToolCall): ToolResult {
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        val x = toolCall.arguments.get("x")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: x", isError = true)
        val y = toolCall.arguments.get("y")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: y", isError = true)
        val durationMs = toolCall.arguments.get("duration_ms")?.asLong ?: 500L
        val metrics = getScreenMetrics(displayId)
            ?: return ToolResult(toolCall.id, "Cannot determine current screen dimensions", isError = true)
        if (!PhoneActionSupport.pointsWithinScreen(metrics.widthPixels, metrics.heightPixels, listOf(PhoneActionSupport.ScreenPoint(x, y)))) {
            return ToolResult(toolCall.id, "Long-click point is outside the current display", isError = true)
        }
        if (durationMs !in 50L..PhoneActionSupport.MAX_GESTURE_DURATION_MS) {
            return ToolResult(toolCall.id, "duration_ms must be between 50 and 30000", isError = true)
        }

        // Only an unaccepted dispatch can safely fall through to ADB.
        if (AccessibilityCoreService.isRunning()) {
            val guard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
            val outcome = awaitAccessibilityGesture(durationMs + 3_000L) { callback ->
                if (guard != null && !guard.validate()) callback(GestureController.GestureOutcome.REJECTED)
                else gestureController.longClickWithOutcome(x, y, durationMs, callback, displayId)
            }
            when (outcome) {
                GestureController.GestureOutcome.COMPLETED -> return actionResult(toolCall.id, true, "Long clicked ($x, $y) ${durationMs}ms", "accessibility")
                GestureController.GestureOutcome.INTERRUPTED -> return actionResult(toolCall.id, false, "Long click was interrupted and may be partially applied", "accessibility", retryable = false)
                GestureController.GestureOutcome.REJECTED -> {
                    if (guard != null) return actionResult(toolCall.id, false, "Recording target changed or long click was rejected", "accessibility", retryable = false)
                    Log.w(TAG, "Accessibility long click was rejected, falling through to ADB/shell")
                }
            }
        }

        if (coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext] != null)
            return actionResult(toolCall.id, false, "Recording target is unavailable", "accessibility", retryable = false)

        if (secondaryDisplayId() != null) return actionResult(toolCall.id, false, "Secondary display long click failed", "accessibility")
        // ADB fallback
        if (adbFallbackExecutor?.isAvailable == true) {
            val adbResult = adbFallbackExecutor!!.longClick(x, y, durationMs)
            return ToolResult(toolCall.id, adbResult)
        }

        // Shell last resort
        val shellResult = ShellExecutor.longClick(x, y, durationMs)
        return ToolResult(toolCall.id, shellResult).requiringUiPermissionAfterFallback()
    }

    // ========================================================================
    // Swipe
    // ========================================================================

    private suspend fun executeSwipe(toolCall: ToolCall): ToolResult {
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        val startX = toolCall.arguments.get("start_x")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: start_x", isError = true)
        val startY = toolCall.arguments.get("start_y")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: start_y", isError = true)
        val endX = toolCall.arguments.get("end_x")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: end_x", isError = true)
        val endY = toolCall.arguments.get("end_y")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: end_y", isError = true)
        val durationMs = toolCall.arguments.get("duration_ms")?.asLong ?: 300L
        val metrics = getScreenMetrics(displayId)
            ?: return ToolResult(toolCall.id, "Cannot determine current screen dimensions", isError = true)
        if (!PhoneActionSupport.pointsWithinScreen(metrics.widthPixels, metrics.heightPixels,
                listOf(PhoneActionSupport.ScreenPoint(startX, startY), PhoneActionSupport.ScreenPoint(endX, endY)))) {
            return ToolResult(toolCall.id, "Swipe point is outside the current display", isError = true)
        }
        if (durationMs !in 50L..PhoneActionSupport.MAX_GESTURE_DURATION_MS) {
            return ToolResult(toolCall.id, "duration_ms must be between 50 and 30000", isError = true)
        }

        val guard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        if (swipeAccessibilityAvailable()) {
            val outcome = awaitAccessibilityGesture(durationMs + 3_000L) { callback ->
                if (guard != null && !guard.validate()) callback(GestureController.GestureOutcome.REJECTED)
                else gestureController.swipeWithOutcome(startX, startY, endX, endY, durationMs, callback, displayId)
            }
            when (outcome) {
                GestureController.GestureOutcome.COMPLETED -> return actionResult(toolCall.id, true, "Swiped ($startX,$startY)->($endX,$endY)", "accessibility")
                GestureController.GestureOutcome.INTERRUPTED -> return actionResult(toolCall.id, false, "Swipe was interrupted and may be partially applied", "accessibility", retryable = false)
                GestureController.GestureOutcome.REJECTED -> {
                    if (guard != null) return actionResult(toolCall.id, false, "Recording target changed or swipe was rejected", "accessibility", retryable = false)
                    Log.w(TAG, "Accessibility swipe was rejected, falling through to ADB/shell")
                }
            }
        }

        if (guard != null) return actionResult(toolCall.id, false, "Recording target is unavailable", "accessibility", retryable = false)

        if (secondaryDisplayId() != null) return actionResult(toolCall.id, false, "Secondary display swipe failed", "accessibility")
        // ADB fallback
        if (adbFallbackExecutor?.isAvailable == true) {
            val adbResult = adbFallbackExecutor!!.swipe(startX, startY, endX, endY, durationMs)
            return ToolResult(toolCall.id, adbResult)
        }

        // Shell last resort
        val shellResult = ShellExecutor.swipe(startX, startY, endX, endY, durationMs)
        return ToolResult(toolCall.id, shellResult).requiringUiPermissionAfterFallback()
    }

    private suspend fun executeMultiClick(toolCall: ToolCall): ToolResult {
        val x = toolCall.arguments.get("x")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: x", isError = true)
        val y = toolCall.arguments.get("y")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: y", isError = true)
        val count = toolCall.arguments.get("count")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: count", isError = true)
        val intervalMs = toolCall.arguments.get("interval_ms")?.asLong ?: 100L
        PhoneActionSupport.validateMultiClick(count, intervalMs)?.let {
            return ToolResult(toolCall.id, it, isError = true)
        }
        if (x < 0 || y < 0) return ToolResult(toolCall.id, "coordinates must be non-negative", isError = true)

        if (coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext] == null &&
            !AccessibilityCoreService.isRunning() && secondaryDisplayId() == null &&
            coroutineContext[DisplayControlContext] == null && adbFallbackExecutor?.isAvailable == true &&
            (count - 1L) * intervalMs + minOf(40L, intervalMs / 2) <= 30_000L) {
            val result = adbFallbackExecutor!!.multiClick(x, y, count, intervalMs)
            return actionResult(toolCall.id, result.completed,
                if (result.completed) "Clicked ($x, $y) $count times" else "Scheduled multi-click failed or could not be confirmed",
                "adb", retryable = !result.mayHaveStarted)
        }

        repeat(count) { index ->
            val clickStartedAt = android.os.SystemClock.elapsedRealtime()
            val arguments = JsonObject().apply { addProperty("x", x); addProperty("y", y) }
            val result = executeClick(ToolCall("${toolCall.id}-$index", "phone_click", arguments))
            if (!isSuccess(result)) {
                if (index == 0 && result.requiredPermission != null) return result.copy(toolCallId = toolCall.id)
                return actionResult(
                    toolCall.id,
                    false,
                    "Multi-click stopped at ${index + 1}/$count: ${result.content}",
                    "composite", retryable = false
                )
            }
            if (index < count - 1) delay(PhoneActionSupport.multiClickWaitMs(
                intervalMs, android.os.SystemClock.elapsedRealtime() - clickStartedAt))
        }
        return actionResult(toolCall.id, true, "Clicked ($x, $y) $count times", "composite")
    }

    private suspend fun executeRecordedMultiTouch(toolCall: ToolCall): ToolResult {
        if (coroutineContext[DisplayControlContext] != null) return actionResult(toolCall.id, false, "Recorded multi-touch requires the primary display", "unavailable")
        val metrics = getScreenMetrics(Display.DEFAULT_DISPLAY)
            ?: return actionResult(toolCall.id, false, "Cannot determine current screen dimensions", "unavailable")
        val plan = toolCall.arguments.get("plan")?.let {
            com.alipay.pi.testing.RecordedMultiTouchCodec.decode(it, metrics.widthPixels, metrics.heightPixels)
        } ?: return actionResult(toolCall.id, false, "Invalid recorded multi-touch plan", "unavailable")
        val adb = adbFallbackExecutor?.takeIf { it.isLocalAvailable }
            ?: return localAdbRequired(toolCall.id, "Recorded multi-touch requires local ADB")
        val result = adb.recordedMultiTouch(plan)
        val message = when {
            result.completed -> "Recorded multi-touch completed"
            result.releaseConfirmed -> "Multi-touch was applied, but timing or cleanup could not be confirmed"
            result.mayHaveStarted -> "Multi-touch may be partially applied; input release could not be confirmed"
            else -> "Multi-touch unavailable before input"
        }
        return actionResult(toolCall.id, result.completed, message, "adb", retryable = result.completed || !result.mayHaveStarted)
    }

    private suspend fun executeGesture(toolCall: ToolCall): ToolResult {
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        val metrics = getScreenMetrics(displayId)
            ?: return ToolResult(toolCall.id, "Cannot determine current screen dimensions", isError = true)
        val absolute = toolCall.arguments.get("points")
        val screenPoints = toolCall.arguments.get("legacy_screen_points")
        val nodePoints = toolCall.arguments.get("legacy_node_points")
        val safeArg = toolCall.arguments.get("require_non_sensitive")
        if (safeArg != null && (!safeArg.isJsonPrimitive || !safeArg.asJsonPrimitive.isBoolean))
            return ToolResult(toolCall.id, "Invalid sensitive-node guard", isError = true)
        val guardedNode = nodePoints != null && safeArg?.asBoolean == true
        if (listOf(absolute, screenPoints, nodePoints).count { it != null } != 1) return ToolResult(toolCall.id, "Provide exactly one gesture point array", isError = true)
        val relative = screenPoints ?: nodePoints
        val equalSegments = toolCall.arguments.get("legacy_equal_segment_time")?.asBoolean == true
        val dynamic = toolCall.arguments.get("legacy_dynamic_points")?.asBoolean == true
        val array = if (dynamic) runCatching {
            require(equalSegments && relative != null && relative.isJsonPrimitive && relative.asJsonPrimitive.isString)
            val raw = relative.asString
            require(raw.length <= 65_536 && com.alipay.pi.testing.ImportJsonDepth.isAllowed(raw))
            val parsed = JsonParser.parseString(raw).asJsonArray
            require(parsed.all { point -> point.isJsonObject && listOf("x", "y").all { key ->
                point.asJsonObject.get(key)?.let { it.isJsonPrimitive && it.asJsonPrimitive.isNumber } == true
            } })
            parsed
        }.getOrNull() else (absolute ?: relative)?.takeIf { it.isJsonArray }?.asJsonArray
        if (array == null) return ToolResult(toolCall.id, "Gesture points must be an array", isError = true)
        val maxPoints = if (equalSegments) PhoneActionSupport.MAX_LEGACY_GESTURE_POINTS else PhoneActionSupport.MAX_GESTURE_POINTS
        if (array.size() !in 2..maxPoints) return ToolResult(toolCall.id, "Gesture point count exceeds the supported range", isError = true)
        val bounds = if (nodePoints != null) resolveLegacyGestureBounds(toolCall, displayId, metrics.widthPixels, metrics.heightPixels)
            ?: return ToolResult(toolCall.id, "Gesture target not found, ambiguous or unavailable", isError = true)
        else Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        val points = runCatching {
            array.map { element ->
                val point = element.asJsonObject
                if (relative != null) {
                    val x = point.get("x").asDouble; val y = point.get("y").asDouble
                    require(x.isFinite() && y.isFinite() && x >= 0 && x < 1 && y >= 0 && y < 1)
                    PhoneActionSupport.ScreenPoint(bounds.left + (x.toFloat() * bounds.width()).toInt(), bounds.top + (y.toFloat() * bounds.height()).toInt())
                } else PhoneActionSupport.ScreenPoint(point.get("x").asInt, point.get("y").asInt)
            }
        }.getOrElse {
            return ToolResult(toolCall.id, "Invalid gesture coordinates", isError = true)
        }
        val legacySegment = toolCall.arguments.get("legacy_segment_duration_ms")
        val durationMs = if (legacySegment != null) {
            if (!equalSegments || toolCall.arguments.has("duration_ms")) return ToolResult(toolCall.id, "Invalid legacy gesture timing", isError = true)
            val segment = runCatching {
                val value = legacySegment.asJsonPrimitive
                if (value.isNumber) value.asBigDecimal.longValueExact() else value.asString.toLongOrNull()
            }.getOrNull() ?: return ToolResult(toolCall.id, "Legacy segment duration must be an integer", isError = true)
            PhoneActionSupport.legacyGestureDuration(segment, points.size)
                ?: return ToolResult(toolCall.id, "Legacy gesture duration is out of range", isError = true)
        } else toolCall.arguments.get("duration_ms")?.asLong ?: 500L
        val rawOffsets = toolCall.arguments.get("offsets_ms")
        val offsets = if (rawOffsets == null) null else runCatching {
            require(relative == null && !equalSegments && rawOffsets.isJsonArray)
            rawOffsets.asJsonArray.map { value ->
                require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
                value.asBigDecimal.longValueExact()
            }.also { require(com.alipay.pi.testing.LocalGestureReplay.validOffsets(it, points.size, durationMs)) }
        }.getOrElse { return ToolResult(toolCall.id, "Invalid gesture timing", isError = true) }
        PhoneActionSupport.validateGesture(points, durationMs, legacyTiming = equalSegments)?.let {
            return ToolResult(toolCall.id, it, isError = true)
        }
        val segments = points.size - 1
        if (equalSegments && (durationMs % segments != 0L || durationMs / segments < 1L)) {
            return ToolResult(toolCall.id, "Legacy gesture duration must divide evenly into positive segment durations", isError = true)
        }
        if (!PhoneActionSupport.pointsWithinScreen(metrics.widthPixels, metrics.heightPixels, points)) {
            return ToolResult(toolCall.id, "Gesture point is outside the current display", isError = true)
        }

        val recordingGuard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        if (offsets != null && (recordingGuard != null || guardedNode))
            return actionResult(toolCall.id, false, "Timed gesture is unavailable during recording", "unavailable", retryable = false)
        if (offsets != null) {
            if (secondaryDisplayId() != null) return actionResult(toolCall.id, false, "Timed gesture requires the primary display", "unavailable")
            val adb = adbFallbackExecutor?.takeIf { it.isLocalAvailable }
                ?: return localAdbRequired(toolCall.id, "Timed gesture requires local ADB")
            val result = adb.continuousGesture(points, durationMs, offsetsMs = offsets)
            val message = when {
                result.completed -> "Timed gesture completed"
                result.releaseConfirmed -> "Gesture was applied, but its timing or cleanup could not be confirmed"
                result.mayHaveStarted -> "Gesture may be partially applied; input release could not be confirmed"
                else -> "Timed gesture unavailable before input"
            }
            return actionResult(toolCall.id, result.completed, message, "adb", retryable = result.completed || !result.mayHaveStarted)
        }

        if (recordingGuard == null && !guardedNode && equalSegments && points.size > 2 && secondaryDisplayId() == null && adbFallbackExecutor?.isLocalAvailable == true) {
            val result = adbFallbackExecutor.continuousGesture(points, durationMs, equalSegmentTime = true)
            val message = when {
                result.completed -> "Continuous gesture completed"
                result.releaseConfirmed -> "Gesture was applied, but its timing or cleanup could not be confirmed"
                result.mayHaveStarted -> "Gesture may be partially applied; input release could not be confirmed"
                else -> "Continuous gesture unavailable before input"
            }
            return actionResult(toolCall.id, result.completed, message, "adb", retryable = result.completed || !result.mayHaveStarted)
        }

        if (AccessibilityCoreService.isRunning()) {
            val path = points.map { PointF(it.x.toFloat(), it.y.toFloat()) }
            val outcome = if (equalSegments && points.size > 2) {
                awaitSegmentedAccessibilityGesture(durationMs + 3_000L) { callback, active ->
                    if ((recordingGuard != null && !recordingGuard.validate()) || (guardedNode && !safeGestureTargetMatches(toolCall, displayId, bounds))) callback(GestureController.GestureOutcome.REJECTED)
                    else gestureController.segmentedGestureWithOutcome(path, durationMs / segments,
                        { active() && (recordingGuard == null || recordingGuard.validate()) && (!guardedNode || safeGestureTargetMatches(toolCall, displayId, bounds)) }, callback, displayId)
                }
            } else awaitAccessibilityGesture(durationMs + 3_000L) { callback ->
                if ((recordingGuard != null && !recordingGuard.validate()) || (guardedNode && !safeGestureTargetMatches(toolCall, displayId, bounds))) callback(GestureController.GestureOutcome.REJECTED)
                else gestureController.gestureWithOutcome(path, durationMs, callback, displayId)
            }
            when (outcome) {
                GestureController.GestureOutcome.COMPLETED -> return actionResult(toolCall.id, true, "Gesture completed", "accessibility")
                GestureController.GestureOutcome.INTERRUPTED -> return actionResult(toolCall.id, false, "Gesture was interrupted and may be partially applied", "accessibility", retryable = false)
                GestureController.GestureOutcome.REJECTED -> Unit
            }
        }

        if (recordingGuard != null || guardedNode) return actionResult(toolCall.id, false, "Gesture target changed or gesture was rejected", "accessibility", retryable = false)
        if (secondaryDisplayId() != null) return actionResult(toolCall.id, false, "Secondary display gesture failed", "accessibility")
        if (points.size > 2) {
            val result = adbFallbackExecutor?.takeIf { it.isAvailable }?.continuousGesture(
                points, durationMs, equalSegments
            )
                ?: return actionResult(toolCall.id, false, "Continuous multi-point gesture requires local ADB or accessibility", "unavailable")
                    .requiringUiPermissionAfterFallback()
            val message = when {
                result.completed -> "Continuous gesture completed"
                result.releaseConfirmed -> "Gesture was applied, but its timing or cleanup could not be confirmed"
                result.mayHaveStarted -> "Gesture may be partially applied; input release could not be confirmed"
                else -> "Continuous gesture unavailable before input"
            }
            return actionResult(toolCall.id, result.completed, message, "adb", retryable = result.completed || !result.mayHaveStarted)
        }
        val start = points.first(); val end = points.last()
        val raw = if (adbFallbackExecutor?.isAvailable == true) {
            adbFallbackExecutor.swipe(start.x, start.y, end.x, end.y, durationMs)
        } else ShellExecutor.swipe(start.x, start.y, end.x, end.y, durationMs)
        val success = runCatching { JsonParser.parseString(raw).asJsonObject.get("success")?.asBoolean == true }.getOrDefault(false)
        return actionResult(toolCall.id, success, if (success) "Gesture completed" else "Gesture failed: $raw", "fallback")
            .requiringUiPermissionAfterFallback()
    }

    private fun safeGestureTargetMatches(toolCall: ToolCall, displayId: Int, expectedBounds: Rect): Boolean {
        val xpath = toolCall.arguments.get("legacy_xpath")?.asString?.trim()?.takeIf { it.isNotEmpty() }
        val locator = locatorFrom(toolCall)
        if (xpath == null && locator == null) return false
        val match = if (xpath != null || locator?.isLegacy == true) uiQuerier.findXpathMatch(xpath, displayId, legacyQuery = legacyNodeQuery(xpath, locator, displayId))
            else uiQuerier.findClickMatch(UiClickMatcher.Query(locator?.text, locator?.resourceId, locator?.desc), displayId)
        val node = match.node ?: return false
        try {
            val root = AccessibilityCoreService.instance?.getActiveWindowRoot(displayId) ?: return false
            try {
                return match.windowAvailable && match.count == 1 && node.refresh() &&
                    Rect().also(node::getBoundsInScreen) == expectedBounds && isSafeRecordingNodeRead(node, root)
            } finally { @Suppress("DEPRECATION") root.recycle() }
        } finally { @Suppress("DEPRECATION") node.recycle() }
    }

    private suspend fun resolveLegacyGestureBounds(toolCall: ToolCall, displayId: Int, width: Int, height: Int): Rect? {
        if (!validLegacyAssistants(toolCall)) return null
        val safeArg = toolCall.arguments.get("require_non_sensitive")
        if (safeArg != null && (!safeArg.isJsonPrimitive || !safeArg.asJsonPrimitive.isBoolean)) return null
        val requireSafeNode = safeArg?.asBoolean == true
        if (requireSafeNode && (toolCall.arguments.has("template_base64") || !AccessibilityCoreService.isRunning())) return null
        val bounds = if (toolCall.arguments.has("template_base64")) {
            val image = try { performImageMatch(toolCall.arguments) } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                return null
            }
            if (!image.found || image.screenshotWidth != width || image.screenshotHeight != height) return null
            Rect(image.left, image.top, image.right, image.bottom)
        } else {
            val xpath = toolCall.arguments.get("legacy_xpath")?.asString?.trim()?.takeIf { it.isNotEmpty() }
            if (xpath != null && !com.alipay.pi.service.accessibility.UiLocator.isValidXpath(xpath)) return null
            val locator = locatorFrom(toolCall)
            if (xpath == null && locator == null) return null
            val query = UiClickMatcher.Query(locator?.text, locator?.resourceId, locator?.desc)
            if (AccessibilityCoreService.isRunning()) withContext(Dispatchers.Main) {
                val match = if (xpath != null || locator?.isLegacy == true) uiQuerier.findXpathMatch(xpath, displayId, legacyQuery = legacyNodeQuery(xpath, locator, displayId))
                    else uiQuerier.findClickMatch(query, displayId)
                val node = match.node ?: return@withContext null
                try {
                    if (!match.windowAvailable || match.count != 1 || !node.refresh() || !node.isVisibleToUser || !node.isEnabled) return@withContext null
                    if (requireSafeNode) {
                        val root = AccessibilityCoreService.instance?.getActiveWindowRoot(displayId) ?: return@withContext null
                        val safe = try { isSafeRecordingNodeRead(node, root) } finally { @Suppress("DEPRECATION") root.recycle() }
                        if (!safe) return@withContext null
                    }
                    val initial = Rect().also(node::getBoundsInScreen)
                    val current = if (xpath != null || locator?.isLegacy == true) uiQuerier.findXpathMatch(xpath, displayId, legacyQuery = legacyNodeQuery(xpath, locator, displayId))
                        else uiQuerier.findClickMatch(query, displayId)
                    val again = current.node
                    try {
                        if (!current.windowAvailable || current.count != 1 || again != node || Rect().also { again?.getBoundsInScreen(it) } != initial) null else initial
                    } finally { @Suppress("DEPRECATION") again?.recycle() }
                } finally { @Suppress("DEPRECATION") node.recycle() }
            } else {
                if (displayId != Display.DEFAULT_DISPLAY) return null
                val raw = fallbackUiTree(locator)
                runCatching {
                    val data = JsonParser.parseString(raw).asJsonObject
                    if (data.get("success")?.asBoolean != true) return@runCatching null
                    val root = com.alipay.pi.service.accessibility.UiLocator.parseXml(data.get("message").asString) ?: return@runCatching null
                    val candidates = legacyMatches(root, xpath, locator).filter { it.enabled && it.visible && it.bounds?.let { b -> b.width > 0 && b.height > 0 } == true }
                    candidates.singleOrNull()?.bounds?.let { Rect(it.left, it.top, it.right, it.bottom) }
                }.getOrNull()
            }
        } ?: return null
        return bounds.takeIf { !it.isEmpty && it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height }
    }

    private suspend fun executePinch(toolCall: ToolCall): ToolResult {
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        val metrics = getScreenMetrics(displayId)
            ?: return ToolResult(toolCall.id, "Cannot determine current screen dimensions", isError = true)
        val legacy = toolCall.arguments.get("legacy_pinch_direction")?.asString
        if (legacy != null && (legacy !in setOf("in", "out") || listOf("center_x", "center_y", "start_radius", "end_radius").any(toolCall.arguments::has)))
            return ToolResult(toolCall.id, "Invalid legacy pinch parameters", isError = true)
        val centerX = if (legacy != null) metrics.widthPixels / 2 else toolCall.arguments.get("center_x")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: center_x", isError = true)
        val centerY = if (legacy != null) metrics.heightPixels / 2 else toolCall.arguments.get("center_y")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: center_y", isError = true)
        val startRadius = if (legacy != null) metrics.widthPixels / if (legacy == "in") 2 else 6 else toolCall.arguments.get("start_radius")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: start_radius", isError = true)
        val endRadius = if (legacy != null) metrics.widthPixels / if (legacy == "in") 6 else 2 else toolCall.arguments.get("end_radius")?.asInt
            ?: return ToolResult(toolCall.id, "Missing required parameter: end_radius", isError = true)
        val durationMs = toolCall.arguments.get("duration_ms")?.asLong ?: 500L
        if (durationMs !in 50L..PhoneActionSupport.MAX_GESTURE_DURATION_MS) {
            return ToolResult(toolCall.id, "duration_ms must be between 50 and 30000", isError = true)
        }
        val strokes = (if (legacy != null) PhoneActionSupport.legacyPinchStrokes(metrics.widthPixels, metrics.heightPixels, startRadius, endRadius)
            else PhoneActionSupport.pinchStrokes(centerX, centerY, startRadius, endRadius))
            ?: return ToolResult(toolCall.id, "Pinch center/radii are invalid or radii are equal", isError = true)
        if (!PhoneActionSupport.pointsWithinScreen(metrics.widthPixels, metrics.heightPixels,
                listOf(strokes.firstStart, strokes.firstEnd, strokes.secondStart, strokes.secondEnd))) {
            return ToolResult(toolCall.id, "Pinch point is outside the current display", isError = true)
        }
        if (!AccessibilityCoreService.isRunning()) {
            return actionResult(toolCall.id, false, "Pinch requires the accessibility service for simultaneous pointers", "unavailable")
                .requiringIfMissing(CapabilityPermission.ACCESSIBILITY, context)
        }
        val recordingGuard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        val success = awaitAccessibilityAction(durationMs + 3_000L) { callback ->
            if (recordingGuard != null && !recordingGuard.validate()) callback(false)
            else gestureController.pinch(strokes, durationMs, callback, displayId)
        }
        val direction = if (endRadius > startRadius) "out" else "in"
        return actionResult(toolCall.id, success, "Pinch $direction ${if (success) "completed" else "failed"}", "accessibility", retryable = success)
    }

    // ========================================================================
    // Click Element — accessibility only (shell fallback via UI dump + tap)
    // ========================================================================

    private suspend fun executeClickElement(toolCall: ToolCall): ToolResult {
        val fallbackValue = toolCall.arguments.get("recorded_stable_fallback")
        if (fallbackValue != null && (!fallbackValue.isJsonPrimitive || !fallbackValue.asJsonPrimitive.isBoolean)) {
            return ToolResult(toolCall.id, "Invalid recorded click fallback", isError = true)
        }
        suspend fun attempt(): ToolResult {
            val exact = executeClickElementOnce(toolCall)
            if (isSuccess(exact) || isClickGuardFailure(exact) || fallbackValue?.asBoolean != true || exact.isError || !isMissingNode(exact)) return exact
            val hasText = toolCall.arguments.get("text")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.isNotBlank() == true
            val hasStable = listOf("resource_id", "desc").any { key ->
                toolCall.arguments.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.isNotBlank() == true
            }
            if (!hasText || !hasStable) return exact
            val fallbackArgs = toolCall.arguments.deepCopy().apply {
                remove("text"); remove("exact_text")
                if (get("desc")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.isNotBlank() == true)
                    addProperty("exact_desc", true)
            }
            return executeClickElementOnce(ToolCall(toolCall.id, toolCall.name, fallbackArgs))
        }
        var result = attempt()
        if (isSuccess(result) || isClickGuardFailure(result) || (fallbackValue?.asBoolean == true && !isMissingNode(result))) return result
        if (!SecondaryDisplayToolPolicy.allowsAutomaticElementScroll(secondaryDisplayId() != null)) return result

        val maxScrolls = settingsRepository?.settingsFlow?.first()?.maxScrollFindCount
            ?.coerceIn(0, MAX_SCROLL_FIND_ATTEMPTS)
            ?: 0
        repeat(maxScrolls) { index ->
            val scroll = executeScroll(
                ToolCall(toolCall.id, "phone_scroll", JsonObject().apply { addProperty("direction", "up") })
            )
            if (!isSuccess(scroll)) return withScrollAttempts(result, index)
            delay(SCROLL_FIND_SETTLE_MS)
            result = attempt()
            if (isSuccess(result)) return withScrollAttempts(result, index + 1)
            if (isClickGuardFailure(result)) return withScrollAttempts(result, index + 1)
            if (fallbackValue?.asBoolean == true && !isMissingNode(result)) return withScrollAttempts(result, index + 1)
        }
        return withScrollAttempts(result, maxScrolls)
    }

    private suspend fun executeClickElementOnce(toolCall: ToolCall): ToolResult {
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        requireSecondaryWindow(displayId)
        val keyboardExact = toolCall.arguments.get("legacy_keyboard_exact")?.let {
            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isBoolean) return ToolResult(toolCall.id, "Invalid keyboard match mode", isError = true)
            it.asBoolean
        } ?: false
        val exactText = toolCall.arguments.get("exact_text")?.let {
            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isBoolean) return ToolResult(toolCall.id, "Invalid exact text match mode", isError = true)
            it.asBoolean
        } ?: false
        val exactDesc = toolCall.arguments.get("exact_desc")?.let {
            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isBoolean) return ToolResult(toolCall.id, "Invalid exact description match mode", isError = true)
            it.asBoolean
        } ?: false
        val text = toolCall.arguments.get("text")?.asString?.let { if (keyboardExact) it else it.trim() }
        val resourceId = toolCall.arguments.get("resource_id")?.asString?.trim()
        val desc = toolCall.arguments.get("desc")?.asString?.trim()

        if ((if (keyboardExact) text.isNullOrEmpty() else text.isNullOrBlank()) && resourceId.isNullOrBlank() && desc.isNullOrBlank()) {
            return ToolResult(toolCall.id, "Must provide at least one of: text, resource_id, desc", isError = true)
        }

        val searchInfo = if (toolCall.arguments.has("legacy_keyboard_exact")) "keyboard key" else listOfNotNull(
            if (!text.isNullOrBlank()) "text=\"$text\"" else null,
            if (!resourceId.isNullOrBlank()) "id=$resourceId" else null,
            if (!desc.isNullOrBlank()) "desc=\"$desc\"" else null
        ).joinToString(", ")
        if (exactText && text.isNullOrBlank()) return ToolResult(toolCall.id, "Exact text matching requires text", isError = true)
        if (exactDesc && desc.isNullOrBlank()) return ToolResult(toolCall.id, "Exact description matching requires description", isError = true)
        val query = UiClickMatcher.Query(text?.takeIf { if (keyboardExact) it.isNotEmpty() else it.isNotBlank() }, resourceId?.takeIf { it.isNotBlank() }, desc?.takeIf { it.isNotBlank() }, keyboardExact || exactText, exactDesc)

        // Accessibility path (fall through to ADB on failure)
        if (AccessibilityCoreService.isRunning()) {
            val result = withContext(Dispatchers.Main) {
                var node: android.view.accessibility.AccessibilityNodeInfo? = null
                val foundBy = searchInfo
                try {
                    val match = uiQuerier.findClickMatch(query, displayId)
                    if (!match.windowAvailable) return@withContext actionResult(toolCall.id, false, "Unable to read accessibility window", "accessibility")
                    if (match.count > 1) return@withContext clickGuardFailure(toolCall.id, "ambiguous_element", "Multiple elements match; inspect the UI and add more specific conditions: $searchInfo")
                    node = match.node

                    if (node == null) {
                        val json = JsonObject()
                        json.addProperty("success", false)
                        json.addProperty("code", "element_not_found")
                        json.addProperty("message", if (displayId != Display.DEFAULT_DISPLAY)
                            "Accessibility element not found. Inspect the current screen with phone_read_screen_text; when the target is clear and unique, use its OCR bounds with phone_click. Do not guess or repeat the lookup."
                        else "Element not found: $searchInfo")
                        json.addProperty("method", "accessibility")
                        return@withContext ToolResult(toolCall.id, json.toString())
                    }

                    val originalBounds = Rect().also { node.getBoundsInScreen(it) }
                    val originalCandidate = UiClickMatcher.Candidate(
                        node.text?.toString(), node.viewIdResourceName, node.contentDescription?.toString(),
                        node.isEnabled, node.isVisibleToUser, node.packageName?.toString(), node.className?.toString()
                    )
                    val highlightEnabled = settingsRepository?.settingsFlow?.first()?.highlightReplayNode ?: true
                    if (highlightEnabled && displayId == Display.DEFAULT_DISPLAY) {
                        val bounds = Rect()
                        node.getBoundsInScreen(bounds)
                        val service = AccessibilityCoreService.instance
                        if (service?.showReplayNodeHighlight(bounds) == true) {
                            try {
                                delay(REPLAY_NODE_HIGHLIGHT_MS)
                            } finally {
                                service.hideReplayNodeHighlight()
                            }
                        }
                    }

                    // The highlight delay can outlive the screen that produced the match.
                    val refreshed = node.refresh()
                    val refreshedBounds = Rect().also { node.getBoundsInScreen(it) }
                    val refreshedCandidate = UiClickMatcher.Candidate(
                        node.text?.toString(), node.viewIdResourceName, node.contentDescription?.toString(),
                        node.isEnabled, node.isVisibleToUser, node.packageName?.toString(), node.className?.toString()
                    )
                    val current = uiQuerier.findClickMatch(query, displayId)
                    val currentNode = current.node
                    val currentBounds = Rect().also { currentNode?.getBoundsInScreen(it) }
                    val unchanged = refreshed && UiClickMatcher.remainsSame(query, originalCandidate, refreshedCandidate) &&
                        refreshedBounds == originalBounds && current.count == 1 && currentNode == node &&
                        currentBounds == originalBounds
                    @Suppress("DEPRECATION") currentNode?.recycle()
                    if (!unchanged) return@withContext clickGuardFailure(toolCall.id, "stale_element", "The matching element changed; inspect the UI and retry: $searchInfo")

                    // Strategy 1: Accessibility ACTION_CLICK
                    when (com.alipay.pi.service.accessibility.PhoneActionSupport.attemptNodeClick { uiQuerier.clickNode(node) }) {
                        com.alipay.pi.service.accessibility.PhoneActionSupport.NodeClickResult.ACCEPTED -> {
                            val json = JsonObject()
                            json.addProperty("success", true)
                            json.addProperty("message", "Clicked element ($foundBy)")
                            json.addProperty("method", "accessibility_node")
                            return@withContext ToolResult(toolCall.id, json.toString())
                        }
                        com.alipay.pi.service.accessibility.PhoneActionSupport.NodeClickResult.UNCERTAIN -> return@withContext actionResult(
                            toolCall.id, false, context.getString(com.alipay.pi.R.string.record_node_click_unconfirmed), "accessibility", retryable = false)
                        com.alipay.pi.service.accessibility.PhoneActionSupport.NodeClickResult.REJECTED -> Unit
                    }

                    // Strategy 2: Gesture click at node bounds center
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    val centerX = (bounds.left + bounds.right) / 2
                    val centerY = (bounds.top + bounds.bottom) / 2

                    if (centerX > 0 && centerY > 0) {
                        val outcome = awaitAccessibilityGesture(5_000L) { callback ->
                            gestureController.clickWithOutcome(centerX, centerY, callback, displayId)
                        }
                        return@withContext when (outcome) {
                            GestureController.GestureOutcome.COMPLETED -> actionResult(toolCall.id, true, "Clicked element by gesture ($foundBy)", "accessibility_gesture")
                            GestureController.GestureOutcome.REJECTED -> actionResult(toolCall.id, false, "Gesture click was rejected ($foundBy)", "accessibility_gesture")
                            GestureController.GestureOutcome.INTERRUPTED -> actionResult(toolCall.id, false,
                                context.getString(com.alipay.pi.R.string.record_node_click_unconfirmed), "accessibility_gesture", retryable = false)
                        }
                    }

                    val json = JsonObject()
                    json.addProperty("success", false)
                    json.addProperty("message", "Click element failed: all strategies failed ($foundBy)")
                    ToolResult(toolCall.id, json.toString())
                } finally {
                    @Suppress("DEPRECATION") node?.recycle()
                }
            }
            if (isSuccess(result) || isClickGuardFailure(result) ||
                (toolCall.arguments.get("recorded_stable_fallback")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true &&
                    (!isMissingNode(result) || (!text.isNullOrBlank() && (!resourceId.isNullOrBlank() || !desc.isNullOrBlank())))) || displayId != Display.DEFAULT_DISPLAY ||
                toolCall.arguments.has("legacy_keyboard_exact")) return result
            Log.w(TAG, "Accessibility clickElement failed, falling through to ADB/shell")
        }

        if (displayId != Display.DEFAULT_DISPLAY) return actionResult(toolCall.id, false, "Element not found or click failed on secondary display", "accessibility")
        // ADB fallback: use ADB uiautomator dump to find element bounds, then tap
        Log.i(TAG, "Trying ADB/shell fallback for click_element: $searchInfo")

        // Try ADB first, then shell
        val uiDumpResult: String = if (adbFallbackExecutor?.isAvailable == true) {
            adbFallbackExecutor!!.getUiTree()
        } else {
            ShellExecutor.getUiTree()
        }
        val uiDumpJson = com.google.gson.JsonParser.parseString(uiDumpResult).asJsonObject
        if (!uiDumpJson.get("success").asBoolean) {
            val result = JsonObject()
            result.addProperty("success", false)
            result.addProperty("message", "Shell UI dump failed, cannot find element: $searchInfo")
            result.addProperty("method", "shell")
            return ToolResult(toolCall.id, result.toString()).requiringUiPermissionAfterFallback()
        }

        val xml = uiDumpJson.get("message").asString
        val match = runCatching { UiClickMatcher.findInXml(xml, query) }.getOrElse {
            return actionResult(toolCall.id, false, "Unable to parse UI tree for element lookup", "shell")
        }
        if (match is UiClickMatcher.XmlResult.Ambiguous) {
            return clickGuardFailure(toolCall.id, "ambiguous_element", "Multiple elements match; inspect the UI and add more specific conditions: $searchInfo")
        }
        if (match !is UiClickMatcher.XmlResult.Found) {
            val result = JsonObject()
            result.addProperty("success", false)
            result.addProperty("code", "element_not_found")
            result.addProperty("message", "Element not found in shell UI dump: $searchInfo")
            result.addProperty("method", "shell")
            return ToolResult(toolCall.id, result.toString())
        }

        val cx = match.bounds.left + (match.bounds.right - match.bounds.left) / 2
        val cy = match.bounds.top + (match.bounds.bottom - match.bounds.top) / 2
        val method = if (adbFallbackExecutor?.isAvailable == true) "adb" else "shell"
        val clickResult = if (adbFallbackExecutor?.isAvailable == true) {
            adbFallbackExecutor!!.click(cx, cy)
        } else {
            ShellExecutor.click(cx, cy)
        }
        val clickJson = com.google.gson.JsonParser.parseString(clickResult).asJsonObject
        // Augment with element info
        clickJson.addProperty("message", clickJson.get("message").asString + " (element: $searchInfo)")
        clickJson.addProperty("method", method)
        return ToolResult(toolCall.id, clickJson.toString()).requiringUiPermissionAfterFallback()
    }

    private fun clickGuardFailure(id: String, code: String, message: String): ToolResult = ToolResult(
        id, JsonObject().apply {
            addProperty("success", false)
            addProperty("code", code)
            addProperty("message", message)
        }.toString()
    )

    private fun isClickGuardFailure(result: ToolResult): Boolean =
        com.alipay.pi.service.accessibility.PhoneActionSupport.stopClickFallback(result.content)

    private fun withScrollAttempts(result: ToolResult, attempts: Int): ToolResult {
        val content = runCatching { JsonParser.parseString(result.content).asJsonObject.deepCopy() }
            .getOrNull()
            ?: return result
        content.addProperty("scroll_attempts", attempts)
        return result.copy(content = content.toString())
    }

    private suspend fun executeClickIfExists(toolCall: ToolCall): ToolResult {
        if (locatorFrom(toolCall) == null) return ToolResult(
            toolCall.id,
            "Must provide at least one of: text, resource_id, desc",
            isError = true
        )
        val clicked = executeClickElementOnce(toolCall)
        val result = runCatching { JsonParser.parseString(clicked.content).asJsonObject.deepCopy() }
            .getOrElse { return clicked }
        if (result.get("code")?.asString == "element_not_found") {
            val result = JsonObject().apply {
                addProperty("success", true)
                addProperty("clicked", false)
                addProperty("message", "Element not present; optional click skipped")
            }
            return ToolResult(toolCall.id, result.toString())
        }
        result.addProperty("clicked", result.get("success")?.asBoolean == true)
        return clicked.copy(content = result.toString())
    }

    private suspend fun executeWaitForElement(toolCall: ToolCall): ToolResult {
        if (!validLegacyAssistants(toolCall)) return ToolResult(toolCall.id, "Invalid legacy locator metadata", isError = true)
        val xpath = if (toolCall.name == "phone_reveal_and_wait_for_element") toolCall.arguments.get("legacy_xpath")?.asString?.trim()?.takeIf { it.isNotEmpty() } else null
        val locator = locatorFrom(toolCall)
        if (xpath != null && !com.alipay.pi.service.accessibility.UiLocator.isValidXpath(xpath)) return ToolResult(toolCall.id, "Unsupported or invalid XPath", isError = true)
        if (locator == null && xpath == null) return ToolResult(
            toolCall.id,
            "Must provide at least one of: text, resource_id, desc",
            isError = true
        )
        val shouldExist = toolCall.arguments.get("should_exist")?.asBoolean ?: true
        val configuredTimeout = settingsRepository?.settingsFlow?.first()?.maxWaitTimeMs ?: 10_000L
        val legacyTimeout = if (toolCall.name == "phone_reveal_and_wait_for_element") toolCall.arguments.get("legacy_timeout_ms")?.asLong else null
        val timeoutMs = legacyTimeout ?: toolCall.arguments.get("timeout_ms")?.asLong ?: configuredTimeout
        val pollIntervalMs = toolCall.arguments.get("poll_interval_ms")?.asLong ?: 250L
        (if (legacyTimeout != null) PhoneActionSupport.validateLegacyElementWait(timeoutMs, pollIntervalMs) else PhoneActionSupport.validateElementWait(timeoutMs, pollIntervalMs))?.let {
            return ToolResult(toolCall.id, it, isError = true)
        }
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val legacyReveal = shouldExist && toolCall.name == "phone_reveal_and_wait_for_element" && secondaryDisplayId() == null
        var adbRevealScrolls = 0
        do {
            if (legacyReveal && AccessibilityCoreService.isRunning()) {
                val (inspection, ambiguous) = withContext(Dispatchers.Main) {
                    val match = if (xpath != null || locator?.isLegacy == true) uiQuerier.findXpathMatch(xpath, Display.DEFAULT_DISPLAY, includeInvisible = true, legacyQuery = legacyNodeQuery(xpath, locator))
                    else uiQuerier.findClickMatch(UiClickMatcher.Query(locator?.text, locator?.resourceId, locator?.desc),
                        Display.DEFAULT_DISPLAY, includeInvisible = true)
                    if (!match.windowAvailable) return@withContext null to false
                    if (match.count > 1) return@withContext null to true
                    val node = match.node ?: return@withContext null to false
                    try {
                        val bounds = Rect().also { node.getBoundsInScreen(it) }
                        val metrics = getScreenMetrics(Display.DEFAULT_DISPLAY) ?: return@withContext null to false
                        val viewport = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
                        var scrollable: android.view.accessibility.AccessibilityNodeInfo? = null
                        var ancestor = node.parent
                        while (ancestor != null) {
                            val current = ancestor
                            ancestor = current.parent
                            try {
                                if (current.isScrollable) {
                                    val container = Rect().also { current.getBoundsInScreen(it) }
                                    if (!container.isEmpty && viewport.intersect(container)) {
                                        @Suppress("DEPRECATION")
                                        scrollable = android.view.accessibility.AccessibilityNodeInfo.obtain(current)
                                        break
                                    }
                                }
                            } finally { @Suppress("DEPRECATION") current.recycle() }
                        }
                        @Suppress("DEPRECATION") ancestor?.recycle()
                        val direction = when {
                            bounds.bottom <= viewport.top + 5 && bounds.left < bounds.right && bounds.top != bounds.bottom -> "down"
                            bounds.top >= viewport.bottom - 5 && bounds.left < bounds.right -> "up"
                            bounds.right <= viewport.left + 5 && bounds.top < bounds.bottom && bounds.left != bounds.right -> "right"
                            bounds.left >= viewport.right - 5 && bounds.top < bounds.bottom -> "left"
                            else -> null
                        }
                        val accepted = try {
                            if (direction != null && timeoutMs - (android.os.SystemClock.elapsedRealtime() - startedAt) > 300L && scrollable != null) {
                                val action = if (direction == "up" || direction == "left")
                                    android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                                else android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                                val actions = scrollable.actions
                                val scrollActions = android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD or
                                    android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                                when {
                                    actions and action != 0 -> scrollable.performAction(action)
                                    actions and scrollActions != 0 -> false
                                    else -> null
                                }
                            } else null
                        } finally { @Suppress("DEPRECATION") scrollable?.recycle() }
                        Triple(node.isVisibleToUser && !bounds.isEmpty && Rect.intersects(bounds, viewport) && direction == null, direction, accepted) to false
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                }
                if (ambiguous) return ToolResult(toolCall.id, "Multiple elements match; refine the locator", isError = true)
                if (inspection != null) {
                    if (inspection.first) return actionResult(toolCall.id, true, "Element appeared after ${android.os.SystemClock.elapsedRealtime() - startedAt}ms", "poll")
                    val direction = inspection.second
                    if (direction != null && timeoutMs - (android.os.SystemClock.elapsedRealtime() - startedAt) > 300L) {
                        if (inspection.third == false) return ToolResult(toolCall.id, "Scrollable container cannot scroll in the requested direction", isError = true)
                        if (inspection.third == null) {
                            val scroll = executeScroll(ToolCall(toolCall.id, "phone_scroll", JsonObject().apply {
                                addProperty("direction", direction); addProperty("distance_percent", 40); addProperty("duration_ms", 300)
                            }))
                            if (!isSuccess(scroll)) return scroll
                        }
                    }
                    if (android.os.SystemClock.elapsedRealtime() - startedAt >= timeoutMs) break
                    delay(minOf(pollIntervalMs, (timeoutMs - (android.os.SystemClock.elapsedRealtime() - startedAt)).coerceAtLeast(0)))
                    continue
                }
                if (android.os.SystemClock.elapsedRealtime() - startedAt >= timeoutMs) break
                delay(minOf(pollIntervalMs, (timeoutMs - (android.os.SystemClock.elapsedRealtime() - startedAt)).coerceAtLeast(0)))
                continue
            }
            val exists = if (xpath != null || locator?.isLegacy == true) {
                if (secondaryDisplayId() != null) return ToolResult(toolCall.id, "XPath waiting is unavailable on a secondary display", isError = true)
                suspend fun probe(localShellOnly: Boolean): Pair<Boolean, ToolResult?> {
                    val compressed = locator?.extraFields?.containsKey("xpath") == true
                    val raw = when {
                        localShellOnly -> ShellExecutor.getUiTree(compressed)
                        legacyReveal -> requireNotNull(adbFallbackExecutor).getUiTree(compressed)
                        else -> fallbackUiTree(locator)
                    }
                    val parsed = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
                    if (parsed?.get("success")?.asBoolean != true) return false to ToolResult(toolCall.id, "Unable to read UI tree for XPath wait", isError = true)
                        .requiringUiPermissionAfterFallback()
                    val root = com.alipay.pi.service.accessibility.UiLocator.parseXml(parsed.get("message").asString, allowSignedBounds = legacyReveal)
                        ?: return false to ToolResult(toolCall.id, "Unable to parse UI tree for XPath wait", isError = true)
                    val matches = legacyMatches(root, xpath, locator)
                        .filter { it.enabled && it.visible && it.bounds?.let { b -> b.width > 0 && b.height > 0 } == true }
                    if (matches.size > 1) return false to ToolResult(toolCall.id, "Multiple elements match; refine the XPath", isError = true)
                    return if (legacyReveal && matches.size == 1) {
                        val metrics = getScreenMetrics(Display.DEFAULT_DISPLAY)
                            ?: return false to ToolResult(toolCall.id, "Unable to determine display bounds for element wait", isError = true)
                        val b = requireNotNull(matches.single().bounds)
                        val rect = PhoneActionSupport.ScreenRect(b.left, b.top, b.right, b.bottom)
                        val visible = PhoneActionSupport.intersectsScreen(rect, metrics.widthPixels, metrics.heightPixels)
                        val direction = PhoneActionSupport.offscreenDirection(rect, metrics.widthPixels, metrics.heightPixels)
                        if (!visible && direction != null && adbRevealScrolls < 3 && timeoutMs - (android.os.SystemClock.elapsedRealtime() - startedAt) > 300L) {
                            val points = PhoneActionSupport.scrollPoints(metrics.widthPixels, metrics.heightPixels, direction, 40)
                                ?: return false to ToolResult(toolCall.id, "Invalid scroll dimensions", isError = true)
                            val result = if (localShellOnly) ShellExecutor.swipe(points[0].x, points[0].y, points[1].x, points[1].y, 300)
                            else {
                                val adb = adbFallbackExecutor?.takeIf { it.isLocalAvailable }
                                    ?: return false to ToolResult(toolCall.id, "Local ADB connection lost", isError = true)
                                adb.swipe(points[0].x, points[0].y, points[1].x, points[1].y, 300)
                            }
                            val scroll = ToolResult(toolCall.id, result)
                            if (!isSuccess(scroll)) return false to scroll
                            adbRevealScrolls++
                        }
                        visible to null
                    } else matches.isNotEmpty() to null
                }
                val probeResult = if (legacyReveal && adbFallbackExecutor?.isAvailable == true) {
                    adbFallbackExecutor.withStableLocalConnection { probe(false) }
                        ?: return ToolResult(toolCall.id, "Legacy element wait requires a stable local ADB connection", isError = true)
                } else probe(legacyReveal)
                probeResult.second?.let { return it }
                probeResult.first
            } else elementExists(requireNotNull(locator))
                ?: return ToolResult(toolCall.id, "Unable to read the UI tree for element wait", isError = true)
                    .requiringUiPermissionAfterFallback()
            if (exists == shouldExist) {
                val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                return actionResult(toolCall.id, true, "Element ${if (exists) "appeared" else "disappeared"} after ${elapsed}ms", "poll")
            }
            if (android.os.SystemClock.elapsedRealtime() - startedAt >= timeoutMs) break
            delay(pollIntervalMs)
        } while (true)
        return actionResult(
            toolCall.id,
            false,
            "Timed out after ${timeoutMs}ms waiting for element to ${if (shouldExist) "appear" else "disappear"}",
            "poll"
        )
    }

    private suspend fun executeAssertToast(toolCall: ToolCall): ToolResult {
        val expected = toolCall.arguments.get("expected")?.asString?.takeIf { it.isNotEmpty() }
            ?: return ToolResult(toolCall.id, "Parameter expected must not be empty", isError = true)
        val legacyMode = toolCall.arguments.get("legacy_toast_mode")?.asString
        val modeName = legacyMode ?: toolCall.arguments.get("mode")?.asString ?: ToastMatchMode.CONTAINS.wireName
        val mode = (if (legacyMode != null) ToastMatchMode.fromLegacyName(modeName) else ToastMatchMode.fromWireName(modeName))
            ?: return ToolResult(toolCall.id, "Invalid Toast match mode: $modeName", isError = true)
        if (mode == ToastMatchMode.REGEX) {
            runCatching { Regex(expected) }.getOrElse {
                return ToolResult(toolCall.id, "Invalid Toast regular expression: ${it.message}", isError = true)
            }
        }
        val timeoutMs = toolCall.arguments.get("timeout_ms")?.asLong ?: 3_000L
        val lookbackMs = toolCall.arguments.get("lookback_ms")?.asLong ?: 3_000L
        if (timeoutMs !in 0L..30_000L || lookbackMs !in 0L..30_000L) {
            return ToolResult(toolCall.id, "timeout_ms and lookback_ms must be between 0 and 30000", isError = true)
        }
        if (!AccessibilityCoreService.isRunning()) {
            return actionResult(toolCall.id, false, "Accessibility service is required to observe Toast events", "unavailable")
                .requiringIfMissing(CapabilityPermission.ACCESSIBILITY, context)
        }
        val packageName = toolCall.arguments.get("package_name")?.asString?.trim()?.takeIf(String::isNotEmpty)
        val startedAt = System.currentTimeMillis()
        val sinceMs = startedAt - lookbackMs
        do {
            val match = toastEventTracker.latestMatching(expected, mode, packageName, sinceMs)
            if (match != null) {
                val result = JsonObject().apply {
                    addProperty("success", true)
                    addProperty("message", "Toast matched")
                    addProperty("text", match.text)
                    match.packageName?.let { addProperty("package_name", it) }
                    addProperty("mode", mode.wireName)
                    addProperty("observed_at_ms", match.timestampMs)
                }
                return ToolResult(toolCall.id, result.toString())
            }
            if (System.currentTimeMillis() - startedAt >= timeoutMs) break
            delay(100L)
        } while (true)
        return actionResult(
            toolCall.id,
            false,
            "Timed out after ${timeoutMs}ms waiting for matching Toast",
            "accessibility"
        )
    }

    private suspend fun executeHandleAlert(toolCall: ToolCall): ToolResult {
        val permission = toolCall.arguments.get("legacy_permission")
        if (permission != null) {
            if (!permission.isJsonPrimitive || !permission.asJsonPrimitive.isBoolean || !permission.asBoolean ||
                toolCall.arguments.has("button_text") || toolCall.arguments.has("action") || toolCall.arguments.has("legacy_alert"))
                return ToolResult(toolCall.id, "Invalid legacy permission parameters", isError = true)
            var emptyChecks = 0
            var clicks = 0
            while (emptyChecks < 5 && clicks < 20) {
                val outcome = retryPermissionAlertBeforeDispatch(toolCall.id) {
                    executeLegacyHandleAlert(toolCall, permission = true)
                }
                if (outcome.isError || !isSuccess(outcome)) return outcome
                val clicked = JsonParser.parseString(outcome.content).asJsonObject.get("clicked")?.asBoolean == true
                if (clicked) { clicks++; emptyChecks = 0 } else emptyChecks++
                delay(500L)
            }
            return actionResult(toolCall.id, clicks < 20, if (clicks < 20) "Legacy permission handling completed" else "Permission handling limit reached", "legacy", retryable = false)
        }
        val legacy = toolCall.arguments.get("legacy_alert")
        if (legacy != null) {
            if (!legacy.isJsonPrimitive || !legacy.asJsonPrimitive.isBoolean || !legacy.asBoolean ||
                toolCall.arguments.has("button_text") || toolCall.arguments.has("action")) {
                return ToolResult(toolCall.id, "Invalid legacy alert parameters", isError = true)
            }
            return executeLegacyHandleAlert(toolCall)
        }
        val explicitText = toolCall.arguments.get("button_text")?.asString?.trim()?.takeIf { it.isNotEmpty() }
        val action = toolCall.arguments.get("action")?.asString ?: "confirm"
        val texts = explicitText?.let(::listOf) ?: when (action) {
            "allow" -> listOf("使用应用时允许", "仅在使用中允许", "始终允许", "允许", "Allow")
            "deny" -> listOf("不允许", "拒绝", "Deny")
            "confirm" -> listOf("确定", "确认", "继续", "OK", "Confirm")
            else -> return ToolResult(toolCall.id, "Invalid action: $action", isError = true)
        }
        for (text in texts) {
            val args = JsonObject().apply { addProperty("text", text) }
            val call = ToolCall(toolCall.id, "phone_click_element", args)
            if (elementExists(ElementLocator(text = text)) == true) {
                return executeClickElement(call)
            }
        }
        val ids = when (action) {
            "allow" -> listOf(
                "com.android.permissioncontroller:id/permission_allow_foreground_only_button",
                "com.android.permissioncontroller:id/permission_allow_button"
            )
            "deny" -> listOf("com.android.permissioncontroller:id/permission_deny_button")
            else -> listOf("android:id/button1")
        }
        for (id in ids) {
            val args = JsonObject().apply { addProperty("resource_id", id) }
            if (elementExists(ElementLocator(resourceId = id)) == true) {
                return executeClickElement(ToolCall(toolCall.id, "phone_click_element", args))
            }
        }
        return actionResult(toolCall.id, false, "No matching $action alert button found", "accessibility")
    }

    private suspend fun executeLegacyHandleAlert(toolCall: ToolCall, permission: Boolean = false): ToolResult {
        val recordingGuard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        if (recordingGuard != null && !withContext(Dispatchers.Main) { recordingGuard.validate() })
            return actionResult(toolCall.id, false, "Recording target changed", "accessibility", retryable = false)
        var controllerSeen = false
        fun matches(text: String?): Boolean = if (permission) text in setOf("始终允许", "允许", "总是允许", "好的", "仅在使用中允许", "仅在使用该应用时允许")
            else com.alipay.pi.testing.LegacyAlertText.matches(text)
        fun systemAllowId(packageName: String?, resourceId: String?): String? {
            return if (permission) com.alipay.pi.service.adb.SystemPermissionTarget.allowId(packageName, resourceId) else null
        }
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        requireSecondaryWindow(displayId)
        val accessibilityRunning = AccessibilityCoreService.isRunning()
        val accessibilityLabels: List<Pair<String, String?>>? = if (accessibilityRunning) withContext(Dispatchers.Main) {
            val service = AccessibilityCoreService.instance ?: return@withContext null
            val root = service.getActiveWindowRoot(displayId) ?: return@withContext null
            val found = mutableListOf<Pair<String, String?>>()
            var count = 0
            fun visit(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int): Boolean {
                if (++count > 5000 || depth > 40) return false
                if (permission && com.alipay.pi.service.adb.SystemPermissionTarget.isController(node.packageName?.toString())) controllerSeen = true
                val text = node.text?.toString()
                val id = systemAllowId(node.packageName?.toString(), node.viewIdResourceName)
                if (id != null || matches(text)) found.add((text ?: "") to id)
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: return false
                    val complete = try { visit(child, depth + 1) } finally {
                        @Suppress("DEPRECATION") child.recycle()
                    }
                    if (!complete) return false
                }
                return true
            }
            try {
                if (permission && displayId == Display.DEFAULT_DISPLAY) {
                    val windows = service.windows
                    val active = try { windows.filter { it.isActive && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }.map { it.id } }
                    finally { windows.forEach { @Suppress("DEPRECATION") it.recycle() } }
                    if (!permissionRootMatchesActiveWindow(root.windowId, active)) return@withContext null
                }
                if (visit(root, 0)) found else null
            } catch (_: Exception) { null } finally {
                @Suppress("DEPRECATION") root.recycle()
            }
        } else null
        val localFallback = recordingGuard == null && permission && accessibilityRunning && accessibilityLabels == null && displayId == Display.DEFAULT_DISPLAY &&
            adbFallbackExecutor?.isLocalAvailable == true
        val labels: List<Pair<String, String?>>? = if (accessibilityLabels != null) accessibilityLabels
        else if (recordingGuard == null && displayId == Display.DEFAULT_DISPLAY && (!accessibilityRunning || localFallback)) {
            val raw = if (adbFallbackExecutor?.isAvailable == true) adbFallbackExecutor.getUiTree() else ShellExecutor.getUiTree()
            runCatching {
                val response = JsonParser.parseString(raw).asJsonObject
                if (response.get("success")?.asBoolean != true) return@runCatching null
                val root = com.alipay.pi.service.accessibility.UiLocator.parseXml(response.get("message").asString) ?: return@runCatching null
                val found = mutableListOf<Pair<String, String?>>()
                var count = 0
                fun visit(node: com.alipay.pi.service.accessibility.UiLocator.UiNode, depth: Int): Boolean {
                    if (++count > 5000 || depth > 40) return false
                    if (permission && com.alipay.pi.service.adb.SystemPermissionTarget.isController(node.packageName)) controllerSeen = true
                    val id = systemAllowId(node.packageName, node.fullResourceId)
                    if (id != null || matches(node.text)) found.add(node.text to id)
                    return node.children.all { visit(it, depth + 1) }
                }
                if (visit(root, 0)) found else null
            }.getOrNull()
        } else null
        if (labels == null) return actionResult(toolCall.id, false, "Alert page is unavailable or incomplete", "legacy", retryable = false)
        if (recordingGuard != null && !withContext(Dispatchers.Main) { recordingGuard.validate() })
            return actionResult(toolCall.id, false, "Recording target changed", "accessibility", retryable = false)
        if (permission && labels.isEmpty() && controllerSeen) return actionResult(toolCall.id, false, "System permission dialog has no recognized allow button", "legacy", retryable = false)
        if (localFallback && !controllerSeen) return actionResult(toolCall.id, false, "Cannot confirm permission window after accessibility became unavailable", "legacy", retryable = false)
        if (labels.isEmpty()) return if (permission) ToolResult(toolCall.id, JsonObject().apply { addProperty("success", true); addProperty("clicked", false) }.toString())
            else actionResult(toolCall.id, true, "No legacy alert button found; continued", "legacy")
        if (labels.size != 1) return actionResult(toolCall.id, false, "Legacy alert buttons are ambiguous", "legacy", retryable = false)
        if (localFallback) {
            val resourceId = labels.single().second ?: return actionResult(toolCall.id, false, "Unrecognized system permission button", "legacy", retryable = false)
            val metrics = getScreenMetrics(displayId) ?: return actionResult(toolCall.id, false, "Cannot determine display dimensions", "legacy", retryable = false)
            val clicked = adbFallbackExecutor?.clickSystemPermissionButton(resourceId, metrics.widthPixels, metrics.heightPixels) == true
            return if (clicked) ToolResult(toolCall.id, JsonObject().apply { addProperty("success", true); addProperty("clicked", true) }.toString())
                else actionResult(toolCall.id, false, "System permission button could not be verified", "legacy", retryable = false)
        }
        val clickCall = ToolCall(toolCall.id, "phone_click_element", JsonObject().apply {
            val candidate = labels.single()
            if (candidate.second != null) addProperty("resource_id", candidate.second) else addProperty("text", candidate.first)
            if (permission) addProperty("legacy_keyboard_exact", true)
        })
        val click = if (permission) executeClickElementOnce(clickCall) else executeClickElement(clickCall)
        val success = !click.isError && runCatching { JsonParser.parseString(click.content).asJsonObject.get("success")?.asBoolean == true }.getOrDefault(false)
        if (permission && success) return ToolResult(toolCall.id, JsonObject().apply { addProperty("success", true); addProperty("clicked", true) }.toString())
        if (success) delay(1_500L)
        return click
    }

    // ========================================================================
    // Input Text
    // ========================================================================

    private suspend fun executeLegacyReplaceText(toolCall: ToolCall): ToolResult {
        if (coroutineContext[DisplayControlContext] != null) return ToolResult(toolCall.id,
            "Legacy replacement is not supported on a secondary display", isError = true)
        val text = toolCall.arguments.get("text")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: text", isError = true)
        val globalInput = toolCall.arguments.get("legacy_global_input")
        if (globalInput != null && (!globalInput.isJsonPrimitive || !globalInput.asJsonPrimitive.isBoolean))
            return ToolResult(toolCall.id, "Invalid legacy global input mode", isError = true)
        if (globalInput?.asBoolean == true && text.isEmpty())
            return ToolResult(toolCall.id, "Legacy global input requires non-empty text", isError = true)
        if (AccessibilityCoreService.isRunning()) return executeInputText(ToolCall(toolCall.id, "phone_input_text", JsonObject().apply {
            addProperty("text", text); addProperty("clearFirst", true)
        }))
        val result = adbFallbackExecutor?.replaceLegacyFocusedText(text)
            ?: com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.UNAVAILABLE
        return when (result) {
            com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.VERIFIED ->
                actionResult(toolCall.id, true, "Text replaced and verified", "adb")
            com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.UNAVAILABLE ->
                actionResult(toolCall.id, false, "A unique non-password editable focus and local ADB are required", "adb", retryable = false)
            com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.TARGET_MISSING ->
                actionResult(toolCall.id, false, "Input target not found", "adb", retryable = false)
            com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.UNSUPPORTED_TEXT ->
                actionResult(toolCall.id, false, "Text is unsupported by local ADB input; the field was not changed", "adb", retryable = false)
            com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.NOT_CONFIRMED ->
                actionResult(toolCall.id, false, "Text replacement could not be verified and may be partially applied", "adb", retryable = false)
        }
    }

    private suspend fun executeInputText(toolCall: ToolCall): ToolResult {
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        val text = toolCall.arguments.get("text")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: text", isError = true)
        val legacyKeyboard = toolCall.arguments.get("legacy_keyboard")
        if (legacyKeyboard != null) {
            if (!legacyKeyboard.isJsonPrimitive || !legacyKeyboard.asJsonPrimitive.isBoolean || !legacyKeyboard.asBoolean ||
                toolCall.arguments.has("clearFirst")) return ToolResult(toolCall.id, "Invalid legacy keyboard parameters", isError = true)
            if (displayId != Display.DEFAULT_DISPLAY) return ToolResult(toolCall.id, "Legacy keyboard input requires the primary display", isError = true)
            return executeLegacyKeyboardInput(toolCall.id, text)
        }
        val clearFirst = toolCall.arguments.get("clearFirst")?.asBoolean ?: false

        if (displayId != Display.DEFAULT_DISPLAY) {
            val result = setSecondaryFocusedText(displayId, text)
            val message = when (result) {
                SecondaryTextInputResult.VERIFIED -> "Text set and verified on the secondary display"
                SecondaryTextInputResult.NO_EDITABLE_FOCUS -> "No focused editable field was found; no text was entered. For a visible field, use secondary_input_text_at with its coordinates; for a WeChat private message use secondary_wechat_prepare_message."
                SecondaryTextInputResult.PRE_INPUT_REJECTED -> "The input target could not be safely verified; no text was entered. Re-observe the screen; for a WeChat private message use secondary_wechat_prepare_message."
                SecondaryTextInputResult.NOT_CONFIRMED -> "Text input could not be verified; inspect the field before retrying"
            }
            val response = actionResult(toolCall.id, result == SecondaryTextInputResult.VERIFIED, message, "accessibility")
            val json = JsonParser.parseString(response.content).asJsonObject
            json.addProperty("input_reason", result.name)
            return response.copy(content = json.toString())
        }

        if (clearFirst) {
            val success = AccessibilityCoreService.isRunning() && awaitAccessibilityAction(5_000L) { callback ->
                gestureController.setFocusedText(text, callback, displayId)
            }
            return actionResult(toolCall.id, success, if (success) "Text replaced" else "Unable to replace text in focused editable field", "accessibility")
        }

        if (AccessibilityCoreService.isRunning()) {
            val success = awaitAccessibilityAction(5_000L) { callback ->
                gestureController.inputText(text, callback, displayId)
            }
            val result = actionResult(
                toolCall.id,
                success,
                if (success) "Input text: ${text.take(100)}" else "Input text failed (no focused input field?)",
                "accessibility"
            )
            if (isSuccess(result)) return result
            Log.w(TAG, "Accessibility inputText failed, falling through to ADB/shell")
        }

        if (displayId != Display.DEFAULT_DISPLAY) return actionResult(toolCall.id, false, "Secondary display text input failed", "accessibility")
        // ADB fallback
        if (adbFallbackExecutor?.isAvailable == true) {
            val adbResult = adbFallbackExecutor!!.inputText(text)
            return ToolResult(toolCall.id, adbResult)
        }

        // Shell last resort
        val shellResult = ShellExecutor.inputText(text)
        return ToolResult(toolCall.id, shellResult).requiringUiPermissionAfterFallback()
    }

    private suspend fun executeLegacyKeyboardInput(id: String, text: String): ToolResult {
        if (text.length !in 1..512 || text.any { it.isISOControl() || it.isSurrogate() })
            return ToolResult(id, "Legacy keyboard input requires 1–512 non-control BMP characters", isError = true)
        suspend fun click(label: String, exact: Boolean): ToolResult = executeClickElementOnce(ToolCall(id, "phone_click_element", JsonObject().apply {
            addProperty("text", label); addProperty("legacy_keyboard_exact", exact)
        }))
        for (character in text) {
            var result = click(character.toString(), true)
            if (!isSuccess(result) && isMissingNode(result)) {
                val switch = click(if (character in '0'..'9') "123" else "ABC", false)
                if (!isSuccess(switch)) return actionResult(id, false, "Keyboard mode switch failed; input may be partial", "legacy_keyboard", retryable = false)
                delay(1_000L)
                result = click(character.toString(), true)
            }
            if (!isSuccess(result)) return actionResult(id, false, "Keyboard key unavailable or ambiguous; input may be partial", "legacy_keyboard", retryable = false)
        }
        return actionResult(id, true, "Keyboard sequence dispatched", "legacy_keyboard", retryable = false)
    }

    private data class UnseenTarget(val windowId: Int, val packageName: String, val bounds: Rect)

    private enum class UnseenTargetReason {
        MATCH, SERVICE_UNAVAILABLE, WINDOWS_UNAVAILABLE, APPLICATION_WINDOW_AMBIGUOUS,
        ROOT_UNAVAILABLE, PACKAGE_MISMATCH, WINDOW_ID_MISMATCH, POINT_OUTSIDE,
        OCR_WINDOW_UNAVAILABLE, POINT_PROTECTED, WINDOW_ID_CHANGED, BOUNDS_CHANGED,
    }

    private data class UnseenTargetInspection(val target: UnseenTarget?, val reason: UnseenTargetReason)

    /** A missing or ambiguous application window is never used as an input target. */
    private fun inspectUnseenTarget(displayId: Int, packageName: String, x: Int, y: Int): UnseenTargetInspection {
        fun rejected(reason: UnseenTargetReason) = UnseenTargetInspection(null, reason)
        val service = AccessibilityCoreService.instance ?: return rejected(UnseenTargetReason.SERVICE_UNAVAILABLE)
        val windows = service.windowsOnAllDisplays[displayId]?.toList() ?: return rejected(UnseenTargetReason.WINDOWS_UNAVAILABLE)
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        if (apps.size != 1) return rejected(UnseenTargetReason.APPLICATION_WINDOW_AMBIGUOUS)
        val app = apps.single()
        val root = app.root ?: return rejected(UnseenTargetReason.ROOT_UNAVAILABLE)
        val target = try {
            val bounds = Rect().also(app::getBoundsInScreen)
            when {
                root.packageName?.toString() != packageName -> return rejected(UnseenTargetReason.PACKAGE_MISMATCH)
                root.windowId != app.id -> return rejected(UnseenTargetReason.WINDOW_ID_MISMATCH)
                !bounds.contains(x, y) -> return rejected(UnseenTargetReason.POINT_OUTSIDE)
                else -> UnseenTarget(app.id, packageName, bounds)
            }
        } finally { @Suppress("DEPRECATION") root.recycle() }
        val observation = observeOcrWindows(displayId) ?: return rejected(UnseenTargetReason.OCR_WINDOW_UNAVAILABLE)
        if (observation.protectedBounds.any { it.contains(x, y) }) return rejected(UnseenTargetReason.POINT_PROTECTED)
        return UnseenTargetInspection(target, UnseenTargetReason.MATCH)
    }

    private fun unseenTarget(displayId: Int, packageName: String, x: Int, y: Int): UnseenTarget? =
        inspectUnseenTarget(displayId, packageName, x, y).target

    private fun unseenTargetFailure(id: String, message: String, inspection: UnseenTargetInspection,
                                    expected: UnseenTarget): ToolResult {
        val reason = when {
            inspection.target == null -> inspection.reason
            inspection.target.windowId != expected.windowId -> UnseenTargetReason.WINDOW_ID_CHANGED
            inspection.target.bounds != expected.bounds -> UnseenTargetReason.BOUNDS_CHANGED
            else -> UnseenTargetReason.MATCH
        }
        return ToolResult(id, JsonObject().apply {
            addProperty("success", false)
            addProperty("message", message)
            addProperty("method", "unavailable")
            addProperty("target_check", reason.name)
        }.toString(), isError = true)
    }

    /** OCR text remains local and is used only to compare visibility before and after input. */
    private data class UnseenOcrFrame(
        val generation: Long,
        val lines: Map<com.alipay.pi.service.accessibility.OcrEngine, List<String>>,
    )

    private suspend fun unseenOcrLines(
        toolCall: ToolCall, control: DisplayControlContext, displayId: Int, minFrameTimestampNanos: Long = 0L,
        minGenerationExclusive: Long = -1L,
        onFailure: ((OcrObservationFailure) -> Unit)? = null,
    ): UnseenOcrFrame? {
        var lines: List<com.alipay.pi.service.accessibility.OcrLine>? = null
        var status: OcrStatus? = null
        var generation = -1L
        val result = retryOcrScreenChanges {
            val attempt = readScreenTextAttempt(toolCall, control, displayId, minFrameTimestampNanos, minGenerationExclusive, onFailure) { accepted, ocrStatus, frameGeneration, imeBounds ->
                val ime = imeBounds.map { listOf(it.left, it.top, it.right, it.bottom) }
                lines = accepted.filter { line ->
                    val r = line.bounds
                    unseenLineOutsideIme(listOf(r.left, r.top, r.right, r.bottom), ime)
                }
                status = ocrStatus
                generation = frameGeneration
            }
            if (attempt == null) onFailure?.invoke(OcrObservationFailure.SCREEN_CHANGED)
            attempt
        } ?: return null
        if (result.isError) return null
        if (status != OcrStatus.COMPLETE) {
            onFailure?.invoke(OcrObservationFailure.OCR_PARTIAL)
            return null
        }
        val accepted = lines ?: return null
        val byEngine = com.alipay.pi.service.accessibility.OcrEngine.entries.associateWith { engine ->
            accepted.filter { it.engine == engine }.map { it.text }
        }
        return UnseenOcrFrame(generation, byEngine)
    }

    private suspend fun executeInputTextAt(toolCall: ToolCall): ToolResult {
        fun diagnostic(result: ToolResult, stage: CoordinateInputStage, reason: Enum<*>): ToolResult =
            coordinateInputDiagnostic(result, stage, reason)
        fun fail(message: String, stage: CoordinateInputStage, reason: Enum<*>, method: String = "unavailable") =
            diagnostic(actionResult(toolCall.id, false, message, method), stage, reason)
        val control = coroutineContext[DisplayControlContext]
            ?: return fail("Coordinate input requires a chat secondary display", CoordinateInputStage.VALIDATION, CoordinateInputReason.CONTROL_UNAVAILABLE)
        val displayId = secondaryDisplayId()
            ?: return fail("Secondary display is unavailable", CoordinateInputStage.VALIDATION, CoordinateInputReason.DISPLAY_UNAVAILABLE)
        fun string(name: String): String? = toolCall.arguments.get(name)?.takeIf {
            it.isJsonPrimitive && it.asJsonPrimitive.isString
        }?.asString
        val text = string("text")?.takeIf { it.isNotBlank() && it.length <= 2_000 && it.none(Char::isISOControl) }
            ?: return fail("A nonempty single-line text of at most 2000 characters is required", CoordinateInputStage.VALIDATION, CoordinateInputReason.INVALID_TEXT)
        val packageName = string("package_name")?.takeIf {
            it.length <= 255 && it.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) && it != context.packageName
        } ?: return fail("A valid target application package is required", CoordinateInputStage.VALIDATION, CoordinateInputReason.INVALID_PACKAGE)
        val metrics = getScreenMetrics(displayId)
            ?: return fail("Cannot determine secondary screen dimensions", CoordinateInputStage.VALIDATION, CoordinateInputReason.METRICS_UNAVAILABLE)
        val crop = control.cropObservations.current()
        val point = try {
            requireCoordinateSource(control, toolCall.arguments)
            if (cropScreenshotId(toolCall.arguments) != null) requireCropCurrent(crop, displayId)
            mapScreenshotPoint(toolCall.arguments, metrics.widthPixels, metrics.heightPixels, displayId, crop,
                control.cropObservations.hasCrop())
        }
            catch (e: IllegalArgumentException) { return fail("Invalid input coordinates: ${e.message}", CoordinateInputStage.VALIDATION, CoordinateInputReason.INVALID_COORDINATES) }
            catch (e: IllegalStateException) { return fail("Invalid input coordinates: ${e.message}", CoordinateInputStage.VALIDATION, CoordinateInputReason.INVALID_COORDINATES) }
        val (x, y) = point
        if (x !in 0 until metrics.widthPixels || y !in 0 until metrics.heightPixels) {
            return fail("Input point is outside the secondary display", CoordinateInputStage.VALIDATION, CoordinateInputReason.POINT_OUTSIDE)
        }
        val initialInspection = inspectUnseenTarget(displayId, packageName, x, y)
        val initial = initialInspection.target
            ?: return fail("Target window or point cannot be safely verified", CoordinateInputStage.INITIAL_TARGET, initialInspection.reason)
        try {
            requireCoordinateSource(control, toolCall.arguments)
            if (cropScreenshotId(toolCall.arguments) != null) requireCurrentCropToken(control, crop)
        } catch (e: IllegalArgumentException) {
            return fail(e.message ?: "Coordinate source expired", CoordinateInputStage.VALIDATION, CoordinateInputReason.INVALID_COORDINATES)
        }
        val tapStartedAtNanos = System.nanoTime()
        val tapped = awaitAccessibilityAction(5_000L) { callback -> gestureController.click(x, y, callback, displayId) }
        if (!tapped) {
            return fail("Target changed or click failed; no text was entered", CoordinateInputStage.TOUCH, CoordinateInputReason.TOUCH_FAILED, "accessibility")
        }
        val afterTouch = inspectUnseenTarget(displayId, packageName, x, y)
        if (afterTouch.target != initial) {
            return fail("Target changed or click failed; no text was entered", CoordinateInputStage.POST_TOUCH_TARGET,
                if (afterTouch.target == null) afterTouch.reason else CoordinateInputReason.TARGET_CHANGED, "accessibility")
        }
        when (setSecondaryFocusedText(displayId, text, android.graphics.Point(x, y))) {
            SecondaryTextInputResult.VERIFIED -> return diagnostic(actionResult(toolCall.id, true, "Text set and verified on the secondary display", "accessibility"), CoordinateInputStage.FOCUSED_INPUT, SecondaryTextInputResult.VERIFIED)
            SecondaryTextInputResult.NOT_CONFIRMED -> return fail("Text input could not be verified; inspect before retrying", CoordinateInputStage.FOCUSED_INPUT, SecondaryTextInputResult.NOT_CONFIRMED, "accessibility")
            SecondaryTextInputResult.PRE_INPUT_REJECTED -> return fail("The input target could not be safely verified; no text was entered. Re-observe the screen before continuing", CoordinateInputStage.FOCUSED_INPUT, SecondaryTextInputResult.PRE_INPUT_REJECTED, "accessibility")
            SecondaryTextInputResult.NO_EDITABLE_FOCUS -> Unit
        }
        var baselineFailure = OcrObservationFailure.OCR_FAILED
        val before = unseenOcrLines(toolCall, control, displayId, minFrameTimestampNanos = tapStartedAtNanos,
            onFailure = { baselineFailure = it })
            ?: return diagnostic(ToolResult(toolCall.id, JsonObject().apply {
                addProperty("success", false)
                addProperty("message", "Cannot inspect the screen before input; no text was entered")
                addProperty("method", "ocr")
                addProperty("reason", baselineFailure.name)
            }.toString(), isError = true), CoordinateInputStage.BASELINE_OCR, baselineFailure)
        val afterBaseline = inspectUnseenTarget(displayId, packageName, x, y)
        if (afterBaseline.target != initial) {
            return diagnostic(unseenTargetFailure(toolCall.id, "Target window changed; no text was entered", afterBaseline, initial),
                CoordinateInputStage.POST_OCR_TARGET, if (afterBaseline.target == null) afterBaseline.reason else CoordinateInputReason.TARGET_CHANGED)
        }
        val paste = control.pasteUnseen(packageName, text)
        if (paste.result != SecondaryPasteResult.SUBMITTED || paste.startedAtNanos == null) {
            if (paste.result == SecondaryPasteResult.UNAVAILABLE) {
                return fail("Paste unavailable; no text was entered", CoordinateInputStage.PASTE, paste.result, "adb_display")
            }
            return diagnostic(uncertainUnseenInputResult(toolCall.id,
                "Paste or clipboard restoration is uncertain; do not input or send again; inspect the field.",
                paste.result == SecondaryPasteResult.SUBMITTED), CoordinateInputStage.PASTE, paste.result)
        }
        val afterPaste = inspectUnseenTarget(displayId, packageName, x, y)
        if (afterPaste.target != initial) {
            return diagnostic(uncertainUnseenInputResult(toolCall.id,
                "Window changed after input; do not input or send again; inspect the field.", true),
                CoordinateInputStage.POST_PASTE_TARGET,
                if (afterPaste.target == null) afterPaste.reason else CoordinateInputReason.TARGET_CHANGED)
        }
        var observationFailure: Enum<*> = CoordinateInputReason.OBSERVATION_UNAVAILABLE
        val observed = withTimeoutOrNull(12_000L) {
            waitForUnseenText(timeoutMs = 12_000L, now = android.os.SystemClock::uptimeMillis, pause = { delay(150) }) { generation ->
                if (unseenTarget(displayId, packageName, x, y) != initial) {
                    observationFailure = CoordinateInputReason.TARGET_CHANGED
                    return@waitForUnseenText UnseenFrameAttempt.Stop
                }
                val after = unseenOcrLines(toolCall, control, displayId, paste.startedAtNanos, generation,
                    onFailure = { observationFailure = it })
                if (unseenTarget(displayId, packageName, x, y) != initial) {
                    observationFailure = CoordinateInputReason.TARGET_CHANGED
                    return@waitForUnseenText UnseenFrameAttempt.Stop
                }
                if (after == null) UnseenFrameAttempt.Pending
                else UnseenFrameAttempt.Read(after.generation, compareUnseenTextByEngine(text, before.lines, after.lines))
            }
        } ?: UnseenTextObservation.UNAVAILABLE
        return diagnostic(submittedUnseenInputResult(toolCall.id, observed), CoordinateInputStage.POST_PASTE_OCR,
            if (observed == UnseenTextObservation.UNAVAILABLE) observationFailure else observed)
    }

    // ========================================================================
    // System Keys — accessibility-first, shell-fallback
    // ========================================================================

    private suspend fun executePressEnter(toolCall: ToolCall): ToolResult {
        val legacy = toolCall.arguments.get("legacy_editor_text")
        if (legacy != null) {
            if (!legacy.isJsonPrimitive || !legacy.asJsonPrimitive.isString || coroutineContext[DisplayControlContext] != null)
                return ToolResult(toolCall.id, "Invalid legacy editor action", isError = true)
            if (adbFallbackExecutor?.isLocalAvailable != true) return actionResult(
                toolCall.id, false, context.getString(com.alipay.pi.R.string.record_search_local_adb_required),
                "local-ime", retryable = false
            )
            val recordingGuard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
            val useAccessibilitySnapshot = recordingGuard != null || AccessibilityCoreService.isRunning()
            val result = try {
                adbFallbackExecutor?.submitLegacyEditorAction(legacy.asString, validateTarget = { focusedPackage ->
                    if (!useAccessibilitySnapshot) recordingGuard == null else withContext(Dispatchers.Main) {
                        val root = AccessibilityCoreService.instance?.rootInActiveWindow
                        try { root?.packageName?.toString() == focusedPackage && (recordingGuard == null || recordingGuard.validate()) }
                        finally { @Suppress("DEPRECATION") root?.recycle() }
                    }
                }, focusedSnapshot = if (!useAccessibilitySnapshot) null else ({
                    withContext(Dispatchers.Main) {
                        val root = AccessibilityCoreService.instance?.rootInActiveWindow
                        try { root?.let(com.alipay.pi.testing.FocusedInputSnapshot::fromAccessibilityRoot) }
                        finally { @Suppress("DEPRECATION") root?.recycle() }
                    }
                }))
                    ?: com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.UNAVAILABLE
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.NOT_CONFIRMED
            }
            val success = result == com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.VERIFIED
            return actionResult(toolCall.id, success,
                if (success) "Editor action dispatched" else "Editor action unavailable or not confirmed; inspect before retrying",
                "local-ime", retryable = false)
        }
        val (success, output, method) = executeShellWithFallback("input keyevent 66")
        return actionResult(
            toolCall.id,
            success,
            output.ifBlank { if (success) "Pressed enter" else "Press enter failed" },
            method
        )
    }

    private suspend fun executeHideKeyboard(toolCall: ToolCall): ToolResult {
        val (success, output, method) = executeShellWithFallback("input keyevent 111")
        return actionResult(
            toolCall.id,
            success,
            output.ifBlank { if (success) "Keyboard dismissed" else "Unable to dismiss keyboard" },
            method
        )
    }

    private suspend fun executeHideKeyboardIfVisible(toolCall: ToolCall): ToolResult {
        if (coroutineContext[DisplayControlContext] != null) return ToolResult(toolCall.id,
            "Keyboard visibility is not supported on a secondary display", isError = true)
        val required = toolCall.arguments.get("legacy_required")
        if (required != null && (!required.isJsonPrimitive || !required.asJsonPrimitive.isBoolean))
            return ToolResult(toolCall.id, "Invalid keyboard visibility parameter", isError = true)
        val accessibilityResult = withContext(Dispatchers.Main) {
            val service = AccessibilityCoreService.instance
            fun snapshot(): Boolean? {
                val windows = service?.windows ?: return null
                if (windows.isEmpty()) return null
                return try { windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
                finally { windows.forEach { @Suppress("DEPRECATION") it.recycle() } }
            }
            val visible = snapshot()
            if (visible == null) return@withContext null
            if (!visible) return@withContext ToolResult(toolCall.id, JsonObject().apply {
                addProperty("success", true); addProperty("verified", true); addProperty("hidden", false)
                addProperty("message", "Keyboard is not visible")
            }.toString())
            if (service?.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK) != true) {
                return@withContext ToolResult(toolCall.id, "Could not dismiss visible keyboard", isError = true)
            }
            val start = android.os.SystemClock.elapsedRealtime()
            while (android.os.SystemClock.elapsedRealtime() - start < 1_500L) {
                delay(100)
                if (snapshot() == false) return@withContext ToolResult(toolCall.id, JsonObject().apply {
                    addProperty("success", true); addProperty("verified", true); addProperty("hidden", true)
                    addProperty("message", "Keyboard dismissed")
                }.toString())
            }
            actionResult(toolCall.id, false, "Keyboard dismissal could not be confirmed", "accessibility", retryable = false)
        }
        if (accessibilityResult != null) return accessibilityResult
        val adb = adbFallbackExecutor?.takeIf { it.isLocalAvailable }
        suspend fun adbVisibility(): Boolean? {
            if (adb?.isLocalAvailable != true) return null
            val result = withTimeoutOrNull(3_000) {
                adb.executeLocalShellCommand("dumpsys input_method | grep -o 'mInputShown=[a-z]*'")
            }
            return (result as? com.alipay.pi.service.adb.AdbResult.Success)?.output
                ?.let(com.alipay.pi.testing.ImeVisibilityProbe::parse)
        }
        val visible = adbVisibility()
        if (visible == null && required?.asBoolean == true) return actionResult(toolCall.id, false,
            "Keyboard visibility unavailable; no back action sent", "accessibility", retryable = false)
        if (visible == null) return ToolResult(toolCall.id, JsonObject().apply {
            addProperty("success", true); addProperty("verified", false); addProperty("hidden", false)
            addProperty("message", "Keyboard visibility unavailable; no back action sent")
        }.toString())
        if (!visible) return ToolResult(toolCall.id, JsonObject().apply {
            addProperty("success", true); addProperty("verified", true); addProperty("hidden", false)
            addProperty("message", "Keyboard is not visible"); addProperty("method", "adb")
        }.toString())
        if (adb?.isLocalAvailable != true) return ToolResult(toolCall.id, "Local ADB became unavailable", isError = true)
        val action = withTimeoutOrNull(3_000) { adb.executeLocalShellCommand("input keyevent 4") }
        if (action !is com.alipay.pi.service.adb.AdbResult.Success) return actionResult(toolCall.id, false,
            "Could not dismiss visible keyboard", "adb", retryable = false)
        val started = android.os.SystemClock.elapsedRealtime()
        while (android.os.SystemClock.elapsedRealtime() - started < 1_500L) {
            delay(100)
            if (adbVisibility() == false) return ToolResult(toolCall.id, JsonObject().apply {
                addProperty("success", true); addProperty("verified", true); addProperty("hidden", true)
                addProperty("message", "Keyboard dismissed"); addProperty("method", "adb")
            }.toString())
        }
        return actionResult(toolCall.id, false, "Keyboard dismissal could not be confirmed", "adb", retryable = false)
    }

    private suspend fun executePressBack(toolCall: ToolCall): ToolResult {
        val guard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        if (AccessibilityCoreService.isRunning()) {
            val result = withContext(Dispatchers.Main) {
                val service = AccessibilityCoreService.instance ?: return@withContext null
                if (guard != null && !guard.validate()) return@withContext actionResult(toolCall.id, false, "Recording target changed", "accessibility", retryable = false)
                val performed = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                if (performed) {
                    val json = JsonObject()
                    json.addProperty("success", true)
                    json.addProperty("message", "Pressed back")
                    json.addProperty("method", "accessibility")
                    ToolResult(toolCall.id, json.toString())
                } else null
            }
            if (result != null) return result
            Log.w(TAG, "Accessibility pressBack failed, falling through to ADB/shell")
        }
        if (guard != null) return actionResult(toolCall.id, false, "Recording target is unavailable", "accessibility", retryable = false)
        return fallBackShellPressBack(toolCall)
    }

    private suspend fun fallBackShellPressBack(toolCall: ToolCall): ToolResult {
        // ADB fallback
        if (adbFallbackExecutor?.isAvailable == true) {
            val adbResult = adbFallbackExecutor!!.pressBack()
            return ToolResult(toolCall.id, adbResult)
        }
        val shellResult = ShellExecutor.pressBack()
        return ToolResult(toolCall.id, shellResult).requiringUiPermissionAfterFallback()
    }

    private suspend fun executePressHome(toolCall: ToolCall): ToolResult {
        val guard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        if (AccessibilityCoreService.isRunning()) {
            val result = withContext(Dispatchers.Main) {
                val service = AccessibilityCoreService.instance ?: return@withContext null
                if (guard != null && !guard.validate()) return@withContext actionResult(toolCall.id, false, "Recording target changed", "accessibility", retryable = false)
                val performed = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                if (performed) {
                    val json = JsonObject()
                    json.addProperty("success", true)
                    json.addProperty("message", "Pressed home")
                    json.addProperty("method", "accessibility")
                    ToolResult(toolCall.id, json.toString())
                } else null
            }
            if (result != null) return result
            Log.w(TAG, "Accessibility pressHome failed, falling through to ADB/shell")
        }
        if (guard != null) return actionResult(toolCall.id, false, "Recording target is unavailable", "accessibility", retryable = false)
        return fallBackShellPressHome(toolCall)
    }

    private suspend fun fallBackShellPressHome(toolCall: ToolCall): ToolResult {
        // ADB fallback
        if (adbFallbackExecutor?.isAvailable == true) {
            val adbResult = adbFallbackExecutor!!.pressHome()
            return ToolResult(toolCall.id, adbResult)
        }
        val shellResult = ShellExecutor.pressHome()
        return ToolResult(toolCall.id, shellResult).requiringUiPermissionAfterFallback()
    }

    private suspend fun executePressRecents(toolCall: ToolCall): ToolResult {
        val guard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        if (AccessibilityCoreService.isRunning()) {
            val result = withContext(Dispatchers.Main) {
                val service = AccessibilityCoreService.instance ?: return@withContext null
                if (guard != null && !guard.validate()) return@withContext actionResult(toolCall.id, false, "Recording target changed", "accessibility", retryable = false)
                val performed = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                if (performed) {
                    val json = JsonObject()
                    json.addProperty("success", true)
                    json.addProperty("message", "Pressed recents")
                    json.addProperty("method", "accessibility")
                    ToolResult(toolCall.id, json.toString())
                } else null
            }
            if (result != null) return result
            Log.w(TAG, "Accessibility pressRecents failed, falling through to ADB/shell")
        }
        if (guard != null) return actionResult(toolCall.id, false, "Recording target is unavailable", "accessibility", retryable = false)
        return fallBackShellPressRecents(toolCall)
    }

    private suspend fun executeOpenNotifications(toolCall: ToolCall): ToolResult {
        val guard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        if (AccessibilityCoreService.isRunning()) {
            val performed = withContext(Dispatchers.Main) {
                if (guard != null && !guard.validate()) false
                else AccessibilityCoreService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS) == true
            }
            if (performed) return actionResult(toolCall.id, true, "Opened notifications", "accessibility")
        }
        if (guard != null) return actionResult(toolCall.id, false, "Recording target is unavailable", "accessibility", retryable = false)
        val (success, output, method) = executeShellWithFallback("input keyevent 83")
        return actionResult(toolCall.id, success, output.ifBlank { "Opened notifications" }, method)
            .requiringUiPermissionAfterFallback()
    }

    private suspend fun fallBackShellPressRecents(toolCall: ToolCall): ToolResult {
        // ADB fallback
        if (adbFallbackExecutor?.isAvailable == true) {
            val adbResult = adbFallbackExecutor!!.pressRecents()
            return ToolResult(toolCall.id, adbResult)
        }
        val shellResult = ShellExecutor.pressRecents()
        return ToolResult(toolCall.id, shellResult).requiringUiPermissionAfterFallback()
    }

    // ========================================================================
    // Scroll
    // ========================================================================

    private suspend fun executeScroll(toolCall: ToolCall): ToolResult {
        if (!validLegacyAssistants(toolCall)) return ToolResult(toolCall.id, "Invalid legacy locator metadata", isError = true)
        val recordingGuard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        val direction = toolCall.arguments.get("direction")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: direction", isError = true)

        val metrics = getScreenMetrics(displayId)
            ?: return ToolResult(toolCall.id, "Cannot get screen metrics", isError = true)

        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val legacyDistance = toolCall.arguments.get("legacy_global_distance")
        val percent = if (legacyDistance != null) {
            val raw = runCatching { legacyDistance.asString.toIntOrNull() }.getOrNull()
                ?: return ToolResult(toolCall.id, "legacy scroll distance must be an integer", isError = true)
            if (raw <= 0 || raw >= 100) 40 else raw.coerceIn(10, 90)
        } else toolCall.arguments.get("distance_percent")?.asInt
        val legacyDuration = toolCall.arguments.get("legacy_global_duration")
        val durationMs = if (legacyDuration != null) {
            val raw = runCatching {
                val value = legacyDuration.asJsonPrimitive
                if (value.isNumber) value.asBigDecimal.longValueExact() else value.asString.toLongOrNull()
            }.getOrNull()
                ?: return ToolResult(toolCall.id, "legacy scroll duration must be an integer", isError = true)
            if (raw <= 0) 300L else raw
        } else toolCall.arguments.get("duration_ms")?.asLong ?: 500L
        val maxDuration = if (legacyDuration != null) android.accessibilityservice.GestureDescription.getMaxGestureDuration() else 30_000L
        val minDuration = if (legacyDuration != null) 1L else 50L
        if (durationMs !in minDuration..maxDuration) return ToolResult(toolCall.id,
            "duration_ms must be between $minDuration and $maxDuration", isError = true)
        val nodeScope = toolCall.arguments.get("node_scope")?.asBoolean ?: false
        if (nodeScope && toolCall.arguments.get("recorded_node_scroll")?.asBoolean == true) {
            if (!AccessibilityCoreService.isRunning()) return ToolResult(toolCall.id, "Recorded node scroll requires accessibility", isError = true)
                .requiringIfMissing(CapabilityPermission.ACCESSIBILITY, context)
            val locator = locatorFrom(toolCall) ?: return ToolResult(toolCall.id, "Recorded node scroll requires a locator", isError = true)
            val query = UiClickMatcher.Query(locator.text, locator.resourceId, locator.desc)
            return withContext(Dispatchers.Main) {
                val match = uiQuerier.findClickMatch(query, displayId)
                val node = match.node ?: return@withContext ToolResult(toolCall.id, "Scroll target node not found or ambiguous", isError = true)
                try {
                    val originalBounds = Rect().also(node::getBoundsInScreen)
                    val originalCandidate = UiClickMatcher.Candidate(node.text?.toString(), node.viewIdResourceName,
                        node.contentDescription?.toString(), node.isEnabled, node.isVisibleToUser,
                        node.packageName?.toString(), node.className?.toString())
                    val originalWindowId = node.windowId
                    if (!match.windowAvailable || match.count != 1 || !node.refresh() || !node.isEnabled || !node.isVisibleToUser || !node.isScrollable)
                        return@withContext ToolResult(toolCall.id, "Scroll target node unavailable", isError = true)
                    val action = when (direction) {
                        "up" -> android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
                        "down" -> android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
                        "left" -> android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                        "right" -> android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                        else -> return@withContext ToolResult(toolCall.id, "Invalid scroll direction", isError = true)
                    }
                    val actions = node.actionList.map { it.id }.toSet()
                    val genericAction = if (direction == "up") android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    val genericActions = setOf(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                    val collection = node.collectionInfo
                    val gestureFallback = action !in actions && direction in setOf("up", "down") &&
                        node.className?.toString()?.endsWith(".RecyclerView") == true &&
                        collection != null && collection.columnCount == 1 && collection.rowCount > 1 && actions.any { it in genericActions }
                    val selected: Int? = if (action in actions) action else if (gestureFallback) null else {
                        val vertical = node.className?.toString() in setOf("android.widget.ScrollView", "android.widget.ListView")
                        if (!vertical || direction !in setOf("up", "down")) return@withContext ToolResult(toolCall.id, "Scroll direction unavailable for target", isError = true)
                        if (genericAction !in actions) return@withContext ToolResult(toolCall.id, "Scroll direction unavailable for target", isError = true)
                        genericAction
                    }
                    val refreshed = UiClickMatcher.Candidate(node.text?.toString(), node.viewIdResourceName,
                        node.contentDescription?.toString(), node.isEnabled, node.isVisibleToUser,
                        node.packageName?.toString(), node.className?.toString())
                    val current = uiQuerier.findClickMatch(query, displayId)
                    val currentNode = current.node
                    val unchanged = try {
                        val currentCandidate = currentNode?.let {
                            UiClickMatcher.Candidate(it.text?.toString(), it.viewIdResourceName, it.contentDescription?.toString(),
                                it.isEnabled, it.isVisibleToUser, it.packageName?.toString(), it.className?.toString())
                        }
                        current.windowAvailable && current.count == 1 && currentNode == node &&
                            currentNode?.isScrollable == true && currentNode.windowId == originalWindowId &&
                            Rect().also(node::getBoundsInScreen) == originalBounds &&
                            Rect().also { currentNode.getBoundsInScreen(it) } == originalBounds &&
                            UiClickMatcher.remainsSame(query, originalCandidate, refreshed) &&
                            currentCandidate != null && UiClickMatcher.remainsSame(query, originalCandidate, currentCandidate) &&
                            if (selected != null) currentNode.actionList.any { it.id == selected }
                            else currentNode.className?.toString() == node.className?.toString() &&
                                currentNode.collectionInfo?.columnCount == 1 && (currentNode.collectionInfo?.rowCount ?: 0) > 1 &&
                                currentNode.actionList.any { it.id in genericActions }
                    } finally { currentNode?.recycle() }
                    if (!unchanged) return@withContext ToolResult(toolCall.id, "Scroll target changed", isError = true)
                    if (recordingGuard != null && !recordingGuard.validate())
                        return@withContext actionResult(toolCall.id, false, "Recording target changed", "accessibility_node", retryable = false)
                    if (selected == null) {
                        val points = PhoneActionSupport.nodeScrollPoints(width, height,
                            PhoneActionSupport.ScreenRect(originalBounds.left, originalBounds.top, originalBounds.right, originalBounds.bottom),
                            direction, 60, 0.5, if (direction == "up") 0.8 else 0.2)
                            ?: return@withContext ToolResult(toolCall.id, "Invalid scroll target geometry", isError = true)
                        val outcome = awaitAccessibilityGesture(durationMs + 3_000L) { callback ->
                            val root = AccessibilityCoreService.instance?.rootInActiveWindow
                            val sameWindow = try { root?.windowId == originalWindowId && root.packageName == node.packageName }
                                finally { @Suppress("DEPRECATION") root?.recycle() }
                            if (!sameWindow || !node.refresh() || !node.isVisibleToUser || Rect().also(node::getBoundsInScreen) != originalBounds ||
                                recordingGuard != null && !recordingGuard.validate()) callback(GestureController.GestureOutcome.REJECTED)
                            else gestureController.swipeWithOutcome(points[0].x, points[0].y, points[1].x, points[1].y, durationMs, callback, displayId)
                        }
                        return@withContext actionResult(toolCall.id, outcome == GestureController.GestureOutcome.COMPLETED,
                            if (outcome == GestureController.GestureOutcome.COMPLETED) "Scrolled target node" else "Target node scroll was not confirmed",
                            "accessibility_gesture", retryable = false)
                    }
                    val accepted = node.performAction(selected)
                    actionResult(toolCall.id, accepted, if (accepted) "Scrolled target node" else "Target node rejected scroll", "accessibility_node", retryable = false)
                } finally { node.recycle() }
            }
        }
        if (recordingGuard != null && nodeScope) return ToolResult(toolCall.id, "Recording scroll requires a confirmed node", isError = true)
        var resolvedWithFallback = false
        val coords = if (nodeScope) {
            val bounds = if (toolCall.arguments.has("template_base64")) {
                val image = try { performImageMatch(toolCall.arguments) } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    return ToolResult(toolCall.id, "Scroll target image unavailable", isError = true)
                }
                if (!image.found || image.screenshotWidth != width || image.screenshotHeight != height) {
                    return ToolResult(toolCall.id, "Scroll target image not found or screen changed", isError = true)
                }
                android.graphics.Rect(image.left, image.top, image.right, image.bottom)
            } else {
                val xpath = toolCall.arguments.get("legacy_xpath")?.asString?.trim()?.takeIf { it.isNotEmpty() }
                if (xpath != null && !com.alipay.pi.service.accessibility.UiLocator.isValidXpath(xpath)) return ToolResult(toolCall.id, "Unsupported or invalid XPath", isError = true)
                val locator = locatorFrom(toolCall)
                if (locator == null && xpath == null) return ToolResult(toolCall.id, "Node scroll requires a locator", isError = true)
                val query = UiClickMatcher.Query(locator?.text, locator?.resourceId, locator?.desc)
                if (AccessibilityCoreService.isRunning()) {
                    withContext(Dispatchers.Main) {
                        val match = if (xpath != null || locator?.isLegacy == true) uiQuerier.findXpathMatch(xpath, displayId, legacyQuery = legacyNodeQuery(xpath, locator, displayId)) else uiQuerier.findClickMatch(query, displayId)
                        val node = match.node ?: return@withContext null
                        try {
                            if (!match.windowAvailable || match.count != 1 || !node.refresh()) null
                            else android.graphics.Rect().also(node::getBoundsInScreen)
                        } finally { node.recycle() }
                    } ?: return ToolResult(toolCall.id, "Scroll target node not found or ambiguous", isError = true)
                } else {
                    if (displayId != Display.DEFAULT_DISPLAY) return ToolResult(toolCall.id, "Secondary display scroll target unavailable", isError = true)
                    val raw = fallbackUiTree(locator)
                    val match = runCatching {
                        val result = JsonParser.parseString(raw).asJsonObject
                        if (result.get("success")?.asBoolean != true) null
                        else if (xpath == null && locator?.isLegacy != true) UiClickMatcher.findInXml(result.get("message").asString, query)
                        else {
                            val root = com.alipay.pi.service.accessibility.UiLocator.parseXml(result.get("message").asString)
                                ?: return@runCatching null
                            val matches = legacyMatches(root, xpath, locator)
                                .filter { it.enabled && it.visible && it.bounds?.let { b -> b.width > 0 && b.height > 0 } == true }
                            when (matches.size) {
                                0 -> UiClickMatcher.XmlResult.Missing
                                1 -> matches.single().bounds!!.let { UiClickMatcher.XmlResult.Found(UiClickMatcher.Bounds(it.left, it.top, it.right, it.bottom)) }
                                else -> UiClickMatcher.XmlResult.Ambiguous
                            }
                        }
                    }.getOrNull()
                    val found = match as? UiClickMatcher.XmlResult.Found
                        ?: return ToolResult(toolCall.id, "Scroll target node not found, ambiguous or unavailable", isError = true)
                    resolvedWithFallback = true
                    android.graphics.Rect(found.bounds.left, found.bounds.top, found.bounds.right, found.bounds.bottom)
                }
            }
            val points = PhoneActionSupport.nodeScrollPoints(width, height,
                PhoneActionSupport.ScreenRect(bounds.left, bounds.top, bounds.right, bounds.bottom), direction,
                percent ?: 100, toolCall.arguments.get("node_fraction_x")?.asDouble ?: 0.5,
                toolCall.arguments.get("node_fraction_y")?.asDouble ?: 0.5)
                ?: return ToolResult(toolCall.id, "Invalid scroll target geometry", isError = true)
            intArrayOf(points[0].x, points[0].y, points[1].x, points[1].y)
        } else {
            val points = PhoneActionSupport.scrollPoints(width, height, direction, percent ?: 40)
                ?: return ToolResult(toolCall.id, "Invalid scroll direction, dimensions or distance_percent", isError = true)
            intArrayOf(points[0].x, points[0].y, points[1].x, points[1].y)
        }
        val (startX, startY, endX, endY) = coords

        if (!resolvedWithFallback && AccessibilityCoreService.isRunning()) {
            val outcome = awaitAccessibilityGesture(durationMs + 3_000L) { callback ->
                if (recordingGuard != null && !recordingGuard.validate()) callback(GestureController.GestureOutcome.REJECTED)
                else gestureController.swipeWithOutcome(startX, startY, endX, endY, durationMs, callback, displayId)
            }
            when (outcome) {
                GestureController.GestureOutcome.COMPLETED -> return actionResult(toolCall.id, true, "Scrolled $direction", "accessibility")
                GestureController.GestureOutcome.INTERRUPTED -> return actionResult(toolCall.id, false,
                    "Scroll was interrupted and may be partially applied", "accessibility", retryable = false)
                GestureController.GestureOutcome.REJECTED -> {
                    if (recordingGuard != null) return actionResult(toolCall.id, false, "Recording target changed or scroll was rejected", "accessibility", retryable = false)
                    Log.w(TAG, "Accessibility scroll was rejected, falling through to ADB/shell")
                }
            }
        }

        if (recordingGuard != null) return actionResult(toolCall.id, false, "Recording target is unavailable", "accessibility", retryable = false)

        if (displayId != Display.DEFAULT_DISPLAY) return actionResult(toolCall.id, false, "Secondary display scroll failed", "accessibility")
        // ADB fallback
        if (adbFallbackExecutor?.isAvailable == true) {
            val adbResult = adbFallbackExecutor!!.swipe(startX, startY, endX, endY, durationMs)
            return ToolResult(toolCall.id, adbResult)
        }

        // Shell last resort
        val shellResult = ShellExecutor.swipe(startX, startY, endX, endY, durationMs)
        return ToolResult(toolCall.id, shellResult).requiringUiPermissionAfterFallback()
    }

    // ========================================================================
    // UI Tree — accessibility-first, ADB-fallback, shell-last-resort
    // ========================================================================

    private suspend fun executeGetUiTree(toolCall: ToolCall): ToolResult {
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        requireSecondaryWindow(displayId)
        if (AccessibilityCoreService.isRunning()) {
            val observation = uiTreeExtractor.extractObservation(displayId)
            val tree = observation.text
            if (displayId != Display.DEFAULT_DISPLAY && (tree == "No active window" || tree == "Accessibility service not running")) {
                return actionResult(toolCall.id, false, "Secondary display window is unavailable", "accessibility")
            }
            if (displayId != Display.DEFAULT_DISPLAY && observation.emptyRootWithoutNodes) {
                return ToolResult(toolCall.id, JsonObject().apply {
                    addProperty("success", false)
                    addProperty("message", "No usable accessibility tree is available; use local OCR to inspect the secondary display")
                    addProperty("method", "accessibility")
                    addProperty("reason", "empty_root_bounds")
                }.toString(), isError = true)
            }
            val result = JsonObject()
            result.addProperty("success", true)
            result.addProperty("message", tree)
            result.addProperty("method", "accessibility")
            return ToolResult(toolCall.id, result.toString())
        }

        if (displayId != Display.DEFAULT_DISPLAY) return actionResult(toolCall.id, false, "Secondary display window is unavailable", "accessibility")
        // ADB fallback
        if (adbFallbackExecutor?.isAvailable == true) {
            val adbResult = adbFallbackExecutor!!.getUiTree()
            return ToolResult(toolCall.id, adbResult)
        }

        // Shell last resort: uiautomator dump
        val shellResult = ShellExecutor.getUiTree()
        return ToolResult(toolCall.id, shellResult).requiringUiPermissionAfterFallback()
    }

    private suspend fun executeGetElement(toolCall: ToolCall): ToolResult {
        if (!validLegacyAssistants(toolCall)) return ToolResult(toolCall.id, "Invalid legacy locator metadata", isError = true)
        val requireSafeNode = toolCall.arguments.get("require_non_sensitive")?.let {
            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isBoolean) return ToolResult(toolCall.id, "Invalid sensitive-node guard", isError = true)
            it.asBoolean
        } ?: false
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        requireSecondaryWindow(displayId)
        val xpath = toolCall.arguments.get("legacy_xpath")?.asString?.trim()?.takeIf { it.isNotEmpty() }
        if (xpath != null && !com.alipay.pi.service.accessibility.UiLocator.isValidXpath(xpath)) return ToolResult(toolCall.id, "Unsupported or invalid XPath", isError = true)
        val locator = locatorFrom(toolCall)
        if (locator == null && xpath == null) return ToolResult(
            toolCall.id,
            "Must provide at least one of: text, resource_id, desc",
            isError = true
        )
        if (AccessibilityCoreService.isRunning()) {
            val nodeFields = withContext(Dispatchers.Main) {
                val node = if (xpath != null || locator?.isLegacy == true) {
                    val match = uiQuerier.findXpathMatch(xpath, displayId, includeInvisible = true, requireEnabled = false, legacyQuery = legacyNodeQuery(xpath, locator, displayId))
                    if (!match.windowAvailable || match.count != 1) return@withContext null
                    match.node
                } else findAccessibilityNode(requireNotNull(locator), displayId)
                node ?: return@withContext null
                try {
                    if (requireSafeNode) {
                        val root = AccessibilityCoreService.instance?.getActiveWindowRoot(displayId) ?: return@withContext null
                        val safe = try { isSafeRecordingNodeRead(node, root) } finally { @Suppress("DEPRECATION") root.recycle() }
                        if (!safe) return@withContext null
                    }
                    uiQuerier.getNodeInfoMap(node).let { fields ->
                        fields + mapOf(
                            "className" to fields.getValue("className"),
                            "text" to fields.getValue("text"),
                            "contentDescription" to fields.getValue("contentDescription"),
                            "description" to fields.getValue("contentDescription"),
                            "resourceId" to fields.getValue("viewIdResource"),
                            "viewIdResource" to fields.getValue("viewIdResource"),
                            "id" to fields.getValue("viewIdResource"),
                            "bounds" to fields.getValue("bounds"),
                            "nodeBound" to fields.getValue("bounds"),
                            "subtreeText" to if (requireSafeNode) "" else uiQuerier.getSubtreeText(node)
                        )
                    }
                } finally {
                    @Suppress("DEPRECATION") node.recycle()
                }
            }
            if (nodeFields != null) return nodeResult(toolCall.id, nodeFields, "accessibility")
            if (requireSafeNode || xpath != null || locator?.isLegacy == true) return ToolResult(toolCall.id, "Legacy target not found, ambiguous or unavailable", isError = true)
        }

        if (requireSafeNode) return ToolResult(toolCall.id, "Safe node read requires accessibility", isError = true)
            .requiringIfMissing(CapabilityPermission.ACCESSIBILITY, context)

        if (displayId != Display.DEFAULT_DISPLAY) return actionResult(toolCall.id, false, "Element not found on secondary display", "accessibility")
        val raw = fallbackUiTree(locator)
        val parsed = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        if (parsed?.get("success")?.asBoolean != true) {
            return actionResult(toolCall.id, false, "Unable to read UI tree for element lookup", "fallback")
                .requiringUiPermissionAfterFallback()
        }
        val root = com.alipay.pi.service.accessibility.UiLocator.parseXml(parsed.get("message").asString)
        val node = (if ((xpath != null || locator?.isLegacy == true) && root != null) {
            legacyMatches(root, xpath, locator).singleOrNull()
        } else if (root != null && locator != null) {
            com.alipay.pi.service.accessibility.UiLocator.locate(root, com.alipay.pi.service.accessibility.UiLocator.NodeQuery(
                text = locator.text, description = locator.desc, resourceId = locator.resourceId
            ))
        } else null) ?: return actionResult(toolCall.id, false, "Element not found or ambiguous", "fallback")
        return nodeResult(
            toolCall.id,
            mapOf(
                "className" to node.className,
                "text" to node.text,
                "contentDescription" to node.description,
                "description" to node.description,
                "resourceId" to node.fullResourceId.ifEmpty { node.resourceId },
                "viewIdResource" to node.fullResourceId.ifEmpty { node.resourceId },
                "id" to node.fullResourceId.ifEmpty { node.resourceId },
                "bounds" to node.bounds?.let { "[${it.left},${it.top}][${it.right},${it.bottom}]" }.orEmpty(),
                "nodeBound" to node.bounds?.let { "[${it.left},${it.top}][${it.right},${it.bottom}]" }.orEmpty(),
                "clickable" to node.clickable.toString(),
                "enabled" to node.enabled.toString(),
                "packageName" to node.packageName,
                "visible" to node.visible.toString(),
                "focusable" to node.focusable.toString(),
                "focused" to node.focused.toString(),
                "scrollable" to node.scrollable.toString(),
                "checkable" to node.checkable.toString(),
                "checked" to node.checked.toString(),
                "depth" to generateSequence(node.parent) { it.parent }.count().toString(),
                "childCount" to node.children.size.toString(),
                "subtreeText" to buildString { appendUiNodeText(node, this) }
            ),
            if (adbFallbackExecutor?.isAvailable == true) "adb" else "shell"
        )
    }

    private fun isSafeRecordingNodeRead(node: android.view.accessibility.AccessibilityNodeInfo,
        root: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        if (!node.refresh() || !root.refresh() || node.windowId != root.windowId ||
            node.packageName != root.packageName || !node.isVisibleToUser || !node.isEnabled) return false
        @Suppress("DEPRECATION") var current: android.view.accessibility.AccessibilityNodeInfo? = android.view.accessibility.AccessibilityNodeInfo.obtain(node)
        var depth = 0
        try {
            while (current != null && depth++ <= 100) {
                val item = current
                if (item.isPassword || item.windowId != root.windowId || item.packageName != root.packageName) return false
                if (item == root) return true
                current = item.parent
                @Suppress("DEPRECATION") item.recycle()
            }
            return false
        } finally { @Suppress("DEPRECATION") current?.recycle() }
    }

    private suspend fun executeLegacyInputNode(toolCall: ToolCall): ToolResult {
        val text = toolCall.arguments.get("input_text")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            ?: return ToolResult(toolCall.id, "Missing input_text", isError = true)
        if (text.isEmpty()) return ToolResult(toolCall.id, "Legacy node input requires non-empty text", isError = true)
        return executeWithLegacySearch(toolCall) { executeLegacyInputNodeOnce(toolCall) }
    }

    private suspend fun executeLegacyInputNodeOnce(toolCall: ToolCall): ToolResult {
        if (!validLegacyAssistants(toolCall)) return ToolResult(toolCall.id, "Invalid legacy locator metadata", isError = true)
        if (secondaryDisplayId() != null) return ToolResult(toolCall.id, "Legacy node input is unavailable on a secondary display", isError = true)
        val focusArg = toolCall.arguments.get("require_input_focus")
        if (focusArg != null && (!focusArg.isJsonPrimitive || !focusArg.asJsonPrimitive.isBoolean))
            return ToolResult(toolCall.id, "Invalid input focus requirement", isError = true)
        val requireInputFocus = focusArg?.asBoolean == true
        val text = toolCall.arguments.get("input_text")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            ?: return ToolResult(toolCall.id, "Missing input_text", isError = true)
        val xpath = toolCall.arguments.get("legacy_xpath")?.asString?.trim()?.takeIf { it.isNotEmpty() }
        val locator = locatorFrom(toolCall)
        if (locator == null && xpath == null) return ToolResult(toolCall.id, "A node locator is required", isError = true)
        if (xpath != null && !com.alipay.pi.service.accessibility.UiLocator.isValidXpath(xpath)) return ToolResult(toolCall.id, "Unsupported or invalid XPath", isError = true)
        val recordingGuard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        if (!AccessibilityCoreService.isRunning() && (recordingGuard != null || requireInputFocus))
            return actionResult(toolCall.id, false, "Recording target is unavailable", "accessibility", retryable = false)
        if (!AccessibilityCoreService.isRunning()) {
            val query = legacyNodeQuery(xpath, locator ?: ElementLocator(legacyNode = true))
                ?: return actionResult(toolCall.id, false, "Node input target is unavailable", "adb", retryable = false)
            return when (adbFallbackExecutor?.replaceLegacyFocusedText(text, query)
                ?: com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.UNAVAILABLE) {
                com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.VERIFIED ->
                    actionResult(toolCall.id, true, "Text set and verified", "adb", retryable = false)
                com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.TARGET_MISSING ->
                    ToolResult(toolCall.id, JsonObject().apply {
                        addProperty("success", false); addProperty("code", "element_not_found"); addProperty("message", "Input target not found")
                    }.toString(), isError = true)
                com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.UNSUPPORTED_TEXT ->
                    actionResult(toolCall.id, false, "Text is unsupported by local ADB input; the field was not changed", "adb", retryable = false)
                com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.UNAVAILABLE ->
                    actionResult(toolCall.id, false, "A unique non-password editable target and local ADB are required", "adb", retryable = false)
                com.alipay.pi.service.adb.AdbFallbackExecutor.LegacyTextResult.NOT_CONFIRMED ->
                    actionResult(toolCall.id, false, "Node input could not be verified and may be partially applied", "adb", retryable = false)
            }
        }
        return withContext(Dispatchers.Main) {
            val query = legacyNodeQuery(xpath, locator)
            val match = uiQuerier.findXpathMatch(xpath, Display.DEFAULT_DISPLAY, legacyQuery = query)
            if (match.windowAvailable && match.count == 0) {
                val all = uiQuerier.findXpathMatch(xpath, Display.DEFAULT_DISPLAY, includeInvisible = true, requireEnabled = false, legacyQuery = query)
                val missing = all.windowAvailable && (all.count == 0 ||
                    (toolCall.arguments.get("legacy_search")?.asBoolean == true && all.count == 1 &&
                        all.node?.let { !it.isVisibleToUser && it.isEnabled && it.isEditable } == true))
                @Suppress("DEPRECATION") all.node?.recycle()
                if (missing) return@withContext ToolResult(toolCall.id, JsonObject().apply {
                    addProperty("success", false); addProperty("code", "element_not_found"); addProperty("message", "Input target not found")
                }.toString(), isError = true)
            }
            val node = match.node ?: return@withContext ToolResult(toolCall.id, "Input target not found, ambiguous or unavailable", isError = true)
            try {
                if (!match.windowAvailable || match.count != 1 || !node.refresh() || !node.isEditable || !node.isEnabled || !node.isVisibleToUser ||
                    recordingGuard != null && node.isPassword)
                    return@withContext actionResult(toolCall.id, false, "Input target is not editable or available", "accessibility", retryable = false)
                val bounds = Rect().also(node::getBoundsInScreen)
                val current = uiQuerier.findXpathMatch(xpath, Display.DEFAULT_DISPLAY, legacyQuery = query)
                val currentNode = current.node
                try {
                    if (!current.windowAvailable || current.count != 1 || currentNode != node || Rect().also { currentNode?.getBoundsInScreen(it) } != bounds)
                        return@withContext actionResult(toolCall.id, false, "Input target changed", "accessibility", retryable = false)
                } finally { @Suppress("DEPRECATION") currentNode?.recycle() }
                if (recordingGuard != null && !recordingGuard.validate())
                    return@withContext actionResult(toolCall.id, false, "Recording target changed", "accessibility", retryable = false)
                if (requireInputFocus) {
                    val root = AccessibilityCoreService.instance?.rootInActiveWindow
                    val safeFocus = try {
                        if (root == null || com.alipay.pi.testing.FocusedInputSnapshot.fromAccessibilityRoot(root) == null) false
                        else {
                            val focused = root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
                            try { focused != null && focused == node && node.windowId == root.windowId }
                            finally { @Suppress("DEPRECATION") focused?.recycle() }
                        }
                    } finally { @Suppress("DEPRECATION") root?.recycle() }
                    if (!safeFocus) return@withContext actionResult(toolCall.id, false, "Input focus changed or is unavailable", "accessibility", retryable = false)
                }
                val args = android.os.Bundle().apply { putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
                val accepted = node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                val verified = accepted && node.refresh() && node.text?.toString().orEmpty() == text
                if (verified) node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
                actionResult(toolCall.id, verified, if (verified) "Text set and verified" else "Text input could not be verified", "accessibility", retryable = false)
            } finally { @Suppress("DEPRECATION") node.recycle() }
        }
    }

    private suspend fun executeFocusElement(toolCall: ToolCall): ToolResult =
        executeWithLegacySearch(toolCall) { executeFocusElementOnce(toolCall) }

    private suspend fun executeFocusElementOnce(toolCall: ToolCall): ToolResult {
        if (!validLegacyAssistants(toolCall)) return ToolResult(toolCall.id, "Invalid legacy locator metadata", isError = true)
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        requireSecondaryWindow(displayId)
        val xpath = toolCall.arguments.get("legacy_xpath")?.asString?.trim()?.takeIf { it.isNotEmpty() }
        val locator = locatorFrom(toolCall)
        if (xpath != null && !com.alipay.pi.service.accessibility.UiLocator.isValidXpath(xpath)) return ToolResult(toolCall.id, "Unsupported or invalid XPath", isError = true)
        if (locator == null && xpath == null) return ToolResult(
            toolCall.id,
            "Must provide at least one of: text, resource_id, desc",
            isError = true
        )
        if (!AccessibilityCoreService.isRunning()) {
            return actionResult(toolCall.id, false, "Element focus requires accessibility service", "unavailable")
                .requiringIfMissing(CapabilityPermission.ACCESSIBILITY, context)
        }
        return withContext(Dispatchers.Main) {
            val node = if (xpath != null || locator?.isLegacy == true) {
                val match = uiQuerier.findXpathMatch(xpath, displayId, legacyQuery = legacyNodeQuery(xpath, locator, displayId))
                if (match.windowAvailable && match.count == 0) {
                    val all = uiQuerier.findXpathMatch(xpath, displayId, includeInvisible = true, requireEnabled = false,
                        legacyQuery = legacyNodeQuery(xpath, locator, displayId))
                    val missing = all.windowAvailable && (all.count == 0 ||
                        (toolCall.arguments.get("legacy_search")?.asBoolean == true && all.count == 1 &&
                            all.node?.let { !it.isVisibleToUser && it.isEnabled } == true))
                    @Suppress("DEPRECATION") all.node?.recycle()
                    if (missing) return@withContext ToolResult(toolCall.id, JsonObject().apply {
                        addProperty("success", false); addProperty("code", "element_not_found")
                        addProperty("message", "Focus target not found")
                    }.toString(), isError = true)
                }
                if (!match.windowAvailable || match.count != 1) return@withContext ToolResult(toolCall.id,
                    "XPath focus target not found, ambiguous or unavailable", isError = true)
                match.node
            } else findAccessibilityNode(requireNotNull(locator), displayId)
            node ?: return@withContext actionResult(toolCall.id, false, "Element not found", "accessibility")
            try {
                val accepted = node.isFocused || node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
                if (accepted) delay(150L)
                val focused = accepted && node.refresh() && node.isFocused && node.isVisibleToUser
                actionResult(toolCall.id, focused, if (focused) "Element focus verified" else "Element focus could not be verified", "accessibility", retryable = false)
            } finally {
                @Suppress("DEPRECATION") node.recycle()
            }
        }
    }

    // ========================================================================
    // Screenshot — async capture via dedicated executor
    // ========================================================================

    private data class CropWindowState(val rotation: Int, val fingerprint: String)

    private fun cropWindowState(displayId: Int, region: com.alipay.pi.service.display.SecondaryCropRect): CropWindowState? {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId) ?: return null
        val observation = observeOcrWindows(displayId) ?: return null
        val bounds = Rect(region.left, region.top, region.right, region.bottom)
        if (bounds.isEmpty || !observation.topApplicationBounds.contains(bounds) ||
            observation.protectedBounds.any { Rect.intersects(it, bounds) }) return null
        val hash = MessageDigest.getInstance("SHA-256").digest(observation.windowSignature.toByteArray(Charsets.UTF_8))
        return CropWindowState(display.rotation, hash.joinToString("") { "%02x".format(it.toInt() and 0xff) })
    }

    private fun requireCoordinateSource(control: DisplayControlContext, arguments: JsonObject) {
        val store = control.cropObservations
        if (!store.requiresSource()) return
        val cropId = cropScreenshotId(arguments)
        val hasDimensions = listOf("image_width", "image_height", "screen_width", "screen_height").any(arguments::has)
        val kind = if (cropId != null) SecondaryObservationKind.CROP else if (hasDimensions)
            SecondaryObservationKind.FULL_SCREEN else SecondaryObservationKind.OCR
        val observationId = arguments.get("observation_id")?.takeIf {
            it.isJsonPrimitive && it.asJsonPrimitive.isString
        }?.asString
        require(store.sourceMatches(cropId ?: observationId, kind)) {
            "Coordinate source is unavailable or expired. Call phone_read_screen_text again and use its latest observation_id and OCR coordinates, or take a new screenshot."
        }
    }

    private fun requireCurrentCropToken(control: DisplayControlContext?, crop: SecondaryCropObservation?) {
        require(control != null && crop != null && control.cropObservations.isCurrentCrop(crop)) {
            "Crop screenshot is unavailable or expired; take a new screenshot"
        }
    }

    private suspend fun requireCropCurrent(crop: SecondaryCropObservation?, displayId: Int) {
        requireNotNull(crop) { "Crop screenshot is unavailable or expired; take a new screenshot" }
        val current = cropWindowState(displayId, crop.rect)
        require(current != null && current.rotation == crop.rotation && current.fingerprint == crop.windowFingerprint) {
            "Crop screenshot window or rotation changed; take a new screenshot"
        }
        val capture = captureBitmapForImageMatch() ?: error("Cannot verify crop screenshot; take a new screenshot")
        try {
            val bitmap = capture.bitmap
            require(capture.displayId == displayId && bitmap.width == crop.screenWidth && bitmap.height == crop.screenHeight &&
                crop.rect.isInside(bitmap.width, bitmap.height)) { "Crop screenshot display changed" }
            val hash = bitmapRegionHash(bitmap, crop.rect.left, crop.rect.top,
                crop.rect.right - crop.rect.left, crop.rect.bottom - crop.rect.top)
            require(hash == crop.pixelsHash && cropWindowState(displayId, crop.rect) == current) {
                "Crop screenshot content or window changed; take a new screenshot"
            }
        } finally { capture.bitmap.recycle() }
    }

    private suspend fun executeReadScreenText(toolCall: ToolCall, minFrameTimestampNanos: Long = 0L): ToolResult {
        val control = coroutineContext[DisplayControlContext]
            ?: return actionResult(toolCall.id, false, "OCR requires an active secondary display session", "unavailable")
        val displayId = secondaryDisplayId()
            ?: return actionResult(toolCall.id, false, "Secondary display is unavailable", "unavailable")
        val region = try {
            if (toolCall.name == "phone_read_screen_text") screenshotCropRegion(toolCall.arguments) else null
        } catch (e: IllegalArgumentException) {
            return actionResult(toolCall.id, false, e.message ?: "Invalid OCR region", "ocr")
        }
        val result = retryOcrScreenChanges {
            readScreenTextAttempt(toolCall, control, displayId, minFrameTimestampNanos, region = region)
        } ?: actionResult(toolCall.id, false, "Screen changed during text recognition; observe again", "ocr")
        if (!isSuccess(result)) return result
        val id = control.cropObservations.registerSource(SecondaryObservationKind.OCR) ?: return result
        return runCatching {
            val json = JsonParser.parseString(result.content).asJsonObject
            json.addProperty("observation_id", id)
            result.copy(content = json.toString())
        }.getOrElse { control.cropObservations.invalidate(); result }
    }

    /** Null denotes a changed screen; all other failures are terminal for this request. */
    private suspend fun readScreenTextAttempt(
        toolCall: ToolCall,
        control: DisplayControlContext,
        displayId: Int,
        minFrameTimestampNanos: Long = 0L,
        minGenerationExclusive: Long = -1L,
        onFailure: ((OcrObservationFailure) -> Unit)? = null,
        region: com.alipay.pi.service.display.SecondaryCropRect? = null,
        onAccepted: ((List<com.alipay.pi.service.accessibility.OcrLine>, OcrStatus, Long, List<Rect>) -> Unit)? = null,
    ): ToolResult? {
        fun failure(reason: OcrObservationFailure, message: String, method: String): ToolResult {
            onFailure?.invoke(reason)
            return actionResult(toolCall.id, false, message, method)
        }
        if (secondaryDisplayId() != displayId) {
            return failure(OcrObservationFailure.DISPLAY_UNAVAILABLE, "Secondary display is unavailable", "unavailable")
        }
        fun windowFailure(reason: String?): ToolResult {
            onFailure?.invoke(OcrObservationFailure.WINDOWS_UNAVAILABLE)
            return ToolResult(toolCall.id, ocrWindowFailurePayload(reason ?: "unknown").toString())
        }
        val beforeInspection = inspectOcrWindows(displayId)
        val before = beforeInspection.observation ?: return windowFailure(beforeInspection.reason)
        val snapshot = withTimeoutOrNull(2_000L) {
            var candidate = control.snapshot()
            while (candidate == null || !isOcrFrameEligible(candidate.timestampNanos, candidate.generation,
                    minFrameTimestampNanos, minGenerationExclusive)) {
                candidate?.bitmap?.recycle()
                delay(100)
                candidate = control.snapshot()
            }
            candidate
        }
        val stale = snapshot?.let {
            val age = System.nanoTime() - it.timestampNanos
            age < 0L || age > 30_000_000_000L
        } ?: false
        val useActive = (snapshot == null || stale) && canUseActiveOcrScreenshot(minFrameTimestampNanos, minGenerationExclusive)
        if (snapshot == null && !useActive) {
            return failure(OcrObservationFailure.FRAME_UNAVAILABLE, "No fresh secondary display frame; observe again", "unavailable")
        }
        if (stale && !useActive) {
            snapshot?.bitmap?.recycle()
            return failure(OcrObservationFailure.FRAME_STALE, "Secondary display frame is stale; observe again", "unavailable")
        }
        val service = if (useActive) AccessibilityCoreService.instance else null
        val activeRequestedAt = if (useActive) android.os.SystemClock.uptimeMillis() else 0L
        if (useActive) snapshot?.bitmap?.recycle()
        val activeFrame = if (useActive) service?.takeTimedScreenshot(displayId) else null
        if (useActive && (activeFrame == null || !isFreshActiveOcrScreenshot(activeFrame.timestampMillis,
                activeRequestedAt, android.os.SystemClock.uptimeMillis()))) {
            activeFrame?.bitmap?.recycle()
            return failure(OcrObservationFailure.FRAME_UNAVAILABLE, "Cannot capture a fresh secondary display frame", "unavailable")
        }
        val bitmap = activeFrame?.bitmap ?: requireNotNull(snapshot).bitmap
        try {
            if (region != null && !isValidOcrRegion(region, bitmap.width, bitmap.height)) {
                return failure(OcrObservationFailure.IMAGE_UNAVAILABLE, "Invalid or oversized OCR region", "ocr")
            }
            val masked = bitmap.copy(Bitmap.Config.ARGB_8888, true)
                ?: return failure(OcrObservationFailure.IMAGE_UNAVAILABLE, "Cannot prepare protected screen image", "ocr")
            val ocr = try {
                val canvas = Canvas(masked)
                val paint = android.graphics.Paint().apply { color = Color.BLACK }
                before.protectedBounds.forEach { canvas.drawRect(it, paint) }
                if (region == null) {
                    withTimeoutOrNull(10_000L) { localScreenOcr.recognize(masked) }
                        ?: return failure(OcrObservationFailure.OCR_TIMEOUT, "Text recognition timed out", "ocr")
                } else {
                    val cropped = Bitmap.createBitmap(masked, region.left, region.top,
                        region.right - region.left, region.bottom - region.top)
                    try {
                        val scaled = Bitmap.createScaledBitmap(cropped, cropped.width * 2, cropped.height * 2, true)
                        try {
                            val local = withTimeoutOrNull(10_000L) { localScreenOcr.recognize(scaled) }
                                ?: return failure(OcrObservationFailure.OCR_TIMEOUT, "Text recognition timed out", "ocr")
                            local.copy(lines = local.lines.mapNotNull { line ->
                                val box = mapOcrRegionBounds(com.alipay.pi.service.display.SecondaryCropRect(
                                    line.bounds.left, line.bounds.top, line.bounds.right, line.bounds.bottom), region)
                                    ?: return@mapNotNull null
                                line.copy(bounds = Rect(box.left, box.top, box.right, box.bottom))
                            })
                        } finally { if (scaled !== cropped) scaled.recycle() }
                    } finally { if (cropped !== masked) cropped.recycle() }
                }
            } finally { masked.recycle() }
            if (ocr.status == OcrStatus.FAILED) return failure(OcrObservationFailure.OCR_FAILED, "Text recognition failed", "ocr")
            val afterInspection = inspectOcrWindows(displayId)
            val after = afterInspection.observation ?: return windowFailure(afterInspection.reason)
            var acceptedGeneration = snapshot?.generation ?: -1L
            val unchanged = if (useActive) {
                val elapsed = android.os.SystemClock.uptimeMillis() - activeRequestedAt
                if (elapsed < 400L) delay(400L - elapsed)
                val requestedAt = android.os.SystemClock.uptimeMillis()
                val latest = service?.takeTimedScreenshot(displayId)
                    ?: return failure(OcrObservationFailure.FRAME_UNAVAILABLE, "Cannot recheck the secondary display frame", "unavailable")
                try {
                    isFreshActiveOcrScreenshot(latest.timestampMillis, requestedAt, android.os.SystemClock.uptimeMillis()) &&
                        latest.timestampMillis > requireNotNull(activeFrame).timestampMillis &&
                        AccessibilityCoreService.instance === service && secondaryDisplayId() == displayId &&
                        inspectOcrWindows(displayId).observation == before &&
                        sameOcrFrame(bitmap, latest.bitmap, before.protectedBounds, after.protectedBounds)
                } finally { latest.bitmap.recycle() }
            } else {
                val latest = control.snapshot()
                    ?: return failure(OcrObservationFailure.FRAME_UNAVAILABLE, "No fresh secondary display frame; observe again", "unavailable")
                try {
                    acceptedGeneration = latest.generation
                    sameOcrFrame(bitmap, latest.bitmap, before.protectedBounds, after.protectedBounds) &&
                        control.isFrameCurrent(latest.generation)
                } finally { latest.bitmap.recycle() }
            }
            if (before != after || !unchanged) {
                Log.d(TAG, "Secondary OCR changed: ${if (before != after) "window_observation" else "frame_pixels_or_freshness"}")
                return null
            }
            val accepted = mutableListOf<com.alipay.pi.service.accessibility.OcrLine>()
            val verificationLines = mutableListOf<com.alipay.pi.service.accessibility.OcrLine>()
            for (line in ocr.lines) {
                if (line.confidence != null && line.confidence < 0.4f) continue
                if (line.text.none(Char::isLetterOrDigit) || line.text.length > 500) continue
                if (line.bounds.left < 0 || line.bounds.top < 0 || line.bounds.right > bitmap.width || line.bounds.bottom > bitmap.height) continue
                if (before.protectedBounds.any { Rect.intersects(it, line.bounds) }) continue
                if (verificationLines.size < 240 && verificationLines.none {
                        it.engine == line.engine && it.text == line.text && Rect.intersects(it.bounds, line.bounds)
                    }) verificationLines.add(line)
                if (accepted.size < 120 && accepted.none { it.text == line.text && Rect.intersects(it.bounds, line.bounds) }) {
                    accepted.add(line)
                }
            }
            if (accepted.isEmpty()) return failure(OcrObservationFailure.NO_TEXT, "No readable text; screen may be blank or protected", "ocr")
            onAccepted?.invoke(verificationLines, ocr.status, acceptedGeneration, before.imeBounds)
            return ToolResult(toolCall.id, JsonObject().apply {
                addProperty("success", true)
                addProperty("method", "local_ocr")
                addProperty("status", ocr.status.name.lowercase())
                addProperty("width", bitmap.width)
                addProperty("height", bitmap.height)
                addProperty("coordinate_space", "screen_pixels")
                addProperty("ocr_scope", if (region == null) "full_screen" else "region")
                addKeyboardBounds(this, before.imeBounds.map { listOf(it.left, it.top, it.right, it.bottom) })
                addProperty("warning", "OCR may be inaccurate; text is not a clickable element. Screen may have changed.")
                addProperty("ui_tree", before.signature)
                add("lines", JsonArray().apply {
                    accepted.forEach { line -> add(JsonObject().apply {
                        addProperty("text", line.text)
                        add("bounds", JsonArray().apply {
                            add(line.bounds.left); add(line.bounds.top); add(line.bounds.right); add(line.bounds.bottom)
                        })
                    }) }
                })
            }.toString())
        } finally { bitmap.recycle() }
    }

    private suspend fun executeScreenshot(toolCall: ToolCall): ToolResult {
        val recordingGuard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        val recordingService = if (recordingGuard != null) AccessibilityCoreService.instance else null
        val recordingEpoch = recordingService?.windowEpoch?.get()
        if (recordingGuard != null && (recordingService == null || !withContext(Dispatchers.Main) { recordingGuard.validate() }))
            return actionResult(toolCall.id, false, "Recording target is unavailable", "accessibility", retryable = false)
        val legacyName = toolCall.arguments.get("legacy_screenshot_name")?.let {
            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isString) {
                return actionResult(toolCall.id, false, "Invalid screenshot name", "unavailable", retryable = false)
            }
            try {
                com.alipay.pi.testing.LegacyScreenshotName.fileName(it.asString)
                it.asString
            } catch (e: IllegalArgumentException) {
                return actionResult(toolCall.id, false, e.message ?: "Invalid screenshot name", "unavailable", retryable = false)
            }
        }
        if (legacyName != null && android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q &&
            context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return actionResult(toolCall.id, false, "Named screenshot requires storage permission", "unavailable", retryable = false)
                .requiring(CapabilityPermission.LEGACY_STORAGE)
        }
        val control = coroutineContext[DisplayControlContext]
        control?.cropObservations?.invalidate()
        val region = try { screenshotCropRegion(toolCall.arguments) }
        catch (e: IllegalArgumentException) { return actionResult(toolCall.id, false, e.message ?: "Invalid screenshot region", "unavailable") }
        if (legacyName != null && (region != null || secondaryDisplayId() != null)) {
            return actionResult(toolCall.id, false, "Legacy screenshot requires the main display", "unavailable", retryable = false)
        }
        if (region != null && (control == null || secondaryDisplayId() == null)) {
            return actionResult(toolCall.id, false, "Screenshot regions require a secondary display", "unavailable")
        }
        val before = if (region != null) cropWindowState(requireNotNull(secondaryDisplayId()), region)
            ?: return actionResult(toolCall.id, false, "Crop must be inside the top application window and clear of protected areas", "unavailable") else null
        val displayForWindows = secondaryDisplayId()
        val windowsBefore = displayForWindows?.let { inspectOcrWindows(it).observation }
        val captured = (if (recordingGuard != null) {
            screenCaptureService.captureScreenshot(Display.DEFAULT_DISPLAY)?.let { CapturedBitmap(it, "accessibility", Display.DEFAULT_DISPLAY) }
        } else captureBitmapForImageMatch())
            ?: return actionResult(toolCall.id, false, "Screenshot failed via all methods", "unavailable")
                .requiringUiPermissionAfterFallback(screenshot = true)
        var outputBitmap: Bitmap? = null
        var croppedBitmap: Bitmap? = null
        return try {
            val requestedMinEdge = settingsRepository?.settingsFlow?.first()?.screenshotResolution
                ?.coerceIn(240, 2160)
                ?: 720
            val source = captured.bitmap
            if (legacyName != null && captured.displayId != Display.DEFAULT_DISPLAY) {
                return actionResult(toolCall.id, false, "Legacy screenshot requires the main display", "unavailable", retryable = false)
            }
            if (region != null && (!region.isInside(source.width, source.height) ||
                    captured.displayId != secondaryDisplayId() || cropWindowState(captured.displayId, region) != before)) {
                return actionResult(toolCall.id, false, "Invalid region or secondary window changed", "unavailable")
            }
            val input = if (region != null) Bitmap.createBitmap(source, region.left, region.top,
                region.right - region.left, region.bottom - region.top).also { croppedBitmap = it } else source
            val minEdge = minOf(input.width, input.height).coerceAtLeast(1)
            val scale = (requestedMinEdge.toFloat() / minEdge).coerceAtMost(1f)
            outputBitmap = if (scale < 0.999f) {
                Bitmap.createScaledBitmap(
                    input,
                    (input.width * scale).roundToInt().coerceAtLeast(1),
                    (input.height * scale).roundToInt().coerceAtLeast(1),
                    true
                )
            } else {
                input
            }
            val bytes = ByteArrayOutputStream().use { stream ->
                check(outputBitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    "Screenshot PNG encoding failed"
                }
                stream.toByteArray()
            }
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            if (region != null && cropWindowState(captured.displayId, region) != before) {
                return actionResult(toolCall.id, false, "Secondary window changed during screenshot", "unavailable")
            }
            val crop = if (region != null) requireNotNull(control).cropObservations.register(captured.displayId,
                source.width, source.height, region, outputBitmap.width, outputBitmap.height,
                requireNotNull(before).rotation, before.fingerprint,
                bitmapRegionHash(source, region.left, region.top, region.right - region.left, region.bottom - region.top)) else null
            val sourceId = if (region == null) control?.cropObservations?.registerSource(SecondaryObservationKind.FULL_SCREEN) else null
            val windowsAfter = displayForWindows?.let { inspectOcrWindows(it).observation }
            val keyboard = if (displayForWindows == captured.displayId && windowsBefore != null && windowsBefore == windowsAfter)
                windowsBefore.imeBounds.map { listOf(it.left, it.top, it.right, it.bottom) } else null
            val tree = runCatching { uiTreeExtractor.extractObservation(captured.displayId, requireDisplayMatch = true) }.getOrNull()
            if (recordingGuard != null && (AccessibilityCoreService.instance !== recordingService ||
                    recordingService?.windowEpoch?.get() != recordingEpoch ||
                    !withContext(Dispatchers.Main) { recordingGuard.validate() }))
                return actionResult(toolCall.id, false, "Recording target changed during screenshot", "accessibility", retryable = false)
            val legacyOutput = if (legacyName != null) {
                try {
                    withContext(Dispatchers.IO) { com.alipay.pi.testing.LegacyScreenshotStorage.save(context, legacyName, source) }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    val message = when (e) {
                        is com.alipay.pi.testing.LegacyScreenshotStorage.RestoreFailedException ->
                            "Named screenshot save failed; previous image restoration unconfirmed"
                        is com.alipay.pi.testing.LegacyScreenshotStorage.UnresolvedBackupException ->
                            "Named screenshot not replaced; previous backup requires recovery"
                        else -> "Named screenshot save failed"
                    }
                    return actionResult(toolCall.id, false, message, "unavailable", retryable = false)
                }
            } else null
            ToolResult(toolCall.id, JsonObject().apply {
                addProperty("success", true)
                addProperty("message", "data:image/png;base64,$base64")
                addProperty("method", captured.method)
                legacyOutput?.let { addProperty("legacy_screenshot_output", it) }
                addProperty("requested_min_edge", requestedMinEdge)
                addProperty("width", outputBitmap.width)
                addProperty("height", outputBitmap.height)
                addProperty("image_width", outputBitmap.width)
                addProperty("image_height", outputBitmap.height)
                addProperty("screen_width", source.width)
                addProperty("screen_height", source.height)
                if (displayForWindows != null) {
                    addProperty("coordinate_space", "image_pixels")
                    addProperty("coordinate_hint", "Image points use image_width/image_height; input_method_bounds use original screen pixels. Pass screenshot coordinates and returned dimensions unchanged to secondary_click; for crops also pass crop_id and all crop bounds. OCR coordinates use screen pixels and omit screenshot dimensions.")
                    addKeyboardBounds(this, keyboard)
                }
                if (crop != null) {
                    addProperty("crop_id", crop.id)
                    addProperty("crop_left", crop.rect.left); addProperty("crop_top", crop.rect.top)
                    addProperty("crop_right", crop.rect.right); addProperty("crop_bottom", crop.rect.bottom)
                }
                if (sourceId != null) addProperty("observation_id", sourceId)
                addScreenshotTreeObservation(tree, secondary = captured.displayId != Display.DEFAULT_DISPLAY)
            }.toString())
        } finally {
            if (outputBitmap != null && outputBitmap !== captured.bitmap && outputBitmap !== croppedBitmap && !outputBitmap.isRecycled) {
                outputBitmap.recycle()
            }
            if (croppedBitmap != null && croppedBitmap !== captured.bitmap && !croppedBitmap.isRecycled) croppedBitmap.recycle()
            if (!captured.bitmap.isRecycled) captured.bitmap.recycle()
        }
    }

    private suspend fun executeGenerateBarcode(toolCall: ToolCall): ToolResult {
        val content = toolCall.arguments.get("content")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: content", isError = true)
        val formatName = toolCall.arguments.get("format")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: format", isError = true)
        val selectedFormat = if (formatName.isEmpty() && toolCall.arguments.get("legacy_barcode_format")?.asBoolean == true) "EAN_13" else formatName
        val format = GeneratedCodeSupport.parseFormat(selectedFormat)
            ?: return ToolResult(toolCall.id, "Unsupported barcode format: $formatName", isError = true)
        val square = format == com.google.zxing.BarcodeFormat.QR_CODE ||
            format == com.google.zxing.BarcodeFormat.DATA_MATRIX
        val width = toolCall.arguments.get("width")?.asInt ?: if (square) 512 else 1024
        val height = toolCall.arguments.get("height")?.asInt ?: 512
        GeneratedCodeSupport.validate(content, format, width, height)?.let {
            return ToolResult(toolCall.id, it, isError = true)
        }
        if (toolCall.arguments.get("legacy_publish_gallery")?.asBoolean == true &&
            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q &&
            listOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE).any {
                context.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
            }) {
            return ToolResult(toolCall.id, JsonObject().apply {
                addProperty("success", false); addProperty("message", "Gallery publishing requires storage permission")
                addProperty("retryable", false)
            }.toString(), isError = true).requiring(CapabilityPermission.LEGACY_STORAGE)
        }

        return withContext(Dispatchers.IO) {
            var generatedFile: File? = null
            runCatching {
                val matrix = MultiFormatWriter().encode(content, format, width, height)
                val pixels = IntArray(width * height)
                for (y in 0 until height) {
                    val row = y * width
                    for (x in 0 until width) pixels[row + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
                }
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val directory = File(context.filesDir, "generated_codes").apply { mkdirs() }
                val file = File(directory, "code-${UUID.randomUUID()}.png")
                generatedFile = file
                try {
                    bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
                    FileOutputStream(file).use { output ->
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNG encoding failed" }
                    }
                } finally {
                    bitmap.recycle()
                }
                val fileDigest = sha256(file)
                val galleryUri = if (toolCall.arguments.get("legacy_publish_gallery")?.asBoolean == true) {
                    val resolver = context.contentResolver
                    val values = android.content.ContentValues().apply {
                        val name = "solopi-${UUID.randomUUID()}.png"
                        put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "DCIM/solopi")
                            put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
                        } else {
                            @Suppress("DEPRECATION")
                            val directory = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DCIM), "solopi")
                            check(directory.isDirectory || directory.mkdirs()) { "gallery directory unavailable" }
                            @Suppress("DEPRECATION")
                            put(android.provider.MediaStore.Images.Media.DATA, File(directory, name).absolutePath)
                        }
                    }
                    var uri: android.net.Uri? = null
                    try {
                        uri = requireNotNull(resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)) { "gallery insert unavailable" }
                        requireNotNull(resolver.openOutputStream(uri, "w")).use { output -> file.inputStream().use { it.copyTo(output) } }
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                            check(resolver.update(uri, android.content.ContentValues().apply {
                                put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
                            }, null, null) == 1)
                        }
                        uri.toString()
                    } catch (e: Exception) {
                        uri?.let { runCatching { resolver.delete(it, null, null) } }
                        file.delete()
                        throw e
                    }
                } else null
                JsonObject().apply {
                    addProperty("success", true)
                    addProperty("message", "Generated $format PNG")
                    addProperty("format", format.name)
                    addProperty("media_type", "image/png")
                    addProperty("file_path", file.absolutePath)
                    addProperty("byte_size", file.length())
                    addProperty("sha256", fileDigest)
                    addProperty("content_sha256", sha256(content.toByteArray(Charsets.UTF_8)))
                    addProperty("width", width)
                    addProperty("height", height)
                    galleryUri?.let { addProperty("gallery_uri", it) }
                }
            }.fold(
                onSuccess = { ToolResult(toolCall.id, it.toString()) },
                onFailure = {
                    if (toolCall.arguments.get("legacy_publish_gallery")?.asBoolean == true) {
                        generatedFile?.delete()
                    }
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    if (toolCall.arguments.get("legacy_publish_gallery")?.asBoolean == true) {
                        android.util.Log.w("PhoneAutomationSkill", "Gallery publishing failed: ${it.javaClass.simpleName}")
                        ToolResult(toolCall.id, JsonObject().apply {
                            addProperty("success", false)
                            addProperty("message", "Barcode gallery publishing failed")
                            addProperty("retryable", false)
                        }.toString(), isError = true)
                    } else ToolResult(toolCall.id, "Barcode generation failed: ${it.message}", isError = true)
                }
            )
        }
    }

    // ========================================================================
    // Local image matching — audited replacement for SoloPi's image patch
    // ========================================================================

    private suspend fun executeFindImage(toolCall: ToolCall): ToolResult {
        val attempt = runCatching { performImageMatch(toolCall.arguments) }.getOrElse { error ->
            if (error is kotlinx.coroutines.CancellationException) throw error
            return imageMatchFailure(toolCall.id, error)
        }
        return ToolResult(toolCall.id, imageMatchJson(attempt, success = true).toString())
    }

    private suspend fun executeWaitForImage(toolCall: ToolCall): ToolResult {
        val legacyTimeout = toolCall.arguments.get("legacy_timeout_ms")?.asLong
        val timeout = legacyTimeout ?: toolCall.arguments.get("timeout_ms")?.asLong ?: 10_000L
        (if (legacyTimeout != null) PhoneActionSupport.validateLegacyElementWait(timeout, 500L) else PhoneActionSupport.validateElementWait(timeout, 500L))?.let {
            return ToolResult(toolCall.id, it, isError = true)
        }
        if (legacyTimeout == 0L) return ToolResult(toolCall.id, "Timed out after 0ms waiting for image template", isError = true)
        val started = android.os.SystemClock.elapsedRealtime()
        do {
            val attempt = try { performImageMatch(toolCall.arguments) }
            catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (error: Exception) { return imageMatchFailure(toolCall.id, error) }
            if (attempt.found) return ToolResult(toolCall.id, imageMatchJson(attempt, success = true).apply {
                addProperty("message", "Image template found")
            }.toString())
            val remaining = timeout - (android.os.SystemClock.elapsedRealtime() - started)
            if (remaining <= 0) break
            delay(minOf(500L, remaining))
        } while (true)
        return ToolResult(toolCall.id, "Timed out after ${timeout}ms waiting for image template", isError = true)
    }

    private suspend fun executeAssertImage(toolCall: ToolCall): ToolResult {
        val attempt = runCatching { performImageMatch(toolCall.arguments) }.getOrElse { error ->
            if (error is kotlinx.coroutines.CancellationException) throw error
            return imageMatchFailure(toolCall.id, error)
        }
        val success = attempt.found
        return ToolResult(
            toolCall.id,
            imageMatchJson(attempt, success).apply {
                addProperty(
                    "message",
                    if (success) "Image template found" else "Image template similarity is below threshold"
                )
            }.toString(),
            isError = !success
        )
    }

    private suspend fun executeImageClickAction(toolCall: ToolCall): ToolResult {
        if (coroutineContext[DisplayControlContext] != null) return ToolResult(toolCall.id,
            "Image click action is not available on a secondary display", isError = true)
        val fx = toolCall.arguments.get("fraction_x")?.asDouble ?: 0.5
        val fy = toolCall.arguments.get("fraction_y")?.asDouble ?: 0.5
        if (!fx.isFinite() || !fy.isFinite() || fx !in 0.0..1.0 || fy !in 0.0..1.0) {
            return ToolResult(toolCall.id, "Image click fractions must be between 0 and 1", isError = true)
        }
        val attempt = try { performImageMatch(toolCall.arguments) }
        catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (error: Exception) { return imageMatchFailure(toolCall.id, error) }
        if (!attempt.found) {
            if (toolCall.name == "phone_click_image_if_exists" && !attempt.ambiguous) return optionalClickResult(toolCall.id, false)
            return ToolResult(toolCall.id, imageMatchJson(attempt, success = false).apply {
                addProperty("message", if (attempt.ambiguous) "Image match is ambiguous; no click was performed" else "Image template not found; no click was performed")
            }.toString(), isError = true)
        }
        val metrics = getScreenMetrics(Display.DEFAULT_DISPLAY)
        if (metrics == null || metrics.widthPixels != attempt.screenshotWidth || metrics.heightPixels != attempt.screenshotHeight) {
            return ToolResult(toolCall.id, "Screen geometry changed after image matching", isError = true)
        }
        val x = (attempt.left + (attempt.right - attempt.left) * fx).toInt().coerceIn(attempt.left, attempt.right - 1)
        val y = (attempt.top + (attempt.bottom - attempt.top) * fy).toInt().coerceIn(attempt.top, attempt.bottom - 1)
        val args = JsonObject().apply {
            addProperty("x", x); addProperty("y", y)
            toolCall.arguments.get("duration_ms")?.let { add("duration_ms", it.deepCopy()) }
            toolCall.arguments.get("count")?.let { add("count", it.deepCopy()) }
        }
        return when (toolCall.name) {
            "phone_multi_click_image" -> executeMultiClick(ToolCall(toolCall.id, "phone_multi_click", args))
            "phone_click_image_at", "phone_click_image_if_exists" -> {
                val result = executeClick(ToolCall(toolCall.id, "phone_click", args))
                if (toolCall.name == "phone_click_image_if_exists" && isSuccess(result)) optionalClickResult(toolCall.id, true) else result
            }
            else -> executeLongClick(ToolCall(toolCall.id, "phone_long_click", args))
        }
    }

    private suspend fun executeClickImage(toolCall: ToolCall): ToolResult {
        val attempt = runCatching { performImageMatch(toolCall.arguments) }.getOrElse { error ->
            if (error is kotlinx.coroutines.CancellationException) throw error
            return imageMatchFailure(toolCall.id, error)
        }
        if (!attempt.found) {
            return ToolResult(
                toolCall.id,
                imageMatchJson(attempt, success = false).apply {
                    addProperty("message", if (attempt.ambiguous) "Image match is ambiguous; no click was performed" else "Image template similarity is below threshold; no click was performed")
                }.toString(),
                isError = true
            )
        }

        val clickResult = executeClick(
            ToolCall(
                id = toolCall.id,
                name = "phone_click",
                arguments = JsonObject().apply {
                    addProperty("x", attempt.centerX)
                    addProperty("y", attempt.centerY)
                }
            )
        )
        val clickJson = runCatching { JsonParser.parseString(clickResult.content).asJsonObject }.getOrNull()
        val clicked = !clickResult.isError && clickJson?.get("success")?.asBoolean == true
        return ToolResult(
            toolCall.id,
            imageMatchJson(attempt, success = clicked).apply {
                addProperty("clicked", clicked)
                addProperty("message", clickJson?.get("message")?.asString ?: "Image click failed")
                clickJson?.get("method")?.asString?.let { addProperty("click_method", it) }
            }.toString(),
            isError = !clicked
        )
    }

    private suspend fun performImageMatch(arguments: JsonObject): ImageMatchAttempt {
        val encodedTemplate = arguments.get("template_base64")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: error("template_base64 is required")
        val threshold = arguments.get("threshold")?.asDouble ?: DEFAULT_IMAGE_MATCH_THRESHOLD
        require(threshold in 0.5..1.0) { "threshold must be between 0.5 and 1.0" }

        val sourceScreenWidth = arguments.get("source_screen_width")?.asInt
        val sourceScreenHeight = arguments.get("source_screen_height")?.asInt
        require((sourceScreenWidth == null) == (sourceScreenHeight == null)) {
            "source_screen_width and source_screen_height must be provided together"
        }
        if (sourceScreenWidth != null && sourceScreenHeight != null) {
            require(sourceScreenWidth in 1..10_000 && sourceScreenHeight in 1..10_000) {
                "source screen dimensions must be between 1 and 10000"
            }
        }

        val templateBitmap = decodeBitmap(
            encodedTemplate,
            maxEncodedChars = MAX_IMAGE_TEMPLATE_BASE64_CHARS,
            maxDecodedBytes = MAX_IMAGE_TEMPLATE_BYTES,
            maxPixels = MAX_IMAGE_TEMPLATE_PIXELS,
            label = "template"
        )
        val captured = captureBitmapForImageMatch()
            ?: run {
                templateBitmap.recycle()
                throw ImageCaptureUnavailable()
            }
        val ownedBitmaps = mutableListOf<Bitmap>()
        fun own(bitmap: Bitmap): Bitmap {
            if (ownedBitmaps.none { it === bitmap }) ownedBitmaps += bitmap
            return bitmap
        }
        own(templateBitmap)
        own(captured.bitmap)

        try {
            val originalScreen = captured.bitmap
            require(originalScreen.width.toLong() * originalScreen.height <= MAX_IMAGE_SCREEN_PIXELS) {
                "Screenshot exceeds the image matching pixel limit"
            }
            val softwareScreen = if (originalScreen.config == Bitmap.Config.HARDWARE) {
                own(originalScreen.copy(Bitmap.Config.ARGB_8888, false))
            } else {
                originalScreen
            }
            val matchScale = minOf(
                1.0,
                MAX_IMAGE_MATCH_EDGE.toDouble() / maxOf(softwareScreen.width, softwareScreen.height)
            )
            val matchWidth = maxOf(1, (softwareScreen.width * matchScale).roundToInt())
            val matchHeight = maxOf(1, (softwareScreen.height * matchScale).roundToInt())
            val matchScreen = if (matchWidth == softwareScreen.width && matchHeight == softwareScreen.height) {
                softwareScreen
            } else {
                own(Bitmap.createScaledBitmap(softwareScreen, matchWidth, matchHeight, true))
            }

            val sourceWidth = sourceScreenWidth ?: softwareScreen.width
            val sourceHeight = sourceScreenHeight ?: softwareScreen.height
            val legacyCaptureScale = arguments.get("legacy_capture_scale")?.asBoolean == true
            val (mappedTemplateWidth, mappedTemplateHeight) = LocalImageMatcher.mappedTemplateSize(
                templateBitmap.width, templateBitmap.height, sourceWidth, sourceHeight,
                softwareScreen.width, softwareScreen.height, matchScale,
                legacyCaptureScale
            )
            require(mappedTemplateWidth in 1..matchWidth && mappedTemplateHeight in 1..matchHeight) {
                "Template has invalid size after resolution mapping"
            }
            val originalScaleTemplate = if (legacyCaptureScale) {
                val (width, height) = LocalImageMatcher.mappedTemplateSize(
                    templateBitmap.width, templateBitmap.height, sourceWidth, sourceHeight,
                    softwareScreen.width, softwareScreen.height, 1.0, true
                )
                if (width == templateBitmap.width && height == templateBitmap.height) templateBitmap
                else own(Bitmap.createScaledBitmap(templateBitmap, width, height, false))
            } else templateBitmap
            val matchTemplate = if (
                mappedTemplateWidth == originalScaleTemplate.width && mappedTemplateHeight == originalScaleTemplate.height &&
                originalScaleTemplate.config != Bitmap.Config.HARDWARE
            ) {
                originalScaleTemplate
            } else {
                own(Bitmap.createScaledBitmap(originalScaleTemplate, mappedTemplateWidth, mappedTemplateHeight, true))
            }

            val sourcePixels = IntArray(matchWidth * matchHeight)
            val templatePixels = IntArray(mappedTemplateWidth * mappedTemplateHeight)
            matchScreen.getPixels(sourcePixels, 0, matchWidth, 0, 0, matchWidth, matchHeight)
            matchTemplate.getPixels(
                templatePixels,
                0,
                mappedTemplateWidth,
                0,
                0,
                mappedTemplateWidth,
                mappedTemplateHeight
            )
            val sourceImage = LocalImageMatcher.PixelImage(matchWidth, matchHeight, sourcePixels)
            val templateImage = LocalImageMatcher.PixelImage(
                mappedTemplateWidth,
                mappedTemplateHeight,
                templatePixels
            )
            val explicitSearchRegion = parseImageSearchRegion(
                arguments,
                softwareScreen.width,
                softwareScreen.height,
                matchScale
            )
            val originSearchRegion = if (explicitSearchRegion == null) {
                parseImageTemplateOrigin(
                    arguments = arguments,
                    screenWidth = softwareScreen.width,
                    screenHeight = softwareScreen.height,
                    matchWidth = matchWidth,
                    matchHeight = matchHeight,
                    matchScale = matchScale,
                    templateWidth = mappedTemplateWidth,
                    templateHeight = mappedTemplateHeight
                )
            } else {
                null
            }
            val fullScreenRegion = LocalImageMatcher.Region(0, 0, matchWidth, matchHeight)
            var fallbackAmbiguous = false
            val match = withContext(Dispatchers.Default) {
                val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                val checkpoint = { job?.let { if (!it.isActive) throw kotlinx.coroutines.CancellationException("Image matching cancelled") }; Unit }
                fun search(image: LocalImageMatcher.PixelImage, origin: LocalImageMatcher.Region?): LocalImageMatcher.Match = when {
                    explicitSearchRegion != null ->
                        LocalImageMatcher.find(sourceImage, image, explicitSearchRegion, checkpoint)
                    origin != null -> {
                        val hinted = LocalImageMatcher.find(sourceImage, image, origin, checkpoint)
                        if (hinted.similarity >= threshold) {
                            hinted
                        } else {
                            val fullScreen = LocalImageMatcher.find(sourceImage, image, fullScreenRegion, checkpoint)
                            val best = if (fullScreen.similarity > hinted.similarity) fullScreen else hinted
                            best.copy(
                                evaluatedCandidates = hinted.evaluatedCandidates + fullScreen.evaluatedCandidates
                            )
                        }
                    }
                    else -> LocalImageMatcher.find(sourceImage, image, fullScreenRegion, checkpoint)
                }
                val original = search(templateImage, originSearchRegion)
                var evaluated = original.evaluatedCandidates
                if (original.similarity >= threshold || arguments.get("legacy_capture_scale")?.asBoolean != true ||
                    sourceScreenWidth == null || sourceScreenHeight == null ||
                    (sourceScreenWidth == softwareScreen.width && sourceScreenHeight == softwareScreen.height)) return@withContext original
                var accepted: LocalImageMatcher.Match? = null
                for (scale in listOf(1.05, 0.95)) {
                    checkpoint()
                    val width = maxOf(1, (mappedTemplateWidth * scale).roundToInt())
                    val height = maxOf(1, (mappedTemplateHeight * scale).roundToInt())
                    val searchRegion = explicitSearchRegion ?: fullScreenRegion
                    if (width > searchRegion.width || height > searchRegion.height ||
                        (width == mappedTemplateWidth && height == mappedTemplateHeight)) continue
                    val scaled = own(Bitmap.createScaledBitmap(templateBitmap, width, height, true))
                    val pixels = IntArray(width * height)
                    scaled.getPixels(pixels, 0, width, 0, 0, width, height)
                    val image = LocalImageMatcher.PixelImage(width, height, pixels)
                    val origin = if (explicitSearchRegion == null) parseImageTemplateOrigin(
                        arguments, softwareScreen.width, softwareScreen.height, matchWidth, matchHeight, matchScale, width, height
                    ) else null
                    val candidate = search(image, origin)
                    evaluated += candidate.evaluatedCandidates
                    if (candidate.similarity < threshold) continue
                    val foreground = LocalImageMatcher.foregroundOverlap(sourceImage, image, candidate.region.left, candidate.region.top, checkpoint)
                    if (foreground == null || foreground < 0.90) continue
                    val alternative = LocalImageMatcher.hasForegroundAlternative(sourceImage, image, searchRegion, candidate, threshold,
                        LocalImageMatcher.alternativeForegroundThreshold(foreground), checkpoint)
                    evaluated += alternative.evaluatedCandidates
                    if (alternative.found) {
                        fallbackAmbiguous = true
                        return@withContext original.copy(evaluatedCandidates = evaluated)
                    }
                    val previous = accepted
                    if (previous != null && (kotlin.math.abs((previous.region.left + previous.region.right) - (candidate.region.left + candidate.region.right)) > 16 ||
                            kotlin.math.abs((previous.region.top + previous.region.bottom) - (candidate.region.top + candidate.region.bottom)) > 16)) {
                        fallbackAmbiguous = true
                        return@withContext original.copy(evaluatedCandidates = evaluated)
                    }
                    if (previous == null || candidate.similarity > previous.similarity) accepted = candidate
                }
                (accepted ?: original).copy(evaluatedCandidates = evaluated)
            }
            val inverseScale = 1.0 / matchScale
            val left = (match.region.left * inverseScale).roundToInt().coerceIn(0, softwareScreen.width - 1)
            val top = (match.region.top * inverseScale).roundToInt().coerceIn(0, softwareScreen.height - 1)
            val right = (match.region.right * inverseScale).roundToInt().coerceIn(left + 1, softwareScreen.width)
            val bottom = (match.region.bottom * inverseScale).roundToInt().coerceIn(top + 1, softwareScreen.height)
            return ImageMatchAttempt(
                found = match.similarity >= threshold,
                threshold = threshold,
                similarity = match.similarity,
                left = left,
                top = top,
                right = right,
                bottom = bottom,
                screenshotWidth = softwareScreen.width,
                screenshotHeight = softwareScreen.height,
                originalTemplateWidth = templateBitmap.width,
                originalTemplateHeight = templateBitmap.height,
                matchedTemplateWidth = right - left,
                matchedTemplateHeight = bottom - top,
                screenshotMethod = captured.method,
                evaluatedCandidates = match.evaluatedCandidates,
                ambiguous = fallbackAmbiguous
            )
        } finally {
            ownedBitmaps.asReversed().forEach { bitmap ->
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    private suspend fun captureBitmapForImageMatch(): CapturedBitmap? {
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        if (AccessibilityCoreService.isRunning()) {
            repeat(IMAGE_SCREENSHOT_ATTEMPTS) { attempt ->
                val bitmap = try {
                    screenCaptureService.captureScreenshot(displayId)
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                if (bitmap != null) return CapturedBitmap(bitmap, "accessibility", displayId)
                if (attempt < IMAGE_SCREENSHOT_ATTEMPTS - 1) delay(IMAGE_SCREENSHOT_RETRY_DELAY_MS)
            }
        }
        if (displayId != Display.DEFAULT_DISPLAY) return null
        if (adbFallbackExecutor?.isAvailable == true) {
            val bytes = adbFallbackExecutor.takeScreenshot()
            val bitmap = bytes?.let { decodeBitmapBytes(it, MAX_IMAGE_SCREEN_PIXELS, "ADB screenshot") }
            if (bitmap != null) return CapturedBitmap(bitmap, "adb_screencap", displayId)
        }
        val shellResult = runCatching { JsonParser.parseString(ShellExecutor.takeScreenshot()).asJsonObject }.getOrNull()
        if (shellResult?.get("success")?.asBoolean == true) {
            val value = shellResult.get("message")?.asString.orEmpty()
            val bitmap = runCatching {
                decodeBitmap(
                    value,
                    maxEncodedChars = 24_000_000,
                    maxDecodedBytes = 18_000_000,
                    maxPixels = MAX_IMAGE_SCREEN_PIXELS,
                    label = "shell screenshot"
                )
            }.getOrNull()
            if (bitmap != null) return CapturedBitmap(bitmap, "shell", displayId)
        }
        return null
    }

    private fun decodeBitmap(
        value: String,
        maxEncodedChars: Int,
        maxDecodedBytes: Int,
        maxPixels: Long,
        label: String
    ): Bitmap {
        val encoded = value.substringAfter(',', value).filterNot(Char::isWhitespace)
        require(encoded.length <= maxEncodedChars) { "$label Base64 exceeds $maxEncodedChars characters" }
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }
            .getOrElse { error("$label Base64 is invalid") }
        require(bytes.size <= maxDecodedBytes) { "$label exceeds $maxDecodedBytes decoded bytes" }
        return decodeBitmapBytes(bytes, maxPixels, label)
            ?: error("$label is not a supported PNG or JPEG image")
    }

    private fun decodeBitmapBytes(bytes: ByteArray, maxPixels: Long, label: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "$label dimensions are invalid" }
        require(bounds.outWidth.toLong() * bounds.outHeight <= maxPixels) {
            "$label exceeds the decoded pixel limit"
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private fun parseImageSearchRegion(
        arguments: JsonObject,
        screenWidth: Int,
        screenHeight: Int,
        matchScale: Double
    ): LocalImageMatcher.Region? {
        val value = arguments.get("search_region") ?: return null
        require(value.isJsonObject) { "search_region must be an object" }
        val region = value.asJsonObject
        val left = region.get("left")?.asInt ?: error("search_region.left is required")
        val top = region.get("top")?.asInt ?: error("search_region.top is required")
        val right = region.get("right")?.asInt ?: error("search_region.right is required")
        val bottom = region.get("bottom")?.asInt ?: error("search_region.bottom is required")
        require(left >= 0 && top >= 0 && right > left && bottom > top) { "search_region is invalid" }
        require(right <= screenWidth && bottom <= screenHeight) { "search_region exceeds the current screen" }
        val scaledLeft = (left * matchScale).roundToInt()
        val scaledTop = (top * matchScale).roundToInt()
        val scaledRight = (right * matchScale).roundToInt().coerceAtLeast(scaledLeft + 1)
        val scaledBottom = (bottom * matchScale).roundToInt().coerceAtLeast(scaledTop + 1)
        return LocalImageMatcher.Region(scaledLeft, scaledTop, scaledRight, scaledBottom)
    }

    private fun parseImageTemplateOrigin(
        arguments: JsonObject,
        screenWidth: Int,
        screenHeight: Int,
        matchWidth: Int,
        matchHeight: Int,
        matchScale: Double,
        templateWidth: Int,
        templateHeight: Int
    ): LocalImageMatcher.Region? {
        val value = arguments.get("template_origin") ?: return null
        require(value.isJsonObject) { "template_origin must be an object" }
        val origin = value.asJsonObject
        val left = origin.get("left")?.asInt ?: error("template_origin.left is required")
        val top = origin.get("top")?.asInt ?: error("template_origin.top is required")
        val right = origin.get("right")?.asInt ?: error("template_origin.right is required")
        val bottom = origin.get("bottom")?.asInt ?: error("template_origin.bottom is required")
        val sourceWidth = arguments.get("source_screen_width")?.asInt ?: screenWidth
        val sourceHeight = arguments.get("source_screen_height")?.asInt ?: screenHeight
        require(left >= 0 && top >= 0 && right > left && bottom > top) { "template_origin is invalid" }
        require(right <= sourceWidth && bottom <= sourceHeight) {
            "template_origin exceeds the source screen"
        }

        val mappedLeft = (left.toDouble() * screenWidth / sourceWidth * matchScale).roundToInt()
        val mappedTop = (top.toDouble() * screenHeight / sourceHeight * matchScale).roundToInt()
        val mappedRight = (right.toDouble() * screenWidth / sourceWidth * matchScale).roundToInt()
        val mappedBottom = (bottom.toDouble() * screenHeight / sourceHeight * matchScale).roundToInt()
        val horizontalPadding = maxOf(4, templateWidth / 2)
        val verticalPadding = maxOf(4, templateHeight / 2)
        val searchLeft = (mappedLeft - horizontalPadding).coerceIn(0, matchWidth - templateWidth)
        val searchTop = (mappedTop - verticalPadding).coerceIn(0, matchHeight - templateHeight)
        val searchRight = (mappedRight + horizontalPadding)
            .coerceIn(searchLeft + templateWidth, matchWidth)
        val searchBottom = (mappedBottom + verticalPadding)
            .coerceIn(searchTop + templateHeight, matchHeight)
        return LocalImageMatcher.Region(searchLeft, searchTop, searchRight, searchBottom)
    }

    private fun imageMatchJson(attempt: ImageMatchAttempt, success: Boolean) = JsonObject().apply {
        addProperty("success", success)
        addProperty("found", attempt.found)
        addProperty("ambiguous", attempt.ambiguous)
        addProperty("similarity", attempt.similarity)
        addProperty("threshold", attempt.threshold)
        addProperty("evaluated_candidates", attempt.evaluatedCandidates)
        add("rect", JsonObject().apply {
            addProperty("left", attempt.left)
            addProperty("top", attempt.top)
            addProperty("right", attempt.right)
            addProperty("bottom", attempt.bottom)
        })
        add("center", JsonObject().apply {
            addProperty("x", attempt.centerX)
            addProperty("y", attempt.centerY)
        })
        add("screenshot", JsonObject().apply {
            addProperty("width", attempt.screenshotWidth)
            addProperty("height", attempt.screenshotHeight)
            addProperty("method", attempt.screenshotMethod)
        })
        add("template", JsonObject().apply {
            addProperty("original_width", attempt.originalTemplateWidth)
            addProperty("original_height", attempt.originalTemplateHeight)
            addProperty("matched_width", attempt.matchedTemplateWidth)
            addProperty("matched_height", attempt.matchedTemplateHeight)
        })
    }

    private fun imageMatchFailure(id: String, error: Throwable): ToolResult {
        val result = ToolResult(id, JsonObject().apply {
            addProperty("success", false)
            addProperty("found", false)
            addProperty("message", error.message ?: "Image matching failed")
        }.toString(), isError = true)
        return if (error is ImageCaptureUnavailable) result.requiringUiPermissionAfterFallback(screenshot = true) else result
    }

    private class ImageCaptureUnavailable :
        IllegalStateException("Screenshot unavailable; enable Android 11+ accessibility screenshot or connect ADB")

    private data class CapturedBitmap(val bitmap: Bitmap, val method: String, val displayId: Int)

    private data class ImageMatchAttempt(
        val found: Boolean,
        val threshold: Double,
        val similarity: Double,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val screenshotWidth: Int,
        val screenshotHeight: Int,
        val originalTemplateWidth: Int,
        val originalTemplateHeight: Int,
        val matchedTemplateWidth: Int,
        val matchedTemplateHeight: Int,
        val screenshotMethod: String,
        val evaluatedCandidates: Int,
        val ambiguous: Boolean = false
    ) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
    }

    // ========================================================================
    // Open App — PackageManager-first, shell-fallback
    // ========================================================================

    private suspend fun executeOpenApp(toolCall: ToolCall): ToolResult {
        val packageName = toolCall.arguments.get("package_name")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: package_name", isError = true)
        if (!PhoneActionSupport.isValidPackageName(packageName)) {
            return ToolResult(toolCall.id, "Invalid package_name", isError = true)
        }
        val recorded = toolCall.arguments.get("recorded_foreground_transition")
        if (recorded != null && (!recorded.isJsonPrimitive || !recorded.asJsonPrimitive.isBoolean))
            return ToolResult(toolCall.id, "Invalid recorded transition flag", isError = true)
        val lacksLauncher = if (recorded?.asBoolean == true) false else runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName) == null &&
                context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER); setPackage(packageName)
                }, 0).isEmpty()
        }.getOrDefault(false)
        if ((recorded?.asBoolean == true || lacksLauncher) && coroutineContext[DisplayControlContext] == null && AccessibilityCoreService.isRunning()) {
            val started = android.os.SystemClock.elapsedRealtime()
            do {
                val alreadyOpen = withContext(Dispatchers.Main) {
                    val service = AccessibilityCoreService.instance ?: return@withContext false
                    runCatching {
                        val root = service.rootInActiveWindow ?: return@runCatching false
                        try {
                            val windows = service.windows
                            try {
                                root.packageName?.toString() == packageName && windows.any {
                                    it.id == root.windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused)
                                }
                            } finally { windows.forEach { @Suppress("DEPRECATION") it.recycle() } }
                        } finally { @Suppress("DEPRECATION") root.recycle() }
                    }.getOrDefault(false)
                }
                if (alreadyOpen) return actionResult(toolCall.id, true, "App is already in the foreground", "accessibility")
                delay(100L)
            } while (android.os.SystemClock.elapsedRealtime() - started < 2_000L)
        }

        Log.i(TAG, "executeOpenApp: packageName=$packageName")

        // 1. PackageManager: getLaunchIntentForPackage (works with QUERY_ALL_PACKAGES permission)
        try {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            Log.d(TAG, "getLaunchIntentForPackage($packageName) = ${launchIntent?.component}")
            if (launchIntent != null) {
                launchIntent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                if (packageName == context.packageName) {
                    launchIntent.putExtra(MainActivity.EXTRA_NAV_TAB, "chat")
                }
                startActivityOnTargetDisplay(launchIntent)
                val result = JsonObject()
                result.addProperty("success", true)
                result.addProperty("message", "Opened app: $packageName")
                result.addProperty("method", "package_manager")
                return ToolResult(toolCall.id, result.toString())
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException || secondaryDisplayId() != null) throw e
            Log.w(TAG, "getLaunchIntentForPackage failed for $packageName", e)
        }

        // 2. Fallback: query launch activities manually
        try {
            val resolveIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setPackage(packageName)
            }
            val activities = context.packageManager.queryIntentActivities(resolveIntent, 0)
            Log.d(TAG, "queryIntentActivities for $packageName found ${activities.size} activities")
            if (activities.isNotEmpty()) {
                val best = activities[0].activityInfo
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setClassName(best.packageName, best.name)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    if (packageName == context.packageName) {
                        putExtra(MainActivity.EXTRA_NAV_TAB, "chat")
                    }
                }
                startActivityOnTargetDisplay(intent)
                val result = JsonObject()
                result.addProperty("success", true)
                result.addProperty("message", "Opened app: $packageName via ${best.packageName}/${best.name}")
                result.addProperty("method", "package_manager_query")
                return ToolResult(toolCall.id, result.toString())
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException || secondaryDisplayId() != null) throw e
            Log.w(TAG, "queryIntentActivities launch failed for $packageName", e)
        }

        if (secondaryDisplayId() != null) return actionResult(toolCall.id, false, "Unable to open app on secondary display", "unavailable")
        // 3. Check if package exists at all (for better error message)
        try {
            val appInfo = context.packageManager.getApplicationInfo(packageName, 0)
            Log.d(TAG, "Package $packageName exists but no launch intent found, app name: ${appInfo.loadLabel(context.packageManager)}")
        } catch (e: Exception) {
            Log.w(TAG, "Package $packageName not found via PackageManager", e)
            val result = JsonObject()
            result.addProperty("success", false)
            result.addProperty("message", "Package not found: $packageName. Use phone_list_apps to find the correct package name.")
            result.addProperty("method", "package_manager")
            return ToolResult(toolCall.id, result.toString())
        }

        // 4. ADB fallback: open via ADB shell
        Log.i(TAG, "PackageManager launch failed for $packageName, trying ADB/shell fallback")
        if (adbFallbackExecutor?.isAvailable == true) {
            val adbResult = adbFallbackExecutor!!.openApp(packageName)
            return ToolResult(toolCall.id, adbResult)
        }

        // 5. Shell last resort
        val shellResult = ShellExecutor.openApp(packageName)
        return ToolResult(toolCall.id, shellResult)
    }

    private suspend fun executeForceStopApp(toolCall: ToolCall): ToolResult {
        val packageName = validatedTargetPackage(toolCall) ?: return invalidTargetPackageResult(toolCall)
        val (success, output, method) = executeShellWithFallback("am force-stop $packageName")
        return actionResult(
            toolCall.id,
            success,
            output.ifBlank { if (success) "Force-stopped $packageName" else "Failed to force-stop $packageName" },
            method
        )
    }

    private suspend fun executeReloadApp(toolCall: ToolCall): ToolResult {
        val packageName = validatedTargetPackage(toolCall) ?: return invalidTargetPackageResult(toolCall)
        val stopped = executeForceStopApp(toolCall)
        if (!isSuccess(stopped)) return stopped
        delay(250L)
        val opened = executeOpenApp(toolCall)
        if (!isSuccess(opened)) return opened
        return actionResult(toolCall.id, true, "Reloaded $packageName", "force_stop_and_open")
    }

    private suspend fun executeClearAppData(toolCall: ToolCall): ToolResult {
        val packageName = validatedTargetPackage(toolCall) ?: return invalidTargetPackageResult(toolCall)
        val (success, output, method) = executeShellWithFallback("pm clear $packageName")
        return actionResult(
            toolCall.id,
            success,
            output.ifBlank { if (success) "Cleared app data for $packageName" else "Failed to clear app data for $packageName" },
            method
        )
    }

    // ========================================================================
    // Open URI Scheme — navigate to app sub-pages
    // ========================================================================

    private suspend fun executeOpenScheme(toolCall: ToolCall): ToolResult {
        val uri = toolCall.arguments.get("uri")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: uri", isError = true)

        if ('\u0000' in uri) return ToolResult(toolCall.id, "Invalid URI", isError = true)
        val recordingGuard = coroutineContext[com.alipay.pi.testing.RecordingManualTargetContext]
        suspend fun startIfCurrent(intent: Intent): Boolean {
            if (recordingGuard == null) { startActivityOnTargetDisplay(intent); return true }
            return withContext(Dispatchers.Main.immediate) {
                if (!recordingGuard.validate()) false else { startActivityOnTargetDisplay(intent); true }
            }
        }

        // 1. Try Intent.ACTION_VIEW with the URI
        try {
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // For alipays:// schemes, ensure it opens within Alipay if available
                if (uri.startsWith("alipays://") || uri.startsWith("alipay://") || uri.startsWith("alipayqr://")) {
                    setPackage("com.eg.android.AlipayGphone")
                } else if (uri.startsWith("weixin://")) {
                    setPackage("com.tencent.mm")
                } else if (uri.startsWith("taobao://") || uri.startsWith("tmall://")) {
                    setPackage("com.taobao.taobao")
                }
            }
            if (!startIfCurrent(intent)) return actionResult(toolCall.id, false, "Recording target changed", "intent_action_view", retryable = false)
            val result = JsonObject()
            result.addProperty("success", true)
            result.addProperty("message", "Opened scheme: $uri")
            result.addProperty("method", "intent_action_view")
            return ToolResult(toolCall.id, result.toString())
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException || secondaryDisplayId() != null) throw e
            Log.w(TAG, "Intent.ACTION_VIEW failed")
        }

        // 2. Fallback: try without package constraint (in case the target app is different)
        try {
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (!startIfCurrent(intent)) return actionResult(toolCall.id, false, "Recording target changed", "intent_action_view", retryable = false)
            val result = JsonObject()
            result.addProperty("success", true)
            result.addProperty("message", "Opened scheme (no package): $uri")
            result.addProperty("method", "intent_action_view_no_package")
            return ToolResult(toolCall.id, result.toString())
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException || secondaryDisplayId() != null) throw e
            Log.w(TAG, "Intent.ACTION_VIEW without package failed")
        }

        if (recordingGuard != null) return actionResult(toolCall.id, false, "Unable to open scheme during recording", "unavailable", retryable = false)
        if (secondaryDisplayId() != null) return actionResult(toolCall.id, false, "Unable to open scheme on secondary display", "unavailable")
        // 3. ADB fallback: am start -a android.intent.action.VIEW -d <uri>
        if (adbFallbackExecutor?.isAvailable == true) {
            val (success, output, method) = executeShellWithFallback("am start -a android.intent.action.VIEW -d ${com.alipay.pi.service.accessibility.ShellArgument.quote(uri)}", redactCommand = true)
            return if (success) {
                val result = JsonObject()
                result.addProperty("success", true)
                result.addProperty("message", "Opened scheme via $method: $uri")
                result.addProperty("method", "${method}_am_start")
                ToolResult(toolCall.id, result.toString())
            } else {
                val result = JsonObject()
                result.addProperty("success", false)
                result.addProperty("message", "Failed to open scheme: $uri. Error: $output")
                result.addProperty("method", "intent_action_view")
                ToolResult(toolCall.id, result.toString())
            }
        }

        // 4. Shell last resort
        val shellResult = ShellExecutor.execute("am start -a android.intent.action.VIEW -d ${com.alipay.pi.service.accessibility.ShellArgument.quote(uri)}", redactCommand = true)
        return if (shellResult.success) {
            val result = JsonObject()
            result.addProperty("success", true)
            result.addProperty("message", "Opened scheme via shell: $uri")
            result.addProperty("method", "shell_am_start")
            ToolResult(toolCall.id, result.toString())
        } else {
            val result = JsonObject()
            result.addProperty("success", false)
            result.addProperty("message", "Failed to open scheme: $uri. Error: ${shellResult.error}")
            result.addProperty("method", "intent_action_view")
            ToolResult(toolCall.id, result.toString())
        }
    }

    // ========================================================================
    // List Apps (PackageManager only, no shell needed)
    // ========================================================================

    private suspend fun executeListApps(toolCall: ToolCall): ToolResult {
        val filter = toolCall.arguments.get("filter")?.asString?.trim()?.lowercase()
        val displaySystemApps = settingsRepository?.settingsFlow?.first()?.displaySystemApp ?: false

        return try {
            val pm = context.packageManager
            val launchIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = pm.queryIntentActivities(launchIntent, 0)

            val appList = apps.mapNotNull { resolveInfo ->
                val packageName = resolveInfo.activityInfo.packageName
                val label = try {
                    resolveInfo.loadLabel(pm).toString()
                } catch (e: Exception) {
                    packageName
                }
                Pair(packageName, label)
            }.filter { (packageName, label) ->
                val appInfo = runCatching { pm.getApplicationInfo(packageName, 0) }.getOrNull()
                val isSystem = appInfo?.flags?.and(ApplicationInfo.FLAG_SYSTEM) != 0
                val systemAllowed = displaySystemApps || !isSystem
                val matchesFilter = filter.isNullOrBlank() ||
                    packageName.lowercase().contains(filter) || label.lowercase().contains(filter)
                systemAllowed && matchesFilter
            }.sortedBy { it.second.lowercase() }

            if (appList.isEmpty()) {
                val result = JsonObject()
                result.addProperty("success", true)
                result.addProperty("message", if (filter.isNullOrBlank()) "No apps found" else "No apps matching filter '$filter'")
                return ToolResult(toolCall.id, result.toString())
            }

            val sb = StringBuilder()
            sb.append("Found ${appList.size} app(s)")
            if (!filter.isNullOrBlank()) sb.append(" matching '$filter'")
            sb.append(":\n")
            for ((packageName, label) in appList) {
                sb.append("- $label ($packageName)\n")
            }
            val result = JsonObject()
            result.addProperty("success", true)
            result.addProperty("message", sb.toString().trimEnd())
            ToolResult(toolCall.id, result.toString())
        } catch (e: Exception) {
            val result = JsonObject()
            result.addProperty("success", false)
            result.addProperty("message", "List apps failed: ${e.message}")
            ToolResult(toolCall.id, result.toString())
        }
    }

    // ========================================================================
    // Shell Command (direct)
    // ========================================================================

    private suspend fun executeShell(toolCall: ToolCall): ToolResult {
        val command = toolCall.arguments.get("command")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: command", isError = true)

        val (success, output, method) = executeShellWithFallback(command)
        val json = JsonObject()
        json.addProperty("success", success)
        json.addProperty("message", output)
        json.addProperty("method", method)
        return ToolResult(toolCall.id, json.toString())
    }

    // ========================================================================
    // Wait
    // ========================================================================

    private suspend fun executeWait(toolCall: ToolCall): ToolResult {
        val legacy = toolCall.arguments.get("legacy_millis")
        if (legacy != null) {
            val millis = runCatching { legacy.asString.toLongOrNull() }.getOrNull()
                ?: return ToolResult(toolCall.id, "legacy wait requires integer milliseconds", isError = true)
            val duration = millis.coerceAtLeast(500L)
            delay(duration)
            return ToolResult(toolCall.id, JsonObject().apply {
                addProperty("success", true)
                addProperty("message", "Waited ${duration}ms")
            }.toString())
        }
        val seconds = toolCall.arguments.get("seconds")?.asDouble ?: 1.0
        if (!seconds.isFinite() || seconds < 0.0 || seconds > Long.MAX_VALUE / 1000.0) {
            return ToolResult(toolCall.id, "seconds must be non-negative and fit in milliseconds", isError = true)
        }
        val millis = runCatching {
            waitSecondsToMillis(toolCall.arguments.get("seconds")?.asString ?: "1.0")
        }.getOrElse { return ToolResult(toolCall.id, "seconds must be non-negative and fit in milliseconds", isError = true) }
        delay(millis)
        val result = JsonObject()
        result.addProperty("success", true)
        result.addProperty("message", "Waited ${seconds}s")
        return ToolResult(toolCall.id, result.toString())
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private data class ElementLocator(
        val text: String? = null,
        val resourceId: String? = null,
        val desc: String? = null,
        val className: String? = null,
        val assistants: List<com.alipay.pi.service.accessibility.UiLocator.AssistantNode> = emptyList(),
        val extraFields: Map<String, String> = emptyMap(),
        val reference: LegacyReference? = null,
        val legacyNode: Boolean = false,
        val accessibilityNode: Boolean = true
    ) { val isLegacy: Boolean get() = legacyNode || className != null || assistants.isNotEmpty() || extraFields.isNotEmpty() || reference != null }

    private suspend fun fallbackUiTree(locator: ElementLocator?): String {
        val compressed = locator?.extraFields?.containsKey("xpath") == true
        return if (adbFallbackExecutor?.isAvailable == true) adbFallbackExecutor.getUiTree(compressed)
        else ShellExecutor.getUiTree(compressed)
    }

    private data class LegacyReference(val bounds: com.alipay.pi.service.accessibility.UiLocator.Rect, val size: Pair<Int, Int>)

    private fun legacyNodeQuery(xpath: String?, locator: ElementLocator?, displayId: Int = Display.DEFAULT_DISPLAY): com.alipay.pi.service.accessibility.UiLocator.NodeQuery? =
        locator?.let { com.alipay.pi.service.accessibility.UiLocator.NodeQuery(
            text = it.text, description = it.desc, resourceId = it.resourceId, className = it.className, xpath = xpath,
            assistantNodes = it.assistants, refBounds = it.reference?.bounds, refScreenSize = it.reference?.size,
            currentScreenSize = getScreenMetrics(displayId)?.let { metrics -> metrics.widthPixels to metrics.heightPixels },
            accessibilityNode = it.accessibilityNode, extraFields = it.extraFields
        ) }

    private fun legacyMatches(root: com.alipay.pi.service.accessibility.UiLocator.UiNode, xpath: String?, locator: ElementLocator?): List<com.alipay.pi.service.accessibility.UiLocator.UiNode> {
        val query = legacyNodeQuery(xpath, locator)
        return if (query == null) xpath?.let { com.alipay.pi.service.accessibility.UiLocator.findNodeByXpath(it, root) }.orEmpty()
        else com.alipay.pi.service.accessibility.UiLocator.bestLegacyMatches(root, query)
    }

    private fun validLegacyAssistants(toolCall: ToolCall): Boolean {
        val extra = toolCall.arguments.get("legacy_extra_fields")
        if (extra != null && (!extra.isJsonObject || extra.asJsonObject.size() !in 1..6 || extra.asJsonObject.entrySet().any { (key, value) ->
                key !in setOf("className", "text", "description", "resourceId", "packageName", "xpath") ||
                    !value.isJsonPrimitive || !value.asJsonPrimitive.isString || value.asString.isEmpty() || value.asString.length > 4096
            })) return false
        val nodeType = toolCall.arguments.get("legacy_accessibility_node")
        if (nodeType != null && (!nodeType.isJsonPrimitive || !nodeType.asJsonPrimitive.isBoolean)) return false
        if (toolCall.arguments.has("legacy_reference") && parseLegacyReference(toolCall.arguments.get("legacy_reference")) == null) return false
        val value = toolCall.arguments.get("legacy_assistant_nodes") ?: return true
        if (!value.isJsonArray || value.asJsonArray.size() > 100) return false
        return value.asJsonArray.all { element ->
            if (!element.isJsonObject) return@all false
            val item = element.asJsonObject
            val name = item.get("className")
            val height = runCatching { item.get("parentHeight")?.asBigDecimal?.intValueExact() }.getOrNull()
            name?.isJsonPrimitive == true && name.asJsonPrimitive.isString && name.asString.isNotBlank() &&
                height != null && height in 0..100 && listOf("resourceId", "text", "description").all { key ->
                    val field = item.get(key)
                    field == null || field.isJsonNull || (field.isJsonPrimitive && field.asJsonPrimitive.isString)
                }
        }
    }

    private fun parseLegacyReference(value: com.google.gson.JsonElement?): LegacyReference? {
        if (value?.isJsonObject != true) return null
        val obj = value.asJsonObject
        val parts = listOf("left", "top", "right", "bottom", "screenWidth", "screenHeight").map { key ->
            runCatching { obj.get(key)?.asBigDecimal?.intValueExact() }.getOrNull() ?: return null
        }
        val (left, top, right, bottom) = parts
        val width = parts[4]
        val height = parts[5]
        if (listOf(left, top, right, bottom).any { it !in -1_000_000..1_000_000 } ||
            right <= left || bottom <= top || width !in 1..100_000 || height !in 1..100_000) return null
        return LegacyReference(com.alipay.pi.service.accessibility.UiLocator.Rect(left, top, right, bottom), width to height)
    }

    private fun locatorFrom(toolCall: ToolCall): ElementLocator? {
        val supportsLegacy = toolCall.name in setOf("phone_click_element_at", "phone_click_element_if_exists_at",
            "phone_long_click_element", "phone_multi_click_element", "phone_reveal_and_wait_for_element",
            "phone_scroll", "phone_get_element", "phone_focus_element", "phone_legacy_input_node")
        val legacyNode = supportsLegacy && toolCall.arguments.get("legacy_node")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true
        fun locatorField(name: String): String? {
            val raw = toolCall.arguments.get(name)?.asString ?: return null
            return if (legacyNode) raw else raw.trim().takeIf { it.isNotEmpty() }
        }
        val assistants = (if (supportsLegacy) toolCall.arguments.get("legacy_assistant_nodes") else null)?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { element ->
            val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val height = runCatching { item.get("parentHeight")?.asBigDecimal?.intValueExact() }.getOrNull() ?: return@mapNotNull null
            val klass = item.get("className")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (height !in 0..100) return@mapNotNull null
            fun field(name: String) = item.get(name)?.takeIf { it.isJsonPrimitive }?.asString
            com.alipay.pi.service.accessibility.UiLocator.AssistantNode(klass, field("resourceId"), field("text"), field("description"), height)
        }.orEmpty()
        val locator = ElementLocator(
            text = locatorField("text"),
            resourceId = locatorField("resource_id"),
            desc = locatorField("desc"),
            className = if (supportsLegacy)
                toolCall.arguments.get("legacy_class_name")?.asString?.trim()?.takeIf { it.isNotEmpty() } else null,
            assistants = assistants,
            extraFields = (if (supportsLegacy) toolCall.arguments.get("legacy_extra_fields") else null)
                ?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.mapNotNull { entry ->
                    entry.value.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.let { entry.key to it.asString }
                }?.toMap().orEmpty(),
            reference = if (supportsLegacy) parseLegacyReference(toolCall.arguments.get("legacy_reference")) else null,
            legacyNode = legacyNode,
            accessibilityNode = if (supportsLegacy) toolCall.arguments.get("legacy_accessibility_node")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } ?: true else true
        )
        val hasLegacyXpath = legacyNode && toolCall.arguments.get("legacy_xpath")?.let {
            it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString.isNotBlank()
        } == true
        return locator.takeIf { it.text != null || it.resourceId != null || it.desc != null || it.className != null || it.assistants.isNotEmpty() || it.extraFields.isNotEmpty() || it.reference != null || hasLegacyXpath }
    }

    private fun findAccessibilityNode(locator: ElementLocator, displayId: Int): android.view.accessibility.AccessibilityNodeInfo? {
        var node: android.view.accessibility.AccessibilityNodeInfo? = null
        if (locator.resourceId != null) node = uiQuerier.findNodeById(locator.resourceId, displayId)
        if (node == null && locator.text != null) node = uiQuerier.findNodeByText(locator.text, displayId)
        if (node == null && locator.desc != null) node = uiQuerier.findNodeByDesc(locator.desc, displayId)
        return node
    }

    private fun nodeResult(id: String, fields: Map<String, String>, method: String): ToolResult = ToolResult(
        id,
        JsonObject().apply {
            addProperty("success", true)
            addProperty("message", "Element found")
            addProperty("method", method)
            add("node", JsonObject().apply { fields.forEach { (key, value) -> addProperty(key, value) } })
        }.toString()
    )

    private fun appendUiNodeText(
        node: com.alipay.pi.service.accessibility.UiLocator.UiNode,
        output: StringBuilder
    ) {
        if (node.text.isNotEmpty()) output.append(node.text)
        node.children.forEach { appendUiNodeText(it, output) }
    }

    private suspend fun elementExists(locator: ElementLocator): Boolean? {
        val displayId = secondaryDisplayId() ?: Display.DEFAULT_DISPLAY
        requireSecondaryWindow(displayId)
        val accessibilityRunning = AccessibilityCoreService.isRunning()
        if (accessibilityRunning) {
            val exists = withContext(Dispatchers.Main) {
                var node: android.view.accessibility.AccessibilityNodeInfo? = null
                try {
                    if (locator.resourceId != null) node = uiQuerier.findNodeById(locator.resourceId, displayId)
                    if (node == null && locator.text != null) node = uiQuerier.findNodeByText(locator.text, displayId)
                    if (node == null && locator.desc != null) node = uiQuerier.findNodeByDesc(locator.desc, displayId)
                    node != null
                } finally {
                    @Suppress("DEPRECATION") node?.recycle()
                }
            }
            if (exists) return true
        }
        if (displayId != Display.DEFAULT_DISPLAY) {
            requireSecondaryWindow(displayId)
            return false
        }
        val raw = if (adbFallbackExecutor?.isAvailable == true) {
            adbFallbackExecutor!!.getUiTree()
        } else {
            ShellExecutor.getUiTree()
        }
        return runCatching {
            val json = JsonParser.parseString(raw).asJsonObject
            if (json.get("success")?.asBoolean != true) return@runCatching if (accessibilityRunning) false else null
            findElementBoundsInXml(
                json.get("message").asString,
                locator.text,
                locator.resourceId,
                locator.desc
            ) != null
        }.getOrNull()
    }

    private suspend fun awaitAccessibilityAction(
        timeoutMs: Long,
        start: (((Boolean) -> Unit) -> Unit)
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        val lease = coroutineContext[PhoneLeaseContext]?.lease
        val primary = coroutineContext[PrimaryInputLeaseContext]?.lease
        withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            suspendCancellableCoroutine { continuation ->
                runCatching {
                    val callback: (Boolean) -> Unit = { success ->
                        if (continuation.isActive) continuation.resume(success)
                    }
                    dispatchWithInputLeases(lease, primary, start, callback)
                }.onFailure {
                    if (continuation.isActive) continuation.resume(false)
                }
            }
        } ?: false
    }

    private suspend fun awaitAccessibilityGesture(
        timeoutMs: Long,
        start: (((GestureController.GestureOutcome) -> Unit) -> Unit)
    ): GestureController.GestureOutcome = withContext(Dispatchers.Main.immediate) {
        val lease = coroutineContext[PhoneLeaseContext]?.lease
        val primary = coroutineContext[PrimaryInputLeaseContext]?.lease
        withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            suspendCancellableCoroutine { continuation ->
                runCatching {
                    val callback: (GestureController.GestureOutcome) -> Unit = { outcome ->
                        if (continuation.isActive) continuation.resume(outcome)
                    }
                    dispatchWithInputLeases(lease, primary, start, callback)
                }.onFailure {
                    if (continuation.isActive) continuation.resume(GestureController.GestureOutcome.INTERRUPTED)
                }
            }
        } ?: GestureController.GestureOutcome.INTERRUPTED
    }

    private suspend fun awaitSegmentedAccessibilityGesture(
        timeoutMs: Long,
        start: (((GestureController.GestureOutcome) -> Unit), () -> Boolean) -> Unit
    ): GestureController.GestureOutcome = withContext(Dispatchers.Main.immediate) {
        val lease = coroutineContext[PhoneLeaseContext]?.lease
        val primary = coroutineContext[PrimaryInputLeaseContext]?.lease
        withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            suspendCancellableCoroutine { continuation ->
                runCatching {
                    val callback: (GestureController.GestureOutcome) -> Unit = { result ->
                        if (continuation.isActive) continuation.resume(result)
                    }
                    val dispatch: ((GestureController.GestureOutcome) -> Unit) -> Unit = { done ->
                        start(done) { continuation.isActive }
                    }
                    dispatchWithInputLeases(lease, primary, dispatch, callback)
                }.onFailure {
                    if (continuation.isActive) continuation.resume(GestureController.GestureOutcome.INTERRUPTED)
                }
            }
        } ?: GestureController.GestureOutcome.INTERRUPTED
    }

    private fun <T> dispatchWithInputLeases(
        phone: TestOperationGate.PhoneActionLease?, primary: PrimaryInputGate.Lease?,
        start: ((T) -> Unit) -> Unit, callback: (T) -> Unit
    ) {
        val guarded: ((T) -> Unit) -> Unit = if (primary == null) start else { done -> primary.dispatch(start, done) }
        if (phone == null) guarded(callback) else phone.dispatch(guarded, callback)
    }

    private fun localAdbRequired(id: String, message: String): ToolResult =
        actionResult(id, false, message, "unavailable").let {
            if (adbFallbackExecutor == null) it else it.requiring(CapabilityPermission.LOCAL_ADB)
        }

    private fun ToolResult.requiringUiPermissionAfterFallback(screenshot: Boolean = false): ToolResult {
        if (adbFallbackExecutor?.isAvailable == true || isSuccess(this)) return this
        if (screenshot && android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            return if (adbFallbackExecutor == null) this else requiring(CapabilityPermission.LOCAL_ADB)
        }
        return requiringIfMissing(CapabilityPermission.ACCESSIBILITY, context)
    }

    private fun actionResult(id: String, success: Boolean, message: String, method: String, retryable: Boolean = true): ToolResult {
        val json = JsonObject().apply {
            addProperty("success", success)
            addProperty("message", message)
            addProperty("method", method)
            if (!retryable) addProperty("retryable", false)
        }
        return ToolResult(id, json.toString())
    }

    private fun optionalClickResult(id: String, clicked: Boolean): ToolResult = ToolResult(id, JsonObject().apply {
        addProperty("success", true); addProperty("clicked", clicked)
        addProperty("message", if (clicked) "Element clicked" else "Element not found; skipped")
    }.toString())

    private fun elementLocatorParameters(): JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("text", JsonObject().apply { addProperty("type", "string") })
            add("resource_id", JsonObject().apply { addProperty("type", "string") })
            add("desc", JsonObject().apply { addProperty("type", "string") })
            add("legacy_class_name", JsonObject().apply { addProperty("type", "string") })
            add("legacy_assistant_nodes", JsonObject().apply { addProperty("type", "array"); addProperty("maxItems", 100) })
            add("legacy_extra_fields", JsonObject().apply { addProperty("type", "object"); addProperty("maxProperties", 6) })
            add("legacy_reference", JsonObject().apply { addProperty("type", "object") })
            add("legacy_node", JsonObject().apply { addProperty("type", "boolean") })
            add("legacy_accessibility_node", JsonObject().apply { addProperty("type", "boolean") })
            add("legacy_search", JsonObject().apply { addProperty("type", "boolean") })
        })
        add("anyOf", JsonArray().apply {
            add(JsonObject().apply { add("required", JsonArray().apply { add("text") }) })
            add(JsonObject().apply { add("required", JsonArray().apply { add("resource_id") }) })
            add(JsonObject().apply { add("required", JsonArray().apply { add("desc") }) })
            add(JsonObject().apply { add("required", JsonArray().apply { add("legacy_class_name") }) })
            add(JsonObject().apply { add("required", JsonArray().apply { add("legacy_assistant_nodes") }) })
            add(JsonObject().apply { add("required", JsonArray().apply { add("legacy_extra_fields") }) })
        })
    }

    private fun sha256(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun imageMatchParameters(): JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("template_base64", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "PNG/JPEG data URI 或纯 Base64 模板；建议使用裁剪后的小图")
            })
            add("source_screen_width", JsonObject().apply {
                addProperty("type", "integer")
                addProperty("description", "模板采集时截图宽度；与高度同时提供，用于跨分辨率映射")
                addProperty("minimum", 1)
                addProperty("maximum", 10000)
            })
            add("source_screen_height", JsonObject().apply {
                addProperty("type", "integer")
                addProperty("description", "模板采集时截图高度；与宽度同时提供，用于跨分辨率映射")
                addProperty("minimum", 1)
                addProperty("maximum", 10000)
            })
            add("legacy_capture_scale", JsonObject().apply {
                addProperty("type", "boolean")
                addProperty("description", "旧 CaptureTree 模板按屏幕宽度等比缩放")
            })
            add("threshold", JsonObject().apply {
                addProperty("type", "number")
                addProperty("description", "最低相似度，0.5-1.0，默认 0.95；建议只在可接受误匹配时降低")
                addProperty("minimum", 0.5)
                addProperty("maximum", 1.0)
            })
            add("search_region", JsonObject().apply {
                addProperty("type", "object")
                addProperty("description", "可选，当前屏幕像素坐标搜索区域")
                add("properties", JsonObject().apply {
                    listOf("left", "top", "right", "bottom").forEach { key ->
                        add(key, JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("minimum", 0)
                        })
                    }
                })
                add("required", JsonArray().apply {
                    add("left"); add("top"); add("right"); add("bottom")
                })
                addProperty("additionalProperties", false)
            })
            add("template_origin", JsonObject().apply {
                addProperty("type", "object")
                addProperty("description", "可选，模板在来源截图中的像素区域；先在附近搜索，失败后回退全屏")
                add("properties", JsonObject().apply {
                    listOf("left", "top", "right", "bottom").forEach { key ->
                        add(key, JsonObject().apply {
                            addProperty("type", "integer")
                            addProperty("minimum", 0)
                        })
                    }
                })
                add("required", JsonArray().apply {
                    add("left"); add("top"); add("right"); add("bottom")
                })
                addProperty("additionalProperties", false)
            })
        })
        add("required", JsonArray().apply { add("template_base64") })
        addProperty("additionalProperties", false)
    }

    private fun packageNameParameters(): JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply {
            add("package_name", JsonObject().apply {
                addProperty("type", "string")
                addProperty("description", "目标应用包名，不允许 SoloPi-AI 自身包名")
            })
        })
        add("required", JsonArray().apply { add("package_name") })
    }

    private fun validatedTargetPackage(toolCall: ToolCall): String? {
        val packageName = toolCall.arguments.get("package_name")?.asString ?: return null
        return packageName.takeIf {
            PhoneActionSupport.isValidPackageName(it) && it != context.packageName
        }
    }

    private fun invalidTargetPackageResult(toolCall: ToolCall): ToolResult = ToolResult(
        toolCall.id,
        "package_name is missing, invalid, or refers to the SoloPi-AI controller itself",
        isError = true
    )

    @Suppress("DEPRECATION")
    private fun getScreenMetrics(displayId: Int = Display.DEFAULT_DISPLAY): DisplayMetrics? {
        return try {
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId) ?: return null
            val metrics = DisplayMetrics()
            display.getRealMetrics(metrics)
            metrics
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get screen metrics", e)
            null
        }
    }

    private fun requireSecondaryWindow(displayId: Int) {
        if (displayId == Display.DEFAULT_DISPLAY) return
        val root = AccessibilityCoreService.instance?.getActiveWindowRoot(displayId)
            ?: error("Secondary display window is unavailable")
        @Suppress("DEPRECATION")
        root.recycle()
    }

    private suspend fun startActivityOnTargetDisplay(intent: Intent) {
        val displayId = secondaryDisplayId()
        if (displayId == null) context.startActivity(intent)
        else {
            val control = coroutineContext[DisplayControlContext] ?: error("Secondary display session is unavailable")
            when (control.startActivity(intent)) {
                0 -> Unit
                1 -> error("Target app is visible, has multiple tasks, or is in use on another display; background the app and retry")
                2 -> error("Target activity could not be resolved uniquely")
                else -> error("Unable to verify target activity on the secondary display")
            }
        }
    }

    /**
     * Parse UI automator XML dump to find element bounds and return center coordinates.
     * Simple regex-based parsing — sufficient for finding elements in uiautomator XML output.
     */
    private fun findElementBoundsInXml(
        xml: String,
        text: String?,
        resourceId: String?,
        desc: String?
    ): Pair<Int, Int>? {
        // Multi-strategy locator: builds a node tree from the uiautomator XML dump and ranks
        // candidates by how many signals they match (text/desc/resourceId/className), with
        // tie-break by reference-point distance. Replaces the prior single-pass substring OR
        // match that picked the first hit and easily mis-located on ambiguous labels.
        val shortId = resourceId?.substringAfterLast("/")?.takeIf { it.isNotBlank() } ?: resourceId
        val query = com.alipay.pi.service.accessibility.UiLocator.NodeQuery(
            text = text,
            description = desc,
            resourceId = shortId
        )
        return com.alipay.pi.service.accessibility.UiLocator.locateCenterInXml(xml, query)
    }
}

internal fun waitSecondsToMillis(seconds: String): Long {
    val value = java.math.BigDecimal(seconds)
    require(value.signum() >= 0)
    return value.movePointRight(3).setScale(0, java.math.RoundingMode.DOWN).longValueExact()
}
