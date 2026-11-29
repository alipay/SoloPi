package com.alipay.pi.cli

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.lang.reflect.InvocationTargetException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Binder can reject oversized parcels before delivery; exercise the device-side parser directly. */
@RunWith(AndroidJUnit4::class)
class CliReceiverSizeInstrumentedTest {
    @Test fun oversizedCommandsAreRejectedBeforeParsing() {
        val receiver = CliReceiver()
        val parse = CliReceiver::class.java.getDeclaredMethod("parseCommand", Intent::class.java).apply { isAccessible = true }
        fun rejected(key: String, value: String) {
            val intent = Intent().putExtra(key, value)
            try {
                parse.invoke(receiver, intent)
                fail("Oversized input was accepted")
            } catch (error: InvocationTargetException) {
                assertEquals("CommandTooLarge", error.cause?.javaClass?.simpleName)
            }
        }
        val small = """{"op":"health"}"""
        assertEquals(small, parse.invoke(receiver, Intent().putExtra(CliReceiver.EXTRA_COMMAND, small)))
        rejected(CliReceiver.EXTRA_COMMAND, "x".repeat(256 * 1024 + 1))
        rejected(CliReceiver.EXTRA_COMMAND, "中".repeat(90_000))
        rejected(CliReceiver.EXTRA_COMMAND_B64, "A".repeat(((256 * 1024 + 2) / 3) * 4 + 1))
    }
}
