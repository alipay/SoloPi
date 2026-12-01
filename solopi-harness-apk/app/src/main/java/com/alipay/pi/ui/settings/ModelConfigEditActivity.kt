package com.alipay.pi.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import com.alipay.pi.ui.navigation.SoloPiTheme
import com.alipay.pi.ui.navigation.WorkspaceTopBar
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alipay.pi.R
import com.alipay.pi.data.model.ModelApiProtocol
import com.alipay.pi.data.model.ModelProviderPreset
import com.alipay.pi.data.repository.CatalogModel
import com.alipay.pi.ui.setup.SetupButton
import com.alipay.pi.ui.setup.SetupDescription
import com.alipay.pi.ui.setup.SetupPage
import com.alipay.pi.ui.setup.SetupTheme
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class ModelConfigEditActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_PROFILE_ID = "profile_id"
        private const val EXTRA_FIRST_RUN = "first_run_model_setup"

        internal fun firstRunIntent(context: Context) =
            Intent(context, ModelConfigEditActivity::class.java).putExtra(EXTRA_FIRST_RUN, true)
    }

    private val viewModel: ModelConfigEditViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val profileId = intent.getStringExtra(EXTRA_PROFILE_ID)
        val firstRun = profileId == null && intent.getBooleanExtra(EXTRA_FIRST_RUN, false)
        viewModel.loadProfile(profileId)
        val browserContext = applicationContext
        setContent {
            val editor: @Composable () -> Unit = {
                ModelConfigEditScreen(
                    viewModel = viewModel,
                    isEditing = profileId != null,
                    firstRun = firstRun,
                    onAuthorize = {
                        viewModel.authorizeOpenRouter { url ->
                            browserContext.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                addCategory(Intent.CATEGORY_BROWSABLE)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            })
                        }
                    },
                    onClose = { completed ->
                        if (firstRun && completed) setResult(RESULT_OK)
                        finish()
                    },
                )
            }
            if (firstRun) SetupTheme(content = editor) else SoloPiTheme(content = editor)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ModelConfigEditScreen(
    viewModel: ModelConfigEditViewModel,
    isEditing: Boolean,
    firstRun: Boolean,
    onAuthorize: () -> Unit,
    onClose: (completed: Boolean) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val enabled = state.operation == null && !state.profileMissing
    val fieldShape = if (firstRun) RoundedCornerShape(12.dp) else OutlinedTextFieldDefaults.shape
    var showApiKey by remember(state.provider) { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(isEditing) }
    var showCatalog by rememberSaveable { mutableStateOf(false) }
    var showProviders by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(state.saved) {
        if (state.saved) {
            Toast.makeText(context, R.string.model_setup_saved, Toast.LENGTH_SHORT).show()
            onClose(true)
        }
    }
    LaunchedEffect(state.catalog) {
        if (state.catalog.isNotEmpty()) showCatalog = true
    }

    val operationStatus: @Composable () -> Unit = {
        val label = when (state.operation) {
            ModelEditOperation.DISCOVERING -> R.string.model_setup_discovering
            ModelEditOperation.TESTING -> R.string.model_setup_testing
            ModelEditOperation.SAVING -> R.string.model_setup_saving
            else -> null
        }
        if (label != null) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(stringResource(label), style = MaterialTheme.typography.bodySmall)
        }
        state.feedback?.let { feedback ->
            val httpStatus = feedback.httpStatus
            Text(
                if (httpStatus == null) stringResource(feedback.text) else stringResource(feedback.text, httpStatus),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    val testAndSave = { viewModel.save(testFirst = true, activate = firstRun) }
    val fields: @Composable ColumnScope.() -> Unit = fields@{
        if (firstRun) {
            SetupDescription(stringResource(R.string.setup_model_body))
            OutlinedCard(
                onClick = {
                    focus.clearFocus()
                    showProviders = true
                },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ListItem(
                    headlineContent = { Text(providerLabel(state.provider)) },
                    overlineContent = { Text(stringResource(R.string.setup_model_provider)) },
                    trailingContent = { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                )
            }
        } else if (!isEditing) {
            Text(stringResource(R.string.model_setup_account_section), style = MaterialTheme.typography.titleSmall)
            OutlinedCard(onClick = onAuthorize, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                ListItem(
                    headlineContent = { Text("OpenRouter") },
                    supportingContent = { Text(stringResource(R.string.model_setup_openrouter_description)) },
                    trailingContent = { Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface)
                )
            }
            Text(stringResource(R.string.model_setup_key_section), style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (provider in ModelProviderPreset.entries) {
                    FilterChip(
                        selected = state.provider == provider,
                        enabled = enabled,
                        onClick = { viewModel.selectProvider(provider) },
                        label = { Text(providerLabel(provider)) },
                    )
                }
            }
        }
        if (state.profileMissing || state.operation == ModelEditOperation.LOADING_PROFILE) {
            if (state.profileMissing) {
                Text(stringResource(R.string.model_setup_profile_missing), color = MaterialTheme.colorScheme.error)
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            return@fields
        }
        if (state.operation == ModelEditOperation.AUTHORIZING) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(stringResource(R.string.model_setup_wait_browser))
            TextButton(onClick = viewModel::cancelAuthorization) {
                Text(stringResource(R.string.model_setup_cancel))
            }
            return@fields
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.provider.editableUrl) {
                OutlinedTextField(
                    value = state.baseUrl,
                    onValueChange = viewModel::setBaseUrl,
                    label = { Text(stringResource(R.string.model_setup_api_url)) },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                    shape = fieldShape,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true
                )
            } else {
                Text(state.requestBaseUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (state.provider == ModelProviderPreset.CUSTOM) {
                ModelProtocolField(state.protocol, enabled, viewModel::setProtocol)
            }
            if (state.authorized) {
                Text(stringResource(R.string.model_setup_openrouter_connected), color = MaterialTheme.colorScheme.primary)
            } else {
                OutlinedTextField(
                    value = state.apiKey,
                    onValueChange = viewModel::setApiKey,
                    label = { Text(stringResource(if (state.provider.requiresKey) R.string.model_setup_api_key else R.string.model_setup_api_key_optional)) },
                    enabled = enabled,
                    visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        TextButton(enabled = enabled && state.apiKey.isNotEmpty(), onClick = { showApiKey = !showApiKey }) {
                            Text(stringResource(if (showApiKey) R.string.model_setup_hide_key else R.string.model_setup_show_key))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = fieldShape,
                    singleLine = true
                )
            }
            OutlinedTextField(
                value = state.modelName,
                onValueChange = viewModel::setModelName,
                label = { Text(stringResource(R.string.model_setup_model_id)) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                shape = fieldShape,
                singleLine = true
            )
        }
        OutlinedButton(
            onClick = {
                if (firstRun) focus.clearFocus()
                if (state.catalog.isEmpty()) viewModel.discoverModels() else showCatalog = true
            },
            enabled = state.readyToDiscover,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(if (state.catalog.isEmpty()) R.string.model_setup_discover else R.string.model_setup_choose))
        }
        TextButton(enabled = enabled, onClick = { showAdvanced = !showAdvanced }) {
            Text(stringResource(if (showAdvanced) R.string.model_setup_hide_advanced else R.string.model_setup_show_advanced))
        }
        if (showAdvanced) {
            OutlinedTextField(
                value = state.displayName,
                onValueChange = viewModel::setDisplayName,
                label = { Text(stringResource(R.string.model_setup_display_name)) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.maxTokens,
                onValueChange = viewModel::setMaxTokens,
                label = { Text(stringResource(R.string.model_setup_max_tokens)) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true
            )
            if (state.requestProtocol == ModelApiProtocol.CHAT_COMPLETIONS) {
                OutlinedTextField(
                    value = state.temperature,
                    onValueChange = viewModel::setTemperature,
                    label = { Text(stringResource(R.string.model_setup_temperature)) },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true
                )
            }
        }
        if (!firstRun) {
            operationStatus()
            Button(onClick = testAndSave, enabled = state.readyToSave, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.model_setup_test_save))
            }
        }
        if (!firstRun || state.readyToSave) {
            TextButton(
                onClick = { viewModel.save(testFirst = false, activate = firstRun) },
                enabled = state.readyToSave,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            ) {
                Text(stringResource(R.string.model_setup_save_without_test))
            }
        }
    }
    if (firstRun) {
        SetupPage(
            title = R.string.setup_model_title,
            step = 2,
            onBack = { onClose(false) },
            footer = {
                operationStatus()
                SetupButton(R.string.model_setup_test_save, testAndSave, enabled = state.readyToSave)
                TextButton(
                    onClick = { onClose(true) },
                    enabled = state.operation != ModelEditOperation.TESTING && state.operation != ModelEditOperation.SAVING,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.setup_model_skip), textAlign = TextAlign.Center)
                }
            },
            content = fields,
        )
    } else {
        Scaffold(
            modifier = Modifier.imePadding(),
            topBar = {
                WorkspaceTopBar(
                    title = stringResource(if (isEditing) R.string.model_setup_edit else R.string.model_setup_add),
                    onBack = { onClose(false) },
                    backLabel = R.string.model_setup_back,
                )
            },
        ) { padding ->
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = fields,
            )
        }
    }
    if (firstRun && showProviders) {
        ModelProviderSheet(
            selected = state.provider,
            onSelect = { provider ->
                viewModel.selectProvider(provider)
                showProviders = false
            },
            onAuthorize = {
                showProviders = false
                onAuthorize()
            },
            onDismiss = { showProviders = false },
        )
    }
    if (showCatalog && state.catalog.isNotEmpty()) {
        ModelCatalogDialog(
            models = state.catalog,
            onModel = { model -> viewModel.selectModel(model); showCatalog = false },
            onRefresh = { showCatalog = false; viewModel.discoverModels() },
            onDismiss = { showCatalog = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelProviderSheet(
    selected: ModelProviderPreset,
    onSelect: (ModelProviderPreset) -> Unit,
    onAuthorize: () -> Unit,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val search = query.trim()
    val accountMatches = ModelProviderPreset.OPENROUTER.label.contains(search, ignoreCase = true)
    val options = ModelProviderPreset.entries.map { it to providerLabel(it) }
    val matches = options.filter { (provider, label) ->
        label.contains(search, ignoreCase = true) || provider.label.contains(search, ignoreCase = true)
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().imePadding().heightIn(max = 520.dp)
                .padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.setup_choose_model_provider),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.model_setup_cancel))
                }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.setup_search_model_provider)) },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                singleLine = true,
            )
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().selectableGroup()) {
                if (accountMatches) {
                    item {
                        Text(
                            stringResource(R.string.model_setup_account_section),
                            modifier = Modifier.padding(vertical = 6.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ListItem(
                            headlineContent = { Text(ModelProviderPreset.OPENROUTER.label) },
                            supportingContent = { Text(stringResource(R.string.model_setup_openrouter_description)) },
                            trailingContent = { Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null) },
                            modifier = Modifier.clickable(role = Role.Button, onClick = onAuthorize),
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
                if (matches.isNotEmpty()) {
                    item {
                        Text(
                            stringResource(R.string.model_setup_key_section),
                            modifier = Modifier.padding(vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(matches, key = { (provider, _) -> provider.name }) { (provider, label) ->
                        ListItem(
                            headlineContent = { Text(label) },
                            trailingContent = {
                                if (provider == selected) Icon(
                                    Icons.Filled.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            },
                            modifier = Modifier.selectable(
                                selected = provider == selected,
                                role = Role.RadioButton,
                                onClick = { onSelect(provider) },
                            ),
                        )
                    }
                } else if (!accountMatches) {
                    item { SetupDescription(stringResource(R.string.setup_no_model_provider)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelProtocolField(protocol: ModelApiProtocol, enabled: Boolean, onSelect: (ModelApiProtocol) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = open, onExpandedChange = { if (enabled) open = it }) {
        OutlinedTextField(
            value = protocolLabel(protocol),
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            label = { Text(stringResource(R.string.model_setup_protocol)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth()
        )
        ExposedDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (option in ModelApiProtocol.entries) {
                DropdownMenuItem(text = { Text(protocolLabel(option)) }, onClick = { onSelect(option); open = false })
            }
        }
    }
}

@Composable
private fun ModelCatalogDialog(models: List<CatalogModel>, onModel: (CatalogModel) -> Unit, onRefresh: () -> Unit, onDismiss: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val matches = remember(models, query) {
        models.filter { it.id.contains(query.trim(), ignoreCase = true) || it.label.contains(query.trim(), ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.model_setup_choose)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.model_setup_search)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                if (matches.isEmpty()) Text(stringResource(R.string.model_setup_no_matches))
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    items(matches, key = { it.id }) { model ->
                        TextButton(onClick = { onModel(model) }, modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(model.label)
                                if (model.id != model.label) Text(model.id, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.model_setup_cancel)) } },
        dismissButton = { TextButton(onClick = onRefresh) { Text(stringResource(R.string.model_setup_refresh)) } }
    )
}

@Composable
private fun providerLabel(provider: ModelProviderPreset): String = when (provider) {
    ModelProviderPreset.QWEN -> stringResource(R.string.model_provider_qwen)
    ModelProviderPreset.ZHIPU -> stringResource(R.string.model_provider_zhipu)
    ModelProviderPreset.ZHIPU_CODING -> stringResource(R.string.model_provider_zhipu_coding)
    ModelProviderPreset.SILICONFLOW -> stringResource(R.string.model_provider_siliconflow)
    ModelProviderPreset.VOLCENGINE -> stringResource(R.string.model_provider_volcengine)
    ModelProviderPreset.STEPFUN -> stringResource(R.string.model_provider_stepfun)
    ModelProviderPreset.HUNYUAN -> stringResource(R.string.model_provider_hunyuan)
    ModelProviderPreset.QIANFAN -> stringResource(R.string.model_provider_qianfan)
    ModelProviderPreset.CUSTOM -> stringResource(R.string.model_provider_custom)
    else -> provider.label
}

private fun protocolLabel(protocol: ModelApiProtocol): String = when (protocol) {
    ModelApiProtocol.CHAT_COMPLETIONS -> "OpenAI Chat Completions"
    ModelApiProtocol.RESPONSES -> "OpenAI Responses"
    ModelApiProtocol.ANTHROPIC_MESSAGES -> "Anthropic Messages"
}
