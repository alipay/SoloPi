package com.alipay.pi.ui.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.alipay.pi.data.model.ModelProfile
import com.alipay.pi.R
import dagger.hilt.android.AndroidEntryPoint
import com.alipay.pi.ui.navigation.SoloPiTheme
import com.alipay.pi.ui.navigation.WorkspaceTopBar

@AndroidEntryPoint
class ModelConfigActivity : AppCompatActivity() {

    private val viewModel: ModelConfigViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SoloPiTheme {
                ModelConfigScreen(
                    viewModel = viewModel,
                    onBack = { finish() },
                    onAddProfile = {
                        startActivity(Intent(this, ModelConfigEditActivity::class.java))
                    },
                    onEditProfile = { profile ->
                        startActivity(
                            Intent(this, ModelConfigEditActivity::class.java).apply {
                                putExtra(ModelConfigEditActivity.EXTRA_PROFILE_ID, profile.id)
                            }
                        )
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ModelConfigScreen(
    viewModel: ModelConfigViewModel,
    onBack: () -> Unit,
    onAddProfile: () -> Unit,
    onEditProfile: (ModelProfile) -> Unit
) {
    val profiles by viewModel.profiles.collectAsState()
    val activeProfileId by viewModel.activeProfileId.collectAsState()
    val context = LocalContext.current

    Scaffold(
        topBar = {
            WorkspaceTopBar(title = stringResource(R.string.settings_model_config), onBack = onBack)
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onAddProfile) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.model_setup_add))
            }
        }
    ) { padding ->
        if (profiles.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Text(stringResource(R.string.model_profile_no_profiles), style = MaterialTheme.typography.bodyLarge)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(profiles, key = { it.id }) { profile ->
                    ModelProfileItem(
                        profile = profile,
                        isActive = profile.id == activeProfileId,
                        onSetActive = { viewModel.setActiveModel(profile.id) },
                        onSetDefault = { viewModel.setDefault(profile.id) },
                        onEdit = { onEditProfile(profile) },
                        onDelete = { viewModel.deleteProfile(profile) }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ModelProfileItem(
    profile: ModelProfile,
    isActive: Boolean,
    onSetActive: () -> Unit,
    onSetDefault: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var showDeleteDialog by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isActive)
                MaterialTheme.colorScheme.primaryContainer
            else
                MaterialTheme.colorScheme.surface
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onSetActive, onLongClick = onEdit)
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = profile.displayName.ifBlank { profile.modelName.ifBlank { stringResource(R.string.model_unnamed) } },
                style = MaterialTheme.typography.titleMedium
            )
            if (profile.isDefault || isActive) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (isActive) Text(stringResource(R.string.model_profile_active),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    if (profile.isDefault) Text(stringResource(R.string.model_profile_default),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(
                text = buildString {
                    append(profile.providerName)
                    if (profile.modelName.isNotBlank()) {
                        append(" · ")
                        append(profile.modelName)
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconButton(onClick = onSetDefault) {
                    Icon(
                        imageVector = if (profile.isDefault) Icons.Filled.Star else Icons.Outlined.StarOutline,
                        contentDescription = stringResource(R.string.model_profile_set_default),
                        tint = if (profile.isDefault) Color(0xFFFFC107) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.skill_edit))
                }
                IconButton(onClick = { showDeleteDialog = true }) {
                    Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.common_delete))
                }
            }
        }
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(stringResource(R.string.model_delete_title)) },
            text = { Text(stringResource(R.string.model_profile_delete_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    onDelete()
                    showDeleteDialog = false
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}
