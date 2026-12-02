package org.papercraft

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import kotlin.math.roundToInt

/**
 * Pages from 0 named by [text] such as "1-3, 5" in a file of [count] pages, in page order without repeats.
 * Null when it doesn't read as pages or names one past the end.
 */
internal fun pageRange(text: String, count: Int): List<Int>? {
    val pages = sortedSetOf<Int>()
    for (part in text.replace('–', '-').split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
        val ends = part.split('-').map { it.trim().toIntOrNull() ?: return null }
        if (ends.size > 2 || ends.first() < 1 || ends.last() > count || ends.first() > ends.last()) return null
        (ends.first()..ends.last()).forEach { pages += it - 1 }
    }
    return pages.toList().ifEmpty { null }
}

/** [name], or "name (2).ext", "name (3).ext"… when [taken] has it, ignoring case as most phone storage does. */
internal fun freeName(name: String, taken: Set<String>): String {
    val lower = taken.mapTo(HashSet()) { it.lowercase() }
    if (name.lowercase() !in lower) return name
    val (base, ext) = name.substringBeforeLast('.') to name.substringAfterLast('.', "")
    return generateSequence(2) { it + 1 }.map { if (ext.isEmpty()) "$base ($it)" else "$base ($it).$ext" }.first { it.lowercase() !in lower }
}

private enum class Which { All, This, Range }

/** Where the pictures go: one file from the save picker, or a folder that gets one file per page. */
private sealed interface Target {
    class One(val uri: Uri) : Target
    class Folder(val tree: Uri) : Target
}

/** How it ended: [saved] of [total] pictures written to [where]; [error] says why it stopped early. */
private class Outcome(val saved: Int, val total: Int, val where: String, val stopped: Boolean, val error: String?)

private const val JPEG_QUALITY = 90

/**
 * Saves pages of [doc] as JPG pictures on white: one page through the save picker, several into a folder.
 * [page] is the page the viewer is on, from 0.
 */
