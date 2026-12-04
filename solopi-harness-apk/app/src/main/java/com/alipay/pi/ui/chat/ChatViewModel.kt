package com.alipay.pi.ui.chat

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.alipay.pi.data.model.*
import com.alipay.pi.data.repository.AgentConfigRepository
import com.alipay.pi.data.repository.ChatRepository
import com.alipay.pi.data.repository.ConfigRepository
import com.alipay.pi.data.repository.ConversationRepository
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import com.alipay.pi.data.repository.ToolScreenshotBudgeter
import com.alipay.pi.memory.ChatMemoryLearning
import com.alipay.pi.memory.ChatMemoryTurn
import com.alipay.pi.memory.MemoryAgentContext
import com.alipay.pi.memory.MemoryManager
import com.alipay.pi.memory.MemoryNoticeAction
import com.alipay.pi.memory.MemoryNoticeAnchor
import com.alipay.pi.memory.MemoryPreferences
import com.alipay.pi.memory.currentChatMemoryTurn
import com.alipay.pi.skill.ToolApprovalPolicy
import com.alipay.pi.service.agent.AgentExecutionService
import com.alipay.pi.service.agent.AgentState
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.skill.builtin.SecondaryDisplayToolPolicy
import com.alipay.pi.skill.builtin.SecondaryTakeoverSkill
import com.alipay.pi.testing.TestOperationGate
import com.alipay.pi.ui.setup.PermissionSetupNavigator
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.io.ByteArrayOutputStream
import java.util.UUID
import javax.inject.Inject

/**
 * ChatViewModel with integrated Skill/MCP tool calling support and conversation persistence.
 * Supports loading/switching conversations via [loadConversation].
 * Supports multimodal messages (images/documents) and tool screenshot display.
 */
