package com.alipay.pi.testing

import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Collects logcat output for a specific process (by PID) during test replay.
 * Starts a background `logcat` process that writes to a file, and stops it
 * when the test finishes. The collected file is then available for analysis
 * by [LogcatAnalyzer].
 *
 * Uses `logcat --pid=<pid>` (API 24+) to filter only the target app's logs.
 * Falls back to unfiltered logcat if PID resolution fails.
 *
 * v3 fix: uses a volatile flag to signal the reader thread to stop, and
 * flushes the writer before closing. The previous version (v2) could leave
 * 0-byte files because process.destroy() sometimes doesn't unblock
 * readLine() on certain devices, and the catch branch didn't flush
 * previously-written data.
 */
class LogcatCollector(
    private val outputStreamFactory: (File) -> OutputStream = { it.outputStream() }
) {

    companion object {
        private const val TAG = "LogcatCollector"
        /** Timeout to wait for the reader thread to finish after process destroy. */
        private const val THREAD_JOIN_TIMEOUT_MS = 3000L
        private const val PROCESS_STOP_TIMEOUT_MS = 1000L
        private const val PROCESS_FORCE_STOP_TIMEOUT_MS = 1000L
    }

    private var logcatProcess: Process? = null
    private var logcatFile: File? = null
    private var readerThread: Thread? = null
    /** Latch that the reader thread signals when it has fully flushed and closed the output file. */
    private var doneLatch: CountDownLatch? = null
    /** Flag to signal the reader thread to stop reading and flush. */
    @Volatile
    private var stopping = false
    @Volatile
    private var captureError: String? = null

    /**
     * Start collecting logcat for the given PID. Writes output to [outputFile].
     * If pid <= 0, collects all logcat (no PID filter).
     */
    fun start(pid: Int, outputFile: File) {
        stop() // stop any previous session
        logcatFile = outputFile
        stopping = false
        captureError = null
        val latch = CountDownLatch(1)
        doneLatch = latch
        try {
            val command = if (pid > 0) {
                arrayOf("logcat", "--pid=$pid", "-v", "time")
            } else {
                arrayOf("logcat", "-v", "time")
            }
            logcatProcess = Runtime.getRuntime().exec(command)
            // Read logcat output in a background thread and write to file
            readerThread = Thread({
                var writer: java.io.BufferedWriter? = null
                try {
                    val reader = BufferedReader(InputStreamReader(logcatProcess?.inputStream))
                    writer = outputStreamFactory(outputFile).bufferedWriter()
                    var line: String?
                    while (!stopping) {
                        // Use a short read with a check: readLine blocks indefinitely,
                        // so we use a separate approach — read available characters
                        // or check the stopping flag after each line.
                        line = reader.readLine()
                        if (line == null) break // EOF
                        writer.write(line)
                        writer.newLine()
                    }
                } catch (e: Exception) {
                    // Expected when process is destroyed: IOException "Stream closed"
                    if (e is EvidenceQuotaExceededException) captureError = e.message
                    Log.d(TAG, "Logcat reader thread ended: ${e.message}")
                } finally {
                    // Always flush and close the writer to preserve captured data
                    try {
                        writer?.flush()
                        writer?.close()
                    } catch (e: Exception) {
                        if (e is EvidenceQuotaExceededException) captureError = e.message
                        Log.w(TAG, "Error flushing logcat writer: ${e.message}")
                    }
                    latch.countDown()
                }
            }, "logcat-collector").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "Logcat collection started: pid=$pid, file=${outputFile.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start logcat collection", e)
            latch.countDown()
        }
    }


    /** Stop collecting and return the file path, or null if nothing was collected. */
    fun stop(): String? {
        val proc = logcatProcess
        val file = logcatFile
        logcatProcess = null
        logcatFile = null

        // Signal the reader thread to stop and flush
        stopping = true

        if (proc != null) {
            try {
                // Some OEM Process implementations block while closing a live process stream.
                // Terminate the process first so the reader observes EOF without an unbounded close.
                proc.destroy()
                if (!proc.waitFor(PROCESS_STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    Log.w(TAG, "Logcat process did not exit after destroy; forcing termination")
                    proc.destroyForcibly()
                    proc.waitFor(PROCESS_FORCE_STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                try { proc.inputStream.close() } catch (_: Exception) {}
                try { proc.errorStream.close() } catch (_: Exception) {}
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping logcat process: ${e.message}")
            }
        }

        // Wait for the reader thread to finish flushing data to the file.
        try {
            doneLatch?.await(THREAD_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Timeout waiting for logcat reader thread to finish", e)
        }
        // If still not done, interrupt the thread
        readerThread?.interrupt()
        readerThread = null
        doneLatch = null

        if (file != null && file.exists() && file.length() > 0) {
            Log.i(TAG, "Logcat collection stopped: ${file.absolutePath} (${file.length()} bytes)")
            return file.absolutePath
        }
        Log.w(TAG, "Logcat collection stopped but no data captured (file=${file?.absolutePath}, size=${file?.length() ?: -1})")
        return null
    }

    fun consumeCaptureError(): String? = captureError.also { captureError = null }

    /** Resolve the PID for a given package name via `pidof`. */
    fun pidOf(packageName: String): Int {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("pidof", packageName))
            val output = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            output.toIntOrNull() ?: -1
        } catch (e: Exception) {
            -1
        }
    }
}
