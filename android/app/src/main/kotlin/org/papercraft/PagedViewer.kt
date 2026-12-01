package org.papercraft

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.ceil
import kotlinx.coroutines.launch

/** Where a zoom step wants the view: scroll [x], scroll the list by [dy], once the content is [width] px wide. */
private class ZoomAnchor(val x: Float, val dy: Float, val width: Int)

/** A file shown as a column of drawn pages: PDF pages, document pages, slides or sheets. */
interface Pages {
    /** Null when only drawing reveals it (Word documents): pages then appear until [render] returns null. */
    val pageCount: Int?

    /** A caption shown above each page (sheet names), or null for none. */
    fun title(index: Int): String? = null

    /** Page [index] about [width] pixels wide, or null past the last page. */
    suspend fun render(index: Int, width: Int): Bitmap?

    /** Matches of [query] in page order, at most [limit]; stops between pages once its coroutine is cancelled. */
    suspend fun find(query: String, limit: Int): List<PageHit>

    /** Page [index]'s text for copying, or null when the file has none to give. */
    suspend fun text(index: Int): String? = null

    /** Page [index]'s links. */
    suspend fun links(index: Int): List<PageLink> = emptyList()

    /** Page [index]'s width over height when known before drawing it. */
    fun aspect(index: Int): Float? = null

    /** Frees the file once any render in flight has finished. */
    fun closeLater()
}

private const val MAX_ZOOM = 4f

