package com.alipay.pi.skill.builtin

import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.InputMethod
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.ConfirmedSecondaryInputTarget
import com.alipay.pi.service.accessibility.GestureController
import com.alipay.pi.service.accessibility.InputSurrounding
import com.alipay.pi.service.accessibility.SecondaryConnectionInputResult
import com.alipay.pi.service.accessibility.inputConfirmedSecondaryConnection
import com.alipay.pi.service.accessibility.isAllowedInputType
import com.alipay.pi.service.accessibility.isConfirmedConnectionCurrent
import com.alipay.pi.service.accessibility.isEmptyEditor
import com.alipay.pi.service.accessibility.isExactEditor
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.testing.TestOperationGate
import com.alipay.pi.ui.chat.ReviewRect
import com.alipay.pi.ui.chat.SecondaryReviewCoordinator
import com.alipay.pi.ui.chat.SecondaryReviewDetails
import com.alipay.pi.ui.chat.SecondaryReviewRegions
import com.alipay.pi.ui.chat.SecondaryReviewResult
import com.alipay.pi.ui.chat.SecondaryReviewStage
import com.alipay.pi.ui.chat.SecondaryWechatOcrReview
import com.alipay.pi.ui.chat.SecondaryWechatUserIntent
import com.alipay.pi.ui.chat.explicitWechatRecipientMatches
import com.alipay.pi.ui.chat.VisibleWechatObservation
import com.alipay.pi.ui.chat.WechatReviewDiagnostic
import com.alipay.pi.ui.chat.WechatComposer
import com.alipay.pi.ui.chat.wechatRegionsPlausible
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

/** Active chat only: inspect the current WeChat screen with local OCR. */
class SecondaryWechatManualSkill(private val operationGate: TestOperationGate) : Skill {
    override val id = "builtin_secondary_wechat_manual"
    override val displayName = "副屏微信消息核对"
    private val mutex = Mutex()
    private val ocrReview = SecondaryWechatOcrReview()
    private val visibleWechatObservation = VisibleWechatObservation()
    @Volatile private var prepared: Prepared? = null
    @Volatile private var focused: Focused? = null

    private data class Prepared(
        val coordinator: SecondaryReviewCoordinator,
        val control: DisplayControlContext,
        val target: ConfirmedSecondaryInputTarget,
        val service: AccessibilityCoreService,
        val input: InputMethod,
        val editor: EditorInfo,
        val connection: InputMethod.AccessibilityInputConnection,
        val contact: String,
        val text: String,
    )

    private data class FocusedBeforeTouch(
        val input: InputMethod,
        val editor: EditorInfo,
        val connection: InputMethod.AccessibilityInputConnection,
        val target: ConfirmedSecondaryInputTarget,
        val empty: Boolean,
    )

    private data class Focused(
        val coordinator: SecondaryReviewCoordinator,
        val control: DisplayControlContext,
        val target: ConfirmedSecondaryInputTarget,
        val service: AccessibilityCoreService,
        val input: InputMethod,
        val editor: EditorInfo,
        val connection: InputMethod.AccessibilityInputConnection,
        val contact: String,
        val text: String,
        val beforeEpoch: Long,
        val unchanged: Boolean,
        val validBeforeTouch: Boolean,
        val emptyBeforeTouch: Boolean,
        var correctionAvailable: Boolean = true,
    )

