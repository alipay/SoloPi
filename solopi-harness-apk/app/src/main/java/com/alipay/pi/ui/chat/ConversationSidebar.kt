package com.alipay.pi.ui.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alipay.pi.R
import com.alipay.pi.data.db.ConversationWithLastMessage
import com.alipay.pi.ui.navigation.BottomNavTab
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val toolTabs = listOf(BottomNavTab.RECORD, BottomNavTab.PERFORMANCE, BottomNavTab.LIVE_CONTROL, BottomNavTab.SCANNER)

/** Navigation and recent conversations for the app drawer. */
@Composable
fun ConversationDrawerContent(
    currentConversationId: String?,
    onConversationSelected: (String) -> Unit,
    onNewConversation: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ConversationListViewModel = hiltViewModel(),
    selectedTab: BottomNavTab = BottomNavTab.CHAT,
    canChangeConversation: Boolean = true,
    taskRunning: Boolean = false,
    onTabSelected: (BottomNavTab) -> Unit = {}
) {
    val conversations by viewModel.conversationsWithLastMessage.collectAsStateWithLifecycle()
    Column(
        modifier = modifier
            .widthIn(max = 344.dp)
            .fillMaxWidth(0.90f)
            .fillMaxHeight()
            .clip(RoundedCornerShape(topEnd = 24.dp, bottomEnd = 24.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Image(
                        painterResource(R.mipmap.ic_launcher),
                        contentDescription = null,
                        modifier = Modifier.size(34.dp).clip(MaterialTheme.shapes.small)
                    )
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            item {
                Button(
                    onClick = onNewConversation,
                    enabled = canChangeConversation,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.drawer_new_chat))
                }
                if (taskRunning) {
                    Text(
                        text = stringResource(R.string.drawer_new_chat_task_running),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item { DrawerSectionTitle(stringResource(R.string.drawer_tools)) }
            items(toolTabs.chunked(2)) { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { tab ->
                        DrawerToolTile(tab, selectedTab == tab, Modifier.weight(1f)) { onTabSelected(tab) }
                    }
                }
            }
            if (conversations.isNotEmpty()) item { DrawerSectionTitle(stringResource(R.string.drawer_recent)) }
            items(conversations, key = { it.id }) { conversation ->
                ConversationDrawerItem(
                    conversation = conversation,
                    isSelected = selectedTab == BottomNavTab.CHAT && conversation.id == currentConversationId,
                    canChangeConversation = canChangeConversation,
                    onSelect = { onConversationSelected(conversation.id) },
                    onDelete = { viewModel.deleteConversation(conversation.id) }
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        DrawerEntry(
            BottomNavTab.SETTINGS.icon,
            stringResource(BottomNavTab.SETTINGS.labelRes),
            selectedTab == BottomNavTab.SETTINGS,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        ) { onTabSelected(BottomNavTab.SETTINGS) }
    }
}

@Composable
private fun DrawerSectionTitle(title: String) {
    Text(title, modifier = Modifier.padding(start = 4.dp, top = 10.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun DrawerToolTile(tab: BottomNavTab, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    Column(
        modifier = modifier.heightIn(min = 68.dp).clip(shape)
            .background(if (selected) palette.primaryContainer else palette.surface)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(tab.icon, contentDescription = null, modifier = Modifier.size(20.dp),
            tint = if (selected) palette.primary else palette.onSurfaceVariant)
        Text(stringResource(tab.labelRes), style = MaterialTheme.typography.labelLarge,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = if (selected) palette.onPrimaryContainer else palette.onSurface)
    }
}

@Composable
private fun DrawerEntry(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val background by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        label = "drawer navigation selection"
    )
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clip(MaterialTheme.shapes.medium).background(background).selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ConversationDrawerItem(
    conversation: ConversationWithLastMessage,
    isSelected: Boolean,
    canChangeConversation: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    val background by animateColorAsState(
        if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        label = "conversation selection"
    )
    var menuOpen by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val title = conversation.title.ifBlank { stringResource(R.string.drawer_new_chat) }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
            .background(background).clickable(enabled = canChangeConversation, onClick = onSelect).padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        conversation.lastMessageTimestamp?.let { timestamp ->
            Text(formatTimestamp(timestamp), modifier = Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        Box {
            IconButton(onClick = { menuOpen = true }, enabled = canChangeConversation, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.drawer_conversation_actions),
                    modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.drawer_delete_chat)) }, onClick = {
                    menuOpen = false
                    showDeleteConfirm = true
                })
            }
        }
    }
    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.drawer_delete_chat)) },
            text = { Text(stringResource(R.string.drawer_delete_confirmation, title)) },
            confirmButton = {
                TextButton(onClick = { onDelete(); showDeleteConfirm = false }) {
                    Text(stringResource(R.string.drawer_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { showDeleteConfirm = false }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
}

@Composable
private fun formatTimestamp(timestamp: Long): String {
    val date = Date(timestamp)
    val today = Calendar.getInstance()
    val day = Calendar.getInstance().apply { time = date }
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    fun sameDay(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    return when {
        sameDay(today, day) -> SimpleDateFormat("HH:mm", Locale.getDefault()).format(date)
        sameDay(yesterday, day) -> stringResource(R.string.drawer_yesterday)
        today.get(Calendar.YEAR) == day.get(Calendar.YEAR) -> SimpleDateFormat("M/d", Locale.getDefault()).format(date)
        else -> SimpleDateFormat("yyyy/M/d", Locale.getDefault()).format(date)
    }
}
