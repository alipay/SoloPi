package com.alipay.pi.ui.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.annotation.StringRes
import com.alipay.pi.R

/**
 * Top-level navigation destinations, also used by existing intent routes.
 */
enum class BottomNavTab(@StringRes val labelRes: Int, val icon: ImageVector) {
    CHAT(R.string.nav_chat, Icons.Filled.Chat),
    RECORD(R.string.nav_record, Icons.Filled.PlayCircle),
    PERFORMANCE(R.string.nav_performance, Icons.Filled.Speed),
    LIVE_CONTROL(R.string.nav_live_control, Icons.Filled.Devices),
    SCANNER(R.string.nav_scanner, Icons.Filled.QrCodeScanner),
    SETTINGS(R.string.nav_settings, Icons.Filled.Settings)
}
