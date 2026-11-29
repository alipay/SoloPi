package com.alipay.pi.testing

import android.graphics.Point
import android.os.Build
import android.os.Process
import android.view.Display

/** Read-only shell probe; reports only support status, never input dumps or identifiers. */
object HardwareInputProbeMain {
    @JvmStatic fun main(args: Array<String>) {
        if (Process.myUid() != 2000) { println("SHELL_REQUIRED"); return }
        var stage = "DISCOVERY"
        try {
            fun read(vararg command: String): String {
                val process = ProcessBuilder(*command).redirectErrorStream(true).start()
                return try {
                    val output = StringBuilder()
                    process.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (line.startsWith("Input Dispatcher State:")) break
                            require(line.length <= 2048 && output.length + line.length < 512 * 1024)
                            output.append(line).append('\n')
                        }
                    }
                    output.toString()
                } finally { process.destroy() }
            }
            val capabilities = read("getevent", "-lp")
            val selected = if (args.singleOrNull() == "virtual") {
                Regex("(?m)(?=^add device \\d+: )").split(capabilities)
                    .singleOrNull { Regex("(?m)^\\s*name:\\s*\"solopi-protocol-a-test\"\\s*$").containsMatchIn(it) }
                    ?: run { println("DEVICE_UNSUPPORTED"); return }
            } else capabilities
            val result = RawTouchDeviceDiscovery.parse(selected)
            val device = (result as? RawTouchDeviceDiscovery.Result.Found)?.device
            if (device == null) {
                println(if (result is RawTouchDeviceDiscovery.Result.Ambiguous) "DEVICE_AMBIGUOUS" else "DEVICE_UNSUPPORTED")
                return
            }
            println("DEVICE_${device.protocol}")
            stage = "DISPLAY"
            val clazz = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val manager = clazz.getMethod("getInstance").invoke(null)
            val display = clazz.getMethod("getRealDisplay", Int::class.javaPrimitiveType).invoke(manager, 0) as Display
            if (args.singleOrNull() == "virtual") println("DISPLAY_ROTATION ${display.rotation}")
            @Suppress("DEPRECATION") val size = Point().also(display::getRealSize)
            stage = "DUMP"
            val dump = read("dumpsys", "input")
            stage = "MAPPING"
            val mapper = RawTouchCoordinateMapper.parse(dump, device, Build.VERSION.SDK_INT, size.x, size.y, display.rotation)
            val x = ((device.xAxis.first.toLong() + device.xAxis.last.toLong()) / 2).toInt()
            val y = ((device.yAxis.first.toLong() + device.yAxis.last.toLong()) / 2).toInt()
            println(if (mapper?.map(x, y) != null) "MAPPING_SUPPORTED" else "MAPPING_UNSUPPORTED")
            if (args.singleOrNull() == "virtual" && mapper != null) {
                val start = mapper.map(300, 1400)
                val end = mapper.map(600, 1200)
                if (start != null && end != null) println("SYNTHETIC_MAP ${start.x},${start.y} ${end.x},${end.y}")
            }
        } catch (error: Throwable) { println("PROBE_FAILED stage=$stage type=${error.javaClass.simpleName}") }
    }
}
