package com.alipay.pi.testing

import android.os.Process

/** Runs on the primary device through its authorized local ADB connection. */
internal object LiveActivityProbeMain {
    @JvmStatic fun main(args: Array<String>) {
        if (Process.myUid() != 2000 || args.size != 1 || args[0].length > 255 ||
            !Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$").matches(args[0])) return
        println("READY")
        System.out.flush()
        while (true) {
            val line = LiveInputHelperMain.readLineBounded(System.`in`) ?: return
            if (line != "GET") return
            println(LiveForegroundActivity.digestFor(args[0]) ?: "UNAVAILABLE")
            System.out.flush()
        }
    }
}
