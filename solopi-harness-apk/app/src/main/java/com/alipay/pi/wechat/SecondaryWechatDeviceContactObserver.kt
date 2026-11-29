package com.alipay.pi.wechat

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Display
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.LocalScreenOcr
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.AdbResult
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.service.notification.WeChatNotificationParser
import com.alipay.pi.testing.TestOperationGate
import com.alipay.pi.ui.chat.SecondaryWechatOcrReview
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** Reads a profile the user already opened in WeChat. The display helper restores the borrowed task. */
internal class SecondaryWechatDeviceContactObserver @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val adb: AdbManager,
    private val displays: SecondaryDisplayManager,
    private val operationGate: TestOperationGate,
    private val ocr: LocalScreenOcr,
) : SecondaryWechatContactObserver {
    override suspend fun observe(rule: WechatReplyRule): ObservedWechatContact? {
        val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return null
        if (Build.VERSION.SDK_INT < 34 || keyguard.isDeviceLocked ||
            AccessibilityCoreService.instance == null || !adb.isLocalConnected) return unavailable("prerequisites")
        val lease = operationGate.tryStartPhoneAction(blocksRecordingAndReplay = true) ?: return unavailable("busy")
        val control = DisplayControlContext(displays)
        val contact: ObservedWechatContact?
        val cleaned: Boolean
        try {
            contact = withTimeoutOrNull(50_000L) {
                val userId = Process.myUid() / 100_000
                // Code security: the helper can only read the user's already open profile, identified by its activity record.
                val chosen = readWechatActivityRows(adb)?.let { selectedWechatProfileActivity(it, userId) }
                    ?: return@withTimeoutOrNull unavailable("primary_profile")
                val display = control.displayId()
                val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(WeChatNotificationParser.PACKAGE_NAME)
                if (control.startActivity(launch) != 0) return@withTimeoutOrNull unavailable("borrow_task")

                val review = SecondaryWechatOcrReview(ocr)
                suspend fun profileOnSecondary() = readWechatActivityRows(adb)?.let { currentWechatProfileActivity(it, display, userId) }
                // A moved task may start resuming after the helper reports that it is visible.
                val profile = withTimeoutOrNull(5_000L) {
                    var profile = profileOnSecondary()
                    while (profile == null) {
                        delay(200)
                        profile = profileOnSecondary()
                    }
                    profile
                }
                if (profile != chosen) return@withTimeoutOrNull unavailable("secondary_profile")
                val observed = review.readContactProfile(control, display, rule.displayName, chosen.fromPrivateChat)
                    ?: return@withTimeoutOrNull null
                if (keyguard.isDeviceLocked || profileOnSecondary() != chosen) {
                    return@withTimeoutOrNull unavailable("profile_changed")
                }
                observed
            }
        } finally {
            cleaned = try {
                withContext(NonCancellable) { control.close() }
            } finally {
                lease.close()
            }
        }
        return if (cleaned) contact else unavailable("cleanup")
    }

    private fun unavailable(stage: String): Nothing? {
        // Code security: diagnostics carry only fixed stages and no captured profile data.
        Log.i("SecondaryWechatBinding", "stage=$stage")
        return null
    }

}

private const val ACTIVITIES = "dumpsys activity activities | grep -E " +
    "'^[[:space:]]*Display #[0-9]+|^[[:space:]]*(topResumedActivity|mResumedActivity)[[:space:]]*[:=]|" +
    "^[[:space:]]*\\* Hist[[:space:]]+#[0-9]+: ActivityRecord'"

internal suspend fun readWechatActivityRows(adb: AdbManager): String? = withTimeoutOrNull(2_500L) {
    adb.withStableConnection(localOnly = true) {
        (adb.executeShell(ACTIVITIES) as? AdbResult.Success)?.output
    }
}

/** Activity manager evidence is independent of whatever strings WeChat renders inside a conversation. */
internal data class WechatProfileActivity(val record: String, val taskId: Int, val fromPrivateChat: Boolean = false)

