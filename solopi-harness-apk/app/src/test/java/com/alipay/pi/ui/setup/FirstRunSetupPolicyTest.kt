package com.alipay.pi.ui.setup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FirstRunSetupPolicyTest {
    @Test fun savedOrSkippedModelDoesNotBlockDeviceSetup() {
        assertEquals(FirstRunStage.WELCOME, firstRunStage(modelHandled = false, modelConfigured = false, deviceNeeded = true))
        assertEquals(FirstRunStage.DEVICE, firstRunStage(modelHandled = true, modelConfigured = false, deviceNeeded = true))
        assertEquals(FirstRunStage.DEVICE, firstRunStage(modelHandled = false, modelConfigured = true, deviceNeeded = true))
        assertEquals(FirstRunStage.COMPLETE, firstRunStage(modelHandled = true, modelConfigured = false, deviceNeeded = false))
    }

    @Test fun undetectableSwitchesCanBeConfirmedAndPairingIsNotConnection() {
        val permissions = DevicePermissions(developer = null, usb = null, accessibility = true, wireless = true)
        assertEquals(DeviceSetupStep.DEVELOPER, currentDeviceSetupStep(
            permissions, emptySet(), accessibilitySkipped = false, useLegacy = false, paired = false, connected = false,
        ))
        val confirmed = setOf(DeviceSetupStep.DEVELOPER, DeviceSetupStep.USB)
        assertEquals(DeviceSetupStep.PAIR, currentDeviceSetupStep(
            permissions, confirmed, accessibilitySkipped = false, useLegacy = false, paired = false, connected = false,
        ))
        assertEquals(DeviceSetupStep.CONNECT, currentDeviceSetupStep(
            permissions, confirmed, accessibilitySkipped = false, useLegacy = false, paired = true, connected = false,
        ))
        assertNull(currentDeviceSetupStep(
            permissions, confirmed, accessibilitySkipped = false, useLegacy = false, paired = true, connected = true,
        ))
    }

    @Test fun explicitTcpFallbackCanContinueWithAccessibilityDeferred() {
        val permissions = DevicePermissions(developer = true, usb = true, accessibility = false, wireless = false)
        assertEquals(DeviceSetupStep.ACCESSIBILITY, currentDeviceSetupStep(
            permissions, emptySet(), accessibilitySkipped = false, useLegacy = true, paired = false, connected = false,
        ))
        assertEquals(DeviceSetupStep.CONNECT, currentDeviceSetupStep(
            permissions, emptySet(), accessibilitySkipped = true, useLegacy = true, paired = false, connected = false,
        ))
    }
}