/**
 * The page column. It fills the screen under the bars ([padding] keeps the first page clear of them),
 * so showing or hiding the bars never moves a page.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PagedViewer(
    doc: Pages,
    padding: PaddingValues,
    chrome: Boolean,
    onTap: () -> Unit,
    onStatus: (String) -> Unit,
    onFirstPage: (Bitmap) -> Unit,
    find: FindState,
    goTo: Boolean = false,
    onGoToClose: () -> Unit = {},
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val screenWidth = maxWidth
        val scope = rememberCoroutineScope()
        var zoom by remember { mutableFloatStateOf(1f) }
        val hScroll = rememberScrollState()
        val list = rememberLazyListState()
        // Re-render only at 1x/2x/3x steps, not on every pinch frame; the last render stays on screen meanwhile.
        val renderWidth = with(LocalDensity.current) { (screenWidth * ceil(zoom).coerceAtMost(3f)).roundToPx() }.coerceAtMost(2048)
        // Page shapes we've seen, so pages don't jump size as they scroll back in.
        val aspects = remember(doc) { mutableStateMapOf<Int, Float>() }
        var lastPage by remember(doc) { mutableStateOf(doc.pageCount) }
        var shown by remember(doc) { mutableIntStateOf(doc.pageCount ?: 1) }
        var thumbSaved by remember(doc) { mutableStateOf(false) }
        var pagesSheet by remember { mutableStateOf(false) }
        var textSheet by remember { mutableStateOf<Int?>(null) }
        val context = LocalContext.current
        val density = LocalDensity.current
        val hits = rememberHits<PageHit>(
            find, doc,
            startAt = { found -> found.firstAtOrAfter(list.firstVisibleItemIndex) { it.page } },
            pagesOnly = { found -> found.all { it.boxes.isEmpty() } },
        ) { query -> doc.find(query, MAX_FIND_HITS) }
        val hitsOnPage = remember(hits) { hits.indices.groupBy { hits[it].page } }
        LaunchedEffect(hits, find.moves) {
            val hit = hits.getOrNull(find.current) ?: return@LaunchedEffect
            if (lastPage == null) shown = maxOf(shown, hit.page + 1)
            val box = hit.boxes.firstOrNull() ?: return@LaunchedEffect list.animateScrollToItem(hit.page)
            // The match lands a third of the way down the screen and, when zoomed in, across into view.
            val pageWidth = with(density) { (screenWidth * zoom - 24.dp).toPx() }
            val px = box.scaled(pageWidth, pageWidth / (aspects[hit.page] ?: doc.aspect(hit.page) ?: aspects[0] ?: (1 / 1.414f)))
            list.animateScrollToItem(hit.page, (px.top - list.layoutInfo.viewportSize.height / 3).toInt().coerceAtLeast(0))
            val left = px.left + with(density) { 12.dp.toPx() } - hScroll.viewportSize / 3
            hScroll.animateScrollTo(left.toInt().coerceIn(0, hScroll.maxValue))
        }

        val screenPx = with(density) { screenWidth.roundToPx() }
        val listTop = with(density) { (padding.calculateTopPadding() + 12.dp).toPx() }
        // Pending scroll of the zoom steps since the last layout. Scrolling before the wider content is laid out
        // clamps to the old width, which pinned the left edge instead of the point under the fingers.
        var anchor by remember { mutableStateOf<ZoomAnchor?>(null) }
        LaunchedEffect(screenPx) {
            snapshotFlow { anchor to hScroll.maxValue }.collect { (a, max) ->
                if (a == null || abs(max + screenPx - a.width) > 2) return@collect
                hScroll.dispatchRawDelta(a.x - hScroll.value)
                list.dispatchRawDelta(a.dy)
                anchor = null
            }
        }

        // Scales around [centroid], so the point under the fingers stays put.
        fun zoomBy(factor: Float, centroid: Offset) {
            val old = zoom
            val new = (old * factor).coerceIn(1f, MAX_ZOOM)
            if (new == old) return
            zoom = new
            val f = new / old
            // Steps that arrive before the next layout build on the pending anchor, not the stale scroll.
            val pending = anchor
            val x = pending?.x ?: hScroll.value.toFloat()
            val dy = pending?.dy ?: 0f
            anchor = ZoomAnchor(
                x = ((x + centroid.x) * f - centroid.x).coerceAtLeast(0f),
                // The first visible page's top sits at listTop - offset on screen, so the finger is this far into it.
                dy = dy + (list.firstVisibleItemScrollOffset + dy + centroid.y - listTop) * (f - 1),
                width = with(density) { (screenWidth * new).roundToPx() },
            )
        }

        fun animateZoomTo(target: Float, centroid: Offset) = scope.launch {
            animate(zoom, target, animationSpec = tween(240, easing = FastOutSlowInEasing)) { value, _ -> zoomBy(value / zoom, centroid) }
        }
        val center = with(LocalDensity.current) { Offset(screenWidth.toPx() / 2, maxHeight.toPx() / 2) }

        Box(
            Modifier.fillMaxSize()
                // Two fingers zoom; the Initial pass takes them before the page list can scroll with them.
                // Keyed on what zoomBy reads: a running gesture loop keeps its first lambda, so after a rotation it
                // would zoom with the old screen width and never settle its anchor.
                .pointerInput(screenPx, listTop) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.changes.count { it.pressed } >= 2) {
                                val z = event.calculateZoom()
                                if (z != 1f) zoomBy(z, event.calculateCentroid())
                                event.changes.forEach { it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                }
                .pointerInput(screenPx, listTop) {
                    detectTapGestures(
                        onTap = { onTap() },
                        onDoubleTap = { p -> animateZoomTo(if (zoom > 1f) 1f else 2f, p) },
                        // Long-press a page to read and copy its text.
                        onLongPress = { p ->
                            val info = list.layoutInfo
                            textSheet = info.visibleItemsInfo.firstOrNull {
                                val top = it.offset - info.viewportStartOffset
                                p.y >= top && p.y < top + it.size
                            }?.index
                        },
                    )
                }
                .horizontalScroll(hScroll),
        ) {
            LazyColumn(
                Modifier.width(screenWidth * zoom).fillMaxHeight(),
                state = list,
                contentPadding = PaddingValues(
                    start = 12.dp, end = 12.dp,
                    top = padding.calculateTopPadding() + 12.dp,
                    bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 96.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(shown) { i ->
                    var page by remember { mutableStateOf<ImageBitmap?>(null) }
                    var links by remember { mutableStateOf(emptyList<PageLink>()) }
                    LaunchedEffect(i) { links = runCatching { doc.links(i) }.getOrDefault(emptyList()) }
                    LaunchedEffect(renderWidth) {
                        // A broken page shows blank instead of crashing the app.
                        val bitmap = runCatching { doc.render(i, renderWidth) }
                        bitmap.getOrNull()?.let {
                            page = it.asImageBitmap()
                            aspects[i] = it.width.toFloat() / it.height
                            if (lastPage == null) shown = maxOf(shown, i + 2)
                            if (i == 0 && !thumbSaved) { thumbSaved = true; onFirstPage(it) }
                        }
                        if (bitmap.isSuccess && bitmap.getOrNull() == null && lastPage == null) {
                            lastPage = i
                            shown = i
                        }
                    }
                    val alpha by animateFloatAsState(if (page != null) 1f else 0f, tween(220), label = "page")
                    val aspect = aspects[i] ?: doc.aspect(i) ?: aspects[0] ?: (1 / 1.414f) // A4 until we know better
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        doc.title(i)?.let {
                            Text(
                                it, Modifier.semantics { heading() },
                                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box(
                            Modifier.fillMaxWidth().aspectRatio(aspect).shadow(1.dp, MaterialTheme.shapes.extraSmall)
                                .background(Color.White)
                                .semantics { contentDescription = "Page ${i + 1}" + (lastPage?.let { " of $it" } ?: "") },
                        ) {
                            page?.let { Image(it, null, Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha }, contentScale = ContentScale.FillBounds) }
                            hitsOnPage[i]?.let { PageHighlights(hits, it, find.current) }
                            if (links.isNotEmpty()) PageLinks(links, onLongPress = { textSheet = i }) { link ->
                                val target = link.page
                                if (target != null) scope.launch { list.animateScrollToItem(target.coerceAtMost(shown - 1)) }
                                else link.uri?.let { openLink(context, it) }
                            }
                        }
                    }
                }
            }
        }

        // Once scrolled to the end, the last page counts as current even if a taller one sits mid-screen.
        val current by remember {
            derivedStateOf {
                val info = list.layoutInfo
                val middle = (info.viewportStartOffset + info.viewportEndOffset) / 2
                if (!list.canScrollForward && list.canScrollBackward) shown
                else (info.visibleItemsInfo.lastOrNull { it.offset <= middle }?.index ?: 0) + 1
            }
        }
        LaunchedEffect(current, lastPage) { onStatus("Page $current of ${lastPage ?: "…"}") }

        AnimatedVisibility(
            chrome,
            Modifier.align(Alignment.BottomCenter).padding(WindowInsets.navigationBars.asPaddingValues()).padding(16.dp),
            enter = slideInVertically(tween(220)) { it } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(200)) { it } + fadeOut(tween(150)),
        ) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 6.dp) {
                Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ pagesSheet = true }) { Icon(painterResource(R.drawable.ic_pages), "All pages") }
                    IconButton({ animateZoomTo((zoom / 1.5f).coerceAtLeast(1f), center) }, enabled = zoom > 1f) {
                        Icon(painterResource(R.drawable.ic_zoom_out), "Zoom out")
                    }
                    Text(
                        "$current / ${lastPage ?: "…"}",
                        Modifier.padding(horizontal = 4.dp).clearAndSetSemantics {
                            contentDescription = "Page $current" + (lastPage?.let { " of $it" } ?: "")
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                    IconButton({ animateZoomTo((zoom * 1.5f).coerceAtMost(MAX_ZOOM), center) }, enabled = zoom < MAX_ZOOM) {
                        Icon(painterResource(R.drawable.ic_zoom_in), "Zoom in")
                    }
                    IconButton({ animateZoomTo(1f, center) }, enabled = zoom > 1f) { Icon(painterResource(R.drawable.ic_fit), "Fit to width") }
                    IconButton({ textSheet = current - 1 }) { Icon(painterResource(R.drawable.ic_copy), "Show page text") }
                }
            }
        }

        textSheet?.let { index -> PageTextSheet(doc, index) { textSheet = null } }

        // Word pages appear as they're drawn, so until the end is known only the pages found so far can be picked.
        if (goTo) GoToPageDialog(lastPage ?: shown, onGoToClose) { n -> scope.launch { list.animateScrollToItem(n - 1) } }

        if (pagesSheet) {
            ModalBottomSheet({ pagesSheet = false }) {
                LazyVerticalGrid(
                    GridCells.Adaptive(96.dp),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(shown) { i ->
                        var thumb by remember { mutableStateOf<ImageBitmap?>(null) }
                        LaunchedEffect(Unit) { thumb = runCatching { doc.render(i, 240) }.getOrNull()?.asImageBitmap() }
                        val alpha by animateFloatAsState(if (thumb != null) 1f else 0f, tween(180), label = "thumb")
                        Column(
                            Modifier.clip(MaterialTheme.shapes.small).clickable(onClickLabel = "Go to page ${i + 1}") {
                                pagesSheet = false
                                scope.launch { list.animateScrollToItem(i) }
                            },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                Modifier.fillMaxWidth().aspectRatio(aspects[i] ?: doc.aspect(i) ?: aspects[0] ?: (1 / 1.414f))
                                    .shadow(1.dp, MaterialTheme.shapes.extraSmall).background(Color.White),
                            ) {
                                thumb?.let { Image(it, null, Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha }, contentScale = ContentScale.FillBounds) }
                            }
                            Text(
                                "${i + 1}", style = MaterialTheme.typography.labelMedium,
                                color = if (i + 1 == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * An invisible button over each link, so a tap (or TalkBack) follows it instead of toggling the bars.
 * A long press still opens the page's text, as it does anywhere else on the page.
 */
