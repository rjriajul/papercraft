package org.papercraft

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.papercraft.core.PdfPageRef
import org.papercraft.core.pdfFromPages
import java.util.Collections

/** One page on the edit screen: page [page] of [doc], turned [turns] quarter turns clockwise. [key] follows it through moves. */
private data class PageItem(val key: Int, val doc: PdfDoc, val page: Int, val turns: Int = 0)

/** A page being dragged: where it sat in the grid when picked up, and where the finger is now (grid pixels). */
private class Drag(val key: Int, val start: IntOffset, val size: IntSize, finger: Offset) {
    var moved by mutableStateOf(Offset.Zero)
    var finger by mutableStateOf(finger)
}

/** A password question on screen until answered; a null answer skips the file. */
private class PasswordAsk(val title: String, val wrong: Boolean) {
    val answer = CompletableDeferred<String?>()
}

/** Moves each run of [selected] items one place earlier, or later; a run already at that end stays put. */
internal fun <T> List<T>.nudged(later: Boolean, selected: (T) -> Boolean): List<T> {
    val out = toMutableList()
    val step = if (later) 1 else -1
    for (i in if (later) size - 2 downTo 0 else 1 until size) {
        if (selected(out[i]) && !selected(out[i + step])) Collections.swap(out, i, i + step)
    }
    return out
}

private fun PageItem.ref() = PdfPageRef(doc.file, page.toUInt(), turns.toUInt())

/** Opens [uri], asking [password] while the file stays locked; null when the user gave up on the password. */
private suspend fun openPdf(context: Context, uri: Uri, password: suspend (wrong: Boolean) -> String?): PdfDoc? {
    var typed: String? = null
    while (true) {
        try {
            return withContext(Dispatchers.IO) { PdfDoc.open(context, uri, typed) }
        } catch (e: PasswordProtectedException) {
            typed = password(e.wrongPassword) ?: return null
        }
    }
}

@Composable
private fun PasswordQuestion(ask: PasswordAsk?) {
    if (ask != null) key(ask) { PasswordDialog(ask.wrong, { ask.answer.complete(it) }, { ask.answer.complete(null) }, ask.title) }
}