private val activityDisplay = Regex("""^\s*Display #(\d+)(?:\s|$)""")
private val resumedActivity = Regex("""^\s*(?:topResumedActivity|mResumedActivity)\s*[:=]\s*""")
private val historicalActivity = Regex("""^\s*\* Hist\s+#\d+:\s*""")
private val activityRecord = Regex(
    """^ActivityRecord\{([0-9a-fA-F]+)\s+u(\d+)\s+(\S+)\s+t(\d+)(?:[ }\t])""",
)
private val profileComponents = setOf(
    "com.tencent.mm/.plugin.profile.ui.ContactInfoUI",
    "com.tencent.mm/com.tencent.mm.plugin.profile.ui.ContactInfoUI",
)
private val privateChatComponents = setOf(
    "com.tencent.mm/.ui.SingleChatInfoUI",
    "com.tencent.mm/com.tencent.mm.ui.SingleChatInfoUI",
)

private data class WechatActivityRow(val record: String, val user: Int, val component: String, val taskId: Int)

private fun parseActivityRecord(line: String, prefix: Regex): WechatActivityRow? {
    val marker = prefix.find(line) ?: return null
    val (record, user, component, task) = activityRecord.find(line.substring(marker.range.last + 1))?.destructured
        ?: return null
    return WechatActivityRow(record, user.toIntOrNull() ?: return null, component, task.toIntOrNull() ?: return null)
}

private fun List<WechatActivityRow>.profileWithOrigin(profile: WechatActivityRow): WechatProfileActivity? {
    val taskHistory = filter { it.taskId == profile.taskId }
    if (taskHistory.firstOrNull() != profile) return null
    val origin = taskHistory.getOrNull(1)
    // Code security: this is Activity Manager history for the exact user and task, not a screen label.
    val privateChat = origin?.user == profile.user && origin.component in privateChatComponents
    return WechatProfileActivity(profile.record, profile.taskId, privateChat)
}

internal fun currentWechatProfileActivity(rows: String, displayId: Int, userId: Int): WechatProfileActivity? {
    val resumed = resumedWechatActivity(rows, displayId, userId) ?: return null
    if (resumed.component !in profileComponents) return null
    val history = activityRowsOnDisplay(rows, displayId).mapNotNull { parseActivityRecord(it, historicalActivity) }.toList()
    return history.profileWithOrigin(resumed)
}

internal enum class SecondaryWechatPage { CHAT_OR_LIST, PRIVATE_DETAILS, PROFILE }
internal data class SecondaryWechatActivity(val page: SecondaryWechatPage, val record: String, val taskId: Int)

internal fun currentSecondaryWechatActivity(rows: String, displayId: Int, userId: Int): SecondaryWechatActivity? {
    val resumed = resumedWechatActivity(rows, displayId, userId) ?: return null
    val page = when (resumed.component) {
        "com.tencent.mm/.ui.LauncherUI", "com.tencent.mm/com.tencent.mm.ui.LauncherUI",
        "com.tencent.mm/.ui.chatting.ChattingUI", "com.tencent.mm/com.tencent.mm.ui.chatting.ChattingUI" ->
            SecondaryWechatPage.CHAT_OR_LIST
        in privateChatComponents -> SecondaryWechatPage.PRIVATE_DETAILS
        in profileComponents -> SecondaryWechatPage.PROFILE
        else -> return null
    }
    return SecondaryWechatActivity(page, resumed.record, resumed.taskId)
}

private fun resumedWechatActivity(rows: String, displayId: Int, userId: Int): WechatActivityRow? {
    if (displayId <= Display.DEFAULT_DISPLAY) return null
    val resumed = activityRowsOnDisplay(rows, displayId).filter { resumedActivity.containsMatchIn(it) }.toList()
        .map { parseActivityRecord(it, resumedActivity) ?: return null }.distinct().singleOrNull() ?: return null
    return resumed.takeIf { it.user == userId && it.component.startsWith("com.tencent.mm/") }
}

internal fun selectedWechatProfileActivity(rows: String, userId: Int): WechatProfileActivity? {
    val history = activityRowsOnDisplay(rows, Display.DEFAULT_DISPLAY)
        .mapNotNull { parseActivityRecord(it, historicalActivity) }.toList()
    // In the activity dump, each task lists its history from top to bottom.
    val selected = history.distinctBy { it.taskId }
        .singleOrNull { it.user == userId && it.component in profileComponents } ?: return null
    return history.profileWithOrigin(selected)
}

private fun activityRowsOnDisplay(rows: String, displayId: Int): Sequence<String> =
    rows.lineSequence()
        .dropWhile { activityDisplay.find(it)?.groupValues?.get(1)?.toIntOrNull() != displayId }
        .drop(1)
        .takeWhile { !activityDisplay.containsMatchIn(it) }