@HiltViewModel
class ChatViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val chatRepository: ChatRepository,
    private val configRepository: ConfigRepository,
    private val conversationRepository: ConversationRepository,
    private val skillRegistry: SkillRegistry,
    private val gson: Gson,
    private val agentConfigRepository: AgentConfigRepository,
    private val memoryManager: MemoryManager,
    private val memoryPreferences: MemoryPreferences,
    private val memoryLearning: ChatMemoryLearning,
    private val attachmentStorage: com.alipay.pi.data.repository.AttachmentStorage,
    private val runningConfigRepository: com.alipay.pi.data.repository.RunningConfigRepository,
    private val contextPruner: com.alipay.pi.data.repository.ContextPruner,
    private val toolScreenshotBudgeter: ToolScreenshotBudgeter,
    private val soloPiSettingsRepository: SoloPiSettingsRepository,
    private val secondaryDisplayManager: SecondaryDisplayManager,
    private val operationGate: TestOperationGate,
    private val permissionSetup: PermissionSetupNavigator,
) : ViewModel() {

    companion object {
        private const val TAG = "ChatViewModel"
        private const val MAX_IMAGE_SIZE_FOR_API = 4 * 1024 * 1024 // 4MB base64 limit
        private const val MAX_FILE_SIZE = 20 * 1024 * 1024 // 20MB max file size for attachments
    }

    private val _timeline = MutableStateFlow(ChatTimeline())
    internal val timeline = _timeline.asStateFlow()
    private val messages get() = _timeline.value.messages

    private fun updateMessages(transform: (List<ChatMessage>) -> List<ChatMessage>) {
        _timeline.update { it.copy(messages = transform(it.messages)) }
    }

    private fun updateReplyDraft(draft: ChatMessage?) {
        _timeline.update { it.copy(replyDraft = draft) }
    }

    internal val memoryNotices = memoryLearning.notices

    internal fun resolveMemoryNotice(timestamp: Long, token: String, action: MemoryNoticeAction) {
        val anchor = MemoryNoticeAnchor(_currentConversationId.value, timestamp)
        viewModelScope.launch {
            try {
                if (!memoryLearning.resolve(anchor, token, action)) {
                    _error.emit(appContext.getString(com.alipay.pi.R.string.memory_notice_stale))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _error.emit(appContext.getString(com.alipay.pi.R.string.memory_action_failed))
            }
        }
    }

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _permissionPrompt = MutableStateFlow<Pair<String?, CapabilityPermission>?>(null)
    internal val permissionPrompt = _permissionPrompt.asStateFlow()

    internal fun refreshPermissionPrompt() {
        val prompt = _permissionPrompt.value ?: return
        if (!permissionSetup.needsPermission(prompt.second)) dismissPermissionPrompt()
    }

    internal fun openPermissionPrompt() {
        val (conversationId, permission) = _permissionPrompt.value ?: return
        if (conversationId != _currentConversationId.value || _isLoading.value) return
        permissionSetup.openMissing(permission)
        refreshPermissionPrompt()
    }

    internal fun dismissPermissionPrompt() { _permissionPrompt.value = null }

    private val secondaryReviewCoordinator = SecondaryReviewCoordinator(SecondarySendPreferences(appContext))
    internal val secondaryReview = secondaryReviewCoordinator.request
    internal val secondarySendUnresolved = secondaryReviewCoordinator.sendUnresolved
    internal val takeoverPrompt = AgentExecutionService.takeoverPrompt
    private val displayPreviewOwner = MutableStateFlow<DisplayControlContext?>(null)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val secondaryPreview = displayPreviewOwner.flatMapLatest { owner ->
        if (owner == null) flowOf(ChatPreviewFrame(open = false)) else {
            val health = flow {
                while (true) {
                    emit(owner.activeDisplayId())
                    delay(500)
                }
            }
            combine(secondaryDisplayManager.displayPreviewFrame, health) { frame, activeId ->
                ChatPreviewFrame(open = true, bitmap = frame?.takeIf { it.first == activeId }?.second)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ChatPreviewFrame(open = false))
    private val _canRequestTakeover = MutableStateFlow(false)
    internal val canRequestTakeover = _canRequestTakeover.asStateFlow()
    private val _pendingTakeover = MutableStateFlow(false)
    internal val pendingTakeover = _pendingTakeover.asStateFlow()
    private val _activeChatTool = MutableStateFlow<String?>(null)
    internal val activeChatTool = _activeChatTool.asStateFlow()
    internal fun requestChatTakeover() {
        if (_canRequestTakeover.value && !_isStopping.value) _pendingTakeover.value = true
    }
    internal fun respondTakeover(id: String, action: TakeoverAction) = AgentExecutionService.respondTakeover(id, action)
    internal fun respondSecondaryReview(id: Long, accepted: Boolean) = secondaryReviewCoordinator.respond(id, accepted)
    internal fun acknowledgeSecondarySend() {
        if (!_isLoading.value) secondaryReviewCoordinator.acknowledgeUnresolvedSend()
    }

    private val _isStopping = MutableStateFlow(false)
    val isStopping: StateFlow<Boolean> = _isStopping.asStateFlow()
    private var executionJob: Job? = null
    private val stopAction: () -> Unit = { stopExecution() }

    /** Fine-grained agent state for UI and notification display. */
    private val _agentState = MutableStateFlow(AgentState.IDLE)
    val agentState: StateFlow<AgentState> = _agentState.asStateFlow()

    private val _error = MutableSharedFlow<String>()
    val error: SharedFlow<String> = _error.asSharedFlow()

    /** Current conversation ID. Null means no conversation is loaded (transient mode). */
    private val _currentConversationId = MutableStateFlow<String?>(null)
    val currentConversationId: StateFlow<String?> = _currentConversationId.asStateFlow()
    private val _loadedConversationId = MutableStateFlow<String?>(null)
    val loadedConversationId: StateFlow<String?> = _loadedConversationId.asStateFlow()
    private var conversationLoadJob: Job? = null

    /** Expose the active model profile name for UI display (toolbar subtitle). */
    val activeModelName: StateFlow<String> = configRepository.activeProfileFlow
        .map { profile ->
            profile?.displayName?.ifBlank { null }
                ?: profile?.modelName?.ifBlank { null }
                ?: ""
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** Pending attachments to be sent with the next user message. */
    private val _pendingAttachments = MutableStateFlow<List<MessageAttachment>>(emptyList())
    val pendingAttachments: StateFlow<List<MessageAttachment>> = _pendingAttachments.asStateFlow()

    private var currentConfig: ModelConfig = ModelConfig()
    private var currentRunningConfig: com.alipay.pi.data.model.RunningConfig =
        com.alipay.pi.data.model.RunningConfig()

    init {
        viewModelScope.launch {
            configRepository.configFlow.collect { config ->
                currentConfig = config
            }
        }
        viewModelScope.launch {
            runningConfigRepository.runningConfigFlow.collect { config ->
                currentRunningConfig = config
            }
        }
    }

    /**
     * Load an existing conversation from the database.
     * Replaces the current message list with the persisted messages.
     * Handles SQLiteBlobTooBigException for conversations with large base64 image attachments.
     */
    fun loadConversation(conversationId: String): Job? {
        if (_isLoading.value) return null
        conversationLoadJob?.cancel()
        _loadedConversationId.value = null
        _currentConversationId.value = conversationId
        _timeline.value = ChatTimeline()
        return viewModelScope.launch {
            try {
                val persisted = conversationRepository.getMessages(conversationId)
                _timeline.value = ChatTimeline(persisted, conversationId = conversationId)
                _loadedConversationId.value = conversationId
            } catch (e: android.database.sqlite.SQLiteBlobTooBigException) {
                Log.e(TAG, "Conversation $conversationId has messages too large for CursorWindow", e)
                _error.emit("会话消息过大，无法加载。请删除包含超大图片的消息。")
                _timeline.value = ChatTimeline(conversationId = conversationId, historyLoadFailed = true)
                return@launch
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to load conversation $conversationId", e)
                _error.emit("加载会话失败: ${e.message}")
                _timeline.value = ChatTimeline(conversationId = conversationId, historyLoadFailed = true)
                return@launch
            }
            try {
                conversationRepository.touchConversation(conversationId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Unable to update conversation recency", error)
            }
        }.also { conversationLoadJob = it }
    }

    /**
     * Start a new conversation. Clears current messages and sets the conversation ID.
     * If conversationId is null, operates in transient mode (no persistence).
     */
    fun startNewConversation(conversationId: String? = null) {
        if (_isLoading.value) return
        conversationLoadJob?.cancel()
        _currentConversationId.value = conversationId
        _timeline.value = ChatTimeline(conversationId = conversationId)
        _loadedConversationId.value = conversationId
    }

    /**
     * Clear the current chat messages and persist the cleared state.
     */
    fun clearChat() {
        if (_isLoading.value) return
        val convId = _currentConversationId.value
        _timeline.value = ChatTimeline(conversationId = convId)
        if (convId != null) {
            viewModelScope.launch {
                conversationRepository.deleteMessages(convId)
            }
        }
    }

    // ========================================================================
    // Attachment Management
    // ========================================================================

    /**
     * Add an image attachment from a content:// URI.
     * Saves image to disk storage and creates attachment with file path.
     */
    fun addImageAttachment(context: Context, uri: Uri) {
        viewModelScope.launch {
            try {
                val attachment = attachmentStorage.saveImage(
                    source = com.alipay.pi.data.repository.AttachmentStorage.ImageSource.Uri(uri.toString()),
                    mimeType = context.contentResolver.getType(uri) ?: "image/*"
                )
                if (attachment != null) {
                    _pendingAttachments.update { it + attachment }
                } else {
                    _error.emit("保存图片失败")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save image attachment", e)
                _error.emit("读取图片失败: ${e.message}")
            }
        }
    }

    /**
     * Add a document attachment from a content:// URI.
     */
    fun addDocumentAttachment(context: Context, uri: Uri) {
        viewModelScope.launch {
            try {
                val fileName = withContext(Dispatchers.IO) {
                    queryFileName(context, uri) ?: "文档"
                }
                val fileSize = withContext(Dispatchers.IO) {
                    queryFileSize(context, uri)
                }
                val base64 = withContext(Dispatchers.IO) {
                    readFileAsBase64(context, uri)
                }
                val mimeType = withContext(Dispatchers.IO) {
                    context.contentResolver.getType(uri) ?: "application/octet-stream"
                }
                val attachment = MessageAttachment(
                    type = "document",
                    uri = uri.toString(),
                    mimeType = mimeType,
                    fileName = fileName,
                    fileSize = fileSize,
                    base64 = base64
                )
                _pendingAttachments.update { it + attachment }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read document attachment", e)
                _error.emit("读取文档失败: ${e.message}")
            }
        }
    }

    /**
     * Remove a pending attachment by index.
     */
    fun removeAttachment(index: Int) {
        _pendingAttachments.update { current ->
            if (index in current.indices) current.filterIndexed { i, _ -> i != index } else current
        }
    }

    // ========================================================================
    // Message Sending
    // ========================================================================

    fun sendMessage(userInput: String, fromChatComposer: Boolean = false) {
        if (_isLoading.value) return
        if (userInput.isBlank() && _pendingAttachments.value.isEmpty()) return
        dismissPermissionPrompt()

        // Collect pending attachments and clear
        val attachments = _pendingAttachments.value.takeIf { it.isNotEmpty() }
        _pendingAttachments.value = emptyList()

        val userMessage = ChatMessage(
            role = "user",
            content = userInput.ifBlank { "" },
            timestamp = nextMessageTimestamp(messages),
            attachments = attachments
        )
        updateMessages { it + userMessage }

        // Auto-generate title from first user message
        val convId = _currentConversationId.value
        if (convId != null) {
            viewModelScope.launch {
                conversationRepository.saveMessage(convId, userMessage)
                // Set title from first message if it's the first one
                val existing = conversationRepository.getMessages(convId)
                if (existing.size <= 1) {
                    val title = userInput.take(50).ifBlank { "新对话" }
                    conversationRepository.updateConversationTitle(convId, title)
                }
                conversationRepository.touchConversation(convId)
            }
        }

        val modelForTurn = currentConfig
        if (modelForTurn.apiKey.isBlank()) {
            viewModelScope.launch { _error.emit("请先在设置中配置 API Key") }
            return
        }

        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var memoryTurn: ChatMemoryTurn? = null
            var finishedNormally = false
            try {
                AgentExecutionService.registerStopAction(stopAction)
                AgentExecutionService.registerReviewCoordinator(secondaryReviewCoordinator)
                _agentState.value = AgentState.THINKING
                AgentExecutionService.updateAgentState(AgentState.THINKING)
                AgentExecutionService.start(appContext)

                val agent = agentConfigRepository.activeAgentFlow.first()
                val agentId = agent?.id ?: "default"
                val directWechatSend = isDirectWechatSend(userInput)
                val useMemory = !directWechatSend && memoryPreferences.isEnabled()
                val memoryRevision = memoryManager.clearanceRevision
                val memoryAllowed: suspend () -> Boolean = {
                    fromChatComposer && !directWechatSend && memoryManager.clearanceRevision == memoryRevision &&
                        memoryPreferences.isEnabled() && canUseMemoryTool("memory_upsert")
                }
                val turn = ChatMemoryTurn(userInput, convId, agentId, useMemory, memoryAllowed)
                memoryTurn = turn
                val requiredPermission = withContext(MemoryAgentContext(agentId, includeSharedLegacy = true) + turn) {
                    val focusMode = chatSecondaryDisplayFocusMode(soloPiSettingsRepository.settingsFlow.first(), directWechatSend)
                    if (directWechatSend && focusMode == null) {
                        _error.emit(appContext.getString(com.alipay.pi.R.string.secondary_wechat_send_requires_display))
                        return@withContext null
                    }
                    val lease = if (directWechatSend) operationGate.tryStartPhoneAction(blocksRecordingAndReplay = true) else null
                    if (directWechatSend && lease == null) {
                        _error.emit(appContext.getString(com.alipay.pi.R.string.secondary_wechat_send_device_busy))
                        return@withContext null
                    }
                    if (focusMode != null) {
                        val displayContext = DisplayControlContext(secondaryDisplayManager, focusMode)
                        val takeover = createTakeover(displayContext, lease)
                        displayPreviewOwner.value = displayContext
                        try {
                            val intent = SecondaryWechatUserIntent(userInput, lease)
                            if (directWechatSend) Log.i(TAG, "WeChat chat route=reviewed_input")
                            withContext(displayContext + secondaryReviewCoordinator + intent) { executeAgentLoop(agent, modelForTurn, takeover) }
                        } finally {
                            displayPreviewOwner.value = null
                            try {
                                withContext(NonCancellable) {
                                    try {
                                        secondaryReviewCoordinator.stop()
                                    } finally {
                                        AgentExecutionService.clearTakeover(takeover)
                                        val released = displayContext.close()
                                        if (directWechatSend) Log.i(TAG, "WeChat chat display_released=$released")
                                    }
                                }
                            } finally {
                                lease?.close()
                            }
                        }
                    } else {
                        executeAgentLoop(agent, modelForTurn)
                    }
                }
                finishedNormally = requiredPermission == null
                if (requiredPermission != null && _currentConversationId.value == convId) {
                    if (permissionSetup.needsPermission(requiredPermission)) {
                        _permissionPrompt.value = convId to requiredPermission
                    }
                    val notice = ChatMessage(
                        role = "assistant",
                        content = permissionSetup.blockedMessage(requiredPermission),
                        timestamp = nextMessageTimestamp(messages)
                    )
                    if (convId != null) conversationRepository.saveMessage(convId, notice)
                    if (_currentConversationId.value == convId) {
                        updateMessages { it + notice }
                        if (fromChatComposer) {
                            permissionSetup.openMissing(requiredPermission, requireWindowFocus = true)
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (_isStopping.value) withContext(NonCancellable) {
                    val stopped = ChatMessage(
                        role = "assistant",
                        content = appContext.getString(com.alipay.pi.R.string.chat_execution_stopped),
                        timestamp = nextMessageTimestamp(messages)
                    )
                    updateMessages { it + stopped }
                    if (convId != null) {
                        conversationRepository.saveMessage(convId, stopped)
                        conversationRepository.touchConversation(convId)
                    }
                }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Agent loop failed", e)
                val httpCode = e.message?.let { Regex("HTTP ([45][0-9]{2})").matchEntire(it)?.groupValues?.get(1) }
                val message = when {
                    e is EmptyChatReply -> appContext.getString(com.alipay.pi.R.string.chat_reply_empty)
                    httpCode != null -> appContext.getString(com.alipay.pi.R.string.chat_reply_http_error, httpCode)
                    else -> appContext.getString(com.alipay.pi.R.string.chat_reply_failed)
                }
                val notice = ChatMessage("assistant", message, nextMessageTimestamp(messages))
                updateMessages { it + notice }
                if (convId != null) {
                    conversationRepository.saveMessage(convId, notice)
                    conversationRepository.touchConversation(convId)
                }
            } finally {
                updateReplyDraft(null)
                _canRequestTakeover.value = false
                _pendingTakeover.value = false
                _activeChatTool.value = null
                _agentState.value = AgentState.IDLE
                AgentExecutionService.updateAgentState(AgentState.IDLE)
                // Stop foreground service — no longer executing
                secondaryReviewCoordinator.stop()
                AgentExecutionService.stop(appContext)
                AgentExecutionService.clearStopAction(stopAction)
                AgentExecutionService.clearReviewCoordinator(secondaryReviewCoordinator)
                _isStopping.value = false
                executionJob = null
                _isLoading.value = false
                memoryTurn?.let { turn ->
                    memoryLearning.afterTurn(turn, modelForTurn, userMessage.timestamp, finishedNormally && fromChatComposer) {
                        canUseMemoryTool("memory_delete")
                    }
                }
            }
        }
        executionJob = job
        _isLoading.value = true
        job.start()
    }

    fun stopExecution() {
        if (_isStopping.value) return
        val job = executionJob?.takeIf { it.isActive } ?: return
        _isStopping.value = true
        _agentState.value = AgentState.STOPPING
        AgentExecutionService.updateAgentState(AgentState.STOPPING)
        job.cancel()
    }

    private fun createTakeover(control: DisplayControlContext, lease: TestOperationGate.PhoneActionLease?) = SecondaryTakeover(
        port = object : TakeoverPort {
            override suspend fun pin(): Boolean = control.pinTakeoverTask()
            override suspend fun transfer(toUser: Boolean): Int {
                AgentExecutionService.clearScreenshotResult()
                return control.transferTakeoverTask(toUser)
            }
            override suspend fun forget() = control.forgetTakeoverTask()
        },
        reserve = {
            secondaryReviewCoordinator.clearCleanup()
            operationGate.tryStartTakeover(lease)
        },
        onPrompt = { owner, prompt -> AgentExecutionService.updateTakeover(owner, prompt) },
    )

    /**
     * Agent loop: send messages with tools -> if LLM calls a tool, execute it
     * and loop back; otherwise emit the text response.
     */
    private suspend fun executeAgentLoop(agent: AgentConfig?, model: ModelConfig, takeover: SecondaryTakeover? = null): CapabilityPermission? {
        val turnBudget = AgentTurnBudget()
        val directWechatSend = coroutineContext[SecondaryWechatUserIntent]?.directSend == true
        val displayControl = coroutineContext[DisplayControlContext]
        val ocrLoopGuard = if (displayControl != null) SecondaryOcrLoopGuard() else null
        val takeoverContinuation = TakeoverContinuation()
        val userRequestsTakeover = takeover != null && !directWechatSend &&
            messages.lastOrNull { it.role == "user" }?.content?.let(::requestsTakeoverAtEnd) == true
        var attemptedTakeover = false
        val convId = _currentConversationId.value

        val memoryTurn = currentChatMemoryTurn()
        val useMemory = memoryTurn?.useMemory == true
        val baseSystemPrompt = agent?.toSystemPrompt(includeMemoryGuidance = useMemory)
        val memoryContext = if (!useMemory) "" else try {
            memoryManager.chatContext(memoryTurn.userText.take(600), memoryTurn.agentId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Log.w(TAG, "Auto memory recall failed")
            ""
        }

        val systemPrompt = composeChatSystemPrompt(
            baseSystemPrompt, memoryContext, coroutineContext[DisplayControlContext] != null, directWechatSend
        )

        while (turnBudget.tryStartTurn()) {
            coroutineContext.ensureActive()
            val takeoverTool = SecondaryTakeoverSkill.NAME
            val startWithTakeover = _pendingTakeover.value && _canRequestTakeover.value &&
                displayControl?.activeDisplayId() != null

            // Update state: waiting for LLM response
            _agentState.value = AgentState.WAITING_FOR_RESPONSE
            AgentExecutionService.updateAgentState(AgentState.WAITING_FOR_RESPONSE)

            val assistantMessage = ChatMessage(role = "assistant", content = "", timestamp = nextMessageTimestamp(messages))
            val assistantIndex = messages.size
            updateMessages { it + assistantMessage }
            var assistantCommitted = false

            try {
                val sb = StringBuilder()
                val toolCallsAccumulator = ModelToolCallBatch()
                var finishReason: String? = null

                // Build messages with system prompt prepended (not persisted),
                // then apply context pruning to prevent 422 RequestTooLarge
                val rawMessagesForApi = buildList {
                    if (!systemPrompt.isNullOrBlank()) {
                        add(ChatMessage(role = "system", content = systemPrompt))
                    }
                    addAll(messages.dropLast(1)) // exclude empty assistant placeholder
                }
                val preparedMessages = toolScreenshotBudgeter.prepare(
                    rawMessagesForApi,
                    currentRunningConfig.maxInputLength,
                    currentRunningConfig.lightContextConfig.toolResultPruningConfig.enabled
                )
                val messagesForApi = contextPruner.prune(preparedMessages, currentRunningConfig)

                val toolDefinitions = getToolDefinitionsForApi(takeover != null).filter {
                    takeoverContinuation.isOffered(it.function.name)
                }
                val takeoverOffered = toolDefinitions.any { it.function.name == takeoverTool }
                val toolNames = toolDefinitions.mapTo(mutableSetOf()) { it.function.name }
                var hasToolDelta = false
                val allowDraft = canStreamReplyDraft(
                    toolsOffered = toolDefinitions.isNotEmpty(),
                    startWithTakeover = startWithTakeover,
                    userRequestsTakeover = userRequestsTakeover,
                    directWechatSend = directWechatSend,
                )
                if (!startWithTakeover || !takeoverOffered) chatRepository.streamChatWithTools(
                    config = model,
                    messages = messagesForApi,
                    tools = toolDefinitions,
                    strict = true,
                    sessionId = convId?.toString()
                ).collect { event ->
                    when (event) {
                        is StreamEvent.Content -> {
                            sb.append(event.text)
                            if (allowDraft && !hasToolDelta && !_pendingTakeover.value) {
                                updateReplyDraft(draftReply(sb.toString(), toolNames)?.let { assistantMessage.copy(content = it) })
                            }
                        }
                        is StreamEvent.ToolCallDelta -> {
                            hasToolDelta = true
                            updateReplyDraft(null)
                            toolCallsAccumulator.append(event)
                        }
                        is StreamEvent.Done -> { finishReason = event.reason }
                        is StreamEvent.Error -> throw RuntimeException(event.message)
                    }
                }

                val modelToolCalls = toolCallsAccumulator.validate(finishReason)
                Log.d(TAG, "Stream finished: toolCallsCount=${toolCallsAccumulator.size}, contentLength=${sb.length}")

                if (modelToolCalls.isEmpty()) {
                    check(finishReason == null || finishReason == "stop") { "Model reply did not complete" }
                    check(!containsLeakedModelToolCall(sb.toString(), toolNames)) {
                        "模型工具调用格式异常，此次工具调用未执行；请检查模型服务的工具调用兼容性"
                    }
                }
                val manualTakeoverRequested = _pendingTakeover.value && _canRequestTakeover.value
                val validatedToolCalls = if (modelToolCalls.isEmpty() &&
                    (startWithTakeover || (finishReason in listOf(null, "stop") && manualTakeoverRequested) ||
                        (finishReason == "stop" && userRequestsTakeover && !attemptedTakeover)) &&
                    takeoverOffered &&
                    displayControl?.activeDisplayId() != null) {
                    val id = "local_takeover_${UUID.randomUUID()}"
                    val arguments = JsonParser.parseString("""{"reason":"other"}""").asJsonObject
                    listOf(ValidatedModelToolCall(
                        OpenAIToolCallMsg(id = id, function = OpenAIFunctionCall(takeoverTool, arguments.toString())),
                        ToolCall(id = id, name = takeoverTool, arguments = arguments)
                    ))
                } else modelToolCalls
                if (validatedToolCalls.any { it.call.name == takeoverTool }) {
                    attemptedTakeover = true
                    _pendingTakeover.value = false
                    _canRequestTakeover.value = false
                }

                if (validatedToolCalls.isEmpty()) {
                    val text = sb.toString()
                    if (draftReply(text, toolNames) == null) throw EmptyChatReply()
                    val finalMsg = assistantMessage.copy(content = text)
                    if (convId != null) {
                        conversationRepository.saveMessage(convId, finalMsg)
                        conversationRepository.touchConversation(convId)
                    }
                    _timeline.update { it.commitReply(assistantIndex, finalMsg) }
                    assistantCommitted = true
                    memoryTurn?.finalReplyTimestamp = assistantMessage.timestamp
                    return null
                }

                updateReplyDraft(null)

                // Build the OpenAIToolCallMsg list for API context
                val completedToolCalls = validatedToolCalls.map { it.message }

                // Update assistant message with tool_calls info and display summary
                val toolSummary = validatedToolCalls.joinToString("\n") {
                    "🔧 调用工具: ${it.call.name}"
                }
                val displayContent = (if (sb.isNotEmpty()) sb.toString() + "\n" else "") + toolSummary

                val updatedAssistant = ChatMessage(
                    role = "assistant",
                    content = displayContent,
                    timestamp = assistantMessage.timestamp,
                    toolCalls = completedToolCalls
                )
                val completedIds = mutableSetOf<String>()
                var repeatedOcrFailure = false
                var terminalTakeoverStatus: String? = null
                var requiredPermission: CapabilityPermission? = null
                val mixedTakeoverBatch = validatedToolCalls.size != 1 &&
                    validatedToolCalls.any { it.call.name == SecondaryTakeoverSkill.NAME }
                val restrictedAtBatchStart = takeoverContinuation.restricted
                val offeredAtBatchStart = toolDefinitions.mapTo(mutableSetOf()) { it.function.name }
                try {
                    withContext(NonCancellable) {
                        if (convId != null) conversationRepository.saveMessage(convId, updatedAssistant)
                        updateMessages { msgs ->
                            val updated = msgs.toMutableList()
                            updated[updated.lastIndex] = updatedAssistant
                            updated
                        }
                        assistantCommitted = true
                    }

                    coroutineContext.ensureActive()
                    _agentState.value = AgentState.EXECUTING_TOOLS
                    AgentExecutionService.updateAgentState(AgentState.EXECUTING_TOOLS)

                    for (validated in validatedToolCalls) {
                        coroutineContext.ensureActive()
                        val toolCall = ocrLoopGuard?.prepareScreenshot(validated.call) ?: validated.call
                        _activeChatTool.value = toolCall.name
                        val blocked = takeoverContinuation.blocked(toolCall.name, toolCall.id, toolCall.arguments.size() == 0)
                            ?: if (mixedTakeoverBatch) ToolResult(toolCall.id,
                                "Takeover must be requested alone. No action in this batch was executed.", true) else null
                            ?: if (restrictedAtBatchStart && toolCall.name !in offeredAtBatchStart) ToolResult(toolCall.id,
                                "This tool was not available when the batch was planned. Replan after reading the current screen.", true) else null
                        val guarded = blocked ?: secondaryReviewCoordinator.blockUnresolvedSend(toolCall.name, toolCall.id)
                            ?: ocrLoopGuard?.takeUnless { toolCall.name == SecondaryTakeoverSkill.NAME }
                                ?.blockedResult(toolCall.name, toolCall.id, toolCall.arguments)
                            ?: if (directWechatSend && toolCall.name in wechatCoordinatePasteTools) {
                                Log.i(TAG, "WeChat chat reason=generic_coordinate_paste_blocked")
                                ToolResult(toolCall.id, "For this WeChat message, use the dedicated preparation and writing tools. No text was entered.", isError = true)
                            } else null
                        // Only the single top-level request may suspend for takeover. Indirect tools
                        // (including parallel batches and imported skills) never inherit this context.
                        val rawResult = guarded ?: if (toolCall.name == SecondaryTakeoverSkill.NAME && takeover != null) {
                            withContext(takeover) { skillRegistry.executeTool(toolCall) }
                        } else skillRegistry.executeTool(toolCall)
                        if (guarded == null) {
                            if (toolCall.name == SecondaryTakeoverSkill.NAME) {
                                when (val status = runCatching { JsonParser.parseString(rawResult.content).asJsonObject.get("status")?.asString }.getOrNull()) {
                                    "resumed", "user_finished" -> {
                                        takeoverContinuation.returned(status == "user_finished")
                                        ocrLoopGuard?.onTakeoverReturned()
                                    }
                                    "skipped", "unavailable" -> takeoverContinuation.declined()
                                    "timed_out" -> terminalTakeoverStatus = "timed_out"
                                    "transfer_unconfirmed" -> terminalTakeoverStatus = "transfer_unconfirmed"
                                }
                            } else takeoverContinuation.observed(toolCall.name, rawResult)
                        }
                        val stopForOcr = blocked == null && toolCall.name != SecondaryTakeoverSkill.NAME &&
                            ocrLoopGuard?.record(toolCall.name, rawResult, toolCall.arguments) == true
                        val result = ocrLoopGuard?.withObservationHint(rawResult) ?: rawResult

                        Log.d(TAG, "Tool result received: error=${result.isError}")
                        if (toolCall.name == "secondary_read_screen_text" || toolCall.name == "phone_read_screen_text") {
                            Log.d(TAG, "Secondary OCR outcome: ${ocrLoopGuard?.lastObservationOutcome()?.name ?: "UNAVAILABLE"}")
                        }
                        val screenshotAttachments = extractScreenshotAttachments(toolCall.name, result.content)
                        val displayContent = if (!screenshotAttachments.isNullOrEmpty()) {
                            val cleaned = result.content.replace(Regex("data:image/[^;]+;base64,[A-Za-z0-9+/=]+"), "[screenshot]")
                            "[${toolCall.name}] $cleaned"
                        } else {
                            "[${toolCall.name}] ${result.content}"
                        }

                        val toolMessage = ChatMessage(
                            role = "tool",
                            content = displayContent,
                            timestamp = nextMessageTimestamp(messages),
                            toolCallId = toolCall.id,
                            toolName = toolCall.name,
                            attachments = screenshotAttachments
                        )
                        withContext(NonCancellable) {
                            if (convId != null) conversationRepository.saveMessage(convId, toolMessage)
                            updateMessages { it + toolMessage }
                            completedIds.add(toolCall.id)
                        }
                        requiredPermission = rawResult.requiredPermission
                        _canRequestTakeover.value = requiredPermission == null && takeoverOffered && !directWechatSend &&
                            !takeoverContinuation.restricted && !secondarySendUnresolved.value &&
                            displayControl?.activeDisplayId() != null
                        if (!_canRequestTakeover.value) _pendingTakeover.value = false
                        if (requiredPermission != null) break
                        if (stopForOcr ||
                            (blocked == null && guarded != null && toolCall.name != "run_tool_batch" && ocrLoopGuard?.shouldStopAfterBlockedAction() == true)) {
                            repeatedOcrFailure = true
                            break
                        }
                        if (_pendingTakeover.value) break
                    }
                } finally {
                    _activeChatTool.value = null
                    if (assistantCommitted) withContext(NonCancellable) {
                        for (message in interruptedToolMessages(
                            validatedToolCalls, completedIds, nextMessageTimestamp(messages),
                            pausedForPermission = requiredPermission != null
                        )) {
                            if (convId != null) conversationRepository.saveMessage(convId, message)
                            updateMessages { it + message }
                        }
                    }
                }
                if (requiredPermission != null) return requiredPermission
                if (terminalTakeoverStatus != null) {
                    val notice = ChatMessage(role = "assistant", content = appContext.getString(
                        if (terminalTakeoverStatus == "timed_out") com.alipay.pi.R.string.takeover_timeout
                        else com.alipay.pi.R.string.takeover_unconfirmed
                    ), timestamp = nextMessageTimestamp(messages))
                    if (convId != null) conversationRepository.saveMessage(convId, notice)
                    updateMessages { it + notice }
                    return null
                }
                if (repeatedOcrFailure) {
                    val notice = ChatMessage(
                        role = "assistant",
                        content = appContext.getString(when {
                            ocrLoopGuard?.wechatRecipientUnverified == true -> com.alipay.pi.R.string.chat_secondary_wechat_recipient_unverified
                            ocrLoopGuard?.wechatInputConnectionUnavailable == true -> com.alipay.pi.R.string.chat_secondary_wechat_input_unavailable
                            ocrLoopGuard?.wechatOperationFailure == WechatOperationFailure.SEND_UNCERTAIN -> com.alipay.pi.R.string.chat_secondary_wechat_send_unconfirmed
                            ocrLoopGuard?.wechatOperationFailure == WechatOperationFailure.INPUT_UNCERTAIN -> com.alipay.pi.R.string.chat_secondary_wechat_input_unconfirmed
                            ocrLoopGuard?.wechatOperationFailure == WechatOperationFailure.TITLE -> com.alipay.pi.R.string.chat_secondary_wechat_title_unconfirmed
                            ocrLoopGuard?.wechatOperationFailure == WechatOperationFailure.WINDOW -> com.alipay.pi.R.string.chat_secondary_wechat_window_changed
                            ocrLoopGuard?.wechatOperationFailure == WechatOperationFailure.INPUT_AREA -> com.alipay.pi.R.string.chat_secondary_wechat_input_area_invalid
                            ocrLoopGuard?.wechatOperationFailure != null -> com.alipay.pi.R.string.chat_secondary_wechat_operation_failed
                            ocrLoopGuard?.inputUncertain == true -> com.alipay.pi.R.string.chat_secondary_input_uncertain
                            ocrLoopGuard?.lastObservationOutcome() == SecondaryOcrOutcome.SCREEN_CHANGED -> com.alipay.pi.R.string.chat_secondary_screen_changed_stop
                            else -> com.alipay.pi.R.string.chat_secondary_ocr_repeated_failure
                        }),
                        timestamp = nextMessageTimestamp(messages)
                    )
                    if (convId != null) {
                        conversationRepository.saveMessage(convId, notice)
                        conversationRepository.touchConversation(convId)
                    }
                    updateMessages { it + notice }
                    return null
                }
            } finally {
                if (!assistantCommitted && _currentConversationId.value == convId) {
                    _timeline.update {
                        it.copy(messages = discardModelPlaceholder(it.messages, assistantIndex, assistantMessage.timestamp), replyDraft = null)
                    }
                }
            }
        }
        coroutineContext.ensureActive()
        val notice = ChatMessage(
            role = "assistant",
            content = appContext.getString(com.alipay.pi.R.string.chat_execution_turn_limit),
            timestamp = nextMessageTimestamp(messages)
        )
        if (convId != null) {
            conversationRepository.saveMessage(convId, notice)
            conversationRepository.touchConversation(convId)
        }
        updateMessages { it + notice }
        return null
    }

    /**
     * Extract screenshot attachments from tool result content and save to disk.
     * Phone automation tools may return base64 image data - we save it to disk
     * and return attachment with file path instead of inline base64.
     */
    private suspend fun extractScreenshotAttachments(toolName: String, resultContent: String): List<MessageAttachment>? {
        // Only check tools that can produce screenshots
        val screenshotTools = setOf("phone_screenshot", "secondary_screenshot", "phone_click_element", "phone_click",
            "phone_long_click", "phone_swipe", "phone_scroll", "phone_press_back",
            "phone_press_home", "phone_press_recents", "phone_open_app", "phone_input_text")
        if (toolName !in screenshotTools) return null

        return try {
            val json = JsonParser.parseString(resultContent).asJsonObject
            val messageField = json.get("message")?.asString

            // Check if message field contains a base64 data URI (screenshot)
            if (messageField != null && messageField.startsWith("data:image/")) {
                val attachment = attachmentStorage.saveImage(
                    source = com.alipay.pi.data.repository.AttachmentStorage.ImageSource.Base64(messageField),
                    fileName = "${toolName}_screenshot_${System.currentTimeMillis()}.jpg",
                    mimeType = extractMimeTypeFromDataUri(messageField)
                )
                attachment?.let { listOf(it) }
            } else {
                null
            }
        } catch (e: Exception) {
            // Not JSON or no screenshot — ignore
            null
        }
    }

    private fun extractMimeTypeFromDataUri(dataUri: String): String {
        // data:image/jpeg;base64,... → image/jpeg
        val mimeStart = dataUri.indexOf(":")
        val mimeEnd = dataUri.indexOf(";")
        return if (mimeStart >= 0 && mimeEnd > mimeStart) {
            dataUri.substring(mimeStart + 1, mimeEnd)
        } else {
            "image/jpeg"
        }
    }

    private suspend fun getToolDefinitionsForApi(takeoverAvailable: Boolean): List<OpenAIToolDef> {
        val definitions = SecondaryDisplayToolPolicy.visibleDefinitions(
            skillRegistry.getAllToolDefinitions(includeSecondaryDisplay = coroutineContext[DisplayControlContext] != null),
            coroutineContext[DisplayControlContext] != null
        )
        val directWechatSend = coroutineContext[SecondaryWechatUserIntent]?.directSend == true
        val turn = currentChatMemoryTurn()
        val memoryEnabled = turn?.useMemory == true && memoryPreferences.isEnabled()
        val writesAllowed = memoryEnabled && turn?.allowWrites?.invoke() == true
        return definitions.filterNot {
            (directWechatSend && it.name in wechatCoordinatePasteTools) ||
                (it.name == SecondaryTakeoverSkill.NAME && !takeoverAvailable) ||
                (it.name in ChatMemoryTurn.tools && (!memoryEnabled || (it.name != "memory_search" && !writesAllowed)))
        }.map { tool ->
            OpenAIToolDef(
                type = "function",
                function = OpenAIFunctionDef(
                    name = tool.name,
                    description = tool.description,
                    parameters = tool.parameters
                )
            )
        }
    }

    private suspend fun canUseMemoryTool(tool: String): Boolean {
        if (skillRegistry.getSkillForTool(tool) == null) return false
        val approval = try {
            runningConfigRepository.runningConfigFlow.first().approvalLevel
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        return !ToolApprovalPolicy.requiresApproval(approval, tool)
    }

    // ========================================================================
    // File Reading Helpers
    // ========================================================================

    private fun readImageAsBase64(context: Context, uri: Uri): Triple<String, Long, String> {
        val fileName = queryFileName(context, uri) ?: "image"
        val fileSize = queryFileSize(context, uri)

        if (fileSize > MAX_FILE_SIZE) {
            throw RuntimeException("文件过大 (${String.format("%.1f", fileSize / 1024.0 / 1024.0)}MB)，最大支持 20MB")
        }

        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw RuntimeException("Cannot open URI: $uri")

        val bytes = inputStream.use { it.readBytes() }

        // Compress if too large
        val base64 = if (bytes.size > MAX_IMAGE_SIZE_FOR_API) {
            val bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw RuntimeException("无法解码图片，文件可能已损坏")
            val outputStream = ByteArrayOutputStream()
            // Compress to JPEG with 80% quality
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, outputStream)
            bitmap.recycle()
            val compressedBytes = outputStream.toByteArray()
            val mimeType = context.contentResolver.getType(uri) ?: "image/jpeg"
            "data:$mimeType;base64,${Base64.encodeToString(compressedBytes, Base64.NO_WRAP)}"
        } else {
            val mimeType = context.contentResolver.getType(uri) ?: "image/jpeg"
            "data:$mimeType;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
        }

        return Triple(fileName, fileSize, base64)
    }

    private fun readFileAsBase64(context: Context, uri: Uri): String? {
        val fileSize = queryFileSize(context, uri)
        if (fileSize > MAX_FILE_SIZE) {
            throw RuntimeException("文件过大 (${String.format("%.1f", fileSize / 1024.0 / 1024.0)}MB)，最大支持 20MB")
        }
        val inputStream = context.contentResolver.openInputStream(uri) ?: return null
        val bytes = inputStream.use { it.readBytes() }
        val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"
        return "data:$mimeType;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
    }

    private fun queryFileName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIndex >= 0) cursor.getString(nameIndex) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun queryFileSize(context: Context, uri: Uri): Long {
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst() && sizeIndex >= 0) cursor.getLong(sizeIndex) else 0L
            } ?: 0L
        } catch (e: Exception) {
            0L
        }
    }

}

/** Sealed class for stream events */
private class EmptyChatReply : Exception()

sealed class StreamEvent {
    data class Content(val text: String) : StreamEvent()
    data class ToolCallDelta(val index: Int, val id: String?, val name: String?, val arguments: String?) : StreamEvent()
    data class Done(val reason: String?) : StreamEvent()
    data class Error(val message: String) : StreamEvent()
}
