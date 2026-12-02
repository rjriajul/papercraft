package org.papercraft

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.papercraft.core.CoreException
import org.papercraft.core.CropMargins
import org.papercraft.core.pdfCrop
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Nothing cut off. */
internal val NO_CROP = CropMargins(0f, 0f, 0f, 0f)

/** The least share of the page's width and height a crop keeps. */
internal const val MIN_KEPT = 0.05f

/** A crop handle: the sides of the crop it moves. Corners move two, edges one. */
internal class CropHandle(val left: Boolean, val top: Boolean, val right: Boolean, val bottom: Boolean)

/** The eight handles: corners first, so a finger near a corner takes the corner. */
private val handles = listOf(
    CropHandle(true, true, false, false), CropHandle(false, true, true, false),
    CropHandle(false, false, true, true), CropHandle(true, false, false, true),
    CropHandle(true, false, false, false), CropHandle(false, true, false, false),
    CropHandle(false, false, true, false), CropHandle(false, false, false, true),
)

/** [m] with [handle] dragged by [dx], [dy] (shares of the page), always keeping [MIN_KEPT] of the page. */
internal fun dragged(m: CropMargins, handle: CropHandle, dx: Float, dy: Float): CropMargins = CropMargins(
    left = if (handle.left) (m.left + dx).coerceIn(0f, 1f - m.right - MIN_KEPT) else m.left,
    top = if (handle.top) (m.top + dy).coerceIn(0f, 1f - m.bottom - MIN_KEPT) else m.top,
    right = if (handle.right) (m.right - dx).coerceIn(0f, 1f - m.left - MIN_KEPT) else m.right,
    bottom = if (handle.bottom) (m.bottom - dy).coerceIn(0f, 1f - m.top - MIN_KEPT) else m.bottom,
)

/**
 * Margins that trim the white border around the content of [pixels] (ARGB, [width] by [height]), leaving [pad] pixels
 * of white around it. Null when the page is blank.
 */
internal fun contentMargins(pixels: IntArray, width: Int, height: Int, pad: Int): CropMargins? {
    var left = width
    var top = height
    var right = -1
    var bottom = -1
    for (y in 0 until height) for (x in 0 until width) {
        val p = pixels[y * width + x]
        // Near-white counts as paper: smoothing at the edge of letters and faint scan noise.
        if (min(p shr 16 and 0xFF, min(p shr 8 and 0xFF, p and 0xFF)) < 235) {
            left = min(left, x); right = max(right, x); top = min(top, y); bottom = max(bottom, y)
        }
    }
    if (right < 0) return null
    return CropMargins(
        left = max(0, left - pad) / width.toFloat(),
        top = max(0, top - pad) / height.toFloat(),
        right = max(0, width - 1 - right - pad) / width.toFloat(),
        bottom = max(0, height - 1 - bottom - pad) / height.toFloat(),
    )
}

private fun percent(share: Float) = "${(share * 100).roundToInt()}%"

