package com.alipay.pi.ui.settings

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Balance
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.alipay.pi.BuildConfig
import com.alipay.pi.R

class SoloPiAboutActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                AboutScreen(
                    onBack = ::finish,
                    onOpenLicenses = {
                        startActivity(android.content.Intent(this, OpenSourceLicensesActivity::class.java))
                    }
                )
            }
        }
    }
}

class OpenSourceLicensesActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                LicenseScreen(onBack = ::finish)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AboutScreen(onBack: () -> Unit, onOpenLicenses: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.solopi_about_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text("SoloPi-AI", style = MaterialTheme.typography.headlineSmall)
            Text(
                stringResource(R.string.solopi_about_summary),
                style = MaterialTheme.typography.bodyLarge
            )
            AboutValue(stringResource(R.string.solopi_about_version), "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            AboutValue(stringResource(R.string.solopi_about_package), BuildConfig.APPLICATION_ID)
            AboutValue(stringResource(R.string.solopi_about_update_method), stringResource(R.string.solopi_about_update_value))
            Button(onClick = onOpenLicenses) {
                Icon(Icons.Filled.Balance, contentDescription = null)
                Text(stringResource(R.string.solopi_open_source_licenses), modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}

@Composable
private fun AboutValue(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LicenseScreen(onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.solopi_open_source_licenses)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            item {
                Text(
                    stringResource(R.string.solopi_license_summary),
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            items(OPEN_SOURCE_NOTICES, key = { it.name }) { notice ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(notice.name, style = MaterialTheme.typography.titleSmall)
                        Text(notice.license, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        Text(notice.source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
            }
        }
    }
}

private data class OpenSourceNotice(val name: String, val license: String, val source: String)

private val OPEN_SOURCE_NOTICES = listOf(
    OpenSourceNotice("SoloPi", "Apache License 2.0", "github.com/alipay/SoloPi"),
    OpenSourceNotice("AndroidX / Jetpack Compose / Room / CameraX", "Apache License 2.0", "android.googlesource.com/platform/frameworks/support"),
    OpenSourceNotice("Dagger Hilt", "Apache License 2.0", "github.com/google/dagger"),
    OpenSourceNotice("OkHttp / Retrofit", "Apache License 2.0", "github.com/square"),
    OpenSourceNotice("Gson", "Apache License 2.0", "github.com/google/gson"),
    OpenSourceNotice("Kotlin Coroutines", "Apache License 2.0", "github.com/Kotlin/kotlinx.coroutines"),
    OpenSourceNotice("Markwon", "Apache License 2.0", "github.com/noties/Markwon"),
    OpenSourceNotice("Coil", "Apache License 2.0", "github.com/coil-kt/coil"),
    OpenSourceNotice("ZXing", "Apache License 2.0", "github.com/zxing/zxing"),
    OpenSourceNotice("Bouncy Castle", "Bouncy Castle License", "bouncycastle.org"),
    OpenSourceNotice("Termux runtime and bootstrap packages", "Package-specific open source licenses", "github.com/termux")
)