@Composable
fun PdfJpgDialog(doc: PdfDoc, file: DocFile, page: Int, onClose: () -> Unit) {
    val context = LocalContext.current
    val count = doc.pageCount
    val base = file.name.substringBeforeLast('.').ifBlank { "Document" }
    var which by remember { mutableStateOf(if (count == 1) Which.All else Which.This) }
    var range by remember { mutableStateOf("") }
    var dpi by remember { mutableIntStateOf(150) }
    var pages by remember { mutableStateOf<List<Int>>(emptyList()) }
    var target by remember { mutableStateOf<Target?>(null) }
    var done by remember { mutableIntStateOf(0) }
    var stop by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<Outcome?>(null) }
    val pickFile = rememberLauncherForActivityResult(CreateDocumentAs()) { it?.let { target = Target.One(it) } }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let { target = Target.Folder(it) } }

    val chosen = when (which) {
        Which.All -> (0 until count).toList()
        Which.This -> listOf(page.coerceIn(0, count - 1))
        Which.Range -> pageRange(range, count)
    }
    val result = outcome
    val to = target
    when {
        result != null -> AlertDialog(
            onDismissRequest = onClose,
            title = { Text(if (result.error != null) "Couldn't save the pictures" else if (result.stopped) "Stopped" else "Saved") },
            text = {
                val pictures = if (result.saved == 1) "1 picture" else "${result.saved} pictures"
                val summary = when {
                    result.total == 1 && result.saved == 1 -> "Saved as ${result.where}."
                    result.saved == result.total -> "Saved $pictures in ${result.where}."
                    result.saved > 0 -> "Saved ${result.saved} of ${result.total} pictures in ${result.where}."
                    else -> null
                }
                Text(listOfNotNull(result.error, summary).joinToString("\n\n"))
            },
            confirmButton = { TextButton(onClose) { Text("OK") } },
        )
        to != null -> {
            LaunchedEffect(to) {
                var where = ""
                var error: String? = null
                try {
                    withContext(Dispatchers.IO) {
                        val folder = (to as? Target.Folder)?.tree
                        where = folder?.let { folderName(context, it) } ?: ""
                        val taken = folder?.let { childNames(context, it) } ?: mutableSetOf()
                        val digits = count.toString().length
                        for (p in pages) {
                            if (stop) break
                            val name = freeName("$base-${(p + 1).toString().padStart(digits, '0')}.jpg", taken)
                            val bitmap = renderPage(doc, p, dpi)
                            try {
                                val uri = when (to) {
                                    is Target.One -> to.uri
                                    is Target.Folder -> DocumentsContract.createDocument(
                                        context.contentResolver,
                                        DocumentsContract.buildDocumentUriUsingTree(to.tree, DocumentsContract.getTreeDocumentId(to.tree)),
                                        "image/jpeg", name,
                                    ) ?: throw FileNotFoundException(name)
                                }
                                taken += name
                                context.contentResolver.openOutputStream(uri, "w").use { out ->
                                    if (out == null || !bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) throw FileNotFoundException(name)
                                }
                                if (to is Target.One) where = context.describe(uri).name
                            } finally {
                                bitmap.recycle()
                            }
                            withContext(Dispatchers.Main) { done++ }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    error = jpgError(e)
                }
                outcome = Outcome(done, pages.size, where.ifBlank { "the folder you chose" }, stop, error)
            }
            AlertDialog(
                onDismissRequest = {},
                properties = DialogProperties(dismissOnClickOutside = false),
                title = { Text("Saving as JPG…") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(if (stop) "Stopping after this page…" else "Saving page ${minOf(done + 1, pages.size)} of ${pages.size}")
                        LinearProgressIndicator({ done / pages.size.toFloat() }, Modifier.fillMaxWidth())
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton({ stop = true }, enabled = !stop) { Text("Cancel") } },
            )
        }
        else -> AlertDialog(
            onDismissRequest = onClose,
            title = { Text(PdfTool.Jpg.label) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (count > 1) {
                        Text("Pages", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                        Segmented(listOf(Which.All to "All pages", Which.This to "This page", Which.Range to "Range"), which) { which = it }
                        when (which) {
                            Which.All -> Text("All $count pages, one picture each, into a folder you choose.", style = MaterialTheme.typography.bodySmall)
                            Which.This -> Text("Page ${page + 1}.", style = MaterialTheme.typography.bodySmall)
                            Which.Range -> OutlinedTextField(
                                range, { range = it }, Modifier.fillMaxWidth(),
                                label = { Text("Pages, like 1-3, 5") },
                                singleLine = true,
                                isError = range.isNotBlank() && chosen == null,
                                supportingText = { Text(if (range.isNotBlank() && chosen == null) "Use page numbers from 1 to $count." else "Pages 1 to $count") },
                            )
                        }
                    }
                    Text("Quality", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                    Segmented(listOf(150 to "Normal", 300 to "High"), dpi) { dpi = it }
                    Text(
                        if (dpi == 150) "150 dpi: good on screen, smaller files." else "300 dpi: sharp enough to print, bigger files.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton({
                    val list = chosen ?: return@TextButton
                    pages = list
                    if (list.size == 1) pickFile.launch(SaveAsRequest("$base (page ${list[0] + 1}).jpg", "image/jpeg", file.uri))
                    else pickFolder.launch(null)
                }, enabled = chosen != null) { Text("Save") }
            },
            dismissButton = { TextButton(onClose) { Text("Cancel") } },
        )
    }
}

/** Page [index] drawn at [dpi] on white; the core shrinks pages that would pass 16 megapixels, so huge pages fit in memory. */
private suspend fun renderPage(doc: PdfDoc, index: Int, dpi: Int): Bitmap {
    val size = doc.pageSize(index) ?: throw IllegalStateException("That page isn't in the file any more.")
    val width = (size.width / 72f * dpi).roundToInt().coerceAtLeast(1)
    return doc.render(index, width) ?: throw IllegalStateException("That page isn't in the file any more.")
}

/** The names already in folder [tree], so new pictures never replace one. */
private fun childNames(context: Context, tree: Uri): MutableSet<String> {
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    val names = mutableSetOf<String>()
    context.contentResolver.query(children, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
        while (c.moveToNext()) c.getString(0)?.let(names::add)
    }
    return names
}

private fun folderName(context: Context, tree: Uri): String? = runCatching {
    val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    context.contentResolver.query(folder, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()

private fun jpgError(t: Throwable): String = when (t) {
    is FileNotFoundException, is SecurityException -> "Papercraft can't write there. Try another folder."
    is OutOfMemoryError -> "This page is too big to save as a picture."
    is java.io.IOException -> "The pictures couldn't be written. The storage may be full."
    else -> t.message ?: "The pictures couldn't be saved."
}
