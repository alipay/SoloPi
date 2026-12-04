package com.alipay.pi.ui

import android.content.Context
import android.content.Intent
import android.view.inputmethod.InputMethodManager
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.hilt.navigation.compose.hiltViewModel
import com.alipay.pi.BuildConfig
import com.alipay.pi.R
import com.alipay.pi.ui.chat.ChatScreen
import com.alipay.pi.ui.chat.ChatViewModel
import com.alipay.pi.ui.chat.ConversationDrawerContent
import com.alipay.pi.ui.chat.ConversationListViewModel
import com.alipay.pi.ui.navigation.BottomNavTab
import com.alipay.pi.ui.navigation.SoloPiTheme
import com.alipay.pi.ui.performance.PerformanceTab
import com.alipay.pi.ui.live.LiveControlTab
import com.alipay.pi.ui.record.RecordReplayTab
import com.alipay.pi.ui.scanner.QrScannerTab
import com.alipay.pi.ui.settings.SettingsTab
import com.alipay.pi.ui.setup.FirstRunSetupScreen
import com.alipay.pi.ui.setup.FirstRunSetupViewModel
import com.alipay.pi.ui.setup.FirstRunStage
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Main activity — the primary entry point.
 *
 * Provides a shared navigation drawer for chat and the four feature pages.
 *
 * ADB message sending in debug builds:
 *   adb shell am start -n com.alipay.pi/.ui.MainActivity --es message "Hello"
 *
 * ADB broadcast message sending (via ChatBroadcastReceiver):
 *   adb shell am broadcast -a com.alipay.pi.SEND_CHAT_MESSAGE --es message "打开支付宝"
 *
 * Deep-link to a specific tab:
 *   adb shell am start -n com.alipay.pi/.ui.MainActivity --es nav_tab "record"
 *   Valid values: chat, record, performance, scanner, settings
 */
@AndroidEntryPoint
class MainActivity : AppCompatActivity() {
    private val pendingChatMessages: PendingChatMessagesViewModel by viewModels()
    private val firstRunSetup: FirstRunSetupViewModel by viewModels()
    private var launcherEntry by mutableStateOf(false)
    private var requestedTab by mutableStateOf(BottomNavTab.CHAT)

    companion object {
        const val EXTRA_MESSAGE = "message"
        private const val EXTRA_CHAT_TOKEN = "chat_launch_token"
        private val chatLaunchToken = UUID.randomUUID().toString()

        // Protected in-app entry points can forward chat without trusting extras from the launcher.
        internal fun chatIntent(context: Context, message: String) = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_MESSAGE, message)
            putExtra(EXTRA_CHAT_TOKEN, chatLaunchToken)
        }
        const val EXTRA_NAV_TAB = "nav_tab"

        /** Delivers navigation requests when the launcher Activity is reused via singleTop. */
        val navTabFlow = MutableSharedFlow<BottomNavTab>(extraBufferCapacity = 10)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Check for message in initial intent
        if (savedInstanceState == null) enqueueChatIntent(intent)

        requestedTab = navTabFromValue(intent?.getStringExtra(EXTRA_NAV_TAB))
        launcherEntry = intent?.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            !intent.hasExtra(EXTRA_NAV_TAB) && !intent.hasExtra(EXTRA_MESSAGE)

        setContent {
            SoloPiTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val stage = if (launcherEntry) firstRunSetup.stage.collectAsStateWithLifecycle().value
                    else FirstRunStage.COMPLETE
                    if (stage == FirstRunStage.COMPLETE) {
                        SoloPiApp(initialTab = requestedTab, pendingChatMessages = pendingChatMessages)
                    } else {
                        FirstRunSetupScreen(stage, firstRunSetup)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_NAV_TAB)?.let { navTab ->
            requestedTab = navTabFromValue(navTab)
            launcherEntry = false
            navTabFlow.tryEmit(requestedTab)
        }
        if (canLaunchChat(intent) && intent.hasExtra(EXTRA_MESSAGE)) launcherEntry = false
        enqueueChatIntent(intent)
    }

    private fun enqueueChatIntent(intent: Intent?) {
        if (intent == null) return
        if (canLaunchChat(intent)) {
            pendingChatMessages.enqueue(intent.getStringExtra(EXTRA_MESSAGE))
        }
    }

    private fun canLaunchChat(intent: Intent): Boolean =
        BuildConfig.DEBUG || intent.getStringExtra(EXTRA_CHAT_TOKEN) == chatLaunchToken
}

/**
 * Top-level layout with shared navigation and conversation history.
 */
