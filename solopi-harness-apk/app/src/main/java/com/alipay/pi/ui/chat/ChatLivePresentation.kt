package com.alipay.pi.ui.chat

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alipay.pi.R
import com.alipay.pi.service.agent.AgentState
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun ChatProgressFeed(stages: List<ChatProgressStage>, running: Boolean) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val recent = visibleChatProgress(stages)
    val shown = if (expanded) stages else recent
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (recent.size < stages.size || stages.any { it.actions.size > 1 }) {
            Row(
                Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { expanded = !expanded }
                    .heightIn(min = 48.dp).padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(stringResource(if (expanded) R.string.chat_trace_collapse else R.string.chat_trace_expand),
                    color = color, style = MaterialTheme.typography.labelMedium)
                Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null, modifier = Modifier.size(16.dp), tint = color)
            }
        }
        for (stage in shown) key(stage.key) {
            val status = progressStatus(stage.lastAction, running)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.padding(top = 7.dp).size(5.dp).clip(RoundedCornerShape(50)).background(color))
                Column(Modifier.weight(1f)) {
                    Text(stage.narration ?: stringResource(stage.label), color = color,
                        style = MaterialTheme.typography.bodyMedium)
                    if (status != null) Text(status, color = color, style = MaterialTheme.typography.labelSmall)
                    if (expanded && stage.actions.size > 1) {
                        for (action in stage.actions) key(action.id) {
                            val actionStatus = progressStatus(action, running)
                            Text(
                                if (actionStatus == null) stringResource(chatToolLabel(action.name))
                                else stringResource(R.string.chat_progress_detail_status,
                                    stringResource(chatToolLabel(action.name)), actionStatus),
                                modifier = Modifier.padding(start = 10.dp, top = 4.dp), color = color,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun progressStatus(step: ChatExecutionStep, running: Boolean): String? = when (chatProgressOutcome(step)) {
    ChatProgressOutcome.PENDING -> stringResource(if (running) R.string.chat_step_waiting else R.string.chat_step_unconfirmed)
    ChatProgressOutcome.UNCONFIRMED -> stringResource(R.string.chat_step_unconfirmed)
    ChatProgressOutcome.BLOCKED -> stringResource(R.string.chat_progress_blocked)
    ChatProgressOutcome.RETURNED -> null
}

@Composable
internal fun AgentStatusLine(state: AgentState, tool: String?, hasProgress: Boolean, pendingTakeover: Boolean) {
    if (state == AgentState.EXECUTING_TOOLS && hasProgress && !pendingTakeover) return
    val label = when {
        state == AgentState.STOPPING -> stringResource(R.string.chat_execution_stopping)
        pendingTakeover -> stringResource(R.string.chat_takeover_pending)
        state == AgentState.EXECUTING_TOOLS -> stringResource(R.string.chat_action_running,
            stringResource(tool?.let(::chatToolLabel) ?: R.string.chat_action_other))
        hasProgress -> stringResource(R.string.chat_planning_next_action)
        else -> stringResource(R.string.chat_reply_waiting)
    }
    Text(label, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ChatPreviewOverlay(
    frames: StateFlow<ChatPreviewFrame>,
    takingOver: Boolean,
    expanded: Boolean,
    expandedWidth: Dp,
    canRequestTakeover: Boolean,
    pendingTakeover: Boolean,
    modifier: Modifier,
    onTakeover: () -> Unit,
    onPreview: () -> Unit,
) {
    val frame by frames.collectAsStateWithLifecycle()
    val bitmap = if (takingOver) null else frame.bitmap
    var seen by remember { mutableStateOf(false) }
    var minimized by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(bitmap != null) { if (bitmap != null) seen = true }
    if (!frame.open || (!seen && bitmap == null)) return
    val open = stringResource(if (expanded) R.string.chat_preview_collapse else R.string.chat_secondary_preview)
    if (minimized) {
        FilledTonalButton(onClick = { minimized = false }, modifier = modifier) { Text(open) }
        return
    }
    val shape = RoundedCornerShape(12.dp)
    val width = if (expanded) maxOf(78.dp, expandedWidth) else 78.dp
    Column(modifier.width(width), horizontalAlignment = Alignment.End) {
        Box(Modifier.fillMaxWidth().aspectRatio(9f / 16f)) {
            Surface(Modifier.matchParentSize(), shape = shape, color = MaterialTheme.colorScheme.surfaceVariant,
                shadowElevation = 4.dp, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClickLabel = open, onClick = onPreview),
                    contentAlignment = Alignment.Center) {
                    ChatPreviewImage(bitmap, takingOver)
                }
            }
            IconButton(onClick = { if (expanded) onPreview() else minimized = true }, modifier = Modifier.align(Alignment.TopEnd)) {
                Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.Close,
                    contentDescription = if (expanded) open else stringResource(R.string.chat_preview_minimize),
                    modifier = Modifier.size(20.dp).background(MaterialTheme.colorScheme.surface, RoundedCornerShape(50)))
            }
        }
        if (expanded && !takingOver && (canRequestTakeover || pendingTakeover)) {
            FilledTonalButton(onClick = onTakeover, enabled = canRequestTakeover && !pendingTakeover) {
                Text(stringResource(if (pendingTakeover) R.string.chat_takeover_pending else R.string.takeover_take), maxLines = 2)
            }
        }
    }
}

@Composable
private fun ChatPreviewImage(bitmap: Bitmap?, takingOver: Boolean) {
    if (bitmap != null) {
        Image(remember(bitmap) { bitmap.asImageBitmap() }, stringResource(R.string.chat_secondary_live_screen),
            Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    } else {
        Text(stringResource(if (takingOver) R.string.chat_preview_taken_over else R.string.chat_preview_disconnected),
            style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(8.dp))
    }
}
