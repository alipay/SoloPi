package com.alipay.pi.ui.settings

import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.hilt.navigation.compose.hiltViewModel
import com.alipay.pi.R
import com.alipay.pi.service.notification.NotificationListenerService
import com.alipay.pi.wechat.WechatReplyCandidate
import com.alipay.pi.wechat.WechatReplyCandidates
import com.alipay.pi.wechat.WechatReplyRule
import com.alipay.pi.wechat.WechatReplyRuleRepository
import com.alipay.pi.wechat.WechatReplyRuntimeState
import com.alipay.pi.wechat.WechatReplyStatus
import com.alipay.pi.wechat.MessagingMode
import com.alipay.pi.wechat.matchesConversation
import com.alipay.pi.service.notification.WeChatNotificationParser
import com.alipay.pi.wechat.WechatNotificationCompatibility
import com.alipay.pi.wechat.SecondaryWechatBindingCoordinator
import com.alipay.pi.wechat.SecondaryWechatBindingState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class WechatReplySettingsViewModel @Inject constructor(
    private val repository: WechatReplyRuleRepository,
    candidates: WechatReplyCandidates,
    status: WechatReplyStatus,
    private val binding: SecondaryWechatBindingCoordinator,
) : ViewModel() {
    val rules = repository.rules.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val candidates = candidates.candidates
    val status = status.state
    val packageCompatibility = status.packageCompatibility
    val bindingState = binding.state
    var saveFailed by mutableStateOf(false)
        private set

    fun add(candidate: WechatReplyCandidate, agentId: String) = update {
        repository.upsert(WechatReplyRule(shortcutId = candidate.shortcutId, personKey = candidate.personKey,
            displayName = candidate.displayName, agentId = agentId, packageName = candidate.packageName))
    }

    fun addSecondary(name: String, agentId: String, reply: String?) = update {
        repository.createSecondaryDraft(name.trim(), agentId, reply?.trim()?.takeIf { it.isNotEmpty() })
    }

    fun configure(rule: WechatReplyRule, mode: MessagingMode, reply: String) = update {
        repository.configureMessaging(rule.id, rule.agentId, mode, reply.trim().ifEmpty { null })
    }
    fun delete(rule: WechatReplyRule) = update { repository.delete(rule.id) }

    fun verify(rule: WechatReplyRule) = update { binding.start(rule.id) }
    fun confirmBinding(ruleId: String) = update { binding.confirm(ruleId) }
    fun cancelBinding() = update { binding.cancel() }
    fun setSecondaryEnabled(rule: WechatReplyRule, enabled: Boolean) =
        update { repository.setSecondaryEnabled(rule, enabled) }

    private fun update(action: suspend () -> Unit) {
        viewModelScope.launch {
            saveFailed = false
            try { action() } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { saveFailed = true }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WechatReplySettingsScreen(
    agentId: String,
    agentName: String,
    onBack: () -> Unit,
    viewModel: WechatReplySettingsViewModel = hiltViewModel(),
) {
    val allRules by viewModel.rules.collectAsStateWithLifecycle()
    val rules = allRules.filter { it.agentId == agentId }
    val candidates by viewModel.candidates.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val compatibility by viewModel.packageCompatibility.collectAsStateWithLifecycle()
    val bindingState by viewModel.bindingState.collectAsStateWithLifecycle()
    val listenerConnected by NotificationListenerService.connectionState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var notificationAccess by remember { mutableStateOf(NotificationListenerService.isNotificationListenerEnabled(context)) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationAccess = NotificationListenerService.isNotificationListenerEnabled(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var addOpen by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<WechatReplyRule?>(null) }
    var editing by remember { mutableStateOf<WechatReplyRule?>(null) }
    var enablingSecondary by remember { mutableStateOf<WechatReplyRule?>(null) }
    val apps = rememberMessagingApps(context, rules.map { it.appPackage } + candidates.map { it.packageName })

    Scaffold(
        topBar = {
            TopAppBar(title = { Text(stringResource(R.string.messaging_agent_title, agentName), maxLines = 1, overflow = TextOverflow.Ellipsis) }, navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, stringResource(R.string.wechat_reply_back)) }
            })
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { addOpen = true }) {
                Icon(Icons.Filled.Add, stringResource(R.string.wechat_reply_add))
            }
        },
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 88.dp)) {
            item {
                Text(stringResource(R.string.messaging_notice), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
            }
            item {
                Text(stringResource(if (notificationAccess) R.string.wechat_reply_permission_enabled else R.string.wechat_reply_permission_required),
                    color = if (notificationAccess) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                if (!notificationAccess) TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) {
                    Text(stringResource(R.string.wechat_reply_permission_action))
                }
                Text(stringResource(if (listenerConnected) R.string.wechat_reply_listener_connected else R.string.wechat_reply_listener_disconnected),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                val statusText = when (status) {
                    WechatReplyRuntimeState.IDLE -> R.string.wechat_reply_status_idle
                    WechatReplyRuntimeState.PROCESSING -> R.string.wechat_reply_status_processing
                    WechatReplyRuntimeState.SUBMITTED -> R.string.wechat_reply_status_submitted
                    WechatReplyRuntimeState.MODEL_TIMEOUT -> R.string.wechat_reply_status_model_timeout
                    WechatReplyRuntimeState.FAILED -> R.string.wechat_reply_status_failed
                    WechatReplyRuntimeState.UNCERTAIN -> R.string.wechat_reply_status_uncertain
                }
                Text(stringResource(statusText), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
            }
            if (viewModel.saveFailed) item {
                Text(stringResource(R.string.wechat_reply_save_failed), color = MaterialTheme.colorScheme.error)
            }
            if (rules.isEmpty()) item {
                Text(stringResource(R.string.wechat_reply_no_rules), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
            }
            items(rules, key = { it.id }) { rule ->
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(rule.displayName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val app = apps.firstOrNull { it.packageName == rule.appPackage }
                        Text(app?.label ?: rule.appPackage, style = MaterialTheme.typography.bodySmall)
                        if (!rule.isSecondary) {
                            val mode = when {
                                rule.enabled && rule.archiveSince == 0L -> R.string.messaging_reply_legacy
                                rule.enabled -> R.string.messaging_reply_and_archive
                                rule.archiveSince > 0 -> R.string.messaging_archive_only
                                else -> R.string.messaging_paused
                            }
                            Text(stringResource(mode), style = MaterialTheme.typography.bodySmall)
                            val observed = candidates.firstOrNull { rule.matchesConversation(it.packageName, it.shortcutId, it.personKey) }
                            if (observed?.canReply == false) Text(stringResource(R.string.messaging_no_quick_reply),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = { editing = rule }) { Text(stringResource(R.string.messaging_rule_settings)) }
                        }
                        if (rule.isSecondary) {
                            val state = when {
                                rule.enabled -> R.string.wechat_secondary_enabled
                                rule.isBound -> R.string.wechat_secondary_bound
                                else -> R.string.wechat_secondary_pending
                            }
                            Text(stringResource(state), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(
                                onClick = {
                                    when {
                                        !rule.isBound -> viewModel.verify(rule)
                                        rule.enabled -> viewModel.setSecondaryEnabled(rule, false)
                                        else -> enablingSecondary = rule
                                    }
                                },
                                enabled = !rule.isBound || rule.enabled || (notificationAccess && listenerConnected),
                            ) {
                                Text(stringResource(when {
                                    !rule.isBound -> R.string.wechat_secondary_verify
                                    rule.enabled -> R.string.wechat_secondary_pause
                                    else -> R.string.wechat_reply_enable_confirm
                                }))
                            }
                        }
                    }
                    IconButton(onClick = { deleting = rule }) { Icon(Icons.Filled.Delete, stringResource(R.string.wechat_reply_delete)) }
                }
                HorizontalDivider()
            }
        }
    }

    enablingSecondary?.let { rule ->
        AlertDialog(
            onDismissRequest = { enablingSecondary = null },
            title = { Text(stringResource(R.string.wechat_reply_enable_title)) },
            text = { Text(stringResource(R.string.wechat_secondary_enable_body, rule.displayName)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setSecondaryEnabled(rule, true)
                    enablingSecondary = null
                }) { Text(stringResource(R.string.wechat_reply_enable_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { enablingSecondary = null }) { Text(stringResource(R.string.wechat_reply_cancel)) }
            },
        )
    }

    if (addOpen) {
        val unbound = unboundWechatCandidates(candidates, allRules)
        AddRuleDialog(apps, unbound, candidates, compatibility, onDismiss = { addOpen = false }, onSecondary = { name, reply ->
            viewModel.addSecondary(name, agentId, reply)
            addOpen = false
        }) { candidate ->
            viewModel.add(candidate, agentId)
            addOpen = false
        }
    }
    deleting?.let { rule ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.wechat_reply_delete_title)) },
            text = { Text(rule.displayName) }, confirmButton = {
                TextButton(onClick = { viewModel.delete(rule); deleting = null }) { Text(stringResource(R.string.wechat_reply_delete_confirm)) }
            }, dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.wechat_reply_cancel)) }
            })
    }
    editing?.let { rule ->
        val observed = candidates.firstOrNull { rule.matchesConversation(it.packageName, it.shortcutId, it.personKey) }
        MessagingRuleDialog(rule, rule.enabled || observed?.canReply == true, onDismiss = { editing = null }) { mode, reply ->
            viewModel.configure(rule, mode, reply)
            editing = null
        }
    }
    when (val current = bindingState) {
        is SecondaryWechatBindingState.NeedsConfirmation -> AlertDialog(
            onDismissRequest = viewModel::cancelBinding,
            title = { Text(stringResource(R.string.wechat_secondary_confirm_title)) },
            text = {
                val profileName = current.profileDisplayName
                Text(
                    if (profileName == null) stringResource(R.string.wechat_secondary_confirm_body, current.displayName, current.wechatId)
                    else stringResource(R.string.wechat_secondary_confirm_ocr_body, current.displayName, profileName, current.wechatId),
                )
            },
            confirmButton = { TextButton(onClick = { viewModel.confirmBinding(current.ruleId) }) { Text(stringResource(R.string.wechat_secondary_confirm)) } },
            dismissButton = { TextButton(onClick = viewModel::cancelBinding) { Text(stringResource(R.string.wechat_reply_cancel)) } },
        )
        is SecondaryWechatBindingState.Unavailable -> AlertDialog(
            onDismissRequest = viewModel::cancelBinding,
            title = { Text(stringResource(R.string.wechat_secondary_verify)) },
            text = { Text(stringResource(R.string.wechat_secondary_unavailable)) },
            confirmButton = { TextButton(onClick = viewModel::cancelBinding) { Text(stringResource(android.R.string.ok)) } },
        )
        is SecondaryWechatBindingState.Failed -> AlertDialog(
            onDismissRequest = viewModel::cancelBinding,
            title = { Text(stringResource(R.string.wechat_secondary_verify)) },
            text = { Text(stringResource(R.string.wechat_secondary_failed)) },
            confirmButton = { TextButton(onClick = viewModel::cancelBinding) { Text(stringResource(android.R.string.ok)) } },
        )
        else -> Unit
    }
}

