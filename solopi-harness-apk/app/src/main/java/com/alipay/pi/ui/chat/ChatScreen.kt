package com.alipay.pi.ui.chat

import android.graphics.Bitmap
import com.alipay.pi.service.agent.actions
import com.alipay.pi.service.agent.descriptionResource

import android.net.Uri
import android.widget.Toast
import android.widget.TextView
import java.io.File
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.TextSnippet
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.core.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import android.graphics.BitmapFactory
import androidx.core.net.toUri
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import coil.compose.rememberAsyncImagePainter
import com.alipay.pi.service.agent.AgentState
import com.alipay.pi.service.agent.AgentExecutionService
import com.alipay.pi.R
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.MessageAttachment
import com.alipay.pi.memory.MemoryNotice
import com.alipay.pi.memory.MemoryNoticeAction
import com.alipay.pi.memory.MemoryNoticeAnchor
import com.alipay.pi.ui.test.SaveCaseViewModel
import com.alipay.pi.ui.navigation.WorkspaceTopBar
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.LinkResolverDef
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin

/**
 * Full Compose chat screen — displays messages, input field, and model selector.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    conversationId: String?,
    onOpenDrawer: () -> Unit = {},
    viewModel: ChatViewModel = hiltViewModel(),
    contentPadding: PaddingValues = PaddingValues(),
) {
    LifecycleResumeEffect(Unit) {
        AgentExecutionService.setChatStatusVisible(true)
        viewModel.refreshPermissionPrompt()
        onPauseOrDispose { AgentExecutionService.setChatStatusVisible(false) }
    }
    val conversationMessages by viewModel.messages.collectAsStateWithLifecycle()
    val memoryNotices by viewModel.memoryNotices.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val turns = remember(conversationMessages, isLoading) { chatTurns(conversationMessages, isLoading) }
    val isStopping by viewModel.isStopping.collectAsStateWithLifecycle()
    val agentState by viewModel.agentState.collectAsStateWithLifecycle()
    val currentConvId by viewModel.currentConversationId.collectAsStateWithLifecycle()
    val permissionPrompt by viewModel.permissionPrompt.collectAsStateWithLifecycle()
    val activeModelName by viewModel.activeModelName.collectAsStateWithLifecycle()
    val pendingAttachments by viewModel.pendingAttachments.collectAsStateWithLifecycle()
    val secondaryReview by viewModel.secondaryReview.collectAsStateWithLifecycle()
    val takeoverPrompt by viewModel.takeoverPrompt.collectAsStateWithLifecycle()
    val activeTool by viewModel.activeChatTool.collectAsStateWithLifecycle()
    val latestAssistant = conversationMessages.lastOrNull { it.role != "tool" }
    val currentNarration = remember(latestAssistant, agentState) {
        if (agentState == AgentState.EXECUTING_TOOLS) currentToolNarration(latestAssistant) else null
    }
    val previewFrame by viewModel.secondaryPreview.collectAsStateWithLifecycle()
    val canRequestTakeover by viewModel.canRequestTakeover.collectAsStateWithLifecycle()
    val pendingTakeover by viewModel.pendingTakeover.collectAsStateWithLifecycle()
    val secondarySendUnresolved by viewModel.secondarySendUnresolved.collectAsStateWithLifecycle()
    val overlayReviewId by com.alipay.pi.service.agent.AgentExecutionService.overlayReviewId.collectAsStateWithLifecycle()
    val overlayReviewResolvedId by com.alipay.pi.service.agent.AgentExecutionService.overlayReviewResolvedId.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val markdown = remember(context) {
        Markwon.builder(context)
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TablePlugin.create(context))
            .usePlugin(object : AbstractMarkwonPlugin() {
                override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                    val links = LinkResolverDef()
                    builder.linkResolver { view, url ->
                        val uri = Uri.parse(url)
                        if (uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()) {
                            links.resolve(view, url)
                        }
                    }
                }
            })
            .build()
    }
    val saveCaseViewModel: SaveCaseViewModel = hiltViewModel()
    val saveCaseResult by saveCaseViewModel.result.collectAsStateWithLifecycle()

    var inputText by rememberSaveable { mutableStateOf("") }
    var showAttachmentPicker by remember { mutableStateOf(false) }
    var showSaveCaseDialog by rememberSaveable { mutableStateOf(false) }
    var saveCaseError by rememberSaveable { mutableStateOf<String?>(null) }
    var showSecondaryPreview by remember { mutableStateOf(false) }
    LaunchedEffect(isLoading) {
        if (!isLoading) showSecondaryPreview = false
    }
    val listState = rememberLazyListState()
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val mimeType = context.contentResolver.getType(uri) ?: ""
            if (mimeType.startsWith("image/")) {
                viewModel.addImageAttachment(context, uri)
            } else {
                viewModel.addDocumentAttachment(context, uri)
            }
        }
    }

    // Full-screen image viewer state
    var fullScreenImageUri by remember { mutableStateOf<String?>(null) }

    secondaryReview?.takeIf { it.id != overlayReviewId && it.id == overlayReviewResolvedId }?.let { review ->
        SecondaryReviewDialog(
            request = review,
            isStopping = isStopping,
            onStop = viewModel::stopExecution,
            onResponse = { accepted -> viewModel.respondSecondaryReview(review.id, accepted) },
        )
    }

    // Conversation loading is handled by SoloPiApp() which owns the ChatViewModel.
    // No redundant LaunchedEffect here — it caused double loadConversation calls.

    // Auto-scroll to bottom when new messages arrive
    LaunchedEffect(currentConvId, turns.size, turns.lastOrNull()?.replies?.lastOrNull()?.timestamp) {
        if (turns.isNotEmpty()) {
            listState.animateScrollToItem(turns.lastIndex)
        }
    }

    val latestMemoryNoticeCount = turns.lastOrNull()?.replies?.lastOrNull()?.let {
        memoryNotices[MemoryNoticeAnchor(currentConvId, it.timestamp)]?.size
    } ?: 0
    LaunchedEffect(latestMemoryNoticeCount) {
        if (latestMemoryNoticeCount > 0 && turns.isNotEmpty() && listState.firstVisibleItemIndex >= turns.lastIndex - 1) {
            listState.animateScrollToItem(turns.lastIndex)
        }
    }

    // Error handling
    LaunchedEffect(Unit) {
        viewModel.error.collect { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    // Save-case result handling
    LaunchedEffect(saveCaseResult) {
        when (val r = saveCaseResult) {
            is SaveCaseViewModel.Result.Success -> {
                Toast.makeText(context, R.string.chat_case_saved, Toast.LENGTH_SHORT).show()
                showSaveCaseDialog = false
                saveCaseViewModel.consumeResult()
            }
            is SaveCaseViewModel.Result.NoToolCalls -> {
                saveCaseError = context.getString(R.string.chat_case_no_steps)
                saveCaseViewModel.consumeResult()
            }
            is SaveCaseViewModel.Result.Error -> {
                saveCaseError = r.message
                saveCaseViewModel.consumeResult()
            }
            null -> {}
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            WorkspaceTopBar(
                title = "SoloPi",
                onOpenDrawer = onOpenDrawer,
                centered = true,
                actions = {
                    if (currentConvId != null) {
                        IconButton(onClick = {
                            saveCaseError = null
                            showSaveCaseDialog = true
                        }) {
                            Icon(
                                Icons.Filled.BookmarkAdd,
                                contentDescription = stringResource(R.string.chat_save_case),
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .padding(contentPadding)
                .imePadding()
        ) {
            takeoverPrompt?.takeUnless { showSecondaryPreview }?.let { prompt ->
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(stringResource(R.string.takeover_title), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(prompt.descriptionResource()), style = MaterialTheme.typography.bodySmall)
                    Row {
                        prompt.actions().forEach { (action, label) ->
                            TextButton(onClick = { viewModel.respondTakeover(prompt.id, action) }) { Text(stringResource(label)) }
                        }
                    }
                }
            }
            if (secondarySendUnresolved) {
                Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.secondary_send_unresolved), modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                    TextButton(onClick = viewModel::acknowledgeSecondarySend, enabled = !isLoading) {
                        Text(stringResource(R.string.secondary_send_acknowledge))
                    }
                }
            }
            // Message list
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                state = listState,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(turns, key = { it.key }) { turn ->
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val renderMessage: @Composable (ChatMessage) -> Unit = { message ->
                            MessageBubble(message, markdown, onImageClick = { uri -> fullScreenImageUri = uri })
                            for (notice in memoryNotices[MemoryNoticeAnchor(currentConvId, message.timestamp)].orEmpty()) {
                                ChatMemoryNotice(notice) { action -> viewModel.resolveMemoryNotice(message.timestamp, notice.token, action) }
                            }
                        }
                        turn.user?.let { renderMessage(it) }
                        if (isLoading && agentState != AgentState.IDLE && turn.key == turns.lastOrNull()?.key) {
                            AgentStateIndicator(
                                state = agentState,
                                tool = activeTool,
                                narration = currentNarration,
                                hasReceipts = turn.steps.any { it.receipt != null },
                                pendingTakeover = pendingTakeover,
                                preview = previewFrame.takeUnless { takeoverPrompt?.stage == TakeoverStage.USER_CONTROL },
                                onPreview = {
                                    focusManager.clearFocus()
                                    keyboard?.hide()
                                    showSecondaryPreview = true
                                },
                            )
                        }
                        if (turn.steps.isNotEmpty() || turn.reasoning.isNotEmpty()) {
                            ChatExecutionTimeline(
                                steps = turn.steps,
                                reasoning = turn.reasoning,
                                onImageClick = { fullScreenImageUri = it },
                            )
                        }
                        turn.replies.forEach { renderMessage(it) }
                    }
                }
            }

            val permission = permissionPrompt?.takeIf { it.first == currentConvId }?.second
            if (!isLoading && permission != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(permission.label),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = viewModel::dismissPermissionPrompt) {
                        Text(stringResource(R.string.permission_setup_dismiss))
                    }
                    TextButton(onClick = viewModel::openPermissionPrompt) {
                        Text(stringResource(R.string.permission_setup_configure))
                    }
                }
            }

            ChatComposer(
                text = inputText,
                onTextChange = { inputText = it },
                modelName = activeModelName,
                attachments = pendingAttachments,
                isLoading = isLoading,
                isStopping = isStopping,
                onAddAttachment = { showAttachmentPicker = true },
                onRemoveAttachment = viewModel::removeAttachment,
                onStop = viewModel::stopExecution,
                onSend = {
                    viewModel.sendMessage(inputText.trim(), fromChatComposer = true)
                    inputText = ""
                }
            )
        }
    }
    if (showSecondaryPreview) {
        val prompt = takeoverPrompt
        ModalBottomSheet(onDismissRequest = { showSecondaryPreview = false }) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp)
                    .navigationBarsPadding().padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.chat_secondary_preview),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    TextButton(onClick = viewModel::stopExecution, enabled = isLoading && !isStopping) {
                        Text(stringResource(if (isStopping) R.string.chat_execution_stopping else R.string.chat_stop_execution))
                    }
                }
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val bitmap = previewFrame
                    if (bitmap != null && prompt?.stage != TakeoverStage.USER_CONTROL) {
                        Image(
                            bitmap.asImageBitmap(), contentDescription = stringResource(R.string.chat_secondary_preview),
                            modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp),
                            contentScale = ContentScale.Fit,
                        )
                    } else if (prompt == null) {
                        Text(stringResource(R.string.chat_secondary_preview_unavailable))
                    }
                    if (prompt != null) {
                        Text(stringResource(prompt.descriptionResource()))
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            prompt.actions().forEach { (action, label) ->
                                TextButton(onClick = {
                                    viewModel.respondTakeover(prompt.id, action)
                                    if (action == TakeoverAction.TAKE) showSecondaryPreview = false
                                }, enabled = !isStopping) { Text(stringResource(label)) }
                            }
                        }
                    } else if (canRequestTakeover || pendingTakeover) {
                        Button(
                            onClick = viewModel::requestChatTakeover, enabled = !pendingTakeover && !isStopping,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(if (pendingTakeover) R.string.chat_takeover_pending else R.string.takeover_take)) }
                    }
                    TextButton(onClick = { showSecondaryPreview = false }) { Text(stringResource(R.string.chat_close)) }
                }
            }
        }
    }
    // Full-screen image viewer dialog
    if (fullScreenImageUri != null) {
        FullScreenImageDialog(
            imageUri = fullScreenImageUri!!,
            onDismiss = { fullScreenImageUri = null }
        )
    }

    // Attachment type picker dialog
    if (showAttachmentPicker) {
        AttachmentPickerDialog(
            onDismiss = { showAttachmentPicker = false },
            onPickImage = {
                showAttachmentPicker = false
                filePickerLauncher.launch(arrayOf("image/*"))
            },
            onPickDocument = {
                showAttachmentPicker = false
                filePickerLauncher.launch(
                    arrayOf(
                        "application/pdf", "text/plain", "application/msword",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "application/vnd.ms-excel",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        "application/vnd.ms-powerpoint",
                        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                        "text/csv", "application/json", "application/xml"
                    )
                )
            }
        )
    }

    val savingCase by saveCaseViewModel.saving.collectAsStateWithLifecycle()
    if (showSaveCaseDialog && currentConvId != null) {
        SaveCaseSheet(
            conversationId = requireNotNull(currentConvId),
            saving = savingCase,
            error = saveCaseError,
            viewModel = saveCaseViewModel,
            onDismiss = { showSaveCaseDialog = false },
            onSubmit = { saveCaseError = null },
        )
    }
}

private enum class SaveCaseMode(val title: Int, val description: Int, val action: Int) {
    DIRECT(R.string.chat_case_direct, R.string.chat_case_direct_desc, R.string.common_save),
    GENERATE(R.string.chat_case_generate, R.string.chat_case_generate_desc, R.string.chat_case_generate),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SaveCaseSheet(
    conversationId: String,
    saving: Boolean,
    error: String?,
    viewModel: SaveCaseViewModel,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    var name by rememberSaveable(conversationId) { mutableStateOf("") }
    var intent by rememberSaveable(conversationId) { mutableStateOf("") }
    var loaded by rememberSaveable(conversationId) { mutableStateOf(false) }
    var mode by rememberSaveable(conversationId) { mutableStateOf(SaveCaseMode.DIRECT) }
    val submitting by rememberUpdatedState(saving)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !submitting })
    val editable = loaded && !saving

    LaunchedEffect(conversationId) {
        if (!loaded) {
            val (suggestedName, suggestedIntent) = viewModel.suggestNameAndIntent(conversationId)
            name = suggestedName
            intent = suggestedIntent
            loaded = true
        }
    }
    ModalBottomSheet(
        sheetState = sheetState,
        onDismissRequest = { if (!saving) onDismiss() },
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.chat_case_save_title), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss, enabled = !saving) {
                    Icon(Icons.Filled.Close, stringResource(R.string.common_cancel))
                }
            }
            OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.chat_case_name)) },
                singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(intent, { intent = it }, label = { Text(stringResource(R.string.chat_case_intent)) },
                minLines = 2, maxLines = 4, enabled = editable, modifier = Modifier.fillMaxWidth())
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SaveCaseMode.entries.forEach { option ->
                    val selected = mode == option
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().selectable(selected, enabled = editable, role = Role.RadioButton) { mode = option }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            RadioButton(selected = selected, onClick = null, enabled = editable)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(stringResource(option.title), style = MaterialTheme.typography.titleSmall)
                                Text(stringResource(option.description), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            if (error != null) Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Button(
                onClick = {
                    onSubmit()
                    when (mode) {
                        SaveCaseMode.DIRECT -> viewModel.save(conversationId, name, intent)
                        SaveCaseMode.GENERATE -> viewModel.generate(conversationId, name, intent)
                    }
                },
                enabled = editable && name.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (saving) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                    Spacer(Modifier.width(8.dp))
                }
                Text(stringResource(if (saving) R.string.chat_case_saving else mode.action))
            }
        }
    }
}

@Composable
private fun SecondaryReviewDialog(
    request: SecondaryReviewRequest,
    isStopping: Boolean,
    onStop: () -> Unit,
    onResponse: (Boolean) -> Unit,
) {
    val bitmap = remember(request.id) { BitmapFactory.decodeByteArray(request.image, 0, request.image.size) }
    DisposableEffect(bitmap) { onDispose { bitmap?.recycle() } }
    var scale by remember(request.id) { mutableFloatStateOf(1f) }
    var offset by remember(request.id) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Dialog(onDismissRequest = { onResponse(false) }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.94f), shape = MaterialTheme.shapes.small) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.secondary_review_title),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    TextButton(onClick = onStop, enabled = !isStopping) {
                        Text(stringResource(if (isStopping) R.string.chat_execution_stopping else R.string.chat_stop_execution))
                    }
                }
                Column(Modifier.heightIn(max = 140.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(when (request.details.stage) {
                        SecondaryReviewStage.BEFORE_INPUT -> R.string.secondary_review_before_input
                        SecondaryReviewStage.AFTER_FOCUS -> R.string.secondary_review_after_focus
                        SecondaryReviewStage.ALREADY_FOCUSED -> R.string.secondary_review_already_focused
                        SecondaryReviewStage.BEFORE_SEND -> R.string.secondary_review_before_send
                        SecondaryReviewStage.AFTER_SEND -> R.string.secondary_review_after_send
                    }), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.secondary_review_contact, request.details.contact), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.secondary_review_message, request.details.text), style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(8.dp))
                if (bitmap != null) {
                    Image(bitmap = bitmap.asImageBitmap(), contentDescription = stringResource(R.string.secondary_review_title),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.weight(1f).fillMaxWidth().clip(MaterialTheme.shapes.small)
                            .pointerInput(request.id) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    scale = (scale * zoom).coerceIn(1f, 4f)
                                    val limitX = size.width * (scale - 1f) / 2f
                                    val limitY = size.height * (scale - 1f) / 2f
                                    val next = offset + pan
                                    offset = androidx.compose.ui.geometry.Offset(next.x.coerceIn(-limitX, limitX), next.y.coerceIn(-limitY, limitY))
                                }
                            }.graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y })
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { onResponse(false) }, enabled = !isStopping) { Text(stringResource(R.string.secondary_review_reject)) }
                    TextButton(onClick = { onResponse(true) }, enabled = bitmap != null && !isStopping) { Text(stringResource(R.string.secondary_review_confirm)) }
                }
            }
        }
    }
}

@Composable
private fun ChatMemoryNotice(notice: MemoryNotice, resolve: (MemoryNoticeAction) -> Unit) {
    val change = notice.change
    val label = when {
        change.after?.pending == true -> R.string.memory_pending
        change.after == null -> R.string.memory_forgot
        change.before == null -> R.string.memory_saved
        else -> R.string.memory_updated
    }
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
            Text(change.latest.content, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                if (change.after?.pending == true) {
                    TextButton(onClick = { resolve(MemoryNoticeAction.DISCARD) }) { Text(stringResource(R.string.memory_discard)) }
                    TextButton(onClick = { resolve(MemoryNoticeAction.APPROVE) }) { Text(stringResource(R.string.memory_approve)) }
                } else {
                    TextButton(onClick = { resolve(MemoryNoticeAction.UNDO) }) { Text(stringResource(R.string.memory_undo)) }
                }
            }
        }
    }
}

@Composable
private fun MessageBubble(
    message: ChatMessage,
    markdown: Markwon,
    onImageClick: (String) -> Unit
) {
    val isUser = message.role == "user"
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val copyMessage = {
        if (message.content.isNotBlank()) {
            clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(message.content))
            Toast.makeText(context, R.string.chat_copied, Toast.LENGTH_SHORT).show()
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Text(
            text = if (isUser) stringResource(R.string.chat_you) else "SoloPi",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 2.dp)
        )
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = if (isUser) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
            contentColor = if (isUser) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            modifier = if (isUser) Modifier.widthIn(max = 320.dp).pointerInput(message.content) {
                detectTapGestures(onLongPress = { copyMessage() })
            } else Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                // Render attachments (images) as thumbnails
                val imageAttachments = message.attachments?.filter { it.type == "image" }
                if (!imageAttachments.isNullOrEmpty()) {
                    ImageThumbnailRow(
                        attachments = imageAttachments,
                        onClick = onImageClick
                    )
                }

                // Render document attachments
                val docAttachments = message.attachments?.filter { it.type == "document" }
                if (!docAttachments.isNullOrEmpty()) {
                    for (doc in docAttachments) {
                        val (iconColor, iconLabel) = getDocumentIconInfo(doc.mimeType)
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.padding(vertical = 2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = iconColor.copy(alpha = 0.15f)
                                ) {
                                    Text(
                                        text = iconLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = iconColor,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = doc.fileName ?: stringResource(R.string.chat_document),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.widthIn(max = 200.dp)
                                )
                                if (doc.fileSize > 0) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = formatFileSize(doc.fileSize),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    )
                                }
                            }
                        }
                    }
                }

                // Render text content — strip base64 data URIs for cleanliness
                // (ViewModel already strips them for new messages; this handles old DB messages)
                val hasImageAttachments = !imageAttachments.isNullOrEmpty()
                val displayContent = message.content
                    .replace(Regex("data:image/[^;]+;base64,[A-Za-z0-9+/=]+"), "[screenshot]")
                    .takeIf { it.isNotBlank() }
                if (displayContent != null) {
                    if (hasImageAttachments) Spacer(modifier = Modifier.height(4.dp))
                    val bodyStyle = if (hasImageAttachments) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
                    if (isUser) {
                        Text(
                            text = displayContent,
                            style = bodyStyle,
                        )
                    } else {
                        val rendered = remember(markdown, displayContent) { markdown.toMarkdown(displayContent) }
                        val textColor = LocalContentColor.current.toArgb()
                        val linkColor = MaterialTheme.colorScheme.primary.toArgb()
                        AndroidView(
                            modifier = Modifier.fillMaxWidth(),
                            factory = { TextView(it).apply { includeFontPadding = false } },
                            update = { view ->
                                view.textSize = bodyStyle.fontSize.value
                                view.setTextColor(textColor)
                                view.setLinkTextColor(linkColor)
                                if (view.tag !== rendered) {
                                    markdown.setParsedMarkdown(view, rendered)
                                    view.tag = rendered
                                }
                                view.setOnLongClickListener {
                                    copyMessage()
                                    true
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatExecutionTimeline(
    steps: List<ChatExecutionStep>,
    reasoning: List<String>,
    onImageClick: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier = Modifier.clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClickLabel = stringResource(
                if (expanded) R.string.chat_trace_collapse else R.string.chat_trace_expand
            )) { expanded = !expanded }
            .heightIn(min = 48.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val color = MaterialTheme.colorScheme.onSurfaceVariant
        Text(
            if (steps.isEmpty()) stringResource(R.string.chat_reasoning)
            else stringResource(R.string.chat_execution_trace, steps.size),
            style = MaterialTheme.typography.labelSmall,
            color = color,
        )
        Icon(
            if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = color,
        )
    }
    if (expanded) {
        Column(Modifier.fillMaxWidth().padding(start = 12.dp)) {
            if (reasoning.isNotEmpty()) {
                Text(
                    reasoning.joinToString("\n\n"),
                    modifier = Modifier.padding(vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            steps.forEach { step ->
                key(step.id) {
                    var showReceipt by rememberSaveable { mutableStateOf(false) }
                    val receipt = step.receipt
                    val label = if (receipt == null) R.string.chat_trace_no_receipt else R.string.chat_trace_receipt
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable(enabled = receipt != null) { showReceipt = !showReceipt }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(chatToolLabel(step.name)), Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(label), style = MaterialTheme.typography.labelSmall)
                        if (receipt != null) Icon(
                            if (showReceipt) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    if (showReceipt && receipt != null) {
                        val text = remember(receipt.content) {
                            receipt.content.replace(Regex("data:image/[^;]+;base64,[A-Za-z0-9+/=]+"), "[screenshot]")
                        }
                        val images = receipt.attachments.orEmpty().filter { it.type == "image" }
                        if (images.isNotEmpty()) ImageThumbnailRow(images, onImageClick)
                        Text(text, style = MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun ImageThumbnailRow(
    attachments: List<MessageAttachment>,
    onClick: (String) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        for (attachment in attachments) {
            // New architecture: attachment.uri is the file path
            // Legacy: attachment.base64 might have data URI
            val imageUri = when {
                // File path stored (new architecture)
                attachment.uri.startsWith("/") -> attachment.uri
                // Legacy base64 stored in base64 field
                attachment.base64?.startsWith("data:") == true -> attachment.base64
                // Legacy base64 without data: prefix
                attachment.base64 != null -> "data:image/jpeg;base64,${attachment.base64}"
                // Fallback to uri (might be content:// or invalid)
                else -> attachment.uri
            }

            ImageThumbnail(
                imageUri = imageUri,
                onClick = { onClick(imageUri) },
                modifier = Modifier
                    .size(120.dp)
                    .clip(RoundedCornerShape(8.dp))
            )
        }
    }
}

@Composable
private fun ImageThumbnail(
    imageUri: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val imageModel = remember(imageUri) {
        when {
            // File path (new architecture)
            imageUri.startsWith("/") -> File(imageUri)
            // Data URI (legacy or generated)
            imageUri.startsWith("data:image/") && imageUri.contains(";base64,") -> {
                try {
                    val base64Data = imageUri.substringAfter(";base64,")
                    android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
                } catch (e: Exception) {
                    imageUri
                }
            }
            // Regular URI
            else -> imageUri.toUri()
        }
    }

    Image(
        painter = rememberAsyncImagePainter(model = imageModel),
        contentDescription = stringResource(R.string.chat_screenshot),
        modifier = modifier.clickable(onClick = onClick),
        contentScale = ContentScale.Crop
    )
}

@Composable
private fun FullScreenImageDialog(
    imageUri: String,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f),
            shape = MaterialTheme.shapes.large
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Handle both file paths (new) and data URIs (legacy)
                val imageModel = remember(imageUri) {
                    when {
                        // File path (new architecture)
                        imageUri.startsWith("/") -> File(imageUri)
                        // Data URI (legacy)
                        imageUri.startsWith("data:image/") && imageUri.contains(";base64,") -> {
                            try {
                                val base64Data = imageUri.substringAfter(";base64,")
                                android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
                            } catch (e: Exception) {
                                imageUri
                            }
                        }
                        // Regular URI
                        else -> imageUri.toUri()
                    }
                }
                Image(
                    painter = rememberAsyncImagePainter(model = imageModel),
                    contentDescription = stringResource(R.string.chat_fullscreen),
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit
                )

                // Close button
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(R.string.chat_close),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .size(32.dp)
                            .background(
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                                RoundedCornerShape(16.dp)
                            )
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatComposer(
    text: String,
    onTextChange: (String) -> Unit,
    modelName: String,
    attachments: List<MessageAttachment>,
    isLoading: Boolean,
    isStopping: Boolean,
    onAddAttachment: () -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    onStop: () -> Unit,
    onSend: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val expanded = focused || text.isNotEmpty() || attachments.isNotEmpty()
    val canSend = text.isNotBlank() || attachments.isNotEmpty()
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(20.dp),
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, if (focused) colors.primary else colors.outlineVariant)
    ) {
        Column {
            if (attachments.isNotEmpty()) {
                PendingAttachmentsBar(attachments, onRemoveAttachment)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .padding(horizontal = 4.dp)
            ) {
                BasicTextField(
                    value = text,
                    onValueChange = onTextChange,
                    modifier = Modifier
                        .align(if (expanded) Alignment.TopStart else Alignment.CenterStart)
                        .fillMaxWidth()
                        .padding(
                            start = if (expanded) 12.dp else 52.dp,
                            end = if (!expanded && isLoading) 52.dp else 12.dp,
                            top = if (expanded) 12.dp else 0.dp,
                            bottom = if (expanded) 48.dp else 0.dp
                        )
                        .onFocusChanged { focused = it.isFocused },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = if (isLoading) colors.onSurface.copy(alpha = 0.38f) else colors.onSurface
                    ),
                    cursorBrush = SolidColor(colors.primary),
                    maxLines = 4,
                    enabled = !isLoading,
                    decorationBox = { innerTextField ->
                        Box(
                            Modifier.heightIn(min = if (expanded) 28.dp else 48.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (text.isEmpty()) {
                                Text(
                                    stringResource(R.string.hint_message),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            innerTextField()
                        }
                    }
                )
                Row(
                    modifier = Modifier
                        .align(if (expanded) Alignment.BottomStart else Alignment.CenterStart)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onAddAttachment, enabled = !isLoading) {
                        Icon(
                            Icons.Filled.Add,
                            contentDescription = stringResource(R.string.chat_add_attachment)
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        if (expanded && modelName.isNotBlank()) {
                            Text(
                                modelName,
                                modifier = Modifier.padding(end = 8.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (isLoading || canSend) {
                        FilledIconButton(
                            onClick = if (isLoading) onStop else onSend,
                            enabled = !isLoading || !isStopping,
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(
                                if (isLoading) Icons.Filled.Stop else Icons.Filled.ArrowUpward,
                                contentDescription = stringResource(
                                    if (isLoading) R.string.chat_stop_execution else R.string.send
                                )
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PendingAttachmentsBar(
    attachments: List<MessageAttachment>,
    onRemove: (Int) -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for ((index, attachment) in attachments.withIndex()) {
                when (attachment.type) {
                    "image" -> {
                        Box {
                            ImageThumbnail(
                                imageUri = attachment.uri,
                                onClick = {},
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(RoundedCornerShape(8.dp))
                            )
                            IconButton(
                                onClick = { onRemove(index) },
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(20.dp)
                            ) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.chat_remove_attachment),
                                    modifier = Modifier.size(12.dp),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                    "document" -> {
                        val (iconColor, iconLabel) = getDocumentIconInfo(attachment.mimeType)
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = iconColor.copy(alpha = 0.15f)
                                ) {
                                    Text(
                                        text = iconLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = iconColor,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = attachment.fileName ?: stringResource(R.string.chat_document),
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.widthIn(max = 80.dp)
                                )
                                IconButton(
                                    onClick = { onRemove(index) },
                                    modifier = Modifier.size(20.dp)
                                ) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = stringResource(R.string.chat_remove_attachment),
                                        modifier = Modifier.size(12.dp),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentPickerDialog(
    onDismiss: () -> Unit,
    onPickImage: () -> Unit,
    onPickDocument: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_add_attachment)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Image option
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onPickImage)
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.Image,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(stringResource(R.string.chat_image), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(R.string.chat_image_formats),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                HorizontalDivider()
                // Document option
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onPickDocument)
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.Description,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(stringResource(R.string.chat_document), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(R.string.chat_document_formats),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

/**
 * Get an appropriate icon color and label for a document based on its MIME type.
 */
