package com.alipay.pi.testing

import android.os.Process
import java.net.InetAddress
import java.net.Socket

/** Shell-only foreground relay; the independently running helper owns the input session. */
internal object GestureSocketRelayMain {
    @JvmStatic fun main(args: Array<String>) {
        val token = System.getenv("PI_GESTURE_TOKEN") ?: return
        val port = args.singleOrNull()?.toIntOrNull() ?: return
        if (Process.myUid() != 2000 || port !in 1..65535 || !token.matches(Regex("^[0-9a-f]{64}$"))) return
        try {
            Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
                val output = socket.getOutputStream()
                output.write((token + "\n").toByteArray(Charsets.US_ASCII)); output.flush()
                val reader = Thread({
                    runCatching {
                        socket.getInputStream().copyTo(System.out)
                        System.out.flush()
                    }
                    // Unblock the ADB caller even if it still has the relay's stdin open.
                    kotlin.system.exitProcess(0)
                }, "gesture-relay-output").apply { isDaemon = true; start() }
                try {
                    System.`in`.copyTo(output)
                    output.flush()
                    socket.shutdownOutput()
                    reader.join(2_000L)
                } finally { runCatching { socket.close() } }
            }
        } catch (_: Exception) {
            // The caller treats a closed relay as an unconfirmed gesture failure.
        }
    }
}