@Composable
private fun PageLinks(links: List<PageLink>, onLongPress: () -> Unit, onOpen: (PageLink) -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    for (link in links) {
        val a = link.area
        Box(
            Modifier.offset(maxWidth * a.left, maxHeight * a.top)
                .size(maxWidth * (a.right - a.left), maxHeight * (a.bottom - a.top))
                .combinedClickable(
                    onClickLabel = if (link.page != null) "go to page" else "open link",
                    onLongClickLabel = "show page text",
                    onLongClick = onLongPress,
                ) { onOpen(link) }
                // A long address is cut so TalkBack doesn't read all of it.
                .semantics { contentDescription = link.page?.let { "Link to page ${it + 1}" } ?: "Link: ${link.uri.orEmpty().take(80)}" },
        )
    }
}

/** The page number typed in [text] when it's a page from 1 to [max], else null. */
internal fun pageNumber(text: String, max: Int): Int? = text.trim().toIntOrNull()?.takeIf { it in 1..max }

/** Asks for a page number from 1 to [max] and hands it to [onGo]. */
@Composable
private fun GoToPageDialog(max: Int, onClose: () -> Unit, onGo: (Int) -> Unit) {
    var text by remember { mutableStateOf("") }
    val page = pageNumber(text, max)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val go = { page?.let { onClose(); onGo(it) }; Unit }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Go to page") },
        text = {
            OutlinedTextField(
                text, { text = it.filter(Char::isDigit).take(6) },
                Modifier.focusRequester(focus),
                label = { Text("Page (1–$max)") },
                singleLine = true,
                isError = text.isNotEmpty() && page == null,
                // Says why Go is off, in words TalkBack reads too, not only in red.
                supportingText = if (text.isNotEmpty() && page == null) { { Text("Pick a page from 1 to $max") } } else null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { go() }),
            )
        },
        confirmButton = { TextButton(go, enabled = page != null) { Text("Go") } },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}

