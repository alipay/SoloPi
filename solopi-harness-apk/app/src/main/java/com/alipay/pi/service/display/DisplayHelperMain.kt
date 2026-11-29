/* Shell context setup adapted from scrcpy.
 * Copyright (C) 2018 Genymobile; Copyright (C) 2018-2024 Romain Vimont.
 * Licensed under the Apache License, Version 2.0: https://www.apache.org/licenses/LICENSE-2.0
 */
package com.alipay.pi.service.display

import android.annotation.SuppressLint
import android.app.Application
import android.app.ActivityOptions
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.KeyEvent
import android.view.InputDevice
import android.view.InputEvent
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Entrypoint executed by app_process under the local ADB shell UID. */
object DisplayHelperMain {
    @JvmStatic fun main(args: Array<String>) {
        if (args.size != 3 || Process.myUid() != 2000 || Build.VERSION.SDK_INT < 34) return
        val appUid = args[1].toIntOrNull() ?: return
        val nonce = System.`in`.bufferedReader().readLine()?.trim() ?: return
        Looper.prepareMainLooper()
        val context = shellContext()
        if (certificate(context, args[0]) != args[2]) return
        val service = DisplayHelper(context, appUid, args[0])
        if (!handoff(args[0], appUid, nonce, service)) return
        Handler(Looper.getMainLooper()).postDelayed({ service.exitIfUnused() }, 15_000)
        Looper.loop()
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
    private fun shellContext(): Context {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("currentActivityThread").invoke(null) ?: run {
            val created = at.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            at.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, created)
            at.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(created, true)
            runCatching {
                val cls = Class.forName("android.app.ConfigurationController")
                val internal = Class.forName("android.app.ActivityThreadInternal")
                at.getDeclaredField("mConfigurationController").apply { isAccessible = true }
                    .set(created, cls.getDeclaredConstructor(internal).apply { isAccessible = true }.newInstance(created))
            }
            val bindClass = Class.forName("android.app.ActivityThread\$AppBindData")
            val bind = bindClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            bindClass.getDeclaredField("appInfo").apply { isAccessible = true }
                .set(bind, ApplicationInfo().apply { packageName = "com.android.shell" })
            at.getDeclaredField("mBoundApplication").apply { isAccessible = true }.set(created, bind)
            created
        }
        val base = at.getDeclaredMethod("getSystemContext").invoke(thread) as Context
        val context = object : ContextWrapper(base) {
            override fun getPackageName() = "com.android.shell"
            override fun getOpPackageName() = "com.android.shell"
            override fun getApplicationContext(): Context = this
            override fun getAttributionSource(): AttributionSource = AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
        }
        if (at.getDeclaredField("mInitialApplication").apply { isAccessible = true }.get(thread) == null) {
            val app = Instrumentation.newApplication(Application::class.java, context)
            at.getDeclaredField("mInitialApplication").apply { isAccessible = true }.set(thread, app)
        }
        return context
    }

    @Suppress("DEPRECATION")
    private fun certificate(context: Context, pkg: String): String? = runCatching {
        val signatures = context.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners ?: return null
        signatures.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        }.sorted().joinToString(",")
    }.getOrNull()

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun handoff(pkg: String, appUid: Int, nonce: String, helper: IDisplayHelper): Boolean = runCatching {
        val authority = "$pkg.display-helper"
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
        val token = Binder()
        val userId = appUid / 100_000
        val holder = am.javaClass.getMethod("getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType,
            IBinder::class.java, String::class.java).invoke(am, authority, userId, token, "DisplayHelper") ?: return false
        try {
            val info = holder.javaClass.getField("info").get(holder) as? ProviderInfo ?: return false
            if (info.packageName != pkg || info.applicationInfo.uid != appUid) return false
            val provider = holder.javaClass.getField("provider").get(holder)!!
            val extras = Bundle().apply {
                putString("nonce", nonce); putBinder("helper", helper.asBinder()); putInt("pid", Process.myPid())
                putString("apk", System.getProperty("java.class.path"))
            }
            val call = provider.javaClass.methods.first { it.name == "call" && it.parameterTypes.size == 5 && it.parameterTypes[0] == AttributionSource::class.java }
            val caller = AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
            (call.invoke(provider, caller, authority, "attach", null, extras) as? Bundle)?.getBoolean("accepted") == true
        } finally {
            runCatching { am.javaClass.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java,
                Int::class.javaPrimitiveType).invoke(am, authority, token, userId) }
        }
    }.getOrDefault(false)
}