@Composable
fun SoloPiApp(
    initialTab: BottomNavTab = BottomNavTab.CHAT,
    pendingChatMessages: PendingChatMessagesViewModel = viewModel()
) {
    var selectedTab by rememberSaveable { mutableStateOf(initialTab) }
    val recordStateHolder = rememberSaveableStateHolder()
    val drawerState = rememberDrawerState(initialValue = androidx.compose.material3.DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // Shared ViewModels (scoped to Activity)
    val conversationListViewModel: ConversationListViewModel = hiltViewModel()
    val chatViewModel: ChatViewModel = hiltViewModel()
    val pendingMessages by pendingChatMessages.pending.collectAsStateWithLifecycle()
    val loadedConversationId by chatViewModel.loadedConversationId.collectAsStateWithLifecycle()
    val isChatLoading by chatViewModel.isLoading.collectAsStateWithLifecycle()
    var creatingConversation by remember { mutableStateOf(false) }

    // Currently active conversation ID
    var currentConversationId by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        MainActivity.navTabFlow.collect { selectedTab = it }
    }

    // Restore the current conversation, or create one on a fresh start.
    LaunchedEffect(Unit) {
        val id = currentConversationId ?: conversationListViewModel.createConversation().also {
            currentConversationId = it
        }
        if (chatViewModel.currentConversationId.value != id) chatViewModel.loadConversation(id)
    }

    LaunchedEffect(pendingMessages, currentConversationId, loadedConversationId, isChatLoading, creatingConversation) {
        if (creatingConversation) return@LaunchedEffect
        val loadedId = chatViewModel.loadedConversationId.value.takeIf {
            chatViewModel.currentConversationId.value == currentConversationId
        }
        pendingChatMessages.takeFirstIfReady(currentConversationId, loadedId, chatViewModel.isLoading.value)?.let { message ->
            selectedTab = BottomNavTab.CHAT
            chatViewModel.sendMessage(message)
        }
    }

    val returnToChat: () -> Unit = { selectedTab = BottomNavTab.CHAT }
    BackHandler(enabled = drawerState.isOpen || selectedTab != BottomNavTab.CHAT) {
        if (drawerState.isOpen) scope.launch { drawerState.close() }
        else returnToChat()
    }

    val openDrawer: () -> Unit = {
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(
            (context as? android.app.Activity)?.currentFocus?.windowToken,
            0
        )
        scope.launch { drawerState.open() }
    }
    val newConversation: () -> Unit = {
        if (!creatingConversation && !chatViewModel.isLoading.value) {
            creatingConversation = true
            scope.launch {
                try {
                    val newId = conversationListViewModel.createConversation()
                    if (!chatViewModel.isLoading.value) {
                        chatViewModel.startNewConversation(newId)
                        currentConversationId = newId
                        selectedTab = BottomNavTab.CHAT
                        drawerState.close()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.e("MainActivity", "Unable to create conversation", error)
                    Toast.makeText(context, R.string.drawer_new_chat_failed, Toast.LENGTH_SHORT).show()
                } finally {
                    creatingConversation = false
                }
            }
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ConversationDrawerContent(
                currentConversationId = currentConversationId,
                selectedTab = selectedTab,
                onTabSelected = { tab ->
                    selectedTab = tab
                    scope.launch { drawerState.close() }
                },
                onConversationSelected = { id ->
                    if (!creatingConversation && !chatViewModel.isLoading.value) {
                        selectedTab = BottomNavTab.CHAT
                        currentConversationId = id
                        chatViewModel.loadConversation(id)
                        scope.launch { drawerState.close() }
                    }
                },
                onNewConversation = newConversation,
                canChangeConversation = !isChatLoading && !creatingConversation,
                taskRunning = isChatLoading,
                viewModel = conversationListViewModel
            )
        }
    ) {
        when (selectedTab) {
            BottomNavTab.CHAT -> {
                key(currentConversationId) {
                    ChatScreen(
                        conversationId = currentConversationId,
                        onOpenDrawer = openDrawer,
                        viewModel = chatViewModel
                    )
                }
            }
            BottomNavTab.RECORD -> {
                recordStateHolder.SaveableStateProvider("record") {
                    RecordReplayTab(
                        onSwitchToChat = { selectedTab = BottomNavTab.CHAT },
                        onOpenDrawer = openDrawer
                    )
                }
            }
            BottomNavTab.PERFORMANCE -> {
                PerformanceTab(onOpenDrawer = openDrawer)
            }
            BottomNavTab.LIVE_CONTROL -> {
                LiveControlTab(onOpenDrawer = openDrawer)
            }
            BottomNavTab.SCANNER -> {
                QrScannerTab(
                    onSendToAgent = { result ->
                        selectedTab = BottomNavTab.CHAT
                        pendingChatMessages.enqueue(buildScannerAgentMessage(result.content, result.formatName))
                    },
                    onOpenDrawer = openDrawer
                )
            }
            BottomNavTab.SETTINGS -> {
                SettingsTab(onBack = returnToChat)
            }
        }
    }
}

internal fun navTabFromValue(value: String?): BottomNavTab = when (value) {
    "record" -> BottomNavTab.RECORD
    "performance" -> BottomNavTab.PERFORMANCE
    "live_control" -> BottomNavTab.LIVE_CONTROL
    "scanner" -> BottomNavTab.SCANNER
    "settings" -> BottomNavTab.SETTINGS
    else -> BottomNavTab.CHAT
}

internal fun buildScannerAgentMessage(content: String, formatName: String): String = buildString {
    append("请处理以下扫码结果")
    if (formatName.isNotBlank()) append("（").append(formatName).append("）")
    append("：\n").append(content)
}
