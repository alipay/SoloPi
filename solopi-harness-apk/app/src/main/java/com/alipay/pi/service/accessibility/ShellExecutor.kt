package com.alipay.pi.service.accessibility

import android.util.Log
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Lightweight shell command executor for phone automation fallback.
 *
 * When the accessibility service is not available, this executor runs
 * Android shell commands via [Runtime.exec] as a fallback:
 * - `input tap/swipe/keyevent` for gestures
 * - `uiautomator dump` for UI tree
 * - `screencap` for screenshots
 * - `am start/monkey` for app launching
 *
 * Note: These commands require the app to run as shell/root or on a
 * userdebug/eng build. On production user builds without root, the
 * shell fallback will report errors and the accessibility service must
 * be used instead.
 */
object ShellExecutor {

    private const val TAG = "ShellExecutor"
    private const val SHELL_TIMEOUT_MS = 10_000L

    /**
     * Execute a shell command and return the output.
     * @param command The shell command to execute
     * @return ShellResult with success/failure and output
     */
    suspend fun execute(command: String, redactCommand: Boolean = false): ShellResult = withContext(Dispatchers.IO) {
        try {
            val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()

            val stdoutReader = Thread {
                try {
                    process.inputStream.copyTo(stdout)
                } catch (e: Exception) {
                    Log.w(TAG, "Error reading stdout", e)
                }
            }
            val stderrReader = Thread {
                try {
                    process.errorStream.copyTo(stderr)
                } catch (e: Exception) {
                    Log.w(TAG, "Error reading stderr", e)
                }
            }

            stdoutReader.start()
            stderrReader.start()

            val finished = process.waitFor(SHELL_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@withContext ShellResult(false, "", if (redactCommand) "Command timed out" else "Command timed out: $command")
            }

            stdoutReader.join(1000)
            stderrReader.join(1000)

            val exitCode = process.exitValue()
            val output = stdout.toString("UTF-8").trim()
            val error = stderr.toString("UTF-8").trim()

            if (exitCode == 0) {
                if (!redactCommand) Log.d(TAG, "Shell OK: $command -> ${output.take(200)}")
                ShellResult(true, output, error)
            } else {
                if (redactCommand) Log.w(TAG, "Shell command failed ($exitCode)") else Log.w(TAG, "Shell FAIL ($exitCode): $command -> $error")
                ShellResult(false, output, "Exit code $exitCode: $error")
            }
        } catch (e: Exception) {
            if (redactCommand) Log.e(TAG, "Shell command failed") else Log.e(TAG, "Shell exception: $command", e)
            ShellResult(false, "", e.message ?: "Shell execution failed")
        }
    }

    // --- Gesture Commands ---

    suspend fun click(x: Int, y: Int): String {
        val result = execute("input tap $x $y")
        return resultJson(result.success, if (result.success) "Clicked ($x, $y) via shell" else "Shell click failed: ${result.error}", "shell")
    }

    suspend fun longClick(x: Int, y: Int, durationMs: Long = 500): String {
        // input swipe with same start/end point acts as long press
        val result = execute("input swipe $x $y $x $y $durationMs")
        return resultJson(result.success, if (result.success) "Long clicked ($x, $y) ${durationMs}ms via shell" else "Shell long click failed: ${result.error}", "shell")
    }

