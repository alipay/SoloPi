package com.alipay.pi.testing

import android.annotation.SuppressLint
import android.content.ComponentName
import android.os.Build
import android.os.Process
import java.security.MessageDigest

/** Shell-only task inspection, shared by the local probe and peer input helper. */
internal object LiveForegroundActivity {
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    fun digestFor(target: String): String? = runCatching {
        if (Process.myUid() != 2000) return null
        val type = Class.forName(if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)
            "android.app.ActivityManager" else "android.app.ActivityTaskManager")
        val manager = type.getMethod("getService").invoke(null) ?: return null
        val method = manager.javaClass.methods.firstOrNull { candidate ->
            candidate.name == "getTasks" && candidate.parameterTypes.size in 1..4 &&
                candidate.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType &&
                candidate.parameterTypes.drop(1).all { it == Boolean::class.javaPrimitiveType || it == Int::class.javaPrimitiveType }
        } ?: return null
        val args = method.parameterTypes.mapIndexed { index, parameter ->
            (if (index == 0) 1 else if (parameter == Boolean::class.javaPrimitiveType) false else 0) as Any
        }.toTypedArray()
        val task = (method.invoke(manager, *args) as? List<*>)?.singleOrNull() ?: return null
        val component = task.javaClass.getField("topActivity").get(task) as? ComponentName ?: return null
        if (component.packageName != target) return null
        digest(component.flattenToString())
    }.getOrNull()

    internal fun digest(component: String): String = MessageDigest.getInstance("SHA-256")
        .digest(component.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
