package com.alipay.pi.ui.test

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.data.repository.ConversationRepository
import com.alipay.pi.testing.TestCaseGenerator
import com.alipay.pi.testing.TestExecutionEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Backs the "save conversation as test case" dialog surfaced from the chat top bar.
 *
 * Supports two modes:
 * - **Record mode** ([save]): Extracts tool_calls directly from the conversation history
 *   via [TestExecutionEngine.recordFromConversation]. No LLM involved; fast but no assertions.
 * - **Generate mode** ([generate]): Uses [TestCaseGenerator] to ask the LLM to analyze the
 *   conversation and produce structured test steps with assertions. Slower but produces
 *   richer test cases.
 */
@HiltViewModel
class SaveCaseViewModel @Inject constructor(
    private val executionEngine: TestExecutionEngine,
    private val conversationRepository: ConversationRepository,
    private val testCaseGenerator: TestCaseGenerator
) : ViewModel() {

    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving.asStateFlow()

    private val _result = MutableStateFlow<Result?>(null)
    val result: StateFlow<Result?> = _result.asStateFlow()

    fun consumeResult() { _result.value = null }

    /** Derive a default case name + intent from the conversation's first user message. */
    suspend fun suggestNameAndIntent(conversationId: String): Pair<String, String> {
        return try {
            val msgs = conversationRepository.getMessages(conversationId)
            val firstUser = msgs.firstOrNull { it.role == "user" && it.content.isNotBlank() }
            val intent = firstUser?.content ?: ""
            val name = intent.take(50).ifBlank { "测试用例" }
            name to intent
        } catch (e: android.database.sqlite.SQLiteBlobTooBigException) {
            Log.debug("Messages too large for suggestNameAndIntent: ${e.message}")
            "测试用例" to ""
        }
    }

    /** Record mode: extract tool calls directly from conversation (no LLM, no assertions). */
    fun save(conversationId: String, name: String, intent: String) {
        viewModelScope.launch {
            _saving.value = true
            try {
                val caseId = executionEngine.recordFromConversation(
                    conversationId = conversationId,
                    name = name.ifBlank { "测试用例" },
                    intent = intent
                )
                _result.value = if (caseId != null) Result.Success(caseId) else Result.NoToolCalls
            } catch (e: Exception) {
                _result.value = Result.Error(e.message ?: "保存失败")
            } finally {
                _saving.value = false
            }
        }
    }

    /**
     * Generate mode: use LLM to analyze the conversation and produce test steps with assertions.
     * Falls back to record mode if generation fails.
     */
    fun generate(conversationId: String, name: String, intent: String) {
        viewModelScope.launch {
            _saving.value = true
            try {
                val messages = try {
                    conversationRepository.getMessages(conversationId)
                } catch (e: android.database.sqlite.SQLiteBlobTooBigException) {
                    Log.debug("Messages too large for LLM generation: ${e.message}")
                    _result.value = Result.Error("会话消息过大，无法智能生成。请尝试直接录制模式。")
                    _saving.value = false
                    return@launch
                }
                val result = testCaseGenerator.generate(
                    messages = messages,
                    intent = intent.ifBlank { name },
                    name = name.ifBlank { "测试用例" }
                )
                if (result != null) {
                    _result.value = Result.Success(result.caseId, generated = true, stepCount = result.stepCount)
                } else {
                    // Fallback to record mode
                    Log.debug("LLM generation failed, falling back to record mode")
                    val caseId = executionEngine.recordFromConversation(
                        conversationId = conversationId,
                        name = name.ifBlank { "测试用例" },
                        intent = intent
                    )
                    _result.value = if (caseId != null) Result.Success(caseId, generated = false) else Result.NoToolCalls
                }
            } catch (e: Exception) {
                _result.value = Result.Error(e.message ?: "生成失败")
            } finally {
                _saving.value = false
            }
        }
    }

    /**
     * Minimal logger — avoids importing android.util.Log just for the fallback message.
     */
    private object Log {
        private const val TAG = "SaveCaseViewModel"
        fun debug(msg: String) = android.util.Log.d(TAG, msg)
    }

    sealed interface Result {
        data class Success(
            val caseId: String,
            val generated: Boolean = false,
            val stepCount: Int = 0
        ) : Result
        object NoToolCalls : Result
        data class Error(val message: String) : Result
    }
}