    suspend fun swipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long = 300): String {
        val result = execute("input swipe $startX $startY $endX $endY $durationMs")
        return resultJson(result.success, if (result.success) "Swiped ($startX,$startY)->($endX,$endY) via shell" else "Shell swipe failed: ${result.error}", "shell")
    }

    // --- Key Events ---

    suspend fun pressBack(): String {
        val result = execute("input keyevent 4")
        return resultJson(result.success, if (result.success) "Pressed back via shell" else "Shell press back failed: ${result.error}", "shell")
    }

    suspend fun pressHome(): String {
        val result = execute("input keyevent 3")
        return resultJson(result.success, if (result.success) "Pressed home via shell" else "Shell press home failed: ${result.error}", "shell")
    }

    suspend fun pressRecents(): String {
        val result = execute("input keyevent 187")
        return resultJson(result.success, if (result.success) "Pressed recents via shell" else "Shell press recents failed: ${result.error}", "shell")
    }

    // --- Text Input ---

    suspend fun inputText(text: String): String {
        // Set clipboard via am broadcast, then paste via keyevent
        val escaped = text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("'", "\\'")
            .replace("$", "\\$")
            .replace("`", "\\`")

        // Try clipboard broadcast + paste first
        val clipResult = execute("am broadcast -a com.alipay.pi.SET_CLIPBOARD --es text \"$escaped\"")
        if (clipResult.success) {
            val pasteResult = execute("input keyevent 279") // KEYCODE_PASTE
            if (pasteResult.success) {
                return resultJson(true, "Input text via shell (clipboard paste)", "shell")
            }
        }

        // Fallback: use input text (limited to ASCII)
        val inputEscaped = text
            .replace(" ", "%s")
            .replace("&", "\\&")
            .replace("<", "\\<")
            .replace(">", "\\>")
            .replace("(", "\\(")
            .replace(")", "\\)")
            .replace("|", "\\|")
            .replace(";", "\\;")
            .replace("\"", "\\\"")
            .replace("'", "\\'")
            .replace("$", "\\$")
        val inputResult = execute("input text $inputEscaped")
        return resultJson(inputResult.success, if (inputResult.success) "Input text via shell (input text)" else "Shell input text failed: ${inputResult.error}", "shell")
    }

    // --- App Management ---

    suspend fun openApp(packageName: String): String {
        // Try monkey first (auto-resolves launch activity)
        val monkeyResult = execute("monkey -p $packageName -c android.intent.category.LAUNCHER 1")
        if (monkeyResult.success && !monkeyResult.output.contains("Error", ignoreCase = true)) {
            return resultJson(true, "Opened app $packageName via shell (monkey)", "shell")
        }

        // Fallback: resolve launch activity and am start
        val resolveResult = execute("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $packageName 2>/dev/null | tail -1")
        val component = resolveResult.output.trim()
        if (component.contains("/")) {
            val startResult = execute("am start -n $component")
            if (startResult.success) {
                return resultJson(true, "Opened app $packageName via shell (am start -n)", "shell")
            }
        }

        // Last fallback: am start with category
        val startResult = execute("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $packageName")
        return resultJson(startResult.success, if (startResult.success) "Opened app $packageName via shell (am start)" else "Shell open app failed: ${startResult.error}", "shell")
    }

    // --- UI Tree ---

    suspend fun getUiTree(compressed: Boolean = false): String {
        val result = execute("uiautomator dump ${if (compressed) "--compressed " else ""}/dev/tty 2>/dev/null")
        return if (result.success && result.output.startsWith("<")) {
            resultJson(true, result.output, "shell")
        } else {
            resultJson(false, "Shell UI dump failed: ${result.error}", "shell")
        }
    }

    // --- Screenshot ---

    suspend fun takeScreenshot(): String {
        val result = execute("screencap -p 2>/dev/null | base64")
        return if (result.success && result.output.isNotEmpty()) {
            resultJson(true, "data:image/png;base64,${result.output}", "shell")
        } else {
            // Fallback: save to temp file then read
            val tmpPath = "/data/local/tmp/pi_screenshot.png"
            val capResult = execute("screencap -p $tmpPath")
            if (capResult.success) {
                val base64Result = execute("base64 $tmpPath")
                execute("rm -f $tmpPath") // cleanup
                if (base64Result.success && base64Result.output.isNotEmpty()) {
                    resultJson(true, "data:image/png;base64,${base64Result.output}", "shell")
                } else {
                    resultJson(false, "Shell screenshot base64 failed", "shell")
                }
            } else {
                resultJson(false, "Shell screencap failed: ${capResult.error}", "shell")
            }
        }
    }

    // --- Helpers ---

    private fun resultJson(success: Boolean, message: String, method: String): String {
        val json = JsonObject()
        json.addProperty("success", success)
        json.addProperty("message", message)
        json.addProperty("method", method)
        return json.toString()
    }
}

data class ShellResult(
    val success: Boolean,
    val output: String,
    val error: String
)
