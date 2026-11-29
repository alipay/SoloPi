package com.alipay.pi.ui.settings

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.R
import com.alipay.pi.memory.KnowledgeDocument
import com.alipay.pi.memory.LocalKnowledgeRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.inject.Inject

private enum class KnowledgeError { NAME, SIZE, TEXT, COUNT, STORAGE, READ, SAVE }
private class KnowledgeImportException(val kind: KnowledgeError) : Exception()

@HiltViewModel
class WechatKnowledgeViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val knowledge: LocalKnowledgeRepository,
) : ViewModel() {
    var documents by mutableStateOf<List<KnowledgeDocument>>(emptyList())
        private set
    var busy by mutableStateOf(false)
        private set
    private var activeAgent: String? = null
    private var error by mutableStateOf<KnowledgeError?>(null)

    fun errorRes(): Int? = when (error) {
        KnowledgeError.NAME -> R.string.wechat_knowledge_bad_name
        KnowledgeError.SIZE -> R.string.wechat_knowledge_too_large
        KnowledgeError.TEXT -> R.string.wechat_knowledge_bad_text
        KnowledgeError.COUNT -> R.string.wechat_knowledge_count_full
        KnowledgeError.STORAGE -> R.string.wechat_knowledge_storage_full
        KnowledgeError.READ -> R.string.wechat_knowledge_read_failed
        KnowledgeError.SAVE -> R.string.wechat_knowledge_save_failed
        null -> null
    }

    fun load(agentId: String) {
        activeAgent = agentId
        documents = emptyList()
        error = null
        viewModelScope.launch {
            try {
                val list = knowledge.list(agentId)
                if (activeAgent == agentId) documents = list
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (activeAgent == agentId) error = KnowledgeError.SAVE }
        }
    }

    fun importUri(agentId: String, uri: Uri) {
        if (busy || activeAgent != agentId) return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                val (name, text) = withContext(Dispatchers.IO) { readKnowledge(context.contentResolver, uri) }
                knowledge.importText(agentId, name, text)
                val list = knowledge.list(agentId)
                if (activeAgent == agentId) documents = list
            } catch (e: CancellationException) { throw e }
            catch (e: KnowledgeImportException) { if (activeAgent == agentId) error = e.kind }
            catch (e: IllegalArgumentException) {
                if (activeAgent == agentId) error = when (e.message) {
                    "Knowledge document limit reached" -> KnowledgeError.COUNT
                    "Knowledge storage is full" -> KnowledgeError.STORAGE
                    else -> KnowledgeError.SAVE
                }
            } catch (_: Exception) { if (activeAgent == agentId) error = KnowledgeError.READ }
            finally { busy = false }
        }
    }

    fun delete(agentId: String, documentId: String) {
        if (busy || activeAgent != agentId) return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                check(knowledge.delete(agentId, documentId))
                val list = knowledge.list(agentId)
                if (activeAgent == agentId) documents = list
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (activeAgent == agentId) error = KnowledgeError.SAVE }
            finally { busy = false }
        }
    }
}

private fun readKnowledge(resolver: ContentResolver, uri: Uri): Pair<String, String> {
    val name = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: Exception) { null } ?: throw KnowledgeImportException(KnowledgeError.NAME)
    val lowerName = name.lowercase(Locale.ROOT)
    if (name.length !in 1..255 || '/' in name || '\\' in name || '\u0000' in name ||
        (!lowerName.endsWith(".txt") && !lowerName.endsWith(".md"))) throw KnowledgeImportException(KnowledgeError.NAME)
    val bytes = try {
        resolver.openInputStream(uri)?.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (count == 0) throw KnowledgeImportException(KnowledgeError.READ)
                if (out.size() + count > LocalKnowledgeRepository.MAX_DOCUMENT_BYTES) throw KnowledgeImportException(KnowledgeError.SIZE)
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        } ?: throw KnowledgeImportException(KnowledgeError.READ)
    } catch (e: KnowledgeImportException) { throw e }
    catch (_: Exception) { throw KnowledgeImportException(KnowledgeError.READ) }
    val text = try {
        StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) { throw KnowledgeImportException(KnowledgeError.TEXT) }
    if (text.isBlank() || '\u0000' in text) throw KnowledgeImportException(KnowledgeError.TEXT)
    return name to text
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WechatKnowledgeScreen(agentId: String, agentName: String, onBack: () -> Unit,
    viewModel: WechatKnowledgeViewModel = hiltViewModel()) {
    var showingArchive by remember(agentId) { mutableStateOf(false) }
    BackHandler(showingArchive) { showingArchive = false }
    if (showingArchive) {
        MessagingArchiveScreen(agentId, onBack = { showingArchive = false })
        return
    }
    LaunchedEffect(agentId) { viewModel.load(agentId) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importUri(agentId, uri)
    }
    var deleting by remember { mutableStateOf<KnowledgeDocument?>(null) }
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.wechat_knowledge_title)) }, navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, stringResource(R.string.wechat_reply_back)) }
        })
    }, floatingActionButton = {
        FloatingActionButton(onClick = {
            if (!viewModel.busy) launcher.launch(arrayOf("text/plain", "text/markdown", "text/x-markdown", "application/octet-stream"))
        }) { Icon(Icons.Filled.Add, stringResource(R.string.wechat_knowledge_add)) }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 88.dp)) {
            item { Text(agentName, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 12.dp)) }
            item {
                OutlinedButton(onClick = { showingArchive = true }, modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Text(stringResource(R.string.messaging_history))
                }
            }
            viewModel.errorRes()?.let { res -> item { Text(stringResource(res), color = MaterialTheme.colorScheme.error) } }
            if (viewModel.documents.isEmpty()) item { Text(stringResource(R.string.wechat_knowledge_empty), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(viewModel.documents, key = { it.id }) { document ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(document.fileName, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { deleting = document }, enabled = !viewModel.busy) {
                        Icon(Icons.Filled.Delete, stringResource(R.string.wechat_knowledge_delete))
                    }
                }
                HorizontalDivider()
            }
        }
    }
    deleting?.let { document ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.wechat_knowledge_delete_title)) },
            text = { Text(document.fileName) }, confirmButton = {
                TextButton(onClick = { viewModel.delete(agentId, document.id); deleting = null }) {
                    Text(stringResource(R.string.wechat_reply_delete_confirm))
                }
            }, dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.wechat_reply_cancel)) } })
    }
}
