package com.alipay.pi.service.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.nio.file.Files

class ShellArgumentTest {
    @Test fun quotedUrisRemainOneLiteralShellArgument() {
        val directory = Files.createTempDirectory("shell-argument-test")
        try {
            val marker = directory.resolve("unexpected")
            val values = listOf("", "app://page?name=O'Brien&x=1", "app://page' ; touch ${marker} ; echo '",
                "app://page?query=\$(touch ${marker})\nnext")
            for (value in values) {
                val process = ProcessBuilder("/bin/sh", "-c", "printf '%s' " + ShellArgument.quote(value)).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                assertEquals(0, process.waitFor())
                assertEquals(value, output)
                assertFalse(Files.exists(marker))
            }
        } finally { Files.deleteIfExists(directory) }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNul() { ShellArgument.quote("a\u0000b") }
}
