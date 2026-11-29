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
        assertEquals(local, preference.selected())
        preference.configure(configured)
        assertEquals(local, preference.selected())
        val newConfig = AdbEndpoint("192.0.2.3", 5555)
        preference.configure(newConfig)
        preference.recordManual(local, initialRevision)
        assertEquals(newConfig, preference.selected())
    }

    @Test fun disconnectClearsLocalChoiceAndRemoteManualChoiceIsNotRemembered() {
        val preference = AdbReconnectPreference()
        val configured = AdbEndpoint("localhost", 5555)
        preference.configure(configured)
        preference.recordManual(AdbEndpoint("localhost", 12345), preference.revision)
        preference.recordManual(AdbEndpoint("192.0.2.4", 7777), preference.revision)
        assertEquals(configured, preference.selected())
        preference.recordManual(AdbEndpoint("localhost", 12345), preference.revision)
        preference.clear()
        preference.recordManual(AdbEndpoint("192.0.2.4", 7777), preference.revision)
        assertEquals(configured, preference.selected())
    }
}