internal data class MessagingApp(val packageName: String, val label: String)

@Composable
internal fun rememberMessagingApps(context: Context, observedPackages: List<String>): List<MessagingApp> {
    val packages = observedPackages.distinct().sorted()
    val apps by produceState(emptyList<MessagingApp>(), context, packages) {
        value = withContext(Dispatchers.IO) {
            val manager = context.packageManager
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val launchable = manager.queryIntentActivities(launcher, 0).map { it.activityInfo.packageName }
            (launchable + packages).distinct().filterNot { it == context.packageName }.map { name ->
                MessagingApp(name, appLabel(manager, name))
            }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
        }
    }
    return apps
}

private fun appLabel(manager: PackageManager, name: String): String = runCatching {
    manager.getApplicationLabel(manager.getApplicationInfo(name, 0)).toString()
}.getOrDefault(name)

@Composable
private fun AddRuleDialog(apps: List<MessagingApp>, candidates: List<WechatReplyCandidate>, allCandidates: List<WechatReplyCandidate>,
                          compatibility: Map<String, WechatNotificationCompatibility>, onDismiss: () -> Unit,
                          onSecondary: (String, String?) -> Unit, onSave: (WechatReplyCandidate) -> Unit) {
    var selectedApp by remember { mutableStateOf<MessagingApp?>(null) }
    var query by remember { mutableStateOf("") }
    var selectedCandidate by remember { mutableStateOf<WechatReplyCandidate?>(null) }
    var secondary by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var reply by remember { mutableStateOf("") }
    val app = selectedApp
    val context = LocalContext.current
    val exactApp by produceState<MessagingApp?>(null, context, query, app) {
        value = if (app != null || !query.trim().matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) null else {
            withContext(Dispatchers.IO) {
                val packageName = query.trim()
                val manager = context.packageManager
                runCatching { manager.getApplicationInfo(packageName, 0) }.getOrNull()?.let {
                    if (packageName == context.packageName) null else MessagingApp(packageName, manager.getApplicationLabel(it).toString())
                }
            }
        }
    }
    val packageCandidates = candidates.filter { it.packageName == app?.packageName }
    val ambiguousNames = allCandidates.filter { it.packageName == app?.packageName }.groupingBy { it.displayName }
        .eachCount().filterValues { it > 1 }.keys
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.messaging_add_contact)) },
        text = {
            if (app == null) {
                Column {
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.messaging_search_apps)) })
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        val matches = (apps + listOfNotNull(exactApp)).distinctBy { it.packageName }
                            .filter { it.packageName.contains(query.trim(), true) || it.label.contains(query.trim(), true) }
                        items(matches, key = { it.packageName }) { option ->
                            ChoiceRow("${option.label}\n${option.packageName}", false) { selectedApp = option }
                        }
                    }
                }
            } else {
                Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                    TextButton(onClick = { selectedApp = null; selectedCandidate = null; secondary = false }) { Text(app.label) }
                    if (app.packageName == WeChatNotificationParser.PACKAGE_NAME) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = secondary, onCheckedChange = { secondary = it })
                            Text(stringResource(R.string.wechat_secondary_mode))
                        }
                    }
                    if (secondary) {
                        OutlinedTextField(name, { name = it }, singleLine = true,
                            label = { Text(stringResource(R.string.wechat_secondary_contact)) })
                        OutlinedTextField(reply, { reply = it }, label = { Text(stringResource(R.string.wechat_secondary_reply)) })
                        Text(stringResource(R.string.wechat_secondary_pending), style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text(stringResource(R.string.wechat_reply_choose_conversation), style = MaterialTheme.typography.titleSmall)
                        if (packageCandidates.isEmpty()) Text(stringResource(R.string.messaging_wait_for_private_message))
                        val diagnostic = when (compatibility[app.packageName]) {
                            WechatNotificationCompatibility.UNSUPPORTED_FORMAT -> R.string.messaging_compatibility_format
                            WechatNotificationCompatibility.MISSING_IDENTITY -> R.string.messaging_compatibility_identity
                            WechatNotificationCompatibility.NO_REPLY_ACTION -> R.string.messaging_no_quick_reply
                            WechatNotificationCompatibility.AMBIGUOUS_MESSAGE -> R.string.messaging_compatibility_message
                            else -> null
                        }
                        diagnostic?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
                        if (ambiguousNames.isNotEmpty()) Text(stringResource(R.string.wechat_reply_ambiguous), color = MaterialTheme.colorScheme.error)
                        packageCandidates.forEach { candidate ->
                            val label = if (candidate.canReply) candidate.displayName else
                                stringResource(R.string.messaging_contact_archive_only, candidate.displayName)
                            ChoiceRow(label, selectedCandidate == candidate, enabled = candidate.displayName !in ambiguousNames) {
                                selectedCandidate = candidate
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            TextButton(onClick = { if (secondary) onSecondary(name, reply) else selectedCandidate?.let(onSave) },
                enabled = if (secondary) name.trim().length in 1..200 && reply.length <= 2_000
                    else selectedCandidate in packageCandidates && selectedCandidate?.displayName !in ambiguousNames) {
                Text(stringResource(R.string.wechat_reply_save))
            }
        }, dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.wechat_reply_cancel)) } })
}