/** Rotate, delete, reorder and extract pages of [doc], and add pages from other PDFs; saves a new PDF. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfPagesScreen(doc: PdfDoc, file: DocFile, onClose: () -> Unit, onSaved: (Uri) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val snackbar = remember { SnackbarHostState() }
    val pages = remember { mutableStateListOf<PageItem>().apply { addAll(List(doc.pageCount) { PageItem(it, doc, it) }) } }
    var nextKey by remember { mutableIntStateOf(doc.pageCount) }
    val selected = remember { mutableStateSetOf<Int>() }
    var changed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var askClose by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<PasswordAsk?>(null) }
    // Files added here are this screen's to close; the viewer's own file stays open underneath.
    val added = remember { mutableListOf<PdfDoc>() }
    DisposableEffect(Unit) { onDispose { added.forEach { it.closeLater() } } }

    val saveAll = rememberPdfSaver(onSaved)
    // Saving some pages keeps the screen open, so a file can be split into several in one go.
    val saveSome = rememberPdfSaver { uri ->
        scope.launch {
            val open = snackbar.showSnackbar("Saved the selected pages as a new PDF.", "Open", duration = SnackbarDuration.Long)
            if (open == SnackbarResult.ActionPerformed) onSaved(uri)
        }
    }
    val tell = { message: String -> scope.launch { snackbar.showSnackbar(message) } }
    val makePdf = { items: List<PageItem>, then: (ByteArray) -> Unit ->
        scope.launch {
            busy = true
            val made = withContext(Dispatchers.IO) { runCatching { pdfFromPages(items.map { it.ref() }) } }
            busy = false
            made.onSuccess(then).onFailure { tell(friendlyError(it)) }
        }
    }
    val save: () -> Unit = { makePdf(pages.toList()) { saveAll(pdfCopyName(file.name, "edited"), file.uri, it) } }
    val requestClose: () -> Unit = { if (changed) askClose = true else onClose() }
    BackHandler(onBack = requestClose)

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val opened = runCatching {
                openPdf(context, uri) { wrong -> PasswordAsk("Password needed", wrong).also { asking = it }.answer.await().also { asking = null } }
            }
            busy = false
            opened.onFailure { if (it is CancellationException) throw it; tell(friendlyError(it)) }
            val more = opened.getOrNull() ?: return@launch
            added += more
            pages.addAll(List(more.pageCount) { PageItem(nextKey++, more, it) })
            changed = true
            tell("Added ${more.pageCount} ${if (more.pageCount == 1) "page" else "pages"} at the end.")
        }
    }

    val grid = rememberLazyGridState()
    var drag by remember { mutableStateOf<Drag?>(null) }
    val bounds = remember { HashMap<Int, Rect>() }

    /** Moves the dragged page into the slot under its middle, if that's another page's. */
    fun follow(d: Drag) {
        val seen = grid.layoutInfo.visibleItemsInfo
        val middle = Offset(d.start.x + d.moved.x + d.size.width / 2f, d.start.y + d.moved.y + d.size.height / 2f)
        val target = seen.firstOrNull {
            it.key != d.key && middle.x in it.offset.x.toFloat()..(it.offset.x + it.size.width).toFloat() &&
                middle.y in it.offset.y.toFloat()..(it.offset.y + it.size.height).toFloat()
        } ?: return
        val from = pages.indexOfFirst { it.key == d.key }
        val to = target.index
        if (from < 0 || from == to) return
        // The grid keeps its place by the first visible page's key: moving that page would scroll the grid with it.
        if (from == grid.firstVisibleItemIndex || to == grid.firstVisibleItemIndex) {
            grid.requestScrollToItem(grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)
        }
        pages.add(to, pages.removeAt(from))
        changed = true
    }

    // Holding a page near the top or bottom edge scrolls, faster the closer it gets.
    LaunchedEffect(drag) {
        val d = drag ?: return@LaunchedEffect
        val edge = 72f * context.resources.displayMetrics.density
        while (true) {
            withFrameNanos { }
            val height = grid.layoutInfo.viewportSize.height
            val y = d.finger.y
            val speed = when {
                y < edge -> -(edge - y).coerceAtMost(edge)
                y > height - edge -> (y - (height - edge)).coerceAtMost(edge)
                else -> 0f
            } / 4f
            if (speed != 0f && grid.scrollBy(speed) != 0f) follow(d)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Edit pages", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                        val status = when {
                            busy -> "Working…"
                            selected.isNotEmpty() -> "${selected.size} of ${pages.size} selected"
                            changed -> "${pages.size} pages · not saved yet"
                            else -> "Tap to select · hold and drag to move"
                        }
                        Text(status, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = { IconButton(requestClose) { Icon(painterResource(R.drawable.ic_close), "Close") } },
                actions = {
                    IconButton({ pick.launch(arrayOf("application/pdf")) }, enabled = !busy) {
                        Icon(painterResource(R.drawable.ic_add), "Add pages from another PDF")
                    }
                    val all = selected.size == pages.size
                    IconButton({ if (all) selected.clear() else selected.addAll(pages.map { it.key }) }) {
                        Icon(painterResource(R.drawable.ic_select_all), if (all) "Select none" else "Select all")
                    }
                    TextButton(save, enabled = !busy) { Text("Save") }
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        IconButton({ menu = true }) { Icon(painterResource(R.drawable.ic_more), "More options") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Save selected as new PDF") },
                                enabled = selected.isNotEmpty() && !busy,
                                onClick = {
                                    menu = false
                                    makePdf(pages.filter { it.key in selected }) { saveSome(pdfCopyName(file.name, "selected pages"), file.uri, it) }
                                },
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
        bottomBar = {
            val some = selected.isNotEmpty()
            BottomAppBar(
                actions = {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        val rotate = { by: Int ->
                            for (i in pages.indices) if (pages[i].key in selected) pages[i] = pages[i].copy(turns = (pages[i].turns + by) % 4)
                            changed = true
                        }
                        val move = { later: Boolean ->
                            val moved = pages.nudged(later) { it.key in selected }
                            if (moved != pages.toList()) {
                                pages.clear()
                                pages.addAll(moved)
                                changed = true
                            }
                        }
                        IconButton({ rotate(3) }, enabled = some) { Icon(painterResource(R.drawable.ic_rotate_left), "Rotate left") }
                        IconButton({ rotate(1) }, enabled = some) { Icon(painterResource(R.drawable.ic_rotate_right), "Rotate right") }
                        IconButton({ move(false) }, enabled = some) { Icon(painterResource(R.drawable.ic_move_earlier), "Move earlier") }
                        IconButton({ move(true) }, enabled = some) { Icon(painterResource(R.drawable.ic_move_later), "Move later") }
                        IconButton({
                            if (pages.all { it.key in selected }) {
                                tell("A PDF needs at least one page. Leave one or more pages unselected to delete the rest.")
                            } else {
                                pages.removeAll { it.key in selected }
                                selected.clear()
                                changed = true
                            }
                        }, enabled = some) { Icon(painterResource(R.drawable.ic_delete), "Delete") }
                    }
                },
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyVerticalGrid(
            GridCells.Adaptive(104.dp),
            Modifier.fillMaxSize().padding(padding).pointerInput(Unit) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { at ->
                        val hit = grid.layoutInfo.visibleItemsInfo.firstOrNull { bounds[it.key]?.contains(at) == true }
                        if (hit != null) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            drag = Drag(hit.key as Int, hit.offset, hit.size, at)
                        }
                    },
                    onDrag = { change, by ->
                        drag?.let {
                            change.consume()
                            it.moved += by
                            it.finger = change.position
                            follow(it)
                        }
                    },
                    onDragEnd = { drag = null },
                    onDragCancel = { drag = null },
                )
            },
            grid,
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            userScrollEnabled = drag == null,
        ) {
            itemsIndexed(pages, key = { _, it -> it.key }) { i, item ->
                val d = drag?.takeIf { it.key == item.key }
                val place = if (d == null) Modifier.animateItem() else Modifier.zIndex(1f).graphicsLayer {
                    // Wherever the page sits in the grid now, draw it under the finger.
                    val now = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == d.key }?.offset ?: d.start
                    translationX = d.start.x + d.moved.x - now.x
                    translationY = d.start.y + d.moved.y - now.y
                    scaleX = 1.05f
                    scaleY = 1.05f
                }
                PageCell(item, i + 1, item.key in selected, lifted = d != null, place.onPlaced { bounds[item.key] = it.boundsInParent() }) { on ->
                    if (on) selected += item.key else selected -= item.key
                }
            }
        }
    }

    PasswordQuestion(asking)
    if (askClose) {
        AlertDialog(
            onDismissRequest = { askClose = false },
            title = { Text("Save changes?") },
            text = { Text("Your page changes aren't saved yet. \"${file.name}\" itself stays as it was.") },
            confirmButton = { TextButton({ askClose = false; save() }) { Text("Save") } },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ askClose = false }) { Text("Cancel") }
                    TextButton(onClose) { Text("Discard") }
                }
            },
        )
    }
}

