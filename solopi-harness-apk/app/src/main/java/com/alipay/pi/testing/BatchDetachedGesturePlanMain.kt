package com.alipay.pi.testing

import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.PrintStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom

/** Experimental shell-only, one-client loopback wrapper for a continuous gesture session. */
internal object BatchDetachedGesturePlanMain {
    @JvmStatic fun main(args: Array<String>) {
        if (Process.myUid() != 2000 || args.size != 2 ||
            !args[0].matches(Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")) ||
            args[0].length > 255 || !args[1].matches(Regex("^/data/local/tmp/pi-gesture-[0-9a-f]{32}$"))) return
        val dir = File(args[1])
        val readyFile = File(dir, "ready")
        val tmpFile = File(dir, "ready.tmp")
        try {
            if (!dir.isDirectory || dir.canonicalPath != args[1]) return
            val token = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 1_000
                tmpFile.writeText("${server.localPort} $token\n", Charsets.US_ASCII)
                if (!tmpFile.renameTo(readyFile)) return
                val deadline = SystemClock.uptimeMillis() + 10_000L
                var attempts = 0
                while (SystemClock.uptimeMillis() < deadline && attempts++ < 8) {
                    val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                    socket.use { client ->
                        if (!client.inetAddress.isLoopbackAddress) return@use
                        client.soTimeout = 2_000
                        val auth = runCatching { LiveInputHelperMain.readLineBounded(client.getInputStream()) }.getOrNull()
                        if (auth == null || !MessageDigest.isEqual(token.toByteArray(Charsets.US_ASCII), auth.toByteArray(Charsets.US_ASCII))) return@use
                        client.soTimeout = 5_000
                        val lockFile = File("/data/local/tmp/pi-gesture-input.lock")
                        if (lockFile.canonicalPath != lockFile.absolutePath) return
                        RandomAccessFile(lockFile, "rw").use { file ->
                            val lock = runCatching { file.channel.tryLock() }.getOrNull() ?: return
                            lock.use {
                                System.setIn(client.getInputStream())
                                System.setOut(PrintStream(client.getOutputStream(), true, "UTF-8"))
                                BatchGesturePlanMain.run(args[0]) { client.soTimeout = 0 }
                            }
                        }
                        return
                    }
                }
            }
        } catch (_: Exception) {
            // Input release remains the responsibility of the inner session's finally block.
        } finally {
            runCatching { readyFile.delete(); tmpFile.delete(); dir.delete() }
        }
    }
}
