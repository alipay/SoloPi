package com.alipay.pi.ui.chat

import com.alipay.pi.service.agent.actions
import com.alipay.pi.service.agent.descriptionResource

import android.net.Uri
import android.widget.Toast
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import android.graphics.BitmapFactory
import androidx.core.net.toUri
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.rememberAsyncImagePainter
import com.alipay.pi.service.agent.AgentState
import com.alipay.pi.R
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.MessageAttachment
import com.alipay.pi.memory.MemoryNotice
import com.alipay.pi.memory.MemoryNoticeAction
import com.alipay.pi.memory.MemoryNoticeAnchor
import com.alipay.pi.ui.test.SaveCaseViewModel

/**
 * Full Compose chat screen — displays messages, input field, and model selector.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    conversationId: String?,
    onOpenDrawer: () -> Unit = {},
    viewModel: ChatViewModel = hiltViewModel(),
    contentPadding: androidx.compose.foundation.layout.PaddingValues = androidx.compose.foundation.layout.PaddingValues(),
    onNewConversation: () -> Unit = {}
) {
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val memoryNotices by viewModel.memoryNotices.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val isStopping by viewModel.isStopping.collectAsStateWithLifecycle()
    val agentState by viewModel.agentState.collectAsStateWithLifecycle()
    val currentConvId by viewModel.currentConversationId.collectAsStateWithLifecycle()
    val activeModelName by viewModel.activeModelName.collectAsStateWithLifecycle()
    val pendingAttachments by viewModel.pendingAttachments.collectAsStateWithLifecycle()
    val secondaryReview by viewModel.secondaryReview.collectAsStateWithLifecycle()
    val takeoverPrompt by viewModel.takeoverPrompt.collectAsStateWithLifecycle()
    val secondarySendUnresolved by viewModel.secondarySendUnresolved.collectAsStateWithLifecycle()
    val overlayReviewId by com.alipay.pi.service.agent.AgentExecutionService.overlayReviewId.collectAsStateWithLifecycle()
    val overlayReviewResolvedId by com.alipay.pi.service.agent.AgentExecutionService.overlayReviewResolvedId.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val saveCaseViewModel: SaveCaseViewModel = hiltViewModel()
    val saveCaseResult by saveCaseViewModel.result.collectAsStateWithLifecycle()

    var inputText by rememberSaveable { mutableStateOf("") }
    var showAttachmentPicker by remember { mutableStateOf(false) }
    var showSaveCaseDialog by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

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
        SecondaryReviewDialog(review, onResponse = { accepted -> viewModel.respondSecondaryReview(review.id, accepted) })
    }

    // Conversation loading is handled by SoloPiApp() which owns the ChatViewModel.
    // No redundant LaunchedEffect here — it caused double loadConversation calls.

    // Auto-scroll to bottom when new messages arrive
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    val latestMemoryNoticeCount = messages.lastOrNull()?.let {
        memoryNotices[MemoryNoticeAnchor(currentConvId, it.timestamp)]?.size
    } ?: 0
    LaunchedEffect(latestMemoryNoticeCount) {
        if (latestMemoryNoticeCount > 0 && messages.isNotEmpty() && listState.firstVisibleItemIndex >= messages.lastIndex - 1) {
            listState.animateScrollToItem(messages.lastIndex)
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
                Toast.makeText(context, R.string.chat_case_no_steps, Toast.LENGTH_LONG).show()
                saveCaseViewModel.consumeResult()
            }
            is SaveCaseViewModel.Result.Error -> {
                Toast.makeText(context, r.message, Toast.LENGTH_LONG).show()
                saveCaseViewModel.consumeResult()
            }
            null -> {}
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text("SoloPi", style = MaterialTheme.typography.titleMedium)
                },
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.nav_open_drawer))
                    }
                },
                actions = {
                    IconButton(onClick = onNewConversation, enabled = !isLoading) {
                        Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.drawer_new_chat))
                    }
                    if (currentConvId != null) {
                        TextButton(onClick = { showSaveCaseDialog = true }) {
                            Icon(
                                Icons.Filled.BookmarkAdd,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(stringResource(R.string.chat_save_case), style = MaterialTheme.typography.labelMedium)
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
            takeoverPrompt?.let { prompt ->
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
                items(messages, key = { it.timestamp }) { message ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        MessageBubble(message = message, onImageClick = { uri -> fullScreenImageUri = uri })
                        for (notice in memoryNotices[MemoryNoticeAnchor(currentConvId, message.timestamp)].orEmpty()) {
                            ChatMemoryNotice(notice) { action -> viewModel.resolveMemoryNotice(message.timestamp, notice.token, action) }
                        }
                    }
                }
            }

            // Agent state indicator bar (shows current execution state when active)
            if (agentState != AgentState.IDLE) {
                AgentStateIndicator(state = agentState)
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

    val convIdForSave = currentConvId
    val savingCase by saveCaseViewModel.saving.collectAsStateWithLifecycle()
    val saveResult by saveCaseViewModel.result.collectAsStateWithLifecycle()
    LaunchedEffect(saveResult) {
        if (saveResult is SaveCaseViewModel.Result.Success) {
            showSaveCaseDialog = false
            saveCaseViewModel.consumeResult()
        }
    }
    if (showSaveCaseDialog && convIdForSave != null) {
        var caseName by remember(convIdForSave) { mutableStateOf("") }
        var caseIntent by remember(convIdForSave) { mutableStateOf("") }
        var suggested by remember(convIdForSave) { mutableStateOf(false) }
        LaunchedEffect(convIdForSave) {
            if (!suggested) {
                val (n, i) = saveCaseViewModel.suggestNameAndIntent(convIdForSave)
                caseName = n
                caseIntent = i
                suggested = true
            }
        }
        AlertDialog(
            onDismissRequest = { if (!savingCase) showSaveCaseDialog = false },
            title = { Text(stringResource(R.string.chat_case_save_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.chat_case_save_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = caseName,
                        onValueChange = { caseName = it },
                        label = { Text(stringResource(R.string.chat_case_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = caseIntent,
                        onValueChange = { caseIntent = it },
                        label = { Text(stringResource(R.string.chat_case_intent)) },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        stringResource(R.string.chat_case_options),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { saveCaseViewModel.save(convIdForSave, caseName, caseIntent) },
                        enabled = !savingCase && caseName.isNotBlank()
                    ) { Text(stringResource(R.string.chat_case_direct)) }
                    Button(
                        onClick = { saveCaseViewModel.generate(convIdForSave, caseName, caseIntent) },
                        enabled = !savingCase && caseName.isNotBlank()
                    ) {
                        if (savingCase) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text(stringResource(R.string.chat_case_generate))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showSaveCaseDialog = false }, enabled = !savingCase) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun SecondaryReviewDialog(request: SecondaryReviewRequest, onResponse: (Boolean) -> Unit) {
    val bitmap = remember(request.id) { BitmapFactory.decodeByteArray(request.image, 0, request.image.size) }
    DisposableEffect(bitmap) { onDispose { bitmap?.recycle() } }
    var scale by remember(request.id) { mutableFloatStateOf(1f) }
    var offset by remember(request.id) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Dialog(onDismissRequest = { onResponse(false) }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.94f), shape = MaterialTheme.shapes.small) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(stringResource(R.string.secondary_review_title), style = MaterialTheme.typography.titleMedium)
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
                    TextButton(onClick = { onResponse(false) }) { Text(stringResource(R.string.secondary_review_reject)) }
                    TextButton(onClick = { onResponse(true) }, enabled = bitmap != null) { Text(stringResource(R.string.secondary_review_confirm)) }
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
    onImageClick: (String) -> Unit
) {
    val isUser = message.role == "user"
    val isTool = message.role == "tool"
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Text(
            text = when {
                isUser -> stringResource(R.string.chat_you)
                isTool -> when (message.toolName) {
                    "chat_with_codefuse" -> "CodeFuse" // Historical tool results saved before the Skill was removed.
                    "chat_with_agent" -> if (message.content.contains("\"to_agent\":\"orchestrator\"") ||
                        message.content.contains("远程") || message.content.contains("CodeFuse")) stringResource(R.string.chat_remote_agent) else stringResource(R.string.chat_tool_named, "chat_with_agent")
                    else -> if (message.toolName != null) stringResource(R.string.chat_tool_named, message.toolName) else stringResource(R.string.chat_tool)
                }
                else -> "SoloPi"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 2.dp)
        )
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = when {
                isUser -> MaterialTheme.colorScheme.primaryContainer
                isTool -> MaterialTheme.colorScheme.tertiaryContainer
                else -> MaterialTheme.colorScheme.secondaryContainer
            },
            modifier = Modifier
                .widthIn(max = 320.dp)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onLongPress = {
                            val textToCopy = message.content
                            if (textToCopy.isNotBlank()) {
                                clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(textToCopy))
                                Toast.makeText(context, R.string.chat_copied, Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                }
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
                    if (hasImageAttachments) {
                        // Has image attachments, show summary text below the thumbnail
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = displayContent,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (isTool && (message.toolName == "chat_with_codefuse" || message.toolName == "chat_with_agent")) {
                        // A2A remote agent result — render with code block support + collapsible
                        RemoteAgentResultContent(content = displayContent)
                    } else {
                        Text(
                            text = displayContent,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        }
    }
}

/**
 * Renders A2A remote agent results with code block support and collapsible sections.
 * Detects fenced code blocks (```...```) and renders them in monospace,
 * and collapses long responses behind a "展开/收起" toggle.
 */