@Composable
private fun PageCell(item: PageItem, number: Int, selected: Boolean, lifted: Boolean, modifier: Modifier, onSelect: (Boolean) -> Unit) {
    var thumb by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(item.doc, item.page) { thumb = runCatching { item.doc.render(item.page, 240) }.getOrNull() }
    val shown: ImageBitmap? = remember(thumb, item.turns) {
        thumb?.let { if (item.turns == 0) it else Bitmap.createBitmap(it, 0, 0, it.width, it.height, Matrix().apply { setRotate(90f * item.turns) }, true) }
            ?.asImageBitmap()
    }
    val aspect = (item.doc.aspect(item.page) ?: (1 / 1.414f)).let { if (item.turns % 2 == 1) 1 / it else it }
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.toggleable(selected, role = Role.Checkbox, onValueChange = onSelect)
            .semantics { contentDescription = "Page $number" + if (item.turns != 0) ", turned ${item.turns * 90} degrees" else "" },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(0.8f), Alignment.Center) {
            Box(
                Modifier.aspectRatio(aspect).shadow(if (lifted) 8.dp else 1.dp, MaterialTheme.shapes.extraSmall).background(Color.White)
                    .then(if (selected) Modifier.border(3.dp, colors.primary, MaterialTheme.shapes.extraSmall) else Modifier),
            ) {
                shown?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
            }
            if (selected) {
                Surface(Modifier.align(Alignment.TopEnd).padding(4.dp).size(24.dp), shape = CircleShape, color = colors.primary) {
                    Icon(painterResource(R.drawable.ic_check), null, Modifier.padding(3.dp), tint = colors.onPrimary)
                }
            }
        }
        Text("$number", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium, color = if (selected) colors.primary else colors.onSurfaceVariant)
    }
}

