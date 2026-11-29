package com.alipay.pi.service.adb

/**
 * Result of an ADB operation (e.g. shell command, file transfer).
 */
sealed class AdbResult {
    data class Success(val output: String) : AdbResult()
    data class Error(val message: String) : AdbResult()
}