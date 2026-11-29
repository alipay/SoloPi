package com.alipay.pi.ui.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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

/** Navigation and recent conversations for the app drawer. */
@Composable
fun ConversationDrawerContent(
    currentConversationId: String?,
    onConversationSelected: (String) -> Unit,
    onNewConversation: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ConversationListViewModel = hiltViewModel(),
    selectedTab: BottomNavTab = BottomNavTab.CHAT,
    onTabSelected: (BottomNavTab) -> Unit = {}
) {
    val conversations by viewModel.conversationsWithLastMessage.collectAsStateWithLifecycle()
    Column(
        modifier = modifier
            .widthIn(max = 304.dp)
            .fillMaxWidth()
            .fillMaxHeight()
            .clip(RoundedCornerShape(topEnd = 24.dp, bottomEnd = 24.dp))
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 12.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Image(
                        painterResource(R.mipmap.ic_launcher),
                        contentDescription = null,
                        modifier = Modifier.size(38.dp).clip(RoundedCornerShape(8.dp))
                    )
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                }
            }
            item {
                DrawerEntry(Icons.Filled.Edit, stringResource(R.string.drawer_new_chat), false, onClick = onNewConversation)
            }
            items(listOf(BottomNavTab.CHAT, BottomNavTab.RECORD, BottomNavTab.PERFORMANCE, BottomNavTab.LIVE_CONTROL, BottomNavTab.SCANNER)) { tab ->
                DrawerEntry(tab.icon, stringResource(tab.labelRes), selectedTab == tab) { onTabSelected(tab) }
            }
            item {
                Text(
                    stringResource(R.string.drawer_recent),
                    modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            items(conversations, key = { it.id }) { conversation ->
                ConversationDrawerItem(
                    conversation = conversation,
                    isSelected = selectedTab == BottomNavTab.CHAT && conversation.id == currentConversationId,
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
private fun DrawerEntry(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val background by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        label = "drawer navigation selection"
    )
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp)).background(background).clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ConversationDrawerItem(
    conversation: ConversationWithLastMessage,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    val background by animateColorAsState(
        if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        label = "conversation selection"
    )
    var menuOpen by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val title = conversation.title.ifBlank { stringResource(R.string.drawer_new_chat) }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
            .background(background).clickable(onClick = onSelect).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        conversation.lastMessageTimestamp?.let { timestamp ->
            Text(formatTimestamp(timestamp), modifier = Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        Box {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.drawer_conversation_actions), tint = MaterialTheme.colorScheme.onSurfaceVariant)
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
