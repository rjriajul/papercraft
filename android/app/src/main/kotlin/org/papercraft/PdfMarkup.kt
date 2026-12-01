package org.papercraft

import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.papercraft.core.PdfMark
import org.papercraft.core.PdfPoint
import org.papercraft.core.PdfTextBox
import org.papercraft.core.pdfAddMarks
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A mark on one page, in points from the page's top-left as drawn: the space the core draws marks in. */
sealed interface PageMark {
    val page: Int
}

data class InkMark(override val page: Int, val points: List<Offset>, val color: Int, val width: Float) : PageMark

data class HighlightMark(override val page: Int, val area: Rect, val color: Int) : PageMark

/** One line of text whose baseline starts at [at]. */
data class TextMark(override val page: Int, val at: Offset, val text: String, val size: Float, val color: Int) : PageMark {
    /** Where a finger hits it, given its drawn [width]: a little beyond the letters above and below. */
    fun bounds(width: Float) = Rect(at.x, at.y - size, at.x + width, at.y + size * 0.3f)
}

/** A signature drawn once, scaled so its longer side is 1; [pen] is its line width on that scale. */
class Signature(val strokes: List<List<Offset>>, val width: Float, val height: Float, val pen: Float) {
    companion object {
        /** From [strokes] drawn in pixels with a [pen] pixels wide, or null when nothing was drawn. */
        fun of(strokes: List<List<Offset>>, pen: Float): Signature? {
            val all = strokes.flatten().ifEmpty { return null }
            val (left, top) = all.minOf { it.x } to all.minOf { it.y }
            val (w, h) = all.maxOf { it.x } - left to all.maxOf { it.y } - top
            val unit = maxOf(w, h, 1f)
            val corner = Offset(left, top)
            return Signature(strokes.filter { it.isNotEmpty() }.map { s -> s.map { (it - corner) / unit } }, w / unit, h / unit, pen / unit)
        }
    }
}

/** [signature] with its top-left at [at], its longer side [scale] points long. */
data class SignatureMark(override val page: Int, val signature: Signature, val at: Offset, val scale: Float) : PageMark {
    val bounds: Rect get() = Rect(at, Size(signature.width * scale, signature.height * scale))

    val strokes: List<List<Offset>> get() = signature.strokes.map { s -> s.map { at + it * scale } }

    /** Resized so its bottom-right corner follows [corner], keeping its shape. */
    fun resizedTo(corner: Offset): SignatureMark {
        val s = if (signature.width >= signature.height) (corner.x - at.x) / signature.width else (corner.y - at.y) / signature.height
        return copy(scale = s.coerceAtLeast(MIN_SIGNATURE))
    }

    companion object {
        const val MIN_SIGNATURE = 24f

        /** [signature] centred on a page of [page] points, its longer side 40% of the page's width. */
        fun placed(index: Int, signature: Signature, page: Size): SignatureMark {
            val scale = page.width * 0.4f
            return SignatureMark(index, signature, Offset((page.width - signature.width * scale) / 2, (page.height - signature.height * scale) / 2), scale)
        }
    }
}

/** The box with corners [a] and [b], whichever way the finger dragged. */
fun markRect(a: Offset, b: Offset) = Rect(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y))

/** True for characters the core's built-in font can write: printable Latin-1. */
fun markWritable(c: Char) = c in ' '..'~' || c.code in 0xA0..0xFF

private const val SIGNATURE_INK = 0xFF000000.toInt()

private fun PageMark.movedBy(d: Offset): PageMark = when (this) {
    is TextMark -> copy(at = at + d)
    is SignatureMark -> copy(at = at + d)
    else -> this
}

private fun PageMark.toPdf(): PdfMark {
    val p = page.toUInt()
    fun pts(s: List<Offset>) = s.map { PdfPoint(it.x, it.y) }
    return when (this) {
        is InkMark -> PdfMark.Ink(p, listOf(pts(points)), color.toUInt(), width)
        is HighlightMark -> PdfMark.Highlight(p, PdfTextBox(area.left, area.top, area.right, area.bottom), color.toUInt())
        is TextMark -> PdfMark.Text(p, at.x, at.y, text, size, color.toUInt())
        is SignatureMark -> PdfMark.Ink(p, strokes.map(::pts), SIGNATURE_INK.toUInt(), signature.pen * scale)
    }
}