@Composable
private fun getDocumentIconInfo(mimeType: String?): Pair<Color, String> {
    return when {
        mimeType == null -> Color.Gray to stringResource(R.string.chat_file)
        mimeType == "application/pdf" -> Color(0xFFD32F2F) to "PDF"
        mimeType.startsWith("text/") -> Color(0xFF1976D2) to "TXT"
        mimeType.contains("word") || mimeType.contains("wordprocessing") -> Color(0xFF1565C0) to "Word"
        mimeType.contains("excel") || mimeType.contains("spreadsheet") -> Color(0xFF2E7D32) to "Excel"
        mimeType.contains("powerpoint") || mimeType.contains("presentation") -> Color(0xFFE65100) to "PPT"
        else -> Color.Gray to stringResource(R.string.chat_file)
    }
}

private fun formatFileSize(size: Long): String {
    return when {
        size < 1024 -> "${size}B"
        size < 1024 * 1024 -> "${String.format("%.1f", size / 1024.0)}KB"
        else -> "${String.format("%.1f", size / 1024.0 / 1024.0)}MB"
    }
}

/**
 * Shows the current execution phase alongside the live secondary display.
 */
@Composable
private fun AgentStateIndicator(
    state: AgentState,
    tool: String?,
    narration: String?,
    hasReceipts: Boolean,
    pendingTakeover: Boolean,
    preview: Bitmap?,
    onPreview: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 1.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Animated pulsing dot
            val infiniteTransition = rememberInfiniteTransition(label = "agent_state")
            val alpha by infiniteTransition.animateFloat(
                initialValue = 0.3f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 800),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "pulse_alpha"
            )
            val dotColor = when (state) {
                AgentState.THINKING -> MaterialTheme.colorScheme.primary
                AgentState.EXECUTING_TOOLS -> MaterialTheme.colorScheme.tertiary
                AgentState.WAITING_FOR_RESPONSE -> MaterialTheme.colorScheme.secondary
                AgentState.IDLE, AgentState.STOPPING -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            val currentAction = when {
                state == AgentState.STOPPING -> stringResource(R.string.chat_execution_stopping)
                pendingTakeover -> stringResource(R.string.chat_takeover_pending)
                state == AgentState.EXECUTING_TOOLS && tool != null ->
                    stringResource(R.string.chat_action_running, stringResource(chatToolLabel(tool)))
                state == AgentState.EXECUTING_TOOLS -> stringResource(R.string.chat_action_running, stringResource(R.string.chat_action_other))
                hasReceipts -> stringResource(R.string.chat_planning_next_action)
                else -> stringResource(R.string.chat_planning_first_action)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(6.dp).background(dotColor.copy(alpha = alpha), RoundedCornerShape(50)))
                    Text(currentAction, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (narration != null && !pendingTakeover) {
                    Text(narration, modifier = Modifier.padding(start = 14.dp), maxLines = 2,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (preview != null) {
                val openLabel = stringResource(R.string.chat_secondary_preview)
                Surface(
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Black,
                    modifier = Modifier.size(width = 54.dp, height = 96.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button, onClickLabel = openLabel, onClick = onPreview),
                ) {
                    Image(
                        bitmap = remember(preview) { preview.asImageBitmap() },
                        contentDescription = stringResource(R.string.chat_secondary_live_screen),
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                }
            }
        }
    }
}
