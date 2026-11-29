package com.alipay.pi.testing

import java.io.File

/** Only accept explicitly CPU-labelled thermal zones; battery and generic SoC zones are distinct. */
internal object CpuThermalProbe {
    private val cpuType = Regex("(?i)(?:^|[^a-z])cpu(?:[^a-z]|$)")
    const val ADB_COMMAND = "for i in \$(seq 0 63); do d=/sys/class/thermal/thermal_zone\$i; " +
        "[ -r \"\$d/type\" ] && [ -r \"\$d/temp\" ] || continue; " +
        "t=\$(head -c 128 \"\$d/type\"); v=\$(head -c 64 \"\$d/temp\"); printf '%s|%s|%s\\n' \"\$i\" \"\$t\" \"\$v\"; done"

    fun readLocal(): Float? {
        val rows = (0..63).mapNotNull { index ->
            runCatching {
                val root = File("/sys/class/thermal/thermal_zone$index")
                val type = File(root, "type").bufferedReader().use { it.readLine() } ?: return@runCatching null
                val temp = File(root, "temp").bufferedReader().use { it.readLine() } ?: return@runCatching null
                "$index|$type|$temp"
            }.getOrNull()
        }
        return parse(rows.joinToString("\n"))
    }

    fun parse(output: String): Float? {
        if (output.length > 32 * 1024) return null
        val candidates = output.lineSequence().mapNotNull { line ->
            val fields = line.split('|')
            if (fields.size != 3) return@mapNotNull null
            val index = fields[0].toIntOrNull()?.takeIf { it in 0..63 } ?: return@mapNotNull null
            if (fields[1].length > 128 ||
                !cpuType.containsMatchIn(fields[1])) return@mapNotNull null
            val milli = fields[2].trim().toIntOrNull()?.takeIf { it in -40_000..200_000 } ?: return@mapNotNull null
            Triple(if (fields[1].equals("cpu-0-0", true)) 0 else 1, index, milli / 1000f)
        }.sortedWith(compareBy<Triple<Int, Int, Float>> { it.first }.thenBy { it.second }).firstOrNull()
        return candidates?.third
    }
}
