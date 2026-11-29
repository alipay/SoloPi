package com.alipay.pi.ui.test

import android.graphics.Bitmap
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.alipay.pi.R
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.testing.ImageTemplateAction
import com.alipay.pi.testing.ImageTemplateCaptureFiles
import com.alipay.pi.testing.ImageTemplateGeometry
import com.alipay.pi.testing.ImageTemplateStepFactory
import com.alipay.pi.testing.NormalizedImageSelection
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@AndroidEntryPoint
class ImageTemplateEditorActivity : AppCompatActivity() {
    @Inject lateinit var testRepository: TestRepository

    private var capturedBitmap: Bitmap? = null
    private var captureFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra(EXTRA_CAPTURE_TOKEN).orEmpty()
        val caseId = intent.getStringExtra(EXTRA_CASE_ID).orEmpty()
        if (token.isBlank() || caseId.isBlank()) {
            finishWithError(getString(R.string.image_template_invalid_request))
            return
        }
        captureFile = ImageTemplateCaptureFiles.resolve(this, token)
        val bitmap = ImageTemplateCaptureFiles.decode(this, token)
        if (bitmap == null) {
            finishWithError(getString(R.string.image_template_read_failed))
            return
        }
        capturedBitmap = bitmap
        val stepId = intent.getStringExtra(EXTRA_STEP_ID)
        val initialAction = ImageTemplateAction.fromToolName(intent.getStringExtra(EXTRA_ACTION))
            ?: ImageTemplateAction.CLICK
        val initialThreshold = intent.getDoubleExtra(
            EXTRA_THRESHOLD,
            ImageTemplateStepFactory.DEFAULT_THRESHOLD
        ).coerceIn(0.5, 1.0)

