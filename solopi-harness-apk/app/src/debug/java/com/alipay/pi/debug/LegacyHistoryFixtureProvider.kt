package com.alipay.pi.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract

/** Fixed read-only documents used by isolated instrumentation tests. */
class LegacyHistoryFixtureProvider : ContentProvider() {
    companion object {
        val slowStreamsOpened = java.util.concurrent.atomic.AtomicInteger()
        val slowStreamsClosed = java.util.concurrent.atomic.AtomicInteger()
    }
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val columns = requireNotNull(projection)
        val parent = uri.pathSegments.let { it[it.indexOf("document") + 1] }
        val children = when (parent) {
            "root", "root-bad", "root-duplicate", "root-many", "root-chart", "root-chart-large", "root-chart-huge", "root-chart-excess", "root-chart-slow", "root-many-metrics" -> listOf("replay" to true, "records" to true)
            "replay" -> if (uri.pathSegments[1] == "root-duplicate") listOf("sample" to true, "sample" to true) else listOf("sample" to true)
            "sample" -> listOf("info.json" to false, "device.json" to false, "steps.json" to false, "actions.json" to false, "running.log" to false, "shot.png" to false, "large.png" to false)
            "records" -> listOf("performance-fixture" to true)
            "performance-fixture" -> if (uri.pathSegments[1] == "root-many-metrics")
                (0 until 70).map { "metric${it.toString().padStart(2, '0')}_app_1000_2000.csv" to false } + listOf("unrelated.txt" to false)
            else listOf("cpu_app_1000_2000.csv" to false)
            else -> emptyList()
        }
        return MatrixCursor(columns).apply {
            children.forEach { (name, directory) ->
                addRow(columns.map { column -> when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> name
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> name
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> if (directory) DocumentsContract.Document.MIME_TYPE_DIR else "text/plain"
                    DocumentsContract.Document.COLUMN_SIZE -> if (directory) null else content(name, uri.pathSegments[1] == "root-bad").size.toLong()
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> 2000L
                    else -> null
                } }.toTypedArray())
            }
        }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r")
        if (uri.pathSegments[1] == "root-chart-slow" && uri.lastPathSegment == "cpu_app_1000_2000.csv") {
            val pipe = ParcelFileDescriptor.createPipe()
            val streamId = slowStreamsOpened.incrementAndGet()
            Thread {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).bufferedWriter().use { writer ->
                        writer.write("time,value\n")
                        repeat(10_000) {
                            writer.write("$it,1,${"x".repeat(200)}\n")
                            if (it % 10 == 0) { writer.flush(); Thread.sleep(5) }
                        }
                    }
                } catch (_: Exception) { slowStreamsClosed.updateAndGet { maxOf(it, streamId) } }
            }.start()
            return pipe[0]
        }
        if (uri.pathSegments[1] in setOf("root-chart-huge", "root-chart-excess") && uri.lastPathSegment == "cpu_app_1000_2000.csv") {
            val pipe = ParcelFileDescriptor.createPipe()
            Thread { runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).bufferedWriter(charset("GBK")).use { writer ->
                    writer.write("time,CPU(%)\r\n")
                    val extra = "中".repeat(if (uri.pathSegments[1] == "root-chart-excess") 1950 else 500)
                    repeat(9_000) { writer.write("${1000 + it},${if (it == 4000) 10 else 0},$extra\r\n") }
                }
            } }.start()
            return pipe[0]
        }
        val bytes = if (uri.pathSegments[1] == "root-chart-large" && uri.lastPathSegment == "cpu_app_1000_2000.csv") {
            buildString { append("time,CPU(%)\n"); repeat(20_000) { append("${1000 + it},${if (it == 6000) 10 else if (it == 6001) -20 else 0}\n") } }.toByteArray()
        } else if (uri.pathSegments[1] == "root-chart" && uri.lastPathSegment == "cpu_app_1000_2000.csv") {
            "time,CPU(%)\n1000,42,first\n1500,-2,middle\n2000,8,last\n".toByteArray()
        } else if (uri.pathSegments[1] == "root-many" && uri.lastPathSegment == "info.json") {
            """{"caseName":"fixture","screenshots":[${(0..8).joinToString(",") { """{"name":"shot-$it","file":"shot.png"}""" }}]}""".toByteArray()
        } else content(requireNotNull(uri.lastPathSegment), uri.pathSegments[1] == "root-bad")
        val pipe = ParcelFileDescriptor.createPipe()
        Thread { runCatching { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) } } }.start()
        return pipe[0]
    }
    private fun content(name: String, bad: Boolean): ByteArray = when {
        name.startsWith("metric") && name.endsWith(".csv") -> "time,CPU(%)\n1000,2\n2000,4\n".toByteArray()
        name == "unrelated.txt" -> "ignored".toByteArray()
        else -> when (name) {
        "info.json" -> """{"caseName":"fixture","startTime":1000,"exceptionMessage":null,"screenshots":[{"name":"valid","file":"shot.png"},{"name":"missing","file":"missing.png"},{"name":"unsafe","file":"../shot.png"},{"name":"large","file":"large.png"}]}""".toByteArray()
        "large.png" -> java.io.ByteArrayOutputStream().use { out ->
            val bitmap = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                val random = java.util.Random(42)
                val pixels = IntArray(512 * 512) { random.nextInt() or -0x1000000 }
                bitmap.setPixels(pixels, 0, 512, 0, 0, 512, 512)
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
            } finally { bitmap.recycle() }
            out.toByteArray()
        }
        "shot.png" -> java.io.ByteArrayOutputStream().use { out ->
            android.graphics.Bitmap.createBitmap(4, 3, android.graphics.Bitmap.Config.ARGB_8888).let { bitmap ->
                try { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)) } finally { bitmap.recycle() }
            }
            out.toByteArray()
        }
        "device.json" -> if (bad) ByteArray(129 * 1024) { 32 } else """{"model":"fixture"}""".toByteArray()
        "steps.json" -> if (bad) "[invalid".toByteArray() else """[{"id":"step-1"}]""".toByteArray()
        "actions.json" -> """[{"action":"click"}]""".toByteArray()
        "running.log" -> if (bad) ByteArray(65 * 1024) { 65 } else "fixture log".toByteArray()
        "cpu_app_1000_2000.csv" -> if (bad) ByteArray(65 * 1024) { 65 } else "time,value\n1000,42\n中文\n".toByteArray()
        else -> error("Unknown fixture")
        }
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
