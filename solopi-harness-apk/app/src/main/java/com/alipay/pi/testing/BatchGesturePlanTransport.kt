package com.alipay.pi.testing

/** Builds the local ADB bootstrap for an experimental detached gesture helper. */
internal object BatchGesturePlanTransport {
    internal fun command(apk: String, target: String, sessionId: String): String {
        require(apk.matches(Regex("^/data/app/[A-Za-z0-9_+~=.\\-/]+/base\\.apk$")) && ".." !in apk)
        require(target.length <= 255 && target.matches(Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")))
        require(sessionId.matches(Regex("^[0-9a-f]{32}$")))
        val guard = "/data/local/tmp/pi-gesture-$sessionId"
        val script = """
            umask 077
            mkdir "$guard" || exit 1
            CLASSPATH="$apk" setsid app_process /system/bin com.alipay.pi.testing.BatchDetachedGesturePlanMain "$target" "$guard" </dev/null >/dev/null 2>&1 &
            tries=0
            while [ ! -f "$guard/ready" ] && [ "${'$'}tries" -lt 80 ]; do sleep 0.1; tries=${'$'}((tries + 1)); done
            [ -f "$guard/ready" ] || { rm -f "$guard/ready.tmp"; rmdir "$guard" 2>/dev/null; exit 1; }
            read -r port token < "$guard/ready" || exit 1
            case "${'$'}port" in *[!0-9]*|'') exit 1;; esac
            case "${'$'}token" in *[!0-9a-f]*|'') exit 1;; esac
            [ "${'$'}{#token}" -eq 64 ] || exit 1
            rm -f "$guard/ready"; rmdir "$guard" 2>/dev/null
            PI_GESTURE_TOKEN="${'$'}token" CLASSPATH="$apk" exec app_process /system/bin com.alipay.pi.testing.GestureSocketRelayMain "${'$'}port"
        """.trimIndent()
        require('\'' !in apk && '\'' !in target && '\'' !in guard)
        return "sh -c '${script.replace("'", "'\\''")}'"
    }
}
