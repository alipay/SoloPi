package com.alipay.pi.testing

import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * Analyzes a logcat file and produces a structured [LogcatAnalysis] result.
 * Extracts:
 * - Total line count
 * - Count by log level (V/D/I/W/E/F)
 * - Crashes (FATAL EXCEPTION lines)
 * - ANR entries (ANR in / Noticing / Input dispatching timed out)
 * - Error-level messages grouped by tag (top N)
 * - Warning-level messages grouped by tag (top N)
 *
 * All analysis is local/regex-based — no LLM involved — so it runs instantly
 * and works offline. The result is serialized as JSON in the report entity.
 */
object LogcatAnalyzer {

    private const val TAG = "LogcatAnalyzer"
    private const val MAX_TOP_ENTRIES = 10
    private const val MAX_MESSAGE_PREVIEW = 200

    data class LogcatAnalysis(
        val totalLines: Int = 0,
        val verboseCount: Int = 0,
        val debugCount: Int = 0,
        val infoCount: Int = 0,
        val warningCount: Int = 0,
        val errorCount: Int = 0,
        val fatalCount: Int = 0,
        val crashes: List<CrashEntry> = emptyList(),
        val anrs: List<String> = emptyList(),
        val topErrorTags: List<TagSummary> = emptyList(),
        val topWarningTags: List<TagSummary> = emptyList()
    )

    data class CrashEntry(
        val exception: String,
        val message: String,
        val timestamp: String = ""
    )

    data class TagSummary(
        val tag: String,
        val count: Int,
        val sampleMessage: String
    )

    // Logcat line pattern: "MM-DD HH:MM:SS.mmm PID-PID LEVEL/TAG: message"
    // Example: "06-22 23:39:12.345 12345 12345 E/ActivityManager: something failed"
    private val LOGCAT_LINE_REGEX = Regex(
        """^(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+)\s+\d+\s+\d+\s+([VDIWEF])/(.+?):\s*(.*)$"""
    )

    private val FATAL_EXCEPTION = "FATAL EXCEPTION"
    private val ANR_PATTERNS = listOf("ANR in ", "NOTICEABLE", "Input dispatching timed out", "Reason: ANR")

    /**
     * Analyze a logcat file. Returns [LogcatAnalysis] with summary data.
     * If the file doesn't exist or is empty, returns an empty analysis.
     */
    fun analyze(file: File): LogcatAnalysis {
        if (!file.exists() || file.length() == 0L) {
            Log.w(TAG, "Logcat file missing or empty: ${file.absolutePath}")
            return LogcatAnalysis()
        }

        var totalLines = 0
        var verboseCount = 0
        var debugCount = 0
        var infoCount = 0
        var warningCount = 0
        var errorCount = 0
        var fatalCount = 0

        val crashes = mutableListOf<CrashEntry>()
        val anrs = mutableListOf<String>()
        val errorByTag = mutableMapOf<String, MutableList<String>>()  // tag -> messages
        val warningByTag = mutableMapOf<String, MutableList<String>>() // tag -> messages

        var currentFatalException: CrashEntry? = null

        try {
            BufferedReader(InputStreamReader(file.inputStream())).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    totalLines++
                    val match = LOGCAT_LINE_REGEX.find(line ?: continue) ?: continue
                    val (timestamp, level, tag, message) = match.destructured

                    when (level) {
                        "V" -> verboseCount++
                        "D" -> debugCount++
                        "I" -> infoCount++
                        "W" -> {
                            warningCount++
                            warningByTag.getOrPut(tag) { mutableListOf() }
                                .add(message.take(MAX_MESSAGE_PREVIEW))
                        }
                        "E" -> {
                            errorCount++
                            errorByTag.getOrPut(tag) { mutableListOf() }
                                .add(message.take(MAX_MESSAGE_PREVIEW))
                            // Check for FATAL EXCEPTION
                            if (message.contains(FATAL_EXCEPTION)) {
                                currentFatalException = CrashEntry(
                                    exception = message.substringAfter(FATAL_EXCEPTION).trim()
                                        .ifBlank { "Unknown" },
                                    message = "",
                                    timestamp = timestamp
                                )
                            }
                        }
                        "F" -> {
                            fatalCount++
                            // Assert failures and other F-level entries
                            if (currentFatalException == null) {
                                currentFatalException = CrashEntry(
                                    exception = message.take(100),
                                    message = "",
                                    timestamp = timestamp
                                )
                            }
                        }
                    }

                    // Append to current crash entry if we're tracking one
                    currentFatalException?.let { crash ->
                        // Stop tracking when we hit a new log line that looks like end of stack trace
                        if (line.startsWith("---------") || line.contains("Process")) {
                            crashes += crash
                            currentFatalException = null
                        } else if (crash.message.length < 1000) {
                            currentFatalException = crash.copy(
                                message = (crash.message + "\n" + line).take(1000)
                            )
                        }
                    }

                    // Check for ANR
                    for (pattern in ANR_PATTERNS) {
                        if (message.contains(pattern, ignoreCase = true) || line.contains(pattern, ignoreCase = true)) {
                            anrs += line.take(300)
                            break
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error analyzing logcat file", e)
        }

        // Flush any remaining crash entry
        currentFatalException?.let { crashes += it }

        return LogcatAnalysis(
            totalLines = totalLines,
            verboseCount = verboseCount,
            debugCount = debugCount,
            infoCount = infoCount,
            warningCount = warningCount,
            errorCount = errorCount,
            fatalCount = fatalCount,
            crashes = crashes,
            anrs = anrs.distinct().take(5),
            topErrorTags = topTags(errorByTag),
            topWarningTags = topTags(warningByTag)
        )
    }

    private fun topTags(map: Map<String, MutableList<String>>): List<TagSummary> {
        return map.map { (tag, messages) ->
            TagSummary(
                tag = tag.take(80),
                count = messages.size,
                sampleMessage = messages.firstOrNull()?.take(MAX_MESSAGE_PREVIEW) ?: ""
            )
        }.sortedByDescending { it.count }
            .take(MAX_TOP_ENTRIES)
    }
}