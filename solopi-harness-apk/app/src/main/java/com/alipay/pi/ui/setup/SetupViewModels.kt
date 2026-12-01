package com.alipay.pi.ui.setup

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.data.repository.ConfigRepository
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.DeviceDebugSettings
import com.alipay.pi.service.adb.WirelessAdbPairing
import com.alipay.pi.service.adb.WirelessPairingStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject

internal enum class FirstRunStage { LOADING, WELCOME, DEVICE, COMPLETE }

internal fun firstRunStage(modelHandled: Boolean, modelConfigured: Boolean, deviceNeeded: Boolean): FirstRunStage =
    when {
        !modelHandled && !modelConfigured -> FirstRunStage.WELCOME
        deviceNeeded -> FirstRunStage.DEVICE
        else -> FirstRunStage.COMPLETE
    }

@HiltViewModel
internal class FirstRunSetupViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val configs: ConfigRepository,
    private val adb: AdbManager,
) : ViewModel() {
    private val prefs = context.getSharedPreferences("first_run_setup", Context.MODE_PRIVATE)
    private val mutableStage = MutableStateFlow(FirstRunStage.LOADING)
    val stage = mutableStage.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                configs.ensureMigrated()
                configs.activeProfileFlow.map { !it?.baseUrl.isNullOrBlank() && !it?.modelName.isNullOrBlank() }
                    .distinctUntilChanged().collect { configured ->
                        when (mutableStage.value) {
                            FirstRunStage.LOADING -> mutableStage.value = firstRunStage(
                                prefs.getBoolean("model_handled", false), configured, deviceNeeded()
                            )
                            FirstRunStage.WELCOME -> if (configured) finishModel()
                            else -> Unit
                        }
                    }
            } catch (_: IOException) {
                if (mutableStage.value == FirstRunStage.LOADING) mutableStage.value = nextAfterModel()
            }
        }
    }

    fun finishModel() {
        prefs.edit().putBoolean("model_handled", true).apply()
        mutableStage.value = nextAfterModel()
    }

    fun finishDeviceGuide() {
        prefs.edit().putBoolean("device_handled", true).apply()
        mutableStage.value = FirstRunStage.COMPLETE
    }

    private fun deviceNeeded(): Boolean =
        !prefs.getBoolean("device_handled", false) && !(adb.isLocalConnected && AccessibilityCoreService.isRunning())

    private fun nextAfterModel() = if (deviceNeeded()) FirstRunStage.DEVICE else FirstRunStage.COMPLETE
}

internal enum class DeviceSetupStep { DEVELOPER, USB, ACCESSIBILITY, WIRELESS, PAIR, CONNECT }

internal data class DevicePermissions(
    val developer: Boolean?,
    val usb: Boolean?,
    val accessibility: Boolean,
    val wireless: Boolean?,
)

internal fun currentDeviceSetupStep(
    permissions: DevicePermissions,
    confirmed: Set<DeviceSetupStep>,
    accessibilitySkipped: Boolean,
    useLegacy: Boolean,
    paired: Boolean,
    connected: Boolean,
): DeviceSetupStep? = when {
    connected && (permissions.accessibility || accessibilitySkipped) -> null
    permissions.developer != true && DeviceSetupStep.DEVELOPER !in confirmed -> DeviceSetupStep.DEVELOPER
    permissions.usb != true && DeviceSetupStep.USB !in confirmed -> DeviceSetupStep.USB
    !permissions.accessibility && !accessibilitySkipped -> DeviceSetupStep.ACCESSIBILITY
    useLegacy -> DeviceSetupStep.CONNECT
    permissions.wireless != true && DeviceSetupStep.WIRELESS !in confirmed -> DeviceSetupStep.WIRELESS
    !paired -> DeviceSetupStep.PAIR
    else -> DeviceSetupStep.CONNECT
}

@HiltViewModel
internal class DeviceSetupViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val adb: AdbManager,
    private val pairing: WirelessAdbPairing,
) : ViewModel() {
    private val mutablePermissions = MutableStateFlow(readPermissions())
    val permissions = mutablePermissions.asStateFlow()
    val pairingStatus = pairing.status
    val connectionState = adb.connectionState
    val localConnected get() = adb.isLocalConnected
    val wirelessConnected get() = adb.isLocalWirelessConnected
    val supportsWireless get() = DeviceDebugSettings.supportsWireless
    private val mutableConnecting = MutableStateFlow(false)
    val connecting = mutableConnecting.asStateFlow()
    private val mutableConnectionFailed = MutableStateFlow(false)
    val connectionFailed = mutableConnectionFailed.asStateFlow()
    private var connectionAttempt: Job? = null

    fun refreshPermissions() { mutablePermissions.value = readPermissions() }

    fun beginPairing(automatic: Boolean, notify: Boolean) {
        mutableConnectionFailed.value = false
        pairing.begin(automatic, notify)
    }

    fun submitPairing(port: Int, code: String) = pairing.submitManual(port, code)

    fun cancelPairing() = pairing.cancel()

    fun close() {
        pairing.cancel()
        connectionAttempt?.cancel()
        mutableConnectionFailed.value = false
    }

    fun connectWireless(port: Int? = null) = connect { adb.connectLocalWireless(port) }

    fun connectLegacy(port: Int) = connect {
        adb.connect(AdbManager.DEFAULT_HOST, port)
        adb.isLocalConnected && !adb.isLocalWirelessConnected
    }

    private fun connect(action: suspend () -> Boolean) {
        if (mutableConnecting.value) return
        mutableConnecting.value = true
        mutableConnectionFailed.value = false
        connectionAttempt = viewModelScope.launch {
            try {
                mutableConnectionFailed.value = !action()
            } finally {
                mutableConnecting.value = false
            }
        }
    }

    private fun readPermissions() = DevicePermissions(
        developer = DeviceDebugSettings.developerOptions(context),
        usb = DeviceDebugSettings.usbDebugging(context),
        accessibility = AccessibilityCoreService.isRunning(),
        wireless = DeviceDebugSettings.wirelessDebugging(context),
    )
}