private class DisplayHelper(private val context: Context, private val appUid: Int, private val appPackage: String) : IDisplayHelper.Stub() {
    @SuppressLint("PrivateApi")
    private val manager = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
        .apply { isAccessible = true }.newInstance(context)
    private var display: VirtualDisplay? = null
    private var previousImePolicy: Int? = null
    private var client: IBinder? = null
    private val secondaryClipboard by lazy { SecondaryClipboard(context) }
    private data class ManagedTask(val task: DisplayTask, val target: String, val token: IBinder)
    private val borrowedTasks = LinkedHashMap<Int, ManagedTask>()
    private var takeoverTask: ManagedTask? = null
    private var lastTaskRestoreStatus = -1

    private fun taskBinder(token: Any?): IBinder? = try {
        token?.javaClass?.getMethod("asBinder")?.invoke(token) as? IBinder
    } catch (_: Exception) { null }

    private val taskManager: Any by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    }
    private val taskInfo: Class<*> by lazy { Class.forName("android.app.TaskInfo") }

    private data class TaskRow(val task: DisplayTask, val token: Any?, val topPackage: String?, val baseComponent: ComponentName?, val topComponent: ComponentName?)

    private fun tasks(): List<TaskRow> {
        val method = taskManager.javaClass.methods.first { it.name == "getTasks" && it.parameterTypes.size == 4 }
        val rows = method.invoke(taskManager, 500, false, false, Display.INVALID_DISPLAY) as? List<*>
            ?: error("Task list unavailable")
        return rows.filterNotNull().map { row ->
            val packages = listOf("baseActivity", "topActivity").mapNotNull {
                (taskInfo.getField(it).get(row) as? ComponentName)?.packageName
            }.toSet()
            TaskRow(DisplayTask(
                taskInfo.getField("taskId").getInt(row), taskInfo.getField("parentTaskId").getInt(row),
                taskInfo.getField("userId").getInt(row), taskInfo.getField("displayId").getInt(row),
                taskInfo.getField("isVisible").getBoolean(row), packages
            ), taskInfo.getField("token").get(row), (taskInfo.getField("topActivity").get(row) as? ComponentName)?.packageName,
                taskInfo.getField("baseActivity").get(row) as? ComponentName, taskInfo.getField("topActivity").get(row) as? ComponentName)
        }
    }

    /** -2 means the fixed fixture identity or task state could not be established; -1 means absent. */
    @Synchronized override fun fixtureTaskId(displayId: Int): Int {
        enforceCaller()
        if (display?.display?.displayId != displayId) return -2
        return try {
            val pm = context.packageManager
            val fixturePackage = "$appPackage.test"
            val fixture = ComponentName(fixturePackage, "com.alipay.pi.service.accessibility.SecondaryUnseenInputFixtureActivity")
            val app = pm.getApplicationInfo(appPackage, 0)
            val test = pm.getApplicationInfo(fixturePackage, 0)
            // Code security: only the signed instrumentation fixture can be inspected.
            if (app.uid != appUid || (app.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0 ||
                test.uid / 100_000 != appUid / 100_000 ||
                pm.checkSignatures(appPackage, fixturePackage) != PackageManager.SIGNATURE_MATCH ||
                pm.getInstrumentationInfo(ComponentName(fixturePackage, "androidx.test.runner.AndroidJUnitRunner"), 0).targetPackage != appPackage ||
                !pm.getActivityInfo(fixture, 0).exported) return -2
            val rows = tasks()
            if (rows.size >= 500) return -2
            val matches = rows.filter { fixturePackage in it.task.packages }
            if (matches.isEmpty()) return -1
            val row = matches.singleOrNull() ?: return -2
            if (row.task.userId != appUid / 100_000 || row.task.displayId != displayId ||
                row.baseComponent != fixture || row.topComponent != fixture) return -2
            row.task.id.takeIf { it >= 0 } ?: -2
        } catch (_: Throwable) { -2 }
    }

    @Synchronized override fun fixtureKey(displayId: Int, taskId: Int, keyCode: Int): Boolean {
        enforceCaller()
        if (taskId < 0 || keyCode !in setOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ENTER) ||
            fixtureTaskId(displayId) != taskId) return false
        return try {
            val row = tasks().singleOrNull { it.task.id == taskId } ?: return false
            if (!row.task.visible) return false
            val uid = context.packageManager.getApplicationInfo("$appPackage.test", 0).uid
            injectKey(displayId, uid, keyCode, 0)
        } catch (_: Throwable) { false }
    }

    @Synchronized override fun focusFixtureTask(displayId: Int): Boolean {
        enforceCaller()
        if (appPackage != "com.alipay.pi.isolated") return false
        val taskId = fixtureTaskId(displayId)
        if (taskId < 0) return false
        return runCatching {
            val row = tasks().singleOrNull { it.task.id == taskId } ?: return false
            if (!row.task.visible || row.task.displayId != displayId || fixtureTaskId(displayId) != taskId) return false
            taskManager.javaClass.getMethod("setFocusedTask", Int::class.javaPrimitiveType).invoke(taskManager, taskId)
            true
        }.getOrDefault(false)
    }

    private fun canMoveTasks(): Boolean = runCatching {
        val wct = Class.forName("android.window.WindowContainerTransaction")
        val token = Class.forName("android.window.WindowContainerToken")
        wct.getConstructor()
        wct.getMethod("setHidden", token, Boolean::class.javaPrimitiveType)
        wct.getMethod("reorder", token, Boolean::class.javaPrimitiveType)
        taskManager.javaClass.getMethod("moveRootTaskToDisplay", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        val controller = taskManager.javaClass.getMethod("getWindowOrganizerController").invoke(taskManager)!!
        controller.javaClass.methods.first { it.name == "applyTransaction" && it.parameterTypes.size == 1 }
        true
    }.getOrDefault(false)

    private fun transaction(token: Any, hide: Boolean?, reorder: Boolean? = null): Boolean = runCatching {
        val wctClass = Class.forName("android.window.WindowContainerTransaction")
        val tokenClass = Class.forName("android.window.WindowContainerToken")
        val wct = wctClass.getConstructor().newInstance()
        if (reorder != null) wctClass.getMethod("reorder", tokenClass, Boolean::class.javaPrimitiveType).invoke(wct, token, reorder)
        if (hide != null) wctClass.getMethod("setHidden", tokenClass, Boolean::class.javaPrimitiveType).invoke(wct, token, hide)
        val controller = taskManager.javaClass.getMethod("getWindowOrganizerController").invoke(taskManager)!!
        controller.javaClass.methods.first { it.name == "applyTransaction" && it.parameterTypes.size == 1 }.invoke(controller, wct)
        true
    }.getOrDefault(false)

    private fun moveTask(id: Int, displayId: Int): Boolean = runCatching {
        taskManager.javaClass.getMethod("moveRootTaskToDisplay", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(taskManager, id, displayId)
        true
    }.getOrDefault(false)

    @Synchronized override fun pinTakeoverTask(displayId: Int): Boolean {
        enforceCaller()
        if (display?.display?.displayId != displayId || takeoverTask != null || !canMoveTasks()) return false
        return runCatching {
            val rows = tasks()
            if (rows.size >= 500) return false
            val top = rows.singleOrNull { it.task.displayId == displayId && it.task.visible } ?: return false
            val owned = borrowedTasks[top.task.id] ?: return false
            if (!matchesTakeoverTask(top, owned, displayId)) return false
            takeoverTask = owned
            true
        }.getOrDefault(false)
    }

    // Code security: never accept a task ID, package or destination from a model or notification.
    private fun matchesTakeoverTask(row: TaskRow, owned: ManagedTask, source: Int): Boolean =
        row.task.id == owned.task.id && row.task.parentId == -1 &&
            row.task.userId == appUid / 100_000 && row.task.displayId == source &&
            row.baseComponent?.packageName == owned.target && row.topPackage == owned.target &&
            row.task.packages == setOf(owned.target) &&
            owned.target != appPackage && BackgroundTaskPolicy.sameTaskToken(owned.token, taskBinder(row.token))

    /** 0: rejected before moving, 1: observed on destination, 2: outcome not proven. */
    @Synchronized override fun transferTakeoverTask(displayId: Int, toUser: Boolean): Int {
        enforceCaller()
        if (display?.display?.displayId != displayId) return 0
        val owned = takeoverTask ?: return 0
        val source = if (toUser) displayId else Display.DEFAULT_DISPLAY
        val destination = if (toUser) Display.DEFAULT_DISPLAY else displayId
        val issue = runCatching {
            val rows = tasks()
            if (rows.size >= 500) return 0
            val row = rows.singleOrNull { it.task.id == owned.task.id } ?: return 0
            if (!matchesTakeoverTask(row, owned, source) || (toUser && (!row.task.visible ||
                    rows.count { it.task.displayId == source && it.task.visible } != 1))) return 0
            row
        }.getOrElse { return 0 }
        if (!moveTask(issue.task.id, destination)) return 2
        // Move the existing task to front without relaunching or replacing its Activity.
        val token = issue.token ?: return 2
        if (!transaction(token, hide = null, reorder = true)) return 2
        return runCatching {
            repeat(25) {
                val rows = tasks()
                if (rows.size >= 500) return 2
                val row = rows.singleOrNull { it.task.id == issue.task.id } ?: return 2
                if (matchesTakeoverTask(row, owned, destination) && row.task.visible &&
                    rows.firstOrNull { it.task.displayId == destination && it.task.visible }?.task?.id == row.task.id) return 1
                SystemClock.sleep(50)
            }
            2
        }.getOrDefault(2)
    }

    @Synchronized override fun forgetTakeoverTask(displayId: Int) {
        enforceCaller()
        if (display?.display?.displayId == displayId) takeoverTask = null
    }

    private fun restoreBorrowed(displayId: Int): Int {
        if (borrowedTasks.isEmpty()) return 0
        var allRestored = true
        for ((id, entry) in borrowedTasks) {
            val restored = runCatching {
                val current = tasks().singleOrNull { it.task.id == id } ?: return@runCatching false
                // The same task already returned to the user; leave it at the current z-order.
                if (takeoverTask?.token == entry.token && matchesTakeoverTask(current, entry, Display.DEFAULT_DISPLAY)) {
                    return@runCatching true
                }
                if (!BackgroundTaskPolicy.canRestore(entry.task, current.task, displayId) || entry.target !in current.task.packages ||
                    !BackgroundTaskPolicy.sameTaskToken(entry.token, taskBinder(current.token))) return@runCatching false
                val token = current.token ?: run {
                    Log.w("DisplayHelper", "Cannot restore borrowed task: task token unavailable")
                    return@runCatching false
                }
                if (!transaction(token, hide = true)) {
                    Log.w("DisplayHelper", "Cannot restore borrowed task: hiding failed")
                    return@runCatching false
                }
                if (!moveTask(id, Display.DEFAULT_DISPLAY)) {
                    val unhidden = transaction(token, hide = false)
                    Log.w("DisplayHelper", if (unhidden) "Cannot restore borrowed task: move failed" else "Cannot restore borrowed task: move and unhide failed")
                    return@runCatching false
                }
                if (!transaction(token, hide = false, reorder = false)) {
                    val unhidden = transaction(token, hide = false)
                    Log.w("DisplayHelper", if (unhidden) "Restored borrowed task but could not move it behind other tasks" else "Borrowed task remains hidden after restore")
                    return@runCatching false
                }
                repeat(20) {
                    val row = tasks().singleOrNull { it.task.id == id }
                    if (row != null && row.task.userId == entry.task.userId && row.task.displayId == Display.DEFAULT_DISPLAY &&
                        !row.task.visible && entry.target in row.task.packages && BackgroundTaskPolicy.sameTaskToken(entry.token, taskBinder(row.token)))
                        return@runCatching true
                    SystemClock.sleep(50)
                }
                false
            }.onFailure { Log.w("DisplayHelper", "Cannot restore borrowed task: task inspection failed") }.getOrDefault(false)
            if (!restored) allRestored = false
        }
        borrowedTasks.clear()
        return if (allRestored) 1 else 2
    }

    private fun closeDisplay() {
        val active = display ?: return
        runCatching { secondaryClipboard.restore() }
        lastTaskRestoreStatus = restoreBorrowed(active.display.displayId)
        takeoverTask = null
        restoreImePolicy(active.display.displayId)
        active.release()
        display = null
    }

    override fun identity() = intArrayOf(Process.myUid(), Process.myPid())
    @Synchronized fun exitIfUnused() { if (display == null) exitProcess(0) }

    @Synchronized override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int, client: IBinder, allowTopFocus: Boolean, displayName: String): Int {
        enforceCaller()
        check(display == null && width in 1..4096 && height in 1..4096 && dpi in 1..1000)
        lastTaskRestoreStatus = -1
        check(Regex("solopi-agent-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(displayName))
        client.linkToDeath({ synchronized(this) { closeDisplay() }; exitProcess(0) }, 0)
        this.client = client
        val flags = secondaryDisplayFlags(allowTopFocus)
        display = manager.createVirtualDisplay(displayName, width, height, dpi, surface, flags)
        val displayId = requireNotNull(display).display.displayId
        setLocalImePolicy(displayId)
        return displayId
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun setLocalImePolicy(displayId: Int) {
        runCatching {
            val windowManager = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null)
            val getPolicy = windowManager.javaClass.getMethod("getDisplayImePolicy", Int::class.java)
            val setPolicy = windowManager.javaClass.getMethod("setDisplayImePolicy", Int::class.java, Int::class.java)
            previousImePolicy = getPolicy.invoke(windowManager, displayId) as Int
            setPolicy.invoke(windowManager, displayId, 0) // DISPLAY_IME_POLICY_LOCAL
            check(getPolicy.invoke(windowManager, displayId) == 0) { "IME policy was not applied" }
            Log.i("DisplayHelper", "Local IME policy applied to secondary display")
        }.onFailure { Log.w("DisplayHelper", "Could not set local IME policy for secondary display", it) }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun restoreImePolicy(displayId: Int) {
        val previous = previousImePolicy ?: return
        previousImePolicy = null
        runCatching {
            val windowManager = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null)
            windowManager.javaClass.getMethod("setDisplayImePolicy", Int::class.java, Int::class.java)
                .invoke(windowManager, displayId, previous)
            check(windowManager.javaClass.getMethod("getDisplayImePolicy", Int::class.java)
                .invoke(windowManager, displayId) == previous) { "IME policy was not restored" }
            Log.i("DisplayHelper", "Secondary display IME policy restored")
        }.onFailure { Log.w("DisplayHelper", "Could not restore secondary display IME policy", it) }
    }

    @Synchronized override fun releaseDisplay(displayId: Int) {
        enforceCaller()
        if (display?.display?.displayId == displayId) closeDisplay()
    }

    @Synchronized override fun taskRestoreStatus(): Int { enforceCaller(); return lastTaskRestoreStatus }

    @Synchronized override fun releaseOwnedDisplay() {
        enforceCaller()
        closeDisplay()
    }

    @Synchronized override fun pressKey(displayId: Int, keyCode: Int): Boolean {
        enforceCaller()
        if (display?.display?.displayId != displayId || keyCode !in setOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ENTER)) return false
        val process = try { ProcessBuilder("input", "-d", displayId.toString(), "keyevent", keyCode.toString()).start() }
            catch (_: Exception) { return false }
        return try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) false else process.exitValue() == 0
        } finally { process.destroy() }
    }

    /** Status and Ctrl+V start time. WeChat may also request an exact draft readback. */
    @Synchronized override fun pasteText(displayId: Int, targetPackage: String, text: String, verifyDraft: Boolean): LongArray {
        enforceCaller()
        if (displayId <= Display.DEFAULT_DISPLAY || display?.display?.displayId != displayId ||
            targetPackage.isBlank() || targetPackage.length > 255 || text.isEmpty() || text.length > 4_000 ||
            (verifyDraft && targetPackage != "com.tencent.mm")) return longArrayOf(0L, 0L)
        val targetUid = try {
            context.packageManager.getApplicationInfo(targetPackage, 0).uid.takeIf {
                it / 100_000 == appUid / 100_000 && it % 100_000 >= 10_000
            } ?: return longArrayOf(0L, 0L)
        } catch (_: Exception) { return longArrayOf(0L, 0L) }
        fun targetIsCurrent(): Boolean = runCatching {
            val visible = tasks().filter { it.task.displayId == displayId && it.task.visible }
            visible.size == 1 && visible.single().task.userId == appUid / 100_000 &&
                visible.single().topPackage == targetPackage
        }.getOrDefault(false)
        if (!targetIsCurrent()) return longArrayOf(0L, 0L)
        var attempted = false
        var submitted = false
        var unavailable = false
        var restored = false
        var startedAtNanos = 0L
        var draftMatches: Boolean? = null
        try {
            if (!secondaryClipboard.begin(text)) {
                unavailable = true
            } else if (targetIsCurrent()) {
                attempted = true
                if (injectCtrlKey(displayId, targetUid, KeyEvent.KEYCODE_A) && targetIsCurrent() && secondaryClipboard.stillOurs()) {
                    startedAtNanos = System.nanoTime()
                    submitted = injectCtrlKey(displayId, targetUid, KeyEvent.KEYCODE_V) && secondaryClipboard.stillOurs()
                    // Some editors consume paste after the input event callback returns.
                    if (submitted) {
                        SystemClock.sleep(1_500L)
                        val clipboardOwned = secondaryClipboard.stillOurs()
                        submitted = targetIsCurrent() && (clipboardOwned || verifyDraft)
                        if (verifyDraft && !submitted) {
                            Log.i("SecondaryWechatReply", "paste_check=target_changed")
                        } else if (verifyDraft && !clipboardOwned) {
                            // Code security: skip clipboard readback. The caller must prove the exact draft on screen.
                            Log.i("SecondaryWechatReply", "paste_check=review_visual_draft")
                        }
                        if (submitted && verifyDraft && clipboardOwned &&
                            secondaryClipboard.expectCopyFrom(targetPackage)) {
                            if (injectCtrlKey(displayId, targetUid, KeyEvent.KEYCODE_A) && targetIsCurrent() &&
                                secondaryClipboard.stillOurs() &&
                                injectCtrlKey(displayId, targetUid, KeyEvent.KEYCODE_C)) {
                                SystemClock.sleep(350L)
                                draftMatches = secondaryClipboard.copiedTextMatches(text)
                            }
                            if (!targetIsCurrent() || !injectKey(displayId, targetUid, KeyEvent.KEYCODE_DPAD_RIGHT, 0)) {
                                submitted = false
                            }
                        }
                    }
                }
            } else {
                unavailable = true
            }
        } catch (_: Exception) {
            // The clipboard or input service may have acted before the exception.
            attempted = true
        } finally {
            restored = runCatching { secondaryClipboard.restore() }.getOrDefault(false)
        }
        if (verifyDraft && !restored) Log.i("SecondaryWechatReply", "paste_check=clipboard_restore_unconfirmed")
        val status = when {
            !restored -> 2L
            draftMatches == false -> 2L
            submitted && startedAtNanos > 0L && draftMatches == true -> 3L
            submitted && startedAtNanos > 0L -> 1L
            unavailable && !attempted -> 0L
            else -> 2L
        }
        return longArrayOf(status, if (status == 1L || status == 3L) startedAtNanos else 0L)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun injectCtrlKey(displayId: Int, targetUid: Int, keyCode: Int): Boolean {
        if (keyCode != KeyEvent.KEYCODE_A && keyCode != KeyEvent.KEYCODE_V && keyCode != KeyEvent.KEYCODE_C) return false
        return injectKey(displayId, targetUid, keyCode, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun injectKey(displayId: Int, targetUid: Int, keyCode: Int, meta: Int): Boolean {
        return try {
            val manager = Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
            val inject = manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0,
                meta, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
            val up = KeyEvent.changeAction(down, KeyEvent.ACTION_UP)
            val displaySetter = InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            displaySetter.invoke(down, displayId)
            displaySetter.invoke(up, displayId)
            var downAccepted = false
            var upAccepted = false
            try {
                downAccepted = inject.invoke(manager, down, 2, targetUid) as Boolean
            } finally {
                upAccepted = runCatching { inject.invoke(manager, up, 2, targetUid) as Boolean }.getOrDefault(false)
            }
            downAccepted && upAccepted
        } catch (_: Exception) { false }
    }

    @Synchronized override fun startActivity(displayId: Int, requested: Intent): Int {
        enforceCaller()
        if (display?.display?.displayId != displayId) return 3
        if (requested.action !in setOf(Intent.ACTION_MAIN, Intent.ACTION_VIEW) || requested.selector != null || requested.clipData != null) return 2
        return try {
            // Resolve only a single explicit target and discard caller-supplied extras and grant flags.
            val clean = Intent(requested.action, requested.data).apply {
                requested.categories?.forEach(::addCategory)
                requested.`package`?.let(::setPackage)
                requested.component?.let(::setComponent)
            }
            val targets = context.packageManager.queryIntentActivities(clean, 0).mapNotNull { it.activityInfo }
                .map { ComponentName(it.packageName, it.name) }.distinct()
            if (targets.size != 1) return 2
            val target = targets.single()
            val rows = tasks()
            val currentUser = appUid / 100_000
            val launcher = requested.action == Intent.ACTION_MAIN && requested.hasCategory(Intent.CATEGORY_LAUNCHER)
            when (val decision = BackgroundTaskPolicy.decide(rows.map { it.task }, target.packageName, currentUser, displayId, launcher)) {
                BackgroundTaskPolicy.Decision.Blocked -> return 1
                is BackgroundTaskPolicy.Decision.Move -> {
                    if (!canMoveTasks()) return 3
                    val row = rows.single { it.task.id == decision.task.id }
                    val taskToken = taskBinder(row.token) ?: return 3
                    val latest = tasks()
                    if (BackgroundTaskPolicy.decide(latest.map { it.task }, target.packageName, currentUser, displayId, true) != decision) return 1
                    // Remember the exact user task before moving it; teardown only restores this identity.
                    borrowedTasks[row.task.id] = ManagedTask(row.task, target.packageName, taskToken)
                    if (!moveTask(row.task.id, displayId)) return 3
                    repeat(30) {
                        val current = tasks().singleOrNull { it.task.id == row.task.id }
                        if (current != null && BackgroundTaskPolicy.canRestore(row.task, current.task, displayId) && current.topPackage == target.packageName && current.task.visible) return 0
                        SystemClock.sleep(100)
                    }
                    return 3
                }
                BackgroundTaskPolicy.Decision.NewTask -> Unit
            }
            clean.component = target
            clean.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
            val launch = taskManager.javaClass.methods.first { it.name == "startActivityAsUser" && it.parameterTypes.size == 12 }
            val result = launch.invoke(taskManager, null, "com.android.shell", null, clean, null, null, null, 0, 0, null, options, -2) as Int
            if (result < 0) return 3
            repeat(30) {
                val current = tasks()
                val first = current.firstOrNull { it.task.displayId == displayId && it.task.visible }
                if (first != null && first.task.userId == currentUser && first.topPackage == target.packageName) {
                    BackgroundTaskPolicy.newTaskForCleanup(rows.map { it.task }, current.map { it.task },
                        target.packageName, currentUser, displayId)?.let { task ->
                        val token = current.singleOrNull { it.task.id == task.id }?.token
                        taskBinder(token)?.let { borrowedTasks[task.id] = ManagedTask(task, target.packageName, it) }
                    }
                    return 0
                }
                SystemClock.sleep(100)
            }
            3
        } catch (_: Throwable) { 3 }
    }

    @Synchronized override fun shutdown() { enforceCaller(); closeDisplay(); exitProcess(0) }
    private fun enforceCaller() { check(Binder.getCallingUid() == appUid) { "Unauthorized caller" } }
}
