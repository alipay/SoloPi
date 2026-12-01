package com.alipay.pi.ui.live

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.testing.DirectRecordingCoordinator
import com.alipay.pi.testing.LiveControlCoordinator
import com.alipay.pi.testing.LiveControlStart
import com.alipay.pi.testing.RecordingTarget
import com.flyfishxu.kadb.Kadb
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
internal class LiveControlViewModel @Inject constructor(
    private val coordinator: LiveControlCoordinator,
    private val adb: AdbManager,
    private val recording: DirectRecordingCoordinator,
    private val settings: SoloPiSettingsRepository,
) : ViewModel() {
    val state = coordinator.state
    val adbState = adb.connectionState
    val localConnected: Boolean get() = adb.isLocalConnected
    private val mutableTargets = MutableStateFlow<List<RecordingTarget>>(emptyList())
    val targets = mutableTargets.asStateFlow()
    private val mutableMessage = MutableStateFlow<String?>(null)
    val message = mutableMessage.asStateFlow()
    private val mutablePairing = MutableStateFlow(false)
    val pairing = mutablePairing.asStateFlow()

    init { viewModelScope.launch { mutableTargets.value = withContext(Dispatchers.IO) { recording.availableTargets() } } }

    fun connectLocal(portText: String) {
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: run { mutableMessage.value = "invalid_local_port"; return }
        mutableMessage.value = null
        viewModelScope.launch {
            val endpoint = AdbEndpoint("localhost", port)
            val previousServer = settings.settingsFlow.first().adbServer
            adb.connect(endpoint.host, endpoint.port)
            if (adb.connectedEndpoint() != endpoint) return@launch
            try {
                settings.updateSetting { current ->
                    if (current.adbServer == previousServer) current.copy(adbServer = "${endpoint.host}:${endpoint.port}")
                    else current
                }
            } catch (_: java.io.IOException) {
                mutableMessage.value = "local_endpoint_save_failed"
            }
        }
    }

    fun pairLocal(portText: String, code: String) {
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
        if (port == null) { mutableMessage.value = "local_invalid_pairing"; return }
        pair("localhost:$port", code, local = true)
    }

    fun pair(address: String, code: String, local: Boolean = false) {
        val prefix = if (local) "local" else "peer"
        val endpoint = runCatching { AdbEndpoint.parse(address) }.getOrNull()
        if (endpoint == null || !code.matches(Regex("[0-9]{6}"))) { mutableMessage.value = "${prefix}_invalid_pairing"; return }
        if (mutablePairing.value) return
        mutableMessage.value = null
        mutablePairing.value = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { Kadb.pair(endpoint.host, endpoint.port, code) }
                mutableMessage.value = "${prefix}_paired"
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { mutableMessage.value = "${prefix}_pair_failed" }
            finally { mutablePairing.value = false }
        }
    }

    fun start(target: String, peerText: String) {
        val lines = peerText.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val peers = runCatching { lines.map(AdbEndpoint::parse) }.getOrNull()
        val result = if (peers == null) LiveControlStart.INVALID_PEERS else coordinator.start(target, peers)
        mutableMessage.value = when (result) {
            LiveControlStart.STARTED -> null
            LiveControlStart.TARGET_UNAVAILABLE -> "target_unavailable"
            LiveControlStart.INVALID_PEERS -> "invalid_peers"
            LiveControlStart.ACCESSIBILITY_UNAVAILABLE -> "accessibility_unavailable"
            LiveControlStart.BUSY -> "busy"
            LiveControlStart.RELEASE_UNCONFIRMED -> "release_unconfirmed"
        }
    }

    fun stop() = coordinator.stop()
    fun acknowledgeReleaseChecked() = coordinator.acknowledgeReleaseChecked()
    fun clearMessage() { mutableMessage.value = null }
}