        setContent {
            MaterialTheme {
                var saving by remember { mutableStateOf(false) }
                ImageTemplateEditorScreen(
                    bitmap = bitmap,
                    initialAction = initialAction,
                    initialThreshold = initialThreshold,
                    saving = saving,
                    onBack = { finish() },
                    onSave = { selection, action, threshold ->
                        if (!saving) {
                            saving = true
                            saveTemplate(
                                bitmap = bitmap,
                                caseId = caseId,
                                stepId = stepId,
                                selection = selection,
                                action = action,
                                threshold = threshold,
                                onFailure = { saving = false }
                            )
                        }
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        capturedBitmap?.let { if (!it.isRecycled) it.recycle() }
        capturedBitmap = null
        if (isFinishing) captureFile?.delete()
        super.onDestroy()
    }

    private fun saveTemplate(
        bitmap: Bitmap,
        caseId: String,
        stepId: String?,
        selection: NormalizedImageSelection,
        action: ImageTemplateAction,
        threshold: Double,
        onFailure: () -> Unit
    ) {
        lifecycleScope.launch {
            val result = runCatching {
                val encoded = withContext(Dispatchers.Default) {
                    ImageTemplateStepFactory.encode(bitmap, selection)
                }
                withContext(Dispatchers.IO) {
                    val steps = testRepository.getSteps(caseId)
                    val existing = stepId?.let { id ->
                        steps.firstOrNull { it.id == id }
                            ?: error("The image step no longer exists")
                    }
                    val updated = ImageTemplateStepFactory.createStep(
                        action = action,
                        template = encoded,
                        threshold = threshold,
                        existing = existing
                    )
                    val nextSteps = if (existing == null) {
                        steps + updated
                    } else {
                        steps.map { if (it.id == existing.id) updated else it }
                    }
                    testRepository.updateCase(caseId, steps = nextSteps)
                }
            }
            result.onSuccess {
                Toast.makeText(
                    this@ImageTemplateEditorActivity,
                    getString(R.string.image_template_saved),
                    Toast.LENGTH_SHORT
                ).show()
                finish()
            }.onFailure { error ->
                Toast.makeText(
                    this@ImageTemplateEditorActivity,
                    getString(R.string.image_template_save_failed, error.message.orEmpty()),
                    Toast.LENGTH_LONG
                ).show()
                onFailure()
            }
        }
    }

    private fun finishWithError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    companion object {
        const val EXTRA_CAPTURE_TOKEN = "capture_token"
        const val EXTRA_CASE_ID = "case_id"
        const val EXTRA_STEP_ID = "step_id"
        const val EXTRA_ACTION = "action"
        const val EXTRA_THRESHOLD = "threshold"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImageTemplateEditorScreen(
    bitmap: Bitmap,
    initialAction: ImageTemplateAction,
    initialThreshold: Double,
    saving: Boolean,
    onBack: () -> Unit,
    onSave: (NormalizedImageSelection, ImageTemplateAction, Double) -> Unit
) {
    var selection by remember { mutableStateOf(NormalizedImageSelection.DEFAULT) }
    var action by remember { mutableStateOf(initialAction) }
    var threshold by remember { mutableStateOf(initialThreshold.toFloat()) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val pixelRegion = selection.toPixelRegion(bitmap.width, bitmap.height)
    val selectionValid = pixelRegion.width >= 8 && pixelRegion.height >= 8

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.image_template_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !saving) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_cancel)
                        )
                    }
                },
                actions = {
                    if (saving) {
                        CircularProgressIndicator(
                            modifier = Modifier.padding(end = 16.dp).size(24.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        IconButton(
                            onClick = {
                                onSave(selection, action, (threshold * 100f).roundToInt() / 100.0)
                            },
                            enabled = selectionValid
                        ) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = stringResource(R.string.image_template_save)
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color(0xFF212121))
                    .onSizeChanged { viewportSize = it }
            ) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = stringResource(R.string.image_template_screenshot),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
                if (viewportSize.width > 0 && viewportSize.height > 0) {
                    SelectionOverlay(
                        selection = selection,
                        viewportSize = viewportSize,
                        imageWidth = bitmap.width,
                        imageHeight = bitmap.height,
                        onSelectionChange = { selection = it },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    ImageTemplateAction.entries.forEachIndexed { index, option ->
                        SegmentedButton(
                            selected = action == option,
                            onClick = { action = option },
                            shape = SegmentedButtonDefaults.itemShape(index, ImageTemplateAction.entries.size),
                            icon = {
                                Icon(
                                    imageVector = when (option) {
                                        ImageTemplateAction.CLICK -> Icons.Filled.TouchApp
                                        ImageTemplateAction.ASSERT -> Icons.Filled.Verified
                                        ImageTemplateAction.FIND -> Icons.Filled.Search
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        ) {
                            Text(
                                stringResource(
                                    when (option) {
                                        ImageTemplateAction.CLICK -> R.string.image_template_action_click
                                        ImageTemplateAction.ASSERT -> R.string.image_template_action_assert
                                        ImageTemplateAction.FIND -> R.string.image_template_action_find
                                    }
                                )
                            )
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.image_template_threshold), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.weight(1f))
                    Text(
                        String.format(Locale.US, "%.2f", threshold),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge
                    )
                }
                Slider(
                    value = threshold,
                    onValueChange = { threshold = it },
                    valueRange = 0.5f..1f,
                    steps = 49
                )
                Text(
                    "${pixelRegion.width} x ${pixelRegion.height} px",
                    color = if (selectionValid) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun SelectionOverlay(
    selection: NormalizedImageSelection,
    viewportSize: IntSize,
    imageWidth: Int,
    imageHeight: Int,
    onSelectionChange: (NormalizedImageSelection) -> Unit,
    modifier: Modifier = Modifier
) {
    val bounds = ImageTemplateGeometry.fitBounds(
        viewportSize.width,
        viewportSize.height,
        imageWidth,
        imageHeight
    )
    Canvas(
        modifier = modifier.pointerInput(viewportSize, imageWidth, imageHeight) {
            var start: Pair<Float, Float>? = null
            detectDragGestures(
                onDragStart = { offset ->
                    start = ImageTemplateGeometry.pointToNormalized(
                        offset.x,
                        offset.y,
                        viewportSize.width,
                        viewportSize.height,
                        imageWidth,
                        imageHeight
                    )
                },
                onDrag = { change, _ ->
                    val origin = start ?: return@detectDragGestures
                    change.consume()
                    val current = ImageTemplateGeometry.pointToNormalized(
                        change.position.x,
                        change.position.y,
                        viewportSize.width,
                        viewportSize.height,
                        imageWidth,
                        imageHeight
                    )
                    onSelectionChange(
                        NormalizedImageSelection.fromPoints(
                            origin.first,
                            origin.second,
                            current.first,
                            current.second
                        )
                    )
                }
            )
        }
    ) {
        val left = bounds.left + selection.left * bounds.width
        val top = bounds.top + selection.top * bounds.height
        val right = bounds.left + selection.right * bounds.width
        val bottom = bounds.top + selection.bottom * bounds.height
        val mask = Color.Black.copy(alpha = 0.55f)
        drawRect(mask, Offset(bounds.left, bounds.top), Size(bounds.width, maxOf(0f, top - bounds.top)))
        drawRect(mask, Offset(bounds.left, bottom), Size(bounds.width, maxOf(0f, bounds.top + bounds.height - bottom)))
        drawRect(mask, Offset(bounds.left, top), Size(maxOf(0f, left - bounds.left), maxOf(0f, bottom - top)))
        drawRect(mask, Offset(right, top), Size(maxOf(0f, bounds.left + bounds.width - right), maxOf(0f, bottom - top)))
        drawRect(
            color = Color(0xFF2196F3),
            topLeft = Offset(left, top),
            size = Size(maxOf(0f, right - left), maxOf(0f, bottom - top)),
            style = Stroke(width = 3.dp.toPx())
        )
        val handleRadius = 5.dp.toPx()
        listOf(
            Offset(left, top),
            Offset(right, top),
            Offset(left, bottom),
            Offset(right, bottom)
        ).forEach { point ->
            drawCircle(Color.White, handleRadius, point)
            drawCircle(Color(0xFF2196F3), handleRadius, point, style = Stroke(2.dp.toPx()))
        }
    }
}
