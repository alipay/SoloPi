package com.alipay.pi.service.notification

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.AccessibilityUiEventClock
import com.alipay.pi.service.accessibility.GestureController
import com.alipay.pi.service.accessibility.LocalScreenOcr
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.service.display.SecondaryPasteResult
import com.alipay.pi.testing.TestOperationGate
import com.alipay.pi.ui.chat.ReviewRect
import com.alipay.pi.ui.chat.SecondaryReviewDetails
import com.alipay.pi.ui.chat.SecondaryReviewInspection
import com.alipay.pi.ui.chat.SecondaryReviewResult
import com.alipay.pi.ui.chat.SecondaryReviewStage
import com.alipay.pi.ui.chat.SecondaryWechatOcrReview
import com.alipay.pi.ui.chat.SecondaryWechatVisualProof
import com.alipay.pi.ui.chat.VisibleWechatRow
import com.alipay.pi.ui.chat.WechatComposer
import com.alipay.pi.ui.chat.WechatReviewDiagnostic
import com.alipay.pi.ui.chat.inspectSecondaryReviewWindows
import com.alipay.pi.wechat.SecondaryWechatActivity
import com.alipay.pi.wechat.SecondaryWechatPage
import com.alipay.pi.wechat.WechatReplyRule
import com.alipay.pi.wechat.currentSecondaryWechatActivity
import com.alipay.pi.wechat.currentWechatProfileActivity
import com.alipay.pi.wechat.readWechatActivityRows
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class SecondaryWechatDeviceReply @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val adb: AdbManager,
    private val displays: SecondaryDisplayManager,
    private val gate: TestOperationGate,
    private val ocr: LocalScreenOcr,
) {
    fun available(): Boolean = Build.VERSION.SDK_INT >= 34 && adb.isLocalConnected &&
        AccessibilityCoreService.instance != null &&
        context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false

    fun driver(beforeOpeningWechat: suspend (SecondaryWechatSignal?) -> Boolean): SecondaryWechatUiDriver =
        Driver(DisplayControlContext(displays), SecondaryWechatOcrReview(ocr), beforeOpeningWechat)

    private data class VerifiedChat(
        val task: SecondaryWechatActivity,
        val window: Int,
        val title: String,
        val message: VerifiedWechatMessage,
        val backlog: Boolean,
    )

    private class Prepared(
        val chat: VerifiedChat,
        val composer: WechatComposer,
        val window: SecondaryReviewInspection,
        val eventSequence: Long,
        val reply: String,
        val result: CompletableDeferred<Boolean> = CompletableDeferred(),
    ) : PreparedWechatReply {
        var dispatched = false
    }

    private inner class Driver(
        private val control: DisplayControlContext,
        private val review: SecondaryWechatOcrReview,
        private val beforeOpeningWechat: suspend (SecondaryWechatSignal?) -> Boolean,
    ) : SecondaryWechatUiDriver {
        private val pkg = WeChatNotificationParser.PACKAGE_NAME
        private val userId = Process.myUid() / 100_000
        private var lease: TestOperationGate.PhoneActionLease? = null
        private var display = Display.INVALID_DISPLAY
        private var verified: VerifiedChat? = null
        private var replyReady: Prepared? = null

        override suspend fun openAndVerify(rule: WechatReplyRule, signal: SecondaryWechatSignal): VerifiedWechatMessage? =
            open(rule, signal)

        override suspend fun openUnanswered(rule: WechatReplyRule): VerifiedWechatMessage? = open(rule, null)

        private suspend fun open(rule: WechatReplyRule, signal: SecondaryWechatSignal?): VerifiedWechatMessage? =
            withContext(control) {
                if (!available()) return@withContext unavailable("prerequisites")
                lease = gate.tryStartPhoneAction(blocksRecordingAndReplay = true) ?: return@withContext unavailable("device_busy")
                display = try {
                    control.displayId()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@withContext unavailable("create_display")
                }
                if (display <= Display.DEFAULT_DISPLAY) return@withContext unavailable("create_display")
                val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
                if (!available() || !beforeOpeningWechat(signal)) return@withContext unavailable("notification_changed")
                if (control.startActivity(launcher) != 0) return@withContext unavailable("open_wechat")
                val initial = awaitActivity() ?: return@withContext unavailable("activity")
                val preview = findPreview(initial, rule.displayName, signal?.textHash) ?: return@withContext unavailable("list_preview")
                val row = preview.value
                val hash = signal?.textHash ?: row.previewHash ?: return@withContext unavailable("backlog_summary")
                if (!click(
                        (row.titleBounds.left + row.titleBounds.right) / 2,
                        (row.titleBounds.top + row.titleBounds.bottom) / 2,
                        { preview.matchesWindow() },
                    )) return@withContext unavailable("open_conversation")
                delay(500)

                val chat = awaitActivity(SecondaryWechatPage.CHAT_OR_LIST, initial.taskId)
                    ?: return@withContext unavailable("conversation_activity")
                val (window, composer) = readChatComposer(chat, rule.displayName)
                    ?: return@withContext unavailable("chat_composer")
                val incoming = readIncomingNearTail(chat, window, composer, hash, requireUnanswered = signal == null)
                    ?: return@withContext unavailable("incoming_message")
                val id = verifyPrivateContact(chat, composer, incoming.inspection) ?: return@withContext unavailable("private_profile")
                if (id != rule.secondaryWechatId) return@withContext unavailable("identity_mismatch")

                val returned = awaitActivity(SecondaryWechatPage.CHAT_OR_LIST, chat.taskId)
                    ?: return@withContext unavailable("returned_activity")
                if (returned != chat) return@withContext unavailable("changed_chat")
                val (currentWindow, currentComposer) = readChatComposer(chat, composer.contact)
                    ?: return@withContext unavailable("returned_composer")
                val current = readIncomingNearTail(returned, currentWindow, currentComposer, hash, requireUnanswered = signal == null)
                    ?: return@withContext unavailable("returned_message")
                if (current.value != incoming.value || activity() != chat) return@withContext unavailable("changed_message")
                val message = VerifiedWechatMessage(id, true, true, true, true, current.value,
                    "${chat.record}:$currentWindow")
                verified = VerifiedChat(chat, currentWindow, currentComposer.contact, message, backlog = signal == null)
                message
            }

        private suspend fun readChatComposer(chat: SecondaryWechatActivity, contact: String): Pair<Int, WechatComposer>? =
            readPage(chat) { window ->
                review.locateComposer(window.app.id, contact, locateSend = false, allowPartialNickname = true)
                    ?.let { window.app.id to it }
            }

        private suspend fun readIncomingNearTail(
            chat: SecondaryWechatActivity, window: Int, composer: WechatComposer, hash: String, requireUnanswered: Boolean,
        ): SecondaryWechatVisualProof<String>? {
            review.readReplyIncoming(control, display, window, composer, hash, requireUnanswered = requireUnanswered, attempts = 1)
                ?.let { return it }
            val expectedComposer = window to composer
            // Code security: verify the chat title again before scrolling a reused launcher activity.
            if (readChatComposer(chat, composer.contact) != expectedComposer) return null
            val observed = inspectSecondaryReviewWindows(display, composer.regions, allowEmptyWechat = true)
            if (observed != null && revealConversationTail(chat, window, composer, observed)) {
                delay(650)
                if (readChatComposer(chat, composer.contact) != expectedComposer) return null
            }
            if (activity() != chat) return null
            return review.readReplyIncoming(control, display, window, composer, hash, requireUnanswered = requireUnanswered, attempts = 2)
        }

        private suspend fun <T : Any> readPage(
            page: SecondaryWechatActivity,
            observe: suspend (SecondaryReviewInspection) -> T?,
        ): T? =
            withTimeoutOrNull(12_000L) {
                // The activity can resume before accessibility replaces the previous page's window.
                repeat(4) {
                    val current = activity()
                    if (current != null && current != page) return@withTimeoutOrNull null
                    val window = wechatWindow()?.takeIf { it.app.bounds.left == 0 && it.app.bounds.top == 0 }
                    if (current == page && window != null) {
                        val reading = observe(window)
                        if (reading != null && activity() == page) return@withTimeoutOrNull reading
                    }
                    delay(400)
                }
                null
            }

        private suspend fun findPreview(
            initial: SecondaryWechatActivity,
            title: String,
            hash: String?,
        ): SecondaryWechatVisualProof<VisibleWechatRow>? {
            // An earlier manual session can leave the borrowed task inside a profile or chat.
            var activity = initial
            repeat(4) {
                if (activity.page == SecondaryWechatPage.CHAT_OR_LIST) {
                    review.readReplyPreview(control, display, title, hash)?.let { return it }
                }
                if (it == 3 || !back()) return null
                delay(400)
                activity = awaitActivity(taskId = initial.taskId) ?: return null
            }
            return null
        }

        private suspend fun verifyPrivateContact(
            chat: SecondaryWechatActivity,
            composer: WechatComposer,
            observed: SecondaryReviewInspection,
        ): String? {
            val app = observed.app.bounds
            val toolbarY = (composer.regions.title.top + composer.regions.title.bottom) / 2
            if (!click(app.left + (app.right - app.left) * 93 / 100, toolbarY,
                    { inspectSecondaryReviewWindows(display, composer.regions, allowEmptyWechat = true) == observed })) {
                return unavailable("private_details_action")
            }
            val details = awaitActivity(SecondaryWechatPage.PRIVATE_DETAILS, chat.taskId) ?: return unavailable("private_details_activity")
            val profileTarget = readPage(details) {
                review.locateReplyProfile(control, display, it.app.id, composer.contact)
            } ?: return unavailable("private_profile_target")
            val (x, y) = profileTarget.value
            if (activity() != details || !click(x, y, { profileTarget.matchesWindow() })) {
                return unavailable("private_profile_action")
            }
            val profile = awaitActivity(SecondaryWechatPage.PROFILE, chat.taskId) ?: return unavailable("private_profile_activity")
            val origin = readWechatActivityRows(adb)?.let { currentWechatProfileActivity(it, display, userId) }
                ?: return unavailable("private_profile_origin")
            if (!origin.fromPrivateChat || origin.record != profile.record || origin.taskId != chat.taskId) {
                return unavailable("private_profile_origin")
            }
            val contact = review.readContactProfile(control, display, composer.contact, true)
                ?: return unavailable("private_profile_evidence")
            if (activity() != profile || awaitWechatWindow() == null || !back()) return unavailable("private_profile_return")
            if (awaitActivity(SecondaryWechatPage.PRIVATE_DETAILS, chat.taskId) != details ||
                awaitWechatWindow() == null || !back()) {
                return unavailable("private_details_return")
            }
            return contact.wechatId
        }

        override suspend fun prepareReply(message: VerifiedWechatMessage, reply: String): PreparedWechatReply? =
            withContext(control) {
                val chat = verified?.takeIf { it.message === message && activity() == it.task }
                    ?: return@withContext unavailable("prepare_activity")
                if (!available() || reply.any(Char::isISOControl)) return@withContext unavailable("prepare_prerequisites")
                val first = review.locateComposer(chat.window, chat.title, locateSend = false, allowPartialNickname = true)
                    ?: return@withContext unavailable("prepare_composer")
                val hash = secondaryWechatTextHash(message.text)
                val incoming = review.readReplyIncoming(control, display, chat.window, first, hash, keepAnchor = true,
                    requireUnanswered = chat.backlog)
                    ?: return@withContext unavailable("prepare_message")
                if (!verifyEmptyReplyEditor(chat, first, reply, SecondaryReviewStage.BEFORE_INPUT) ||
                    !click(first.x, first.y, { inspectSecondaryReviewWindows(display, first.regions, true) == incoming.inspection })) {
                    return@withContext unavailable("prepare_focus_action")
                }
                delay(350)
                val focused = review.locateComposer(chat.window, chat.title, locateSend = false, allowPartialNickname = true)
                    ?: return@withContext unavailable("focused_composer")
                if (!verifyEmptyReplyEditor(chat, focused, reply, SecondaryReviewStage.AFTER_FOCUS) ||
                    activity() != chat.task || !available()) return@withContext unavailable("prepare_focus_review")
                val paste = control.pasteUnseen(pkg, reply, verifyDraft = true)
                if (paste.result != SecondaryPasteResult.SUBMITTED) {
                    return@withContext unavailable("prepare_input_action")
                }
                Log.i("SecondaryWechatReply", "draft_readback=${if (paste.draftVerified) "verified" else "unavailable"}")
                val focusedWindow = wechatWindow()?.takeIf { it.app.id == chat.window && activity() == chat.task }
                    ?: return@withContext unavailable("written_chat_window")
                if (focusedWindow.imeBounds.isNotEmpty()) {
                    if (!back()) return@withContext unavailable("dismiss_reply_keyboard")
                    val dismissed = withTimeoutOrNull(3_000L) {
                        while (true) {
                            if (activity() != chat.task) return@withTimeoutOrNull false
                            val current = wechatWindow()
                            if (current?.app?.id == chat.window && current.imeBounds.isEmpty()) return@withTimeoutOrNull true
                            delay(200)
                        }
                        @Suppress("UNREACHABLE_CODE")
                        false
                    }
                    if (dismissed != true) return@withContext unavailable("dismiss_reply_keyboard")
                    delay(350)
                }
                verifyPrepared(chat, hash, reply, paste.draftVerified, canRevealMessage = true)
            }

        private suspend fun verifyEmptyReplyEditor(
            chat: VerifiedChat, composer: WechatComposer, reply: String, stage: SecondaryReviewStage,
        ): Boolean {
            val details = SecondaryReviewDetails(stage, chat.title, reply, composer.x, composer.y)
            suspend fun confirmed(): Boolean =
                review.observe(chat.window, details, composer.regions, verifyComposer = true,
                    allowReplyEditorCrop = true) == SecondaryReviewResult.CONFIRMED

            if (confirmed()) return true
            if (review.failureReason != WechatReviewDiagnostic.INPUT_NOT_EMPTY.code) return false
            // Code security: take a fresh editor sample only in the same verified chat task.
            delay(700)
            if (!available() || activity() != chat.task) return false
            Log.i("SecondaryWechatReply", "stage=resample_empty_editor check=${stage.name}")
            return confirmed()
        }

        private suspend fun verifyPrepared(chat: VerifiedChat, hash: String, reply: String,
                                           draftVerified: Boolean, canRevealMessage: Boolean): Prepared? {
                val written = review.locateComposer(chat.window, chat.title, locateSend = true, allowPartialNickname = true)
                    ?: return unavailable("written_composer")
                val same = inspectSecondaryReviewWindows(display, written.regions, true)
                    ?: return unavailable("prepare_written_window")
                if (review.observe(chat.window, SecondaryReviewDetails(SecondaryReviewStage.BEFORE_SEND,
                        chat.title, reply, written.x, written.y), written.regions, verifyComposer = true,
                        draftReadbackVerified = draftVerified) != SecondaryReviewResult.CONFIRMED ||
                    activity() != chat.task || inspectSecondaryReviewWindows(display, written.regions, true) != same) {
                    return unavailable("prepare_send_review")
                }
                // Final visual proof includes the previously verified composer and send control.
                val finalIncoming = review.readReplyIncoming(control, display, chat.window, written, hash,
                    recordBeforeSend = true, requireUnanswered = chat.backlog, attempts = if (canRevealMessage) 1 else 3)
                if (finalIncoming == null) {
                    if (!canRevealMessage || !revealConversationTail(chat.task, chat.window, written, same)) {
                        return unavailable("prepare_final_incoming")
                    }
                    delay(650)
                    return verifyPrepared(chat, hash, reply, draftVerified, canRevealMessage = false)
                }
                if (finalIncoming.value != chat.message.text || finalIncoming.inspection != same) {
                    return unavailable("prepare_final_changed")
                }
                return Prepared(chat, written, same, finalIncoming.eventSequence, reply).also { replyReady = it }
            }

        private suspend fun revealConversationTail(chat: SecondaryWechatActivity, window: Int, composer: WechatComposer,
                                                   observed: SecondaryReviewInspection): Boolean {
            if (activity() != chat || control.activeDisplayId() != display ||
                observed.app.id != window || observed.imeBounds.isNotEmpty()) return false
            val app = observed.app.bounds
            val width = app.right - app.left
            val x = app.left + width / 2
            val start = composer.regions.draft.top - width / 6
            val end = composer.regions.title.bottom + width / 6
            if (start - end < width / 3 || !app.contains(ReviewRect(x, end, x + 1, start + 1))) return false
            val accepted = withContext(Dispatchers.Main.immediate) {
                val owner = lease ?: return@withContext null
                if (!available() || inspectSecondaryReviewWindows(display, composer.regions, true) != observed) {
                    return@withContext null
                }
                CompletableDeferred<Boolean>().also { completion ->
                    owner.dispatch<Boolean>({ callback ->
                        GestureController().swipe(x, start, x, end, 480, callback, display)
                    }) { completion.complete(it) }
                }
            } ?: return false
            return (withTimeoutOrNull(3_000L) { accepted.await() } == true).also {
                if (it) Log.i("SecondaryWechatReply", "stage=conversation_tail_revealed")
            }
        }

        /** Called on Main while holding the rule mutation lock. */
        override fun validateAndSubmit(prepared: PreparedWechatReply): SecondaryWechatSubmit {
            val item = replyReady?.takeIf { it === prepared && !it.dispatched } ?: return SecondaryWechatSubmit.CHANGED
            val exclusive = lease ?: return SecondaryWechatSubmit.CHANGED
            val window = inspectSecondaryReviewWindows(display, item.composer.regions, true)
            val events = AccessibilityUiEventClock.snapshot()
            if (!available() || display <= Display.DEFAULT_DISPLAY || window != item.window ||
                !events.available || events.sequence != item.eventSequence) return SecondaryWechatSubmit.CHANGED
            item.dispatched = true
            exclusive.dispatch<Boolean>({ callback ->
                GestureController().click(item.composer.x, item.composer.y, callback, display)
            }) { item.result.complete(it) }
            return SecondaryWechatSubmit.SUBMITTED
        }

        override suspend fun confirmSubmission(prepared: PreparedWechatReply): Boolean = withContext(control) {
            val item = replyReady?.takeIf { it === prepared && it.dispatched } ?: return@withContext false
            if (withTimeoutOrNull(5_000L) { item.result.await() } != true) return@withContext false
            delay(500)
            suspend fun confirm(attempts: Int): Boolean = activity() == item.chat.task &&
                review.confirmAutomaticReply(control, display, item.chat.window,
                    item.chat.title, item.chat.message.text, item.reply, attempts) && activity() == item.chat.task
            if (confirm(attempts = 1)) return@withContext true
            // The outgoing bubble can be below the viewport after the editor shrinks.
            val composer = review.locateComposer(item.chat.window, item.chat.title, locateSend = false,
                allowPartialNickname = true) ?: return@withContext false
            val window = inspectSecondaryReviewWindows(display, composer.regions, true) ?: return@withContext false
            if (!revealConversationTail(item.chat.task, item.chat.window, composer, window)) return@withContext false
            delay(700)
            confirm(attempts = 2)
        }

        override suspend fun close() {
            review.clear()
            verified = null
            replyReady = null
            try {
                control.close()
            } finally {
                lease?.close()
                lease = null
            }
        }

        private suspend fun activity(): SecondaryWechatActivity? =
            readWechatActivityRows(adb)?.let { currentSecondaryWechatActivity(it, display, userId) }

        private suspend fun awaitActivity(page: SecondaryWechatPage? = null, taskId: Int? = null): SecondaryWechatActivity? =
            withTimeoutOrNull(5_000L) {
                var current = activity()
                while (current == null || (page != null && current.page != page) ||
                    (taskId != null && current.taskId != taskId)) {
                    delay(200)
                    current = activity()
                }
                current
            }

        private fun wechatWindow(): SecondaryReviewInspection? =
            inspectSecondaryReviewWindows(display, null, allowEmptyWechat = true)?.takeIf { it.app.packageName == pkg }

        private suspend fun awaitWechatWindow(): SecondaryReviewInspection? = withTimeoutOrNull(3_000L) {
            var window = wechatWindow()
            while (window == null) {
                delay(200)
                window = wechatWindow()
            }
            window
        }

        private fun SecondaryWechatVisualProof<*>.matchesWindow(): Boolean = wechatWindow() == inspection

        private suspend fun back(): Boolean =
            available() && control.activeDisplayId() == display && wechatWindow() != null && control.pressKey(KeyEvent.KEYCODE_BACK)

        private suspend fun click(x: Int, y: Int, stillCurrent: () -> Boolean): Boolean {
            val point = ReviewRect(x, y, x + 1, y + 1)
            if (control.activeDisplayId() != display) return false
            val accepted = withContext(Dispatchers.Main.immediate) {
                val owner = lease ?: return@withContext null
                val window = wechatWindow() ?: return@withContext null
                if (!available() || !window.app.bounds.contains(point) || window.imeBounds.any { it.intersects(point) } ||
                    !stillCurrent()) return@withContext null
                CompletableDeferred<Boolean>().also { completion ->
                    owner.dispatch<Boolean>({ callback -> GestureController().click(x, y, callback, display) }) {
                        completion.complete(it)
                    }
                }
            } ?: return false
            return withTimeoutOrNull(5_000L) { accepted.await() } == true
        }

        private fun unavailable(stage: String): Nothing? {
            Log.i("SecondaryWechatReply", "stage=$stage")
            return null
        }
    }
}