/** Where a merge has got to. */
private class Merged(val bytes: ByteArray?, val names: List<String>, val pages: Int, val notes: List<String>)

/** Joins [uris] (PDFs, in this order) into one new PDF; [onDone] gets the saved file, or null when cancelled or failed. */
@Composable
fun MergePdfs(uris: List<Uri>, onDone: (Uri?) -> Unit) {
    val context = LocalContext.current
    var progress by remember { mutableStateOf("Opening…") }
    var asking by remember { mutableStateOf<PasswordAsk?>(null) }
    var merged by remember { mutableStateOf<Merged?>(null) }
    val save = rememberPdfSaver(onDone)

    LaunchedEffect(uris) {
        if (uris.size < 2) {
            merged = Merged(null, emptyList(), 0, listOf("Pick two or more PDFs to merge."))
            return@LaunchedEffect
        }
        val docs = ArrayList<Pair<String, PdfDoc>>()
        val notes = ArrayList<String>()
        try {
            for ((i, uri) in uris.withIndex()) {
                val name = withContext(Dispatchers.IO) { runCatching { context.describe(uri).name }.getOrDefault("PDF ${i + 1}") }
                progress = "Opening ${i + 1} of ${uris.size}: $name"
                val opened = runCatching {
                    openPdf(context, uri) { wrong -> PasswordAsk("Password for \"$name\"", wrong).also { asking = it }.answer.await().also { asking = null } }
                }
                opened.onFailure { if (it is CancellationException) throw it; notes += "Left out \"$name\": ${friendlyError(it)}" }
                opened.onSuccess { if (it == null) notes += "Left out \"$name\": it's password-protected." else docs += name to it }
            }
            progress = "Joining…"
            val bytes = if (docs.isEmpty()) null else withContext(Dispatchers.IO) {
                runCatching { pdfFromPages(docs.flatMap { (_, d) -> List(d.pageCount) { PdfPageRef(d.file, it.toUInt(), 0u) } }) }
            }?.onFailure { notes += friendlyError(it) }?.getOrNull()
            merged = Merged(bytes, docs.map { it.first }, docs.sumOf { it.second.pageCount }, notes)
        } finally {
            docs.forEach { it.second.closeLater() }
        }
    }

    val done = merged
    when {
        asking != null -> PasswordQuestion(asking)
        done == null -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Merge PDFs") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                    Text(progress, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            },
            confirmButton = { TextButton({ onDone(null) }) { Text("Cancel") } },
        )
        else -> AlertDialog(
            onDismissRequest = { onDone(null) },
            title = { Text("Merge PDFs") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (done.bytes != null) {
                        Text("${done.pages} pages from ${done.names.size} ${if (done.names.size == 1) "PDF" else "PDFs"}, in this order:")
                        done.names.forEachIndexed { i, name -> Text("${i + 1}. $name", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    } else if (uris.size > 1) {
                        Text("Nothing could be merged.")
                    }
                    done.notes.forEach { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                if (done.bytes != null) {
                    TextButton({ save(pdfCopyName(done.names.first(), "merged"), null, done.bytes) }) { Text("Save") }
                } else {
                    TextButton({ onDone(null) }) { Text("Close") }
                }
            },
            dismissButton = if (done.bytes != null) ({ TextButton({ onDone(null) }) { Text("Cancel") } }) else null,
        )
    }
}
