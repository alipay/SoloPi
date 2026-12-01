package com.alipay.pi.ui.navigation

import android.view.View
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alipay.pi.R
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

private val lightColors = lightColorScheme(
    primary = Color(0xFF2B51BD),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE3EBFF),
    onPrimaryContainer = Color(0xFF172D66),
    secondary = Color(0xFF4B5D80),
    secondaryContainer = Color(0xFFE8EDF7),
    onSecondaryContainer = Color(0xFF202F49),
    tertiary = Color(0xFF176956),
    background = Color(0xFFF5F6FA),
    onBackground = Color(0xFF192133),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF192133),
    surfaceVariant = Color(0xFFEBEEF5),
    onSurfaceVariant = Color(0xFF505B70),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF5F7FB),
    surfaceContainer = Color(0xFFEDF0F7),
    surfaceContainerHigh = Color(0xFFE6EAF3),
    surfaceContainerHighest = Color(0xFFDFE4EF),
    outline = Color(0xFF737D91),
    outlineVariant = Color(0xFFDAE0EB),
)

private val darkColors = darkColorScheme(
    primary = Color(0xFFB7CAFF),
    onPrimary = Color(0xFF13295D),
    primaryContainer = Color(0xFF253D78),
    onPrimaryContainer = Color(0xFFE4EBFF),
    secondary = Color(0xFFB8C7E6),
    secondaryContainer = Color(0xFF293650),
    onSecondaryContainer = Color(0xFFDEEAFF),
    tertiary = Color(0xFF96D7C2),
    background = Color(0xFF10141E),
    onBackground = Color(0xFFE2E7F2),
    surface = Color(0xFF171D2A),
    onSurface = Color(0xFFE2E7F2),
    surfaceVariant = Color(0xFF2D374A),
    onSurfaceVariant = Color(0xFFB9C3D6),
    surfaceContainerLowest = Color(0xFF111520),
    surfaceContainerLow = Color(0xFF1B2230),
    surfaceContainer = Color(0xFF212A39),
    surfaceContainerHigh = Color(0xFF283244),
    surfaceContainerHighest = Color(0xFF323D51),
    outline = Color(0xFF8B96AC),
    outlineVariant = Color(0xFF374359),
)

private val shapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

@Composable
internal fun SoloPiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) darkColors else lightColors,
        shapes = shapes,
        content = content,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceTopBar(
    title: String,
    onOpenDrawer: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    centered: Boolean = false,
    backEnabled: Boolean = true,
    @StringRes backLabel: Int = R.string.common_back,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val titleContent: @Composable () -> Unit = {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val navigation: @Composable () -> Unit = {
        val navigate = onBack ?: onOpenDrawer
        if (navigate != null) {
            IconButton(onClick = navigate, enabled = onBack == null || backEnabled) {
                Icon(
                    if (onBack != null) Icons.AutoMirrored.Filled.ArrowBack else Icons.Filled.Menu,
                    stringResource(if (onBack != null) backLabel else R.string.nav_open_drawer),
                )
            }
        }
    }
    val colors = TopAppBarDefaults.topAppBarColors(
        containerColor = MaterialTheme.colorScheme.surface,
        scrolledContainerColor = MaterialTheme.colorScheme.surface,
    )
    if (centered) {
        CenterAlignedTopAppBar(titleContent, navigationIcon = navigation, actions = actions, colors = colors)
    } else {
        TopAppBar(titleContent, navigationIcon = navigation, actions = actions, colors = colors)
    }
}

@Composable
internal fun WorkspacePanel(
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

internal fun View.applyWorkspaceInsets() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val padding = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
        view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
        insets
    }
    ViewCompat.requestApplyInsets(this)
}
