package com.alipay.pi.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.a2a.A2AEndpointConfig
import com.alipay.pi.a2a.A2AEndpointRepository
import com.alipay.pi.a2a.A2AConnectionTester
import com.alipay.pi.a2a.A2ASecurityException
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Backs the remote A2A endpoint management screen. Exposes the persisted endpoint list,
 * supports add/update/remove, and tests connectivity via GET /.well-known/agent.json.
 */
@HiltViewModel
class A2AEndpointViewModel @Inject constructor(
    private val endpointRepository: A2AEndpointRepository,
    private val connectionTester: A2AConnectionTester
) : ViewModel() {

    val endpoints: StateFlow<List<A2AEndpointConfig>> = endpointRepository.endpointsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()
    fun consumeToast() { _toast.value = null }

    private val _testResult = MutableStateFlow<TestResult?>(null)
    val testResult: StateFlow<TestResult?> = _testResult.asStateFlow()

    data class TestResult(
        val success: Boolean,
        val agentId: String = "",
        val agentName: String = "",
        val capabilities: List<String> = emptyList(),
        val error: String = ""
    )

    fun addEndpoint(cfg: A2AEndpointConfig, developmentBearer: String) {
        viewModelScope.launch {
            persistEndpoint(cfg, developmentBearer, "端点已添加：${cfg.name}")
        }
    }

    fun updateEndpoint(cfg: A2AEndpointConfig, developmentBearer: String) {
        viewModelScope.launch {
            persistEndpoint(cfg, developmentBearer, "端点已更新：${cfg.name}")
        }
    }

    fun removeEndpoint(agentId: String) {
        viewModelScope.launch {
            endpointRepository.remove(agentId)
            _toast.value = "端点已删除"
        }
    }

    /** Test connectivity to a remote A2A server by fetching its AgentCard. */
    fun clearCredential(agentId: String) {
        viewModelScope.launch {
            runCatching { endpointRepository.clearCredential(agentId) }
                .onSuccess { _toast.value = "开发凭据已清除" }
                .onFailure { _toast.value = "清除失败" }
        }
    }

    fun testConnection(
        agentId: String,
        url: String,
        headers: Map<String, String>,
        developmentBearer: String
    ) {
        viewModelScope.launch {
            _testResult.value = null
            val result = connectionTester.test(agentId, url, headers, developmentBearer)
            _testResult.value = TestResult(
                success = result.success,
                agentId = result.agentId,
                agentName = result.agentName,
                capabilities = result.capabilities,
                error = result.error
            )
        }
    }

    fun clearTestResult() { _testResult.value = null }

    private suspend fun persistEndpoint(
        cfg: A2AEndpointConfig,
        developmentBearer: String,
        successMessage: String
    ) {
        try {
            endpointRepository.upsert(cfg, developmentBearer)
            _toast.value = successMessage
        } catch (error: A2ASecurityException) {
            _toast.value = "保存失败：${error.errorCode}"
        } catch (_: Exception) {
            _toast.value = "保存失败"
        }
    }
}
