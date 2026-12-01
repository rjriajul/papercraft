package org.papercraft

import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.papercraft.core.decodeText
import org.papercraft.core.formatXml
import org.papercraft.core.parsePrn
import org.papercraft.core.parseRtf

// Limit: text/CSV become ~5x their size in memory; stream them to lift this.
internal const val MAX_TEXT_BYTES = 30_000_000L

/** Lines to show for a .txt, .rtf (paragraphs), .xml (indented when well-formed) or .prn (printed layout) file. */
fun Context.loadText(file: DocFile): List<String> {
    val bytes = readBytes(file, MAX_TEXT_BYTES)
    val lines = when (file.ext) {
        "rtf" -> parseRtf(bytes)
        "xml" -> formatXml(bytes)
        "prn" -> parsePrn(bytes)
        else -> decodeText(bytes).lines()
    }
    // Giant lines (minified JSON, logs) are split so no single Text has to lay out megabytes.
    return lines.flatMap { splitLine(it) }
}

/** [line] in pieces of at most [size] characters (≥ 2), never cutting an emoji or other surrogate pair in half. */
internal fun splitLine(line: String, size: Int = 4000): List<String> {
    if (line.length <= size) return listOf(line)
    val pieces = ArrayList<String>()
    var start = 0
    while (start < line.length) {
        var end = minOf(start + size, line.length)
        if (end < line.length && line[end - 1].isHighSurrogate()) end--
        pieces += line.substring(start, end)
        start = end
    }
    return pieces
}

/** [monospace] keeps space-aligned columns (print files) lined up: lines don't wrap and the text scrolls sideways as one block. [find]'s matches are highlighted and scrolled to. */
@Composable
fun TextViewer(lines: List<String>, find: FindState, monospace: Boolean = false) {
    val style = MaterialTheme.typography.bodyLarge.let { if (monospace) it.copy(fontFamily = FontFamily.Monospace) else it }
    val across = rememberScrollState()
    val sideways = if (monospace) Modifier.fillMaxHeight().horizontalScroll(across) else Modifier.fillMaxSize()
    val list = rememberLazyListState()
    val found = rememberTextFind(find, lines, list)
    val padding = 20.dp
    val paddingPx = with(LocalDensity.current) { padding.toPx() }
    if (monospace) {
        // Lines don't wrap here, so the current match may sit off to the side: scroll it in once its line is laid out.
        LaunchedEffect(found, find.moves) {
            val hit = found.hits.getOrNull(find.current) ?: return@LaunchedEffect
            val layout = snapshotFlow { found.layouts[hit.line] }.filterNotNull().first()
            val left = paddingPx + layout.getHorizontalPosition(hit.start, true)
            val right = paddingPx + layout.getHorizontalPosition(hit.end, true)
            across.scrollTo(revealSpan(left.toDouble(), right.toDouble(), across.value.toDouble(), across.viewportSize.toDouble()).roundToInt())
        }
    }
    SelectionContainer {
        LazyColumn(sideways, state = list, contentPadding = PaddingValues(horizontal = padding, vertical = 16.dp)) {
            itemsIndexed(lines) { i, line -> FoundLine(found, i, line, style, softWrap = !monospace) }
        }
    }
}
