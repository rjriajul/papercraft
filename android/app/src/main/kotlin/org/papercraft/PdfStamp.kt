package org.papercraft

import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.papercraft.core.CoreException
import org.papercraft.core.NumberPosition
import org.papercraft.core.PageNumbers
import org.papercraft.core.PdfStamp
import org.papercraft.core.Watermark
import org.papercraft.core.pdfStamp
import org.papercraft.core.pdfStampPreview
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** What the stamp screen is set to. Turning a part off keeps its settings for turning it back on. */
private data class StampOptions(
    val numbers: Boolean = true,
    val position: NumberPosition = NumberPosition.BOTTOM_CENTER,
    val withTotal: Boolean = false,
    val size: Float = 11f,
    val watermark: Boolean = false,
    val text: String = "DRAFT",
    val opacity: Float = 0.25f,
) {
    val any get() = numbers || (watermark && text.isNotBlank())

    fun toCore() = PdfStamp(
        numbers = if (numbers) PageNumbers(position, withTotal, size) else null,
        watermark = if (watermark && text.isNotBlank()) Watermark(text, opacity) else null,
    )
}

/** Width of the preview drawing in pixels: sharp on a phone, quick to redraw. */
private const val PREVIEW_WIDTH = 900u

/** Adds page numbers and/or a text watermark to every page of a copy of [doc]; saves a new PDF. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfStampScreen(doc: PdfDoc, file: DocFile, onClose: () -> Unit, onSaved: (Uri) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initial = remember { StampOptions() }
    var options by remember { mutableStateOf(initial) }
    var preview by remember { mutableStateOf<ImageBitmap?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var askClose by remember { mutableStateOf(false) }
    val save = rememberPdfSaver(onSaved)
    val close = { if (options != initial) askClose = true else onClose() }
    BackHandler(onBack = close)

    // Typing in the watermark waits for a pause before redrawing.
    LaunchedEffect(options) {
        if (preview != null) delay(300)
        val result = withContext(Dispatchers.IO) { runCatching { pdfStampPreview(doc.file, options.toCore(), PREVIEW_WIDTH) } }
        result.onSuccess { img ->
            preview = Bitmap.createBitmap(img.width.toInt(), img.height.toInt(), Bitmap.Config.ARGB_8888)
                .apply { copyPixelsFromBuffer(ByteBuffer.wrap(img.pixels)) }.asImageBitmap()
            problem = null
        }.onFailure { problem = it.message ?: "The preview couldn't be drawn." }
    }

    fun saveCopy() {
        busy = true
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { pdfStamp(doc.file, options.toCore()) }
                save(pdfCopyName(file.name, if (options.numbers) "numbered" else "watermarked"), file.uri, bytes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Toast.makeText(context, if (e is CoreException) e.message else "The PDF couldn't be made.", Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(PdfTool.Stamp.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(close) { Icon(painterResource(R.drawable.ic_close), "Close") } },
                actions = { TextButton(::saveCopy, enabled = options.any && problem == null && !busy) { Text(if (busy) "Saving…" else "Save") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val aspect = doc.aspect(0) ?: (1f / 1.414f)
            Box(
                Modifier.widthIn(max = 280.dp).fillMaxWidth().aspectRatio(aspect)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant).background(Color.White),
                Alignment.Center,
            ) {
                val shown = preview
                if (shown == null) CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
                else Image(shown, "Preview of page 1", Modifier.fillMaxSize())
            }

            Toggle("Page numbers", options.numbers) { options = options.copy(numbers = it) }
            if (options.numbers) {
                Segmented(
                    listOf(NumberPosition.BOTTOM_CENTER to "Bottom", NumberPosition.BOTTOM_RIGHT to "Bottom right", NumberPosition.TOP_RIGHT to "Top right"),
                    options.position,
                ) { options = options.copy(position = it) }
                Segmented(listOf(false to "1", true to "Page 1 of ${doc.pageCount}"), options.withTotal) { options = options.copy(withTotal = it) }
                LabeledSlider("Size: ${options.size.roundToInt()} pt", options.size, 8f..24f, steps = 15) { options = options.copy(size = it.roundToInt().toFloat()) }
            }

            Toggle("Watermark", options.watermark) { options = options.copy(watermark = it) }
            if (options.watermark) {
                OutlinedTextField(
                    options.text, { options = options.copy(text = it) },
                    Modifier.fillMaxWidth(),
                    label = { Text("Text") },
                    singleLine = true,
                    isError = problem != null,
                    supportingText = problem?.let { { Text(it) } },
                )
                LabeledSlider("Opacity: ${(options.opacity * 100).roundToInt()}%", options.opacity, 0.1f..0.6f) { options = options.copy(opacity = it) }
            } else problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }

    if (askClose) {
        AlertDialog(
            onDismissRequest = { askClose = false },
            title = { Text("Discard changes?") },
            text = { Text("Nothing is saved until you tap Save.") },
            confirmButton = { TextButton({ askClose = false; onClose() }) { Text("Discard") } },
            dismissButton = { TextButton({ askClose = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Toggle(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Switch(on, onChange)
    }
}

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int = 0, onChange: (Float) -> Unit) {
    val state = remember { SliderState(value, steps, range) }
    Column(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(state, { state.value = it; onChange(it) })
    }
}

/** One choice of a few, as a row of segmented buttons. */
@Composable
internal fun <T> Segmented(choices: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        choices.forEachIndexed { i, (value, label) ->
            SegmentedButton(
                selected = value == selected,
                onClick = { onSelect(value) },
                shape = SegmentedButtonDefaults.itemShape(i, choices.size),
                icon = {},
            ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}