/** Page [index]'s text, ready to select or copy whole. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageTextSheet(doc: Pages, index: Int, onClose: () -> Unit) {
    val context = LocalContext.current
    // Limit: a page's first 100,000 characters; more makes the sheet slow and the copy too big for the clipboard.
    val text by produceState<String?>(null, doc, index) { value = runCatching { doc.text(index) }.getOrNull().orEmpty().take(100_000) }
    // A link's address is often not on the page ("watch this"), so the sheet lists them too.
    val addresses by produceState(emptyList<String>(), doc, index) {
        value = runCatching { doc.links(index) }.getOrDefault(emptyList()).mapNotNull { it.uri }.distinct()
    }
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Text on page ${index + 1}", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                val t = text
                if (!t.isNullOrBlank()) TextButton({ copyText(context, t) }) { Text("Copy all") }
            }
            when {
                text == null -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                text.isNullOrBlank() -> Text(
                    "This page has no text to copy. It may be a scanned picture.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Press and hold to pick part of it.
                else -> SelectionContainer(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(text.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                        if (addresses.isNotEmpty()) {
                            Text("Links on this page", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                            Text(addresses.joinToString("\n"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
    }
}

private fun copyText(context: Context, text: String) {
    val copied = runCatching { context.getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(ClipData.newPlainText("Page text", text)) }
    // Android 13 and later confirm a copy themselves.
    if (copied.isFailure) Toast.makeText(context, "Papercraft couldn't copy this text.", Toast.LENGTH_SHORT).show()
    else if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
}

/** Opens a web or mail link from a file. Other schemes (intent:, file:, content:, javascript:) stay closed: the file isn't trusted. */
private fun openLink(context: Context, link: String) {
    if (!isWebOrMailLink(link)) {
        Toast.makeText(context, "Papercraft doesn't open this kind of link.", Toast.LENGTH_SHORT).show()
        return
    }
    val view = Intent(Intent.ACTION_VIEW, Uri.parse(link.trim()).normalizeScheme()).addCategory(Intent.CATEGORY_BROWSABLE)
    if (runCatching { context.startActivity(view) }.isFailure) {
        Toast.makeText(context, "No app here can open this link.", Toast.LENGTH_SHORT).show()
    }
}

/** True for http, https and mailto links: the only kinds a file may open. */
internal fun isWebOrMailLink(link: String): Boolean {
    val t = link.trim()
    return ':' in t && t.substringBefore(':').lowercase() in setOf("http", "https", "mailto")
}
