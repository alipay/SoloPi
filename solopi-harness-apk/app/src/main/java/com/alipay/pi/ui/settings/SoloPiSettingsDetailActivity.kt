package com.alipay.pi.ui.settings

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material3.MaterialTheme
import dagger.hilt.android.AndroidEntryPoint

/** Internal settings page; the intent keeps the section across locale changes. */
@AndroidEntryPoint
class SoloPiSettingsDetailActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sectionName = intent.getStringExtra(EXTRA_SECTION)
        val section = SoloPiSettingsSection.entries.firstOrNull { it.name == sectionName }
        if (section == null) {
            finish()
            return
        }
        setContent {
            MaterialTheme {
                SoloPiSettingsDetailScreen(section = section, onBack = ::finish)
            }
        }
    }

    companion object {
        const val EXTRA_SECTION = "settings_section"
    }
}