@Composable
private fun RemoteAgentResultContent(content: String) {
    var expanded by remember { mutableStateOf(content.lines().size <= 15) }

    // Parse JSON outside of composable calls to avoid try/catch restriction
    val parsedResult = remember(content) {
        try {
            val json = com.google.gson.JsonParser.parseString(content).asJsonObject
            Triple(
                json.get("content")?.asString ?: content,  // resultText
                json.get("success")?.asBoolean,             // success
                json.get("intent")?.asString                // intent
            )
        } catch (_: Exception) {
            Triple(content, null as Boolean?, null as String?)
        }
    }
    val resultText = parsedResult.first
    val successStatus = parsedResult.second
    val intentLabel = parsedResult.third

    Column {
        val lines = resultText.lines()
        val displayLines = if (expanded) lines else lines.take(10)

        for (line in displayLines) {
            if (line.startsWith("```") || line.endsWith("```")) {
                continue
            }
            val isCodeLike = line.trimStart().let {
                it.startsWith("//") || it.startsWith("#") || it.startsWith("import ") ||
                it.startsWith("fun ") || it.startsWith("val ") || it.startsWith("var ") ||
                it.startsWith("class ") || it.startsWith("if ") || it.startsWith("for ") ||
                it.startsWith("def ") || it.startsWith("return ") || it.startsWith("git ") ||
                it.startsWith("$ ") || it.startsWith("> ") || it.contains(Regex("^[\\s]*[{}()\\[;]$"))
            }
            Text(
                text = line,
                style = if (isCodeLike) MaterialTheme.typography.bodySmall.copy(
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                ) else MaterialTheme.typography.bodyMedium
            )
        }

        if (lines.size > 10) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) stringResource(R.string.chat_collapse) else stringResource(R.string.chat_expand_lines, lines.size))
            }
        }

        // Show success/failure status
        if (successStatus != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 4.dp)
            ) {
                Icon(
                    imageVector = if (successStatus) Icons.Filled.CheckCircle else Icons.Filled.Error,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = if (successStatus) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.size(4.dp))
                Text(
                    text = if (successStatus) stringResource(R.string.chat_task_complete) else stringResource(R.string.chat_task_failed),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (successStatus) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
                if (intentLabel != null) {
                    Spacer(Modifier.size(8.dp))
                    AssistChip(onClick = {}, label = { Text(intentLabel, style = MaterialTheme.typography.labelSmall) })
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
        tonalElevation = 1.dp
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
 * Compact agent state indicator bar showing the current execution phase.
 * Displays an animated dot + state description text.
 */
@Composable
private fun AgentStateIndicator(state: AgentState) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 1.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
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
                AgentState.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(dotColor.copy(alpha = alpha), RoundedCornerShape(4.dp))
            )
            Text(
                text = state.description,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
