package com.alipay.pi.skill.builtin

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Common utilities for code execution sandboxing.
 * Provides output truncation, timeout support, and safety checks
 * for both Python (Chaquopy) and Node.js (Termux) skill execution.
 */
object CodeSandbox {

    /** Maximum bytes for stdout/stderr before truncation */
    const val MAX_OUTPUT_BYTES = 10 * 1024 // 10KB

    /** Default execution timeout in seconds */
    const val DEFAULT_TIMEOUT_SECONDS = 30

    /** Maximum execution timeout allowed in seconds */
    const val MAX_TIMEOUT_SECONDS = 120

    /**
     * Truncate output to [MAX_OUTPUT_BYTES] and append a truncation marker if needed.
     */
    fun truncateOutput(output: String): String {
        val bytes = output.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= MAX_OUTPUT_BYTES) {
            output
        } else {
            val truncated = bytes.copyOf(MAX_OUTPUT_BYTES).toString(Charsets.UTF_8)
            "$truncated\n... [truncated at ${MAX_OUTPUT_BYTES} bytes]"
        }
    }

    /**
     * Clamp timeout to the allowed range [DEFAULT_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS].
     */
    fun clampTimeout(requested: Int?): Int {
        if (requested == null || requested <= 0) return DEFAULT_TIMEOUT_SECONDS
        return requested.coerceIn(1, MAX_TIMEOUT_SECONDS)
    }

    /**
     * Dangerous Python modules/functions that should be blocked.
     * Used by PythonSkill to restrict the execution environment.
     */
    val BLOCKED_PYTHON_IMPORTS = setOf(
        "subprocess", "shutil", "signal",
        "socket", "http.server", "xmlrpc",
        "multiprocessing", "ctypes", "winreg",
        "antigravity", "compileall"
    )

    /**
     * Dangerous Python builtins that should be blocked.
     */
    val BLOCKED_PYTHON_BUILTINS = setOf(
        "execfile", "reload", "__import__",
        "open" // We provide a sandboxed open instead
    )

    /**
     * npm command whitelist for NodeJsSkill.
     * Only these npm subcommands are allowed.
     */
    val NPM_COMMAND_WHITELIST = setOf(
        "install", "uninstall", "remove", "run", "list", "ls", "info",
        "init", "version", "view", "outdated",
        "audit", "pack", "root", "prefix", "bin"
    )

    /**
     * Check if an npm command is in the whitelist.
     * Returns the validated command or null if blocked.
     */
    fun validateNpmCommand(command: String): String? {
        val subcommand = command.trim().split("\\s+".toRegex()).firstOrNull()?.lowercase()
        return if (subcommand != null && subcommand in NPM_COMMAND_WHITELIST) {
            command
        } else {
            null
        }
    }

    /**
     * Build a JSON result string with stdout, stderr, and exit code.
     */
    fun buildResultJson(
        stdout: String,
        stderr: String,
        exitCode: Int = 0,
        timedOut: Boolean = false
    ): String {
        val escapedStdout = escapeJson(stdout)
        val escapedStderr = escapeJson(stderr)
        val status = when {
            timedOut -> "timeout"
            exitCode != 0 -> "error"
            else -> "success"
        }
        return """{"status":"$status","exit_code":$exitCode,"stdout":"$escapedStdout","stderr":"$escapedStderr"}"""
    }

    private fun escapeJson(s: String): String {
        return s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
    }

    /**
     * An OutputStream that limits how many bytes can be written.
     * When the limit is reached, further writes are silently dropped.
     */
    class LimitedOutputStream(
        private val delegate: OutputStream,
        private val maxBytes: Int = MAX_OUTPUT_BYTES
    ) : OutputStream() {
        private var bytesWritten = 0
        private var truncated = false

        val isTruncated: Boolean get() = truncated

        override fun write(b: Int) {
            if (bytesWritten < maxBytes) {
                delegate.write(b)
                bytesWritten++
            } else {
                truncated = true
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            val remaining = maxBytes - bytesWritten
            if (remaining <= 0) {
                truncated = true
                return
            }
            val toWrite = minOf(len, remaining)
            delegate.write(b, off, toWrite)
            bytesWritten += toWrite
            if (toWrite < len) truncated = true
        }

        override fun close() {
            delegate.close()
        }

        override fun flush() {
            delegate.flush()
        }
    }
}