    override fun getToolDefinitions(): List<ToolDefinition> = listOf(
        ToolDefinition("secondary_wechat_observe_visible_contact", "只观察当前微信聊天列表，查找唯一可见 OCR 候选及标题文字框；不返回可点击行区域，不点击、输入或发送，结果不代表身份绑定或发送授权。", JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply { add("query", JsonObject().apply {
                addProperty("type", "string"); addProperty("description", "候选完整名称或括号内完整简称；只做可见 OCR 精确匹配")
            }) })
            add("required", JsonArray().apply { add("query") })
        }),
        definition("secondary_wechat_prepare_message", "使用当前画面核对联系人并定位文字输入框，获取输入焦点。成功后调用 secondary_wechat_write_message。", true),
        definition("secondary_wechat_write_message", "在当前画面重新定位输入框，核对后写入并读回已准备的消息。", false),
        definition("secondary_wechat_adopt_draft", "核对当前已聚焦的微信草稿，并接管用户要求发送的相同正文。成功后调用 secondary_wechat_send_prepared。", true),
        definition("secondary_wechat_send_prepared", "根据当前画面核对联系人、草稿和唯一的发送按钮，然后发送一次并检查新增消息。", false),
        ToolDefinition("secondary_wechat_cancel_prepared", "取消当前微信消息的焦点或草稿准备，停止并恢复输入服务配置。", JsonObject().apply {
            addProperty("type", "object"); add("properties", JsonObject())
        }),
    )

    private fun definition(name: String, description: String, takesMessage: Boolean): ToolDefinition {
        val properties = JsonObject()
        fun string(key: String, description: String) = properties.add(key, JsonObject().apply {
            addProperty("type", "string"); addProperty("description", description)
        })
        if (takesMessage) {
            string("contact", "用户指定的完整联系人名称或会话标题中的完整括号简称")
            string("text", "待发送的非敏感单行消息")
        }
        return ToolDefinition(name, description, JsonObject().apply {
            addProperty("type", "object"); add("properties", properties)
            addProperty("additionalProperties", false)
            add("required", JsonArray().apply { properties.keySet().forEach(::add) })
        })
    }

    private class LeaseContext(val lease: TestOperationGate.PhoneActionLease) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<LeaseContext>
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        val sendLease = coroutineContext[SecondaryWechatUserIntent]?.sendLease
        val lease = (if (sendLease == null) operationGate.tryStartPhoneAction() else sendLease.retain())
            ?: return result(toolCall, if (operationGate.isLiveControlActive()) "device_control_busy" else "agent_session_active")
        return try { withContext(LeaseContext(lease)) { executeLocked(toolCall) } }
        finally { lease.close() }
    }

    private suspend fun executeLocked(toolCall: ToolCall): ToolResult = mutex.withLock {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@withLock result(toolCall, "requires_android_13")
        val control = coroutineContext[DisplayControlContext] ?: return@withLock result(toolCall, "secondary_display_required")
        val coordinator = coroutineContext[SecondaryReviewCoordinator] ?: return@withLock result(toolCall, "review_unavailable")
        val display = control.activeDisplayId() ?: return@withLock result(toolCall, "secondary_display_unavailable")
        if (toolCall.name == "secondary_wechat_observe_visible_contact") {
            val query = textArgument(toolCall, "query", 100) ?: return@withLock result(toolCall, "invalid_query")
            // A candidate is not an actionable coordinate source. The next action
            // must obtain a separate current OCR or screenshot observation.
            control.cropObservations.markHistoricalCrop()
            control.cropObservations.invalidate()
            val observation = visibleWechatObservation.observe(control, query)
            return@withLock visibleWechatObservationResponse(toolCall.id, observation.rows, observation.failureStage,
                observation.cropFailure, observation.failureRow)
        }
        if (toolCall.name == "secondary_wechat_cancel_prepared") {
            coordinator.clearCleanup()
            return@withLock result(toolCall, "cancelled", success = true)
        }
        when (toolCall.name) {
            "secondary_wechat_prepare_message" -> prepare(toolCall, control, coordinator, display)
            "secondary_wechat_write_message" -> write(toolCall, control, coordinator, display)
            "secondary_wechat_adopt_draft" -> adopt(toolCall, control, coordinator, display)
            "secondary_wechat_send_prepared" -> send(toolCall, control, coordinator, display)
            else -> result(toolCall, "unsupported")
        }
    }

    private data class Args(val x: Int, val y: Int, val regions: SecondaryReviewRegions)
    private fun textArgument(call: ToolCall, key: String, max: Int): String? = call.arguments.get(key)?.takeIf {
        it.isJsonPrimitive && it.asJsonPrimitive.isString
    }?.asString?.takeIf { it.isNotBlank() && it.length <= max && it.none(Char::isISOControl) }
    private fun WechatComposer.args() = Args(x, y, regions)

    private suspend fun prepare(call: ToolCall, control: DisplayControlContext, coordinator: SecondaryReviewCoordinator,
                                display: Int): ToolResult {
        if (prepared != null || focused != null) return result(call, "message_already_prepared")
        val requested = textArgument(call, "contact", 200) ?: return result(call, "invalid_contact")
        val text = textArgument(call, "text", 2_000) ?: return result(call, "invalid_text")
        val original = coroutineContext[SecondaryWechatUserIntent]?.original
        if (original?.let { explicitWechatRecipientMatches(it, requested, text) } != true) {
            return result(call, "recipient_unverified", message = "无法核对这条指令的收件人或正文。请用「在微信给联系人发消息：正文」明确分隔。")
        }
        val service = AccessibilityCoreService.instance ?: return result(call, "accessibility_unavailable")
        val window = wechatWindow(service, display) ?: return result(call, "微信副屏未获得输入焦点。请在设置中开启“允许副屏获取输入焦点”，然后开启新对话重试。")
        val composer = ocrReview.locateComposer(window, requested, locateSend = false)
            ?: return result(call, "wechat_composer_unavailable_no_text_entered")
        val args = composer.args()
        val contact = composer.contact
        if (!explicitWechatRecipientMatches(original, contact, text)) return result(call, "recipient_unverified")
        val appWindow = service.windowsOnAllDisplays[display].orEmpty().singleOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.id == window
        } ?: return result(call, "window_changed")
        val appRect = android.graphics.Rect().also(appWindow::getBoundsInScreen)
        if (!wechatRegionsPlausible(ReviewRect(appRect.left, appRect.top, appRect.right, appRect.bottom), args.regions)) {
            return result(call, "输入区域或标题区域范围无效：请在截图中框出完整输入框和标题栏，不要只使用提示文字的 OCR 范围；尚未点击或输入。")
        }
        val point = ReviewRect(args.x, args.y, args.x + 1, args.y + 1)
        val layout = focusedReviewLayout(service, display)
        if (layout == null || visibleWechatDraftRegions(layout.app, args.regions, layout.keyboards, point) != args.regions) {
            return result(call, "输入区域与键盘重叠或窗口状态无效。请根据当前画面重新定位键盘上方的输入框；尚未点击或输入。")
        }
        if (!args.regions.draft.contains(ReviewRect(args.x, args.y, args.x + 1, args.y + 1))) return result(call, "input_point_outside_draft")
        installInputCleanup(service, coordinator)?.let { return result(call, it) }
        var keep = false
        try {
            val review = ocrReview.observe(window, SecondaryReviewDetails(
                SecondaryReviewStage.BEFORE_INPUT, contact, text, args.x, args.y), args.regions, verifyComposer = true)
            if (review != SecondaryReviewResult.CONFIRMED) return result(call, "input_review_${review.name.lowercase()}_${ocrReview.failureReason}")
            if (wechatWindow(service, display) != window) return result(call, "window_changed")
            val beforeEpoch = service.inputSessionEpoch.get()
            val before = captureFocusedBeforeTouch(service, display, window, beforeEpoch)
            if (service.inputSessionEpoch.get() != beforeEpoch || wechatWindow(service, display) != window) {
                return result(call, "input_focus_changed_before_touch")
            }
            control.invalidateFrame()
            control.cropObservations.invalidate()
            if (!click(display, args.x, args.y)) return result(call, "input_touch_uncertain")
            val input = withTimeoutOrNull(5_000) {
                while (true) {
                    val current = withContext(Dispatchers.Main.immediate) { service.inputMethod }
                    val epoch = service.inputSessionEpoch.get()
                    if ((epoch > beforeEpoch || (epoch == beforeEpoch && before?.empty == true)) &&
                        current?.currentInputStarted == true && current.currentInputEditorInfo?.packageName == "com.tencent.mm") {
                        return@withTimeoutOrNull current
                    }
                    delay(100)
                }
                @Suppress("UNREACHABLE_CODE") null
            } ?: return result(call, "input_connection_unavailable", message = "未获得微信输入连接。请检查设置中的“允许副屏获取输入焦点”，再开启新对话重试。")
            val editor = withContext(Dispatchers.Main.immediate) { input.currentInputEditorInfo } ?: return result(call, "editor_unavailable")
            if (!isAllowedInputType(editor.inputType)) return result(call, "editor_type_rejected")
            val connection = withContext(Dispatchers.Main.immediate) { input.currentInputConnection }
                ?: return result(call, "input_connection_unavailable", message = "未获得微信输入连接。请检查设置中的“允许副屏获取输入焦点”，再开启新对话重试。")
            val target = ConfirmedSecondaryInputTarget(display, window, "com.tencent.mm", service.inputSessionEpoch.get())
            fun sameInputSession() = isConfirmedConnectionCurrent(service, input, editor, target)
            if (!withContext(Dispatchers.Main.immediate) { sameInputSession() }) return result(call, "input_focus_changed")
            val unchanged = target.inputEpoch == beforeEpoch
            if (unchanged && (before == null || !before.empty || before.input !== input || before.editor !== editor)) {
                return result(call, "无法核对已聚焦的输入框，请重新观察并确保光标与目标位置可见。")
            }
            val surrounding = readSurrounding(connection)
            val sessionCurrent = withContext(Dispatchers.Main.immediate) { sameInputSession() }
            if (!isEmptyEditor(surrounding) || !sessionCurrent) {
                android.util.Log.w("SecondaryWechatInput", "Input precheck: readAvailable=${surrounding != null}, empty=${isEmptyEditor(surrounding)}, sessionCurrent=$sessionCurrent")
                return result(call, when {
                    !sessionCurrent -> "input_session_changed_no_text_entered"
                    surrounding == null -> "input_readback_unavailable_no_text_entered"
                    else -> "input_not_empty_or_cursor_unavailable_no_text_entered"
                })
            }
            val sameBefore = before != null && before.input === input && before.editor === editor && before.target == target
            if (!coordinator.markFocusPending()) return result(call, "review_unavailable")
            focused = Focused(coordinator, control, target, service, input, editor, connection, contact, text,
                beforeEpoch, unchanged, sameBefore, before?.empty == true)
            keep = true
            return result(call, "focus_ready_call_secondary_wechat_write_message", success = true)
        } finally {
            if (!keep) coordinator.clearCleanup()
        }
    }

    private suspend fun write(call: ToolCall, control: DisplayControlContext, coordinator: SecondaryReviewCoordinator,
                              display: Int): ToolResult {
        val item = focused ?: return result(call, "no_focused_message")
        var keep = false
        try {
            if (item.control !== control || item.coordinator !== coordinator || item.target.displayId != display) {
                return result(call, "input_focus_changed")
            }
            fun sameInputSession() = isConfirmedConnectionCurrent(item.service, item.input, item.editor, item.target)
            val args = ocrReview.locateComposer(item.target.windowId, item.contact, locateSend = false)?.args()
                ?: return result(call, "wechat_composer_unavailable_no_text_entered")
            val point = ReviewRect(args.x, args.y, args.x + 1, args.y + 1)
            val layout = withContext(Dispatchers.Main.immediate) {
                if (sameInputSession()) focusedReviewLayout(item.service, display) else null
            } ?: return result(call, "input_focus_changed")
            val focusedRegions = visibleWechatDraftRegions(layout.app, args.regions, layout.keyboards, point)
            if (focusedRegions == null) {
                val keyboardTop = wechatKeyboardTopForCorrection(layout.app, args.regions.draft, layout.keyboards, point)
                if (item.correctionAvailable && keyboardTop != null) {
                    item.correctionAvailable = false
                    keep = true
                    return result(call, WECHAT_INPUT_POSITION_REOBSERVE,
                        message = "尚未输入正文。请重新调用 secondary_screenshot。键盘当前从原始像素 y=$keyboardTop 开始。" +
                            "按截图显示的宽高与原始屏幕宽高换算坐标，输入框底边和光标必须位于键盘上方。确认后仅重新提交一次。")
                }
                return result(call, WECHAT_INPUT_POSITION_INVALID, message = "无法核对输入框和光标位置，尚未输入正文。")
            }
            if (!withContext(Dispatchers.Main.immediate) { sameInputSession() } || !isEmptyEditor(readSurrounding(item.connection)) ||
                !withContext(Dispatchers.Main.immediate) { sameInputSession() }) return result(call, "input_focus_or_draft_changed")
            val focusReview = ocrReview.observe(item.target.windowId,
                SecondaryReviewDetails(if (item.unchanged) SecondaryReviewStage.ALREADY_FOCUSED else SecondaryReviewStage.AFTER_FOCUS,
                    item.contact, item.text, args.x, args.y), focusedRegions, verifyComposer = true)
            if (focusReview != SecondaryReviewResult.CONFIRMED) {
                return result(call, "focus_review_${focusReview.name.lowercase()}_${ocrReview.failureReason}")
            }
            if (!withContext(Dispatchers.Main.immediate) { sameInputSession() }) return result(call, "input_session_changed_no_text_entered")
            val emptyAfterReview = isEmptyEditor(readSurrounding(item.connection))
            if (!emptyAfterReview || !withContext(Dispatchers.Main.immediate) { sameInputSession() }) {
                return result(call, "input_focus_or_draft_changed")
            }
            if (item.unchanged && !mayUseAlreadyFocusedInput(item.beforeEpoch, item.service.inputSessionEpoch.get(),
                    item.validBeforeTouch, item.emptyBeforeTouch, true, focusedRegions.draft.contains(point), emptyAfterReview)) {
                return result(call, "input_focus_or_draft_changed")
            }
            if (!coordinator.claimInput()) return result(call, "input_already_attempted_inspect_do_not_retry")
            var uncertain = false
            val state = inputConfirmedSecondaryConnection(item.target, item.text, item.service, item.input, item.editor, item.connection) { uncertain = true }
            if (state != SecondaryConnectionInputResult.VERIFIED || uncertain) return result(call, "input_${state.name.lowercase()}_inspect_do_not_retry")
            val preparedItem = Prepared(coordinator, control, item.target, item.service, item.input, item.editor,
                item.connection, item.contact, item.text)
            if (!current(preparedItem)) return result(call, "input_uncertain_inspect_do_not_retry")
            focused = null
            coordinator.clearFocusPending()
            prepared = preparedItem
            keep = true
            return result(call, "prepared_call_secondary_wechat_send_prepared", success = true)
        } finally {
            if (!keep) coordinator.clearCleanup()
        }
    }

    /** Recovers a verified existing draft without performing a touch, write, paste, or send. */
    private suspend fun adopt(call: ToolCall, control: DisplayControlContext, coordinator: SecondaryReviewCoordinator,
                              display: Int): ToolResult {
        if (prepared != null || focused != null) return result(call, "message_already_prepared")
        if (coordinator.sendUnresolved.value) return result(call, "send_unresolved_do_not_retry")
        val requested = textArgument(call, "contact", 200) ?: return result(call, "invalid_contact")
        val text = textArgument(call, "text", 2_000) ?: return result(call, "invalid_text")
        val original = coroutineContext[SecondaryWechatUserIntent]?.original
        if (original?.let { explicitWechatRecipientMatches(it, requested, text) } != true) {
            return result(call, "recipient_unverified", message = "无法从本次用户请求确认完整收件人，尚未接管或发送草稿。请在新对话中明确写出微信联系人完整名称。")
        }
        val service = AccessibilityCoreService.instance ?: return result(call, "accessibility_unavailable")
        val window = wechatWindow(service, display) ?: return result(call, "wechat_window_unavailable")
        val composer = ocrReview.locateComposer(window, requested, locateSend = true)
            ?: return result(call, "wechat_composer_unavailable_no_text_entered")
        val args = composer.args()
        val contact = composer.contact
        if (!explicitWechatRecipientMatches(original, contact, text)) return result(call, "recipient_unverified")
        val point = ReviewRect(args.x, args.y, args.x + 1, args.y + 1)
        if (args.regions.title.contains(point) || args.regions.draft.contains(point)) return result(call, "send_point_overlaps_title_or_draft")
        installInputCleanup(service, coordinator)?.let { return result(call, it) }
        var keep = false
        try {
            val item = withTimeoutOrNull(5_000) {
                while (true) {
                    val candidate = withContext(Dispatchers.Main.immediate) {
                        val input = service.inputMethod
                        val editor = input?.currentInputEditorInfo
                        val connection = input?.currentInputConnection
                        if (input != null && editor != null && connection != null && input.currentInputStarted &&
                            editor.packageName == "com.tencent.mm" && isAllowedInputType(editor.inputType)) {
                            val target = ConfirmedSecondaryInputTarget(display, window, "com.tencent.mm", service.inputSessionEpoch.get())
                            Prepared(coordinator, control, target, service, input, editor, connection, contact, text)
                        } else null
                    }
                    if (candidate != null) return@withTimeoutOrNull candidate
                    delay(100)
                }
                @Suppress("UNREACHABLE_CODE") null
            } ?: return result(call, "input_connection_unavailable")
            val adoption = validateWechatDraftAdoption(
                locked = { coordinator.sendUnresolved.value },
                current = { current(item) },
                review = {
                    ocrReview.observe(window, SecondaryReviewDetails(SecondaryReviewStage.BEFORE_SEND,
                        contact, text, args.x, args.y), args.regions, verifyComposer = true,
                        draftReadbackVerified = current(item)) == SecondaryReviewResult.CONFIRMED
                },
            )
            if (adoption != SecondaryWechatDraftAdoptionResult.READY) {
                return result(call, "draft_adoption_${adoption.name.lowercase()}", message = if (adoption == SecondaryWechatDraftAdoptionResult.CHANGED)
                    "无法确认当前输入框仍包含本次要求的完整正文。已保留草稿，请检查微信。" else null)
            }
            prepared = item
            keep = true
            return result(call, "draft_verified_call_secondary_wechat_send_prepared", success = true)
        } finally {
            if (!keep) coordinator.clearCleanup()
        }
    }

    private suspend fun captureFocusedBeforeTouch(service: AccessibilityCoreService, display: Int,
                                                  window: Int, epoch: Long): FocusedBeforeTouch? {
        val captured = withContext(Dispatchers.Main.immediate) {
            val input = service.inputMethod ?: return@withContext null
            val editor = input.currentInputEditorInfo ?: return@withContext null
            val connection = input.currentInputConnection ?: return@withContext null
            val target = ConfirmedSecondaryInputTarget(display, window, "com.tencent.mm", epoch)
            if (!isConfirmedConnectionCurrent(service, input, editor, target)) return@withContext null
            FocusedBeforeTouch(input, editor, connection, target, false)
        } ?: return null
        val empty = isEmptyEditor(readSurrounding(captured.connection))
        if (!withContext(Dispatchers.Main.immediate) {
                isConfirmedConnectionCurrent(service, captured.input, captured.editor, captured.target)
            }) return null
        return captured.copy(empty = empty)
    }

    private suspend fun readSurrounding(connection: InputMethod.AccessibilityInputConnection): InputSurrounding? =
        withTimeoutOrNull(5_000) {
            withContext(Dispatchers.IO) {
                val value = connection.getSurroundingText(2_001, 2_001, 0) ?: return@withContext null
                InputSurrounding(value.text.toString(), value.offset, value.selectionStart, value.selectionEnd)
            }
        }

    private suspend fun send(call: ToolCall, control: DisplayControlContext, coordinator: SecondaryReviewCoordinator,
                             display: Int): ToolResult {
        val item = prepared ?: return result(call, "no_prepared_message")
        if (item.control !== control || item.coordinator !== coordinator || item.target.displayId != display || !current(item)) {
            coordinator.clearCleanup(); return result(call, "prepared_message_changed")
        }
        val args = ocrReview.locateComposer(item.target.windowId, item.contact, locateSend = true)?.args()
        if (args == null) {
            coordinator.clearCleanup()
            return result(call, "wechat_send_button_or_draft_unavailable_no_send")
        }
        val point = ReviewRect(args.x, args.y, args.x + 1, args.y + 1)
        if (args.regions.title.contains(point) || args.regions.draft.contains(point)) return result(call, "send_point_overlaps_title_or_draft")
        var stage: SecondaryWechatSendStage? = null
        var gesture = "not_started"
        var beforeOcr = "not_attempted"
        var afterOcr = "not_attempted"
        var readback = "not_attempted"
        fun ocrCode(): String = ocrReview.failureReason.takeIf { value ->
            WechatReviewDiagnostic.entries.any { it.code == value }
        } ?: "unavailable"
        val outcome = runSecondaryWechatSend(
            review = {
                val reviewed = ocrReview.observe(item.target.windowId,
                    SecondaryReviewDetails(SecondaryReviewStage.BEFORE_SEND, item.contact, item.text, args.x, args.y),
                    args.regions, verifyComposer = true, draftReadbackVerified = current(item))
                beforeOcr = ocrCode()
                reviewed == SecondaryReviewResult.CONFIRMED
            },
            current = { current(item) },
            claim = coordinator::claimSend,
            dispatch = {
                control.invalidateFrame()
                control.cropObservations.invalidate()
                click(display, args.x, args.y)
            },
            confirm = {
                delay(500)
                val reviewed = ocrReview.observe(item.target.windowId,
                    SecondaryReviewDetails(SecondaryReviewStage.AFTER_SEND, item.contact, item.text), args.regions,
                    )
                afterOcr = ocrCode()
                if (reviewed != SecondaryReviewResult.CONFIRMED) false else {
                    val surrounding = readSurrounding(item.connection)
                    readback = when {
                        surrounding == null -> "unavailable"
                        isEmptyEditor(surrounding) -> "empty"
                        else -> "not_empty_or_invalid"
                    }
                    readback == "empty"
                }
            },
            cleanup = coordinator::clearCleanup,
            onStage = { event ->
                stage = event
                when (event) {
                    SecondaryWechatSendStage.GESTURE_STARTED -> gesture = "started"
                    SecondaryWechatSendStage.GESTURE_CALLBACK_COMPLETED -> gesture = "callback_completed"
                    SecondaryWechatSendStage.GESTURE_UNCONFIRMED -> gesture = "unconfirmed"
                    else -> Unit
                }
                android.util.Log.i("SecondaryWechatSend", "stage=${event.name}")
            },
        )
        val diagnostic = JsonObject().apply {
            addProperty("stage", stage?.name?.lowercase() ?: "unavailable")
            addProperty("gesture", gesture)
            addProperty("before_ocr", beforeOcr)
            addProperty("after_ocr", afterOcr)
            addProperty("input_readback", readback)
        }
        return when (outcome) {
            SecondaryWechatSendResult.CONFIRMED -> {
                if (coordinator.confirmSend()) result(call, "sent_ocr_verified", success = true, diagnostic = diagnostic)
                else result(call, "send_result_record_unavailable_check_wechat", diagnostic = diagnostic)
            }
            SecondaryWechatSendResult.UNCERTAIN -> result(call, "send_uncertain_do_not_retry", diagnostic = diagnostic)
            else -> result(call, "send_${outcome.name.lowercase()}", diagnostic = diagnostic)
        }
    }

    private suspend fun current(item: Prepared): Boolean {
        val valid = withContext(Dispatchers.Main.immediate) {
            isConfirmedConnectionCurrent(item.service, item.input, item.editor, item.target)
        }
        if (!valid) return false
        val read = readSurrounding(item.connection) ?: return false
        return isExactEditor(read, item.text) && withContext(Dispatchers.Main.immediate) {
            isConfirmedConnectionCurrent(item.service, item.input, item.editor, item.target)
        }
    }

    private fun wechatWindow(service: AccessibilityCoreService, display: Int): Int? {
        if (display <= Display.DEFAULT_DISPLAY) return null
        val app = service.windowsOnAllDisplays[display].orEmpty().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull() ?: return null
        if (!app.isFocused) return null
        val root = app.root ?: return null
        return try { app.id.takeIf { root.windowId == app.id && root.packageName?.toString() == "com.tencent.mm" } }
        finally { @Suppress("DEPRECATION") root.recycle() }
    }

    private data class FocusedReviewLayout(val app: ReviewRect, val keyboards: List<ReviewRect>)

    private fun focusedReviewLayout(service: AccessibilityCoreService, display: Int): FocusedReviewLayout? {
        val windows = service.windowsOnAllDisplays[display].orEmpty()
        val app = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull() ?: return null
        val bounds = android.graphics.Rect().also(app::getBoundsInScreen)
        val ime = windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        if (ime.size > 1) return null
        val appBounds = ReviewRect(bounds.left, bounds.top, bounds.right, bounds.bottom)
        val imeBounds = ime.map { window -> android.graphics.Rect().also(window::getBoundsInScreen).let {
            ReviewRect(it.left, it.top, it.right, it.bottom)
        } }
        return FocusedReviewLayout(appBounds, imeBounds)
    }

    private suspend fun installInputCleanup(service: AccessibilityCoreService, coordinator: SecondaryReviewCoordinator): String? {
        val lease = requireNotNull(coroutineContext[LeaseContext]?.lease)
        return withContext(NonCancellable + Dispatchers.Main.immediate) {
            val info = service.serviceInfo ?: return@withContext "input_service_unavailable"
            val oldFlag = info.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR != 0
            val cleanupLease = lease.retain() ?: return@withContext "input_service_unavailable"
            val restored = java.util.concurrent.atomic.AtomicBoolean(false)
            fun restore() {
                if (!restored.compareAndSet(false, true)) return
                prepared = null
                focused = null
                ocrReview.clear()
                val restoreFlags = {
                    try {
                        if (AccessibilityCoreService.instance === service) service.serviceInfo?.let { current ->
                            current.flags = if (oldFlag) current.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                                else current.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR.inv()
                            service.serviceInfo = current
                        }
                    } finally { cleanupLease.close() }
                }
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) restoreFlags()
                else android.os.Handler(android.os.Looper.getMainLooper()).post { restoreFlags() }
            }
            if (!coordinator.installCleanup(::restore)) {
                cleanupLease.close()
                return@withContext "review_unavailable"
            }
            try {
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                service.serviceInfo = info
                null
            } catch (_: Exception) {
                coordinator.clearCleanup()
                "input_service_unavailable"
            }
        }
    }

    private suspend fun click(display: Int, x: Int, y: Int): Boolean = withTimeoutOrNull(5_000) {
        val lease = requireNotNull(coroutineContext[LeaseContext]?.lease)
        suspendCancellableCoroutine { continuation ->
            lease.dispatch<Boolean>({ callback -> GestureController().click(x, y, callback, display) }) { value ->
                if (continuation.isActive) continuation.resume(value)
            }
        }
    } == true

    private fun result(call: ToolCall, status: String, success: Boolean = false, diagnostic: JsonObject? = null, message: String? = null) = ToolResult(call.id,
        JsonObject().apply {
            addProperty("success", success); addProperty("status", status)
            if (message != null) addProperty("message", message)
            if (diagnostic != null) add("diagnostic", diagnostic)
        }.toString(), isError = !success)
}