/** Cuts margins off one page or every page of a copy of [doc]; saves a new PDF. [start] is the page to show first, from 0. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfCropScreen(doc: PdfDoc, file: DocFile, start: Int, onClose: () -> Unit, onSaved: (Uri) -> Unit) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val save = rememberPdfSaver(onSaved)
    var page by remember { mutableIntStateOf(start.coerceIn(0, doc.pageCount - 1)) }
    var margins by remember { mutableStateOf(NO_CROP) }
    var all by remember { mutableStateOf(doc.pageCount > 1) }
    var busy by remember { mutableStateOf(false) }
    var askDiscard by remember { mutableStateOf(false) }
    val pageSize = doc.pageSize(page).let { Size(it?.width ?: 1f, it?.height ?: 1f) }
    val close = { if (margins == NO_CROP) onClose() else askDiscard = true }
    BackHandler(onBack = close)

    fun saveCopy() {
        busy = true
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { pdfCrop(doc.file, if (all) null else page.toUInt(), margins) }
                save(pdfCopyName(file.name, "cropped"), file.uri, bytes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                snackbar.showSnackbar(if (e is CoreException) e.message ?: "The PDF couldn't be made." else "The PDF couldn't be made.")
            } finally {
                busy = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(PdfTool.Crop.label) },
                navigationIcon = { IconButton(close) { Icon(painterResource(R.drawable.ic_close), "Close") } },
                actions = { TextButton(::saveCopy, enabled = margins != NO_CROP && !busy) { Text(if (busy) "Saving…" else "Save") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.navigationBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp)) {
                    if (doc.pageCount > 1) {
                        Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                            Segmented(listOf(false to "This page", true to "All pages"), all) { all = it }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({
                            scope.launch {
                                runCatching { autoTrim(doc, page) }
                                    .onSuccess { m -> if (m == null) snackbar.showSnackbar("This page is blank, so there's nothing to trim to.") else margins = m }
                                    .onFailure { snackbar.showSnackbar("The page couldn't be read.") }
                            }
                        }, enabled = !busy) { Text("Auto") }
                        TextButton({ margins = NO_CROP }, enabled = margins != NO_CROP) { Text("Reset") }
                        Spacer(Modifier.weight(1f))
                        if (doc.pageCount > 1) {
                            IconButton({ page-- }, enabled = page > 0) {
                                Icon(painterResource(R.drawable.ic_find_previous), "Previous page", Modifier.rotate(-90f))
                            }
                            Text(
                                "${page + 1} / ${doc.pageCount}",
                                Modifier.semantics { contentDescription = "Page ${page + 1} of ${doc.pageCount}" },
                                style = MaterialTheme.typography.labelLarge,
                            )
                            IconButton({ page++ }, enabled = page < doc.pageCount - 1) {
                                Icon(painterResource(R.drawable.ic_find_next), "Next page", Modifier.rotate(-90f))
                            }
                        }
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        BoxWithConstraints(
            Modifier.fillMaxSize().padding(padding).background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            val density = LocalDensity.current
            // Room around the page so the handles on its edges stay easy to grab.
            val inset = with(density) { 28.dp.toPx() }
            val touch = with(density) { 24.dp.toPx() }
            val scale = min((constraints.maxWidth - 2 * inset) / pageSize.width, (constraints.maxHeight - 2 * inset) / pageSize.height)
            val px = IntSize((pageSize.width * scale).roundToInt().coerceAtLeast(1), (pageSize.height * scale).roundToInt().coerceAtLeast(1))
            val bitmap by produceState<ImageBitmap?>(null, page, px.width) {
                value = null
                value = runCatching { doc.render(page, px.width)?.asImageBitmap() }.getOrNull()
            }
            val frame = MaterialTheme.colorScheme.primary
            Canvas(
                Modifier.size(with(density) { (px.width + 2 * inset).toDp() }, with(density) { (px.height + 2 * inset).toDp() })
                    .semantics {
                        contentDescription = "Page ${page + 1}. Drag the corners and edges to choose what to keep."
                        stateDescription = "Cutting ${percent(margins.left)} off the left, ${percent(margins.top)} off the top, " +
                            "${percent(margins.right)} off the right and ${percent(margins.bottom)} off the bottom"
                    }
                    .pointerInput(page, px) {
                        val (w, h) = px.width.toFloat() to px.height.toFloat()
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            val from = margins
                            val r = Rect(from.left * w, from.top * h, (1 - from.right) * w, (1 - from.bottom) * h)
                            val at = down.position - Offset(inset, inset)
                            fun near(a: Float, b: Float) = kotlin.math.abs(a - b) < touch
                            val handle = handles.firstOrNull { k ->
                                val xs = when { k.left -> near(at.x, r.left); k.right -> near(at.x, r.right); else -> at.x in r.left..r.right }
                                val ys = when { k.top -> near(at.y, r.top); k.bottom -> near(at.y, r.bottom); else -> at.y in r.top..r.bottom }
                                xs && ys
                            } ?: return@awaitEachGesture
                            down.consume()
                            drag(down.id) {
                                val d = it.position - down.position
                                margins = dragged(from, handle, d.x / w, d.y / h)
                                it.consume()
                            }
                        }
                    },
            ) {
                val (w, h) = px.width.toFloat() to px.height.toFloat()
                translate(inset, inset) {
                    drawRect(Color.White, Offset.Zero, Size(w, h))
                    bitmap?.let { drawImage(it, dstOffset = IntOffset.Zero, dstSize = px) }
                    val r = Rect(margins.left * w, margins.top * h, (1 - margins.right) * w, (1 - margins.bottom) * h)
                    val shade = Color.Black.copy(alpha = 0.5f)
                    drawRect(shade, Offset.Zero, Size(w, r.top))
                    drawRect(shade, Offset(0f, r.bottom), Size(w, h - r.bottom))
                    drawRect(shade, Offset(0f, r.top), Size(r.left, r.height))
                    drawRect(shade, Offset(r.right, r.top), Size(w - r.right, r.height))
                    drawRect(frame, r.topLeft, r.size, style = Stroke(2.dp.toPx()))
                    handles.forEach { k ->
                        val x = if (k.left) r.left else if (k.right) r.right else r.center.x
                        val y = if (k.top) r.top else if (k.bottom) r.bottom else r.center.y
                        drawCircle(Color.White, 9.dp.toPx(), Offset(x, y))
                        drawCircle(frame, 7.dp.toPx(), Offset(x, y))
                    }
                }
            }
            if (bitmap == null) CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
        }
    }

    if (askDiscard) {
        AlertDialog(
            onDismissRequest = { askDiscard = false },
            title = { Text("Discard changes?") },
            text = { Text("Nothing is saved until you tap Save.") },
            confirmButton = { TextButton({ askDiscard = false; onClose() }) { Text("Discard") } },
            dismissButton = { TextButton({ askDiscard = false }) { Text("Cancel") } },
        )
    }
}

/** Width of the drawing Auto looks at: fine enough to find margins to within half a point on a Letter page. */
private const val TRIM_WIDTH = 1200

/** The margins around page [index]'s content, or null when the page is blank. */
private suspend fun autoTrim(doc: PdfDoc, index: Int): CropMargins? {
    val bmp = doc.render(index, TRIM_WIDTH) ?: return null
    return withContext(Dispatchers.Default) {
        try {
            val pixels = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
            // A small white border stays: 1.5% of the page's shorter side.
            contentMargins(pixels, bmp.width, bmp.height, (min(bmp.width, bmp.height) * 0.015f).roundToInt())
        } finally {
            bmp.recycle()
        }
    }
}
