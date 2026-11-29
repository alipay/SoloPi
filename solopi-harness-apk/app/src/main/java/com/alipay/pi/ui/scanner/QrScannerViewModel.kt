package com.alipay.pi.ui.scanner

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.workflow.SoloPiWorkflowResult
import com.alipay.pi.workflow.SoloPiWorkflowRouter
import com.alipay.pi.workflow.SoloPiWorkflowUri
import com.alipay.pi.testing.ScanWorkflowCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel for the QR/barcode scanner tab.
 * Manages scan results and history.
 */
@HiltViewModel
class QrScannerViewModel @Inject constructor(
    private val workflowRouter: SoloPiWorkflowRouter,
    private val scanWorkflow: ScanWorkflowCoordinator
) : ViewModel() {
    internal fun acquireManual(owner: Any) = scanWorkflow.acquireManual(owner)
    internal fun releaseManual(owner: Any) = scanWorkflow.releaseManual(owner)

    data class ScanResult(
        val content: String,
        val formatName: String,
        val timestampMs: Long
    )

    data class State(
        val hasCameraPermission: Boolean = false,
        val scannedResult: ScanResult? = null,
        val scanHistory: List<ScanResult> = emptyList(),
        val isScanning: Boolean = true,
        val workflowAction: String? = null,
        val isWorkflowRunning: Boolean = false,
        val workflowResult: SoloPiWorkflowResult? = null
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun onPermissionResult(granted: Boolean) {
        _state.update { it.copy(hasCameraPermission = granted) }
    }

    fun onBarcodeDetected(content: String, formatName: String) {
        val result = ScanResult(
            content = content,
            formatName = formatName,
            timestampMs = System.currentTimeMillis()
        )
        _state.update { s ->
            val workflowAction = SoloPiWorkflowUri.parseOrNull(content)?.action?.wireName
            s.copy(
                scannedResult = result,
                scanHistory = s.scanHistory + result,
                isScanning = false,
                workflowAction = workflowAction,
                isWorkflowRunning = false,
                workflowResult = null
            )
        }
    }

    fun executeWorkflow() {
        val content = _state.value.scannedResult?.content ?: return
        if (SoloPiWorkflowUri.parseOrNull(content) == null || _state.value.isWorkflowRunning) return
        _state.update { it.copy(isWorkflowRunning = true, workflowResult = null) }
        viewModelScope.launch {
            val result = workflowRouter.execute(content)
            _state.update { current ->
                if (current.scannedResult?.content == content) {
                    current.copy(isWorkflowRunning = false, workflowResult = result)
                } else {
                    current
                }
            }
        }
    }

    fun clearResult() {
        _state.update {
            it.copy(
                scannedResult = null,
                isScanning = true,
                workflowAction = null,
                isWorkflowRunning = false,
                workflowResult = null
            )
        }
    }

    fun clearHistory() {
        _state.update { it.copy(scanHistory = emptyList()) }
    }
}
