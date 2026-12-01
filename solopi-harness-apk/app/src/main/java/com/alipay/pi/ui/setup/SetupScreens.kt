package com.alipay.pi.ui.setup

import android.app.Activity
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.alipay.pi.R
import com.alipay.pi.ui.settings.ModelConfigEditActivity

@Composable
internal fun FirstRunSetupScreen(stage: FirstRunStage, viewModel: FirstRunSetupViewModel) {
    val context = LocalContext.current
    val modelSetup = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) viewModel.finishModel()
    }
    SetupTheme {
        when (stage) {
            FirstRunStage.LOADING -> Box(
                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            FirstRunStage.WELCOME -> WelcomeSetupPage {
                modelSetup.launch(ModelConfigEditActivity.firstRunIntent(context))
            }
            FirstRunStage.DEVICE -> DeviceSetupScreen(onClose = viewModel::finishDeviceGuide, firstRun = true)
            FirstRunStage.COMPLETE -> Unit
        }
    }
}

@Composable
private fun WelcomeSetupPage(onStart: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    SetupPage(step = 1, footer = { SetupButton(R.string.setup_start, onStart) }) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF17365D),
            contentColor = Color(0xFFF5F8FF),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Image(
                    painterResource(R.mipmap.ic_launcher),
                    contentDescription = null,
                    modifier = Modifier.size(52.dp).clip(RoundedCornerShape(14.dp)),
                )
                Text(
                    stringResource(R.string.setup_welcome_body),
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        SetupCard {
            Column {
                WelcomeFeature(Icons.Outlined.ChatBubbleOutline, R.string.setup_feature_chat, R.string.setup_feature_chat_body)
                HorizontalDivider(color = colors.outlineVariant)
                WelcomeFeature(Icons.Outlined.TouchApp, R.string.setup_feature_control, R.string.setup_feature_control_body)
                HorizontalDivider(color = colors.outlineVariant)
                WelcomeFeature(Icons.Outlined.Speed, R.string.setup_feature_testing, R.string.setup_feature_testing_body)
            }
        }
    }
}

@Composable
private fun WelcomeFeature(icon: ImageVector, @StringRes title: Int, @StringRes description: Int) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(36.dp).background(colors.surfaceVariant, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(21.dp), tint = colors.onPrimaryContainer)
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            SetupDescription(stringResource(description))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SetupPage(
    @StringRes title: Int = R.string.app_name,
    step: Int? = null,
    onBack: (() -> Unit)? = null,
    scrollState: ScrollState = rememberScrollState(),
    footer: @Composable ColumnScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(title),
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                navigationIcon = {
                    if (onBack != null) IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.setup_back))
                    }
                },
                actions = {
                    if (step != null) SetupProgress(step, Modifier.padding(start = 8.dp, end = 20.dp))
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background),
            )
        },
        bottomBar = {
            if (!keyboardVisible) {
                Surface(color = colors.surface) {
                    Column(
                        modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        HorizontalDivider(color = colors.outlineVariant)
                        Column(
                            modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            content = footer,
                        )
                    }
                }
            }
        },
    ) { insets ->
        Box(
            modifier = Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(scrollState)
                    .padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun SetupProgress(step: Int, modifier: Modifier = Modifier) {
    val count = 3
    val colors = MaterialTheme.colorScheme
    val description = stringResource(R.string.setup_progress, step, count)
    Row(
        modifier = modifier.semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        for (index in 1..count) {
            Box(
                modifier = Modifier.width(14.dp).height(5.dp)
                    .background(
                        when {
                            index == step -> colors.primary
                            index < step -> colors.primary.copy(alpha = 0.45f)
                            else -> colors.outlineVariant
                        },
                        CircleShape,
                    ),
            )
        }
    }
}

@Composable
internal fun SetupCard(content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
        content = content,
    )
}

@Composable
internal fun SetupDescription(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SetupButton(@StringRes label: Int, onClick: () -> Unit, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        shape = RoundedCornerShape(14.dp),
    ) {
        Text(stringResource(label), textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun SetupSecondaryButton(@StringRes label: Int, onClick: () -> Unit, enabled: Boolean = true) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(stringResource(label), textAlign = TextAlign.Center)
    }
}

@Composable
internal fun SetupTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val view = LocalView.current
    val window = (LocalContext.current as? Activity)?.window
    if (window != null) {
        DisposableEffect(window, view, dark) {
            val controller = WindowCompat.getInsetsController(window, view)
            val lightStatusBars = controller.isAppearanceLightStatusBars
            val lightNavigationBars = controller.isAppearanceLightNavigationBars
            val enforceContrast = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && window.isNavigationBarContrastEnforced
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
            onDispose {
                controller.isAppearanceLightStatusBars = lightStatusBars
                controller.isAppearanceLightNavigationBars = lightNavigationBars
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = enforceContrast
            }
        }
    }
    MaterialTheme(
        colorScheme = if (dark) setupDarkColors else setupLightColors,
        content = content,
    )
}

private val setupLightColors = lightColorScheme(
    primary = Color(0xFF2252BA),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDEE9FF),
    onPrimaryContainer = Color(0xFF162E61),
    secondaryContainer = Color(0xFFDEE9FF),
    onSecondaryContainer = Color(0xFF162E61),
    background = Color(0xFFF5F7FC),
    onBackground = Color(0xFF17253C),
    surface = Color.White,
    onSurface = Color(0xFF17253C),
    surfaceVariant = Color(0xFFEAF0FC),
    onSurfaceVariant = Color(0xFF485873),
    outline = Color(0xFF7A88A0),
    outlineVariant = Color(0xFFD7E1F1),
)

private val setupDarkColors = darkColorScheme(
    primary = Color(0xFFAAC5FF),
    onPrimary = Color(0xFF102958),
    primaryContainer = Color(0xFF223D69),
    onPrimaryContainer = Color(0xFFDFE9FF),
    secondaryContainer = Color(0xFF223D69),
    onSecondaryContainer = Color(0xFFDFE9FF),
    background = Color(0xFF121A29),
    onBackground = Color(0xFFE3EAF8),
    surface = Color(0xFF1A2539),
    onSurface = Color(0xFFE3EAF8),
    surfaceVariant = Color(0xFF24334D),
    onSurfaceVariant = Color(0xFFBAC8DF),
    outline = Color(0xFF9EADC6),
    outlineVariant = Color(0xFF364663),
)
