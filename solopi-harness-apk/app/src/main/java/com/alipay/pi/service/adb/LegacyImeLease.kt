package com.alipay.pi.service.adb

import com.flyfishxu.kadb.stream.AdbStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The shell restores the original IME on STOP, EOF, HUP, or termination. */
internal class LegacyImeLease private constructor(private val stream: AdbStream) : Closeable {
    private val io = Executors.newSingleThreadExecutor { Thread(it, "legacy-ime-lease").apply { isDaemon = true } }

    private fun exchange(send: String?, expected: String): Boolean = runCatching {
        io.submit<Boolean> {
            if (send != null) stream.sink.writeUtf8(send).writeByte('\n'.code).flush()
            stream.source.readUtf8LineStrict(80) == expected
        }.get(8, TimeUnit.SECONDS)
    }.getOrDefault(false)

    suspend fun start(): Boolean = withContext(Dispatchers.IO) { exchange(null, "READY") }
    suspend fun finish(): Boolean = withContext(Dispatchers.IO) { exchange("STOP", "RESTORED") }

    override fun close() {
        runCatching { stream.close() }
        io.shutdownNow()
    }

    companion object {
        internal suspend fun open(adb: AdbManager, packageName: String, expectedPrevious: String? = null): LegacyImeLease {
            require(packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")))
            require(expectedPrevious == null || expectedPrevious.matches(Regex("[A-Za-z0-9._]+/[A-Za-z0-9._]+")))
            val ours = "$packageName/.service.adb.LegacyReplayInputMethod"
            val watcher = """
                parent=${'$'}1; old=${'$'}2; ours=${'$'}3; was_enabled=${'$'}4; guard=${'$'}5; count=0
                : > "${'$'}guard/ready" || exit 1
                while kill -0 "${'$'}parent" 2>/dev/null && [ "${'$'}count" -lt 120 ]; do
                    sleep 1; count=${'$'}((count + 1))
                done
                if kill -0 "${'$'}parent" 2>/dev/null; then kill -TERM "${'$'}parent" 2>/dev/null; fi
                if [ -f "${'$'}guard/done" ]; then rm -f "${'$'}guard/ready" "${'$'}guard/done"; rmdir "${'$'}guard" 2>/dev/null; exit 0; fi
                current=${'$'}(settings get secure default_input_method)
                if [ "${'$'}current" = "${'$'}ours" ] && [ "${'$'}old" != "${'$'}ours" ]; then
                    ime set "${'$'}old" >/dev/null 2>&1
                fi
                current=${'$'}(settings get secure default_input_method)
                if [ "${'$'}was_enabled" = no ] && [ "${'$'}current" != "${'$'}ours" ]; then
                    ime disable "${'$'}ours" >/dev/null 2>&1
                fi
                rm -f "${'$'}guard/ready"; rmdir "${'$'}guard" 2>/dev/null
            """.trimIndent()
            val watchdogCode = android.util.Base64.encodeToString(watcher.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
            val guard = "/data/local/tmp/pi-ime-${java.util.UUID.randomUUID()}"
            val script = """
                ours="$ours"
                guard="$guard"
                umask 077; mkdir "${'$'}guard" || exit 1
                old=${'$'}(settings get secure default_input_method)
                printf "%s" "${'$'}old" | grep -Eq "^[A-Za-z0-9._]+/[A-Za-z0-9._]+${'$'}" || { rmdir "${'$'}guard"; exit 1; }
                ${if (expectedPrevious != null) "[ \"\u0024old\" = \"$expectedPrevious\" ] || { rmdir \"\u0024guard\"; exit 1; }" else ":"}
                was_enabled=no
                ime list -s | grep -Fx "${'$'}ours" >/dev/null && was_enabled=yes
                setsid sh -c "${'$'}(echo $watchdogCode | base64 -d)" watcher "${'$'}${'$'}" "${'$'}old" "${'$'}ours" "${'$'}was_enabled" "${'$'}guard" </dev/null >/dev/null 2>&1 &
                tries=0
                while [ ! -f "${'$'}guard/ready" ] && [ "${'$'}tries" -lt 50 ]; do sleep 0.1; tries=${'$'}((tries + 1)); done
                [ -f "${'$'}guard/ready" ] || { rmdir "${'$'}guard" 2>/dev/null; exit 1; }
                cleanup() {
                    ok=yes
                    current=${'$'}(settings get secure default_input_method)
                    if [ "${'$'}current" = "${'$'}ours" ] && [ "${'$'}old" != "${'$'}ours" ]; then
                        ime set "${'$'}old" >/dev/null 2>&1 || ok=no
                        [ "${'$'}(settings get secure default_input_method)" = "${'$'}old" ] || ok=no
                    fi
                    current=${'$'}(settings get secure default_input_method)
                    if [ "${'$'}was_enabled" = no ] && [ "${'$'}current" != "${'$'}ours" ]; then
                        ime disable "${'$'}ours" >/dev/null 2>&1 || ok=no
                        ime list -s | grep -Fx "${'$'}ours" >/dev/null && ok=no
                    fi
                    if [ "${'$'}ok" = yes ]; then
                        : > "${'$'}guard/done" && printf "RESTORED\n" || printf "RESTORE_ERROR\n"
                    else printf "RESTORE_ERROR\n"; fi
                }
                trap cleanup EXIT
                trap "exit 1" HUP TERM
                ime enable "${'$'}ours" >/dev/null 2>&1 || exit 1
                ime set "${'$'}ours" >/dev/null 2>&1 || exit 1
                [ "${'$'}(settings get secure default_input_method)" = "${'$'}ours" ] || exit 1
                printf "READY\n"
                while IFS= read -r line; do [ "${'$'}line" = STOP ] && break; done
            """.trimIndent()
            check('\'' !in script)
            return LegacyImeLease(adb.openHelperOnStableLocalConnection("sh -c '$script'"))
        }
    }
}
