package com.alipay.pi.service.adb

import com.alipay.pi.data.model.AdbEndpoint
import org.junit.Assert.assertEquals
import org.junit.Test

class AdbReconnectPreferenceTest {
    @Test fun localManualChoiceSurvivesFailureButNotConfigurationChange() {
        val preference = AdbReconnectPreference()
        val configured = AdbEndpoint("192.0.2.2", 5555)
        val local = AdbEndpoint("127.0.0.1", 38291)
        preference.configure(configured)
        val initialRevision = preference.revision
        preference.recordManual(local, initialRevision)
        assertEquals(listOf(local, configured), preference.candidates(null))
        preference.configure(configured)
        assertEquals(listOf(local, configured), preference.candidates(null))
        val newConfig = AdbEndpoint("192.0.2.3", 5555)
        preference.configure(newConfig)
        preference.recordManual(local, initialRevision)
        assertEquals(listOf(newConfig), preference.candidates(null))
    }

    @Test fun disconnectClearsLocalChoiceAndRemoteManualChoiceIsNotRemembered() {
        val preference = AdbReconnectPreference()
        val configured = AdbEndpoint("localhost", 5555)
        preference.configure(configured)
        preference.recordManual(AdbEndpoint("localhost", 12345), preference.revision)
        preference.recordManual(AdbEndpoint("192.0.2.4", 7777), preference.revision)
        assertEquals(listOf(configured), preference.candidates(null))
        preference.recordManual(AdbEndpoint("localhost", 12345), preference.revision)
        preference.clear()
        preference.recordManual(AdbEndpoint("192.0.2.4", 7777), preference.revision)
        assertEquals(listOf(configured), preference.candidates(null))
    }

    @Test fun usesLocalWirelessBeforeConfiguredTcpAndKeepsExplicitManualChoice() {
        val preference = AdbReconnectPreference()
        val tcp = AdbEndpoint("localhost", 5555)
        val wireless = AdbEndpoint("localhost", 39571)
        preference.configure(tcp)
        assertEquals(listOf(wireless, tcp), preference.candidates(wireless))
        assertEquals(listOf(tcp), preference.candidates(AdbEndpoint("192.0.2.71", 39571)))
        preference.recordManual(tcp, preference.revision)
        assertEquals(listOf(tcp, wireless), preference.candidates(wireless))
        preference.recordManual(wireless, preference.revision)
        assertEquals(listOf(wireless, tcp), preference.candidates(wireless))
    }
}