private enum class MarkTool(val label: String, val icon: Int) {
    Text("Text", R.drawable.ic_text),
    Highlight("Highlight", R.drawable.ic_highlight),
    Pen("Pen", R.drawable.ic_edit),
    Sign("Signature", R.drawable.ic_signature),
}

private class Swatch(val name: String, val argb: Int)

private val inks = listOf(
    Swatch("Black", 0xFF000000.toInt()), Swatch("Blue", 0xFF1A56DB.toInt()),
    Swatch("Red", 0xFFD92D20.toInt()), Swatch("Green", 0xFF1B873F.toInt()),
)
private val highlighters = listOf(
    Swatch("Yellow", 0x70FFE600), Swatch("Green", 0x7000E676),
    Swatch("Pink", 0x70FF4FA3), Swatch("Blue", 0x7040B4FF),
)
private val penWidths = listOf(1f, 2.5f, 5f)
private val textSizes = listOf(12f, 18f, 28f)

/** The last signature drawn, offered again until the app closes. Never written anywhere. */
private var sessionSignature by mutableStateOf<Signature?>(null)

/** What the text dialog is changing: mark [index], or a new one at [at] when null. */
private class TextEdit(val index: Int?, val at: Offset)

/** Adds text, highlights, pen drawing and a signature onto pages of a copy of [doc]; saves a new PDF. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfMarkupScreen(doc: PdfDoc, file: DocFile, onClose: () -> Unit, onSaved: (Uri) -> Unit) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val save = rememberPdfSaver(onSaved)
    var page by remember { mutableIntStateOf(0) }
    var tool by remember { mutableStateOf(MarkTool.Pen) }
    var marks by remember { mutableStateOf(listOf<PageMark>()) }
    val history = remember { mutableStateListOf<List<PageMark>>() }
    var live by remember { mutableStateOf<PageMark?>(null) }
    var ink by remember { mutableStateOf(inks[0]) }
    var penWidth by remember { mutableStateOf(penWidths[1]) }
    var highlighter by remember { mutableStateOf(highlighters[0]) }
    var textSize by remember { mutableStateOf(textSizes[1]) }
    var editing by remember { mutableStateOf<TextEdit?>(null) }
    var removing by remember { mutableStateOf<Int?>(null) }
    var pad by remember { mutableStateOf(false) }
    var askDiscard by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val textPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { typeface = Typeface.SANS_SERIF } }
    val pageSize = doc.pageSize(page).let { Size(it?.width ?: 1f, it?.height ?: 1f) }

    fun change(new: List<PageMark>) {
        history += marks
        marks = new
    }
    fun textWidth(m: TextMark): Float {
        textPaint.textSize = m.size
        return textPaint.measureText(m.text)
    }
    fun place(s: Signature) = change(marks + SignatureMark.placed(page, s, pageSize))
    fun close() {
        if (marks.isEmpty()) onClose() else askDiscard = true
    }
    BackHandler { close() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Mark up") },
                navigationIcon = { IconButton(::close) { Icon(painterResource(R.drawable.ic_close), "Close") } },
                actions = {
                    IconButton({ marks = history.removeAt(history.lastIndex) }, enabled = history.isNotEmpty() && !busy) {
                        Icon(painterResource(R.drawable.ic_undo), "Undo")
                    }
                    TextButton(
                        {
                            busy = true
                            scope.launch {
                                val pdf = marks.map { it.toPdf() }
                                runCatching { withContext(Dispatchers.IO) { pdfAddMarks(doc.file, pdf) } }
                                    .onSuccess { save(pdfCopyName(file.name, "marked up"), file.uri, it) }
                                    .onFailure { snackbar.showSnackbar(it.message ?: "The marks couldn't be added.") }
                                busy = false
                            }
                        },
                        enabled = marks.isNotEmpty() && !busy,
                    ) { Text("Save") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.navigationBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp)) {
                    Row(
                        Modifier.fillMaxWidth().height(48.dp).horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when (tool) {
                            MarkTool.Pen -> {
                                inks.forEach { ColorDot(it, it == ink) { ink = it } }
                                Spacer(Modifier.size(8.dp))
                                penWidths.forEach { w -> SizeDot("Line ${w}pt", (w * 2.5f).dp, w == penWidth) { penWidth = w } }
                            }
                            MarkTool.Highlight -> highlighters.forEach { ColorDot(it, it == highlighter) { highlighter = it } }
                            MarkTool.Text -> {
                                inks.forEach { ColorDot(it, it == ink) { ink = it } }
                                Spacer(Modifier.size(8.dp))
                                textSizes.forEach { s -> SizeDot("Text ${s.roundToInt()}pt", (s * 0.7f).dp, s == textSize) { textSize = s } }
                                Text("Tap the page to add text", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            MarkTool.Sign -> {
                                TextButton({ sessionSignature?.let(::place) }, enabled = sessionSignature != null) { Text("Add signature") }
                                TextButton({ pad = true }) { Text("Draw new") }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MarkTool.entries.forEach { t ->
                            FilledTonalIconToggleButton(t == tool, {
                                tool = t
                                if (t == MarkTool.Sign && sessionSignature == null) pad = true
                            }) { Icon(painterResource(t.icon), t.label) }
                        }
                        Spacer(Modifier.weight(1f))
                        IconButton({ page--; live = null }, enabled = page > 0) {
                            Icon(painterResource(R.drawable.ic_find_previous), "Previous page", Modifier.rotate(-90f))
                        }
                        Text(
                            "${page + 1} / ${doc.pageCount}",
                            Modifier.semantics { contentDescription = "Page ${page + 1} of ${doc.pageCount}" },
                            style = MaterialTheme.typography.labelLarge,
                        )
                        IconButton({ page++; live = null }, enabled = page < doc.pageCount - 1) {
                            Icon(painterResource(R.drawable.ic_find_next), "Next page", Modifier.rotate(-90f))
                        }
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        BoxWithConstraints(
            Modifier.fillMaxSize().padding(padding).background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            val scale = min(constraints.maxWidth / pageSize.width, constraints.maxHeight / pageSize.height)
            val px = IntSize((pageSize.width * scale).roundToInt().coerceAtLeast(1), (pageSize.height * scale).roundToInt().coerceAtLeast(1))
            val bitmap by produceState<ImageBitmap?>(null, page, px.width) {
                value = null
                value = runCatching { doc.render(page, px.width)?.asImageBitmap() }.getOrNull()
            }
            val handle = with(LocalDensity.current) { 24.dp.toPx() } / scale
            val density = LocalDensity.current
            Canvas(
                Modifier.size(with(density) { px.width.toDp() }, with(density) { px.height.toDp() })
                    .background(Color.White)
                    .semantics { contentDescription = "Page ${page + 1}" }
                    .pointerInput(page, scale) {
                        val pageRect = Rect(Offset.Zero, pageSize)
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            val start = down.position / scale
                            when (tool) {
                                MarkTool.Pen -> {
                                    var stroke = InkMark(page, listOf(start), ink.argb, penWidth)
                                    live = stroke
                                    drag(down.id) {
                                        stroke = stroke.copy(points = stroke.points + it.position / scale)
                                        live = stroke
                                        it.consume()
                                    }
                                    live = null
                                    change(marks + stroke)
                                }
                                MarkTool.Highlight -> {
                                    var area = Rect(start, start)
                                    drag(down.id) {
                                        area = markRect(start, it.position / scale).intersect(pageRect)
                                        live = HighlightMark(page, area, highlighter.argb)
                                        it.consume()
                                    }
                                    live = null
                                    if (area.width > 2f && area.height > 2f) change(marks + HighlightMark(page, area, highlighter.argb))
                                }
                                MarkTool.Text, MarkTool.Sign -> {
                                    val corner = if (tool != MarkTool.Sign) -1 else marks.indexOfLast {
                                        it is SignatureMark && it.page == page && (it.bounds.bottomRight - start).getDistance() < handle
                                    }
                                    val hit = marks.indexOfLast {
                                        it.page == page && when (it) {
                                            is TextMark -> tool == MarkTool.Text && it.bounds(textWidth(it)).contains(start)
                                            is SignatureMark -> tool == MarkTool.Sign && it.bounds.contains(start)
                                            else -> false
                                        }
                                    }
                                    val moved = awaitTouchSlopOrCancellation(down.id) { c, _ -> c.consume() }
                                    if (moved == null) {
                                        when {
                                            tool == MarkTool.Text -> editing = TextEdit(hit.takeIf { it >= 0 }, start)
                                            hit >= 0 -> removing = hit
                                        }
                                        return@awaitEachGesture
                                    }
                                    val target = if (corner >= 0) corner else hit
                                    if (target < 0) return@awaitEachGesture
                                    val before = marks
                                    val original = before[target]
                                    fun follow(p: Offset) {
                                        val m = if (corner >= 0) (original as SignatureMark).resizedTo(p) else original.movedBy(p - start)
                                        marks = before.toMutableList().also { it[target] = m }
                                    }
                                    history += before
                                    follow(moved.position / scale)
                                    drag(moved.id) {
                                        follow(it.position / scale)
                                        it.consume()
                                    }
                                }
                            }
                        }
                    },
            ) {
                bitmap?.let { drawImage(it, dstSize = px) }
                withTransform({ scale(scale, scale, Offset.Zero) }) {
                    marks.forEach { if (it.page == page) drawMark(it, textPaint, tool == MarkTool.Sign, handle) }
                    live?.let { drawMark(it, textPaint, false, handle) }
                }
            }
            if (bitmap == null) CircularProgressIndicator()
        }
    }

    editing?.let { edit ->
        val existing = edit.index?.let { marks[it] as TextMark }
        TextDialog(
            existing?.text ?: "",
            onDelete = existing?.let { { change(marks.filterIndexed { i, _ -> i != edit.index }); editing = null } },
            onDismiss = { editing = null },
        ) { text ->
            change(
                if (edit.index != null && existing != null) marks.toMutableList().also { it[edit.index] = existing.copy(text = text) }
                // Centred on the tap: the baseline sits about a third of the size below it.
                else marks + TextMark(page, Offset(edit.at.x, edit.at.y + textSize * 0.35f), text, textSize, ink.argb),
            )
            editing = null
        }
    }
    removing?.let { i ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove this signature?") },
            confirmButton = { TextButton({ change(marks.filterIndexed { j, _ -> j != i }); removing = null }) { Text("Remove") } },
            dismissButton = { TextButton({ removing = null }) { Text("Cancel") } },
        )
    }
    if (pad) SignaturePad(onDismiss = { pad = false }) {
        pad = false
        sessionSignature = it
        place(it)
    }
    if (askDiscard) {
        AlertDialog(
            onDismissRequest = { askDiscard = false },
            title = { Text("Discard your marks?") },
            text = { Text("They aren't saved. Save makes a new PDF with them; the original stays as it is.") },
            confirmButton = { TextButton(onClose) { Text("Discard") } },
            dismissButton = { TextButton({ askDiscard = false }) { Text("Keep editing") } },
        )
    }
}

private fun DrawScope.drawMark(m: PageMark, paint: Paint, framed: Boolean, handle: Float) {
    when (m) {
        is InkMark -> drawLine(m.points, Color(m.color), m.width)
        is HighlightMark -> drawRect(Color(m.color), m.area.topLeft, m.area.size)
        is TextMark -> drawIntoCanvas {
            paint.textSize = m.size
            paint.color = m.color
            it.nativeCanvas.drawText(m.text, m.at.x, m.at.y, paint)
        }
        is SignatureMark -> {
            m.strokes.forEach { drawLine(it, Color(SIGNATURE_INK), m.signature.pen * m.scale) }
            if (framed) {
                val frame = Color(0xFF1A56DB)
                drawRect(frame, m.bounds.topLeft, m.bounds.size, style = Stroke(handle / 24f))
                drawCircle(frame, handle / 3f, m.bounds.bottomRight)
            }
        }
    }
}

/** A stroke through [points] with round ends and corners, as the core draws it; one point is a dot. */
private fun DrawScope.drawLine(points: List<Offset>, color: Color, width: Float) {
    val path = Path()
    points.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y) }
    if (points.size == 1) path.lineTo(points[0].x, points[0].y)
    drawPath(path, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
private fun ColorDot(swatch: Swatch, selected: Boolean, onClick: () -> Unit) {
    val ring = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Box(
        Modifier.size(32.dp).clip(CircleShape).border(if (selected) 3.dp else 1.dp, ring, CircleShape)
            .clickable(onClick = onClick).padding(5.dp).clip(CircleShape).background(Color(swatch.argb or 0xFF000000.toInt()))
            .semantics { contentDescription = swatch.name; this.selected = selected },
    )
}

@Composable
private fun SizeDot(label: String, dot: Dp, selected: Boolean, onClick: () -> Unit) {
    val ring = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Box(
        Modifier.size(32.dp).clip(CircleShape).border(if (selected) 3.dp else 1.dp, ring, CircleShape).clickable(onClick = onClick)
            .semantics { contentDescription = label; this.selected = selected },
        contentAlignment = Alignment.Center,
    ) { Box(Modifier.size(dot.coerceAtMost(20.dp)).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface)) }
}

