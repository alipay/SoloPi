package com.alipay.pi.service.adb

/**
 * Represents the current ADB connection state.
 */
sealed class AdbConnectionState {
    /** Not connected to any ADB device. */
    data object Disconnected : AdbConnectionState()

    /** Connection is being established. */
    data object Connecting : AdbConnectionState()

    /** Successfully connected to an ADB device. */
    data object Connected : AdbConnectionState()

    /** Connection failed or was lost. */
    data class Error(val message: String) : AdbConnectionState()
}