@Composable
private fun MessagingRuleDialog(rule: WechatReplyRule, canReply: Boolean, onDismiss: () -> Unit,
                                onSave: (MessagingMode, String) -> Unit) {
    var mode by remember(rule.id) { mutableStateOf(when {
        rule.enabled -> MessagingMode.REPLY
        rule.archiveSince > 0 -> MessagingMode.ARCHIVE
        else -> MessagingMode.PAUSED
    }) }
    var instruction by remember(rule.id) { mutableStateOf(rule.requestedReply.orEmpty()) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(rule.displayName) }, text = {
        Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
            ChoiceRow(stringResource(R.string.messaging_paused), mode == MessagingMode.PAUSED) { mode = MessagingMode.PAUSED }
            ChoiceRow(stringResource(R.string.messaging_archive_only), mode == MessagingMode.ARCHIVE) { mode = MessagingMode.ARCHIVE }
            ChoiceRow(stringResource(R.string.messaging_reply_and_archive), mode == MessagingMode.REPLY, canReply) { mode = MessagingMode.REPLY }
            if (!canReply) Text(stringResource(R.string.messaging_no_quick_reply), style = MaterialTheme.typography.bodySmall)
            if (mode != MessagingMode.PAUSED) Text(stringResource(R.string.messaging_archive_consent), style = MaterialTheme.typography.bodySmall)
            if (mode == MessagingMode.REPLY) {
                Text(stringResource(R.string.messaging_reply_consent), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                OutlinedTextField(instruction, { if (it.length <= 2_000) instruction = it }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.messaging_reply_instruction)) }, minLines = 2)
            }
        }
    }, confirmButton = {
        TextButton(enabled = mode != MessagingMode.REPLY || canReply, onClick = { onSave(mode, instruction) }) {
            Text(stringResource(R.string.wechat_reply_save))
        }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.wechat_reply_cancel)) } })
}

internal fun unboundWechatCandidates(candidates: List<WechatReplyCandidate>, allRules: List<WechatReplyRule>): List<WechatReplyCandidate> =
    candidates.filter { candidate -> allRules.none { it.matchesConversation(candidate.packageName, candidate.shortcutId, candidate.personKey) } }

@Composable
private fun ChoiceRow(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(label, modifier = Modifier.weight(1f).padding(start = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