@Composable
private fun TextDialog(initial: String, onDelete: (() -> Unit)?, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    val bad = text.firstOrNull { !markWritable(it) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (onDelete == null) "Add text" else "Edit text") },
        text = {
            OutlinedTextField(
                text, { text = it }, Modifier.fillMaxWidth().focusRequester(focus),
                singleLine = true,
                isError = bad != null,
                supportingText = bad?.let { { Text("\"$it\" can't be added: only Latin letters, digits and common symbols work for now.") } },
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = { TextButton({ onDone(text.trim()) }, enabled = text.isNotBlank() && bad == null) { Text("Done") } },
        dismissButton = {
            Row {
                onDelete?.let { TextButton(it) { Text("Delete") } }
                TextButton(onDismiss) { Text("Cancel") }
            }
        },
    )
}

@Composable
private fun SignaturePad(onDismiss: () -> Unit, onDone: (Signature) -> Unit) {
    val strokes = remember { mutableStateListOf<List<Offset>>() }
    var current by remember { mutableStateOf<List<Offset>?>(null) }
    val pen = with(LocalDensity.current) { 3.dp.toPx() }
    AlertDialog(
        onDismissRequest = onDismiss,
        // A tap beside the pad must not throw the signature away.
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text("Draw your signature") },
        text = {
            Canvas(
                Modifier.fillMaxWidth().aspectRatio(2f).clip(MaterialTheme.shapes.small).background(Color.White)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                    .semantics { contentDescription = "Signature pad" }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            var stroke = listOf(down.position)
                            current = stroke
                            drag(down.id) {
                                stroke = stroke + it.position
                                current = stroke
                                it.consume()
                            }
                            current = null
                            strokes += stroke
                        }
                    },
            ) {
                (strokes + listOfNotNull(current)).forEach { drawLine(it, Color.Black, pen) }
            }
        },
        confirmButton = {
            TextButton({ Signature.of(strokes, pen)?.let(onDone) }, enabled = strokes.isNotEmpty()) { Text("Done") }
        },
        dismissButton = {
            Row {
                TextButton({ strokes.clear() }, enabled = strokes.isNotEmpty()) { Text("Clear") }
                TextButton(onDismiss) { Text("Cancel") }
            }
        },
    )
}
