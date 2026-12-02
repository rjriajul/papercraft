package org.papercraft

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.papercraft.core.OfficeDoc
import org.papercraft.core.OfficePdf

/** The types the Office to PDF picker offers: Word, Excel and PowerPoint, new and old. */
val officeMimeTypes = arrayOf(
    "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.template",
    "application/vnd.ms-word.document.macroEnabled.12",
    "application/vnd.ms-word.template.macroEnabled.12",
    "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.template",
    "application/vnd.ms-excel.sheet.macroEnabled.12",
    "application/vnd.ms-excel.template.macroEnabled.12",
    "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/vnd.openxmlformats-officedocument.presentationml.template",
    "application/vnd.openxmlformats-officedocument.presentationml.slideshow",
    "application/vnd.ms-powerpoint.presentation.macroEnabled.12",
    "application/vnd.ms-powerpoint.template.macroEnabled.12",
    "application/vnd.ms-powerpoint.slideshow.macroEnabled.12",
    "application/kswps",
    "application/kset",
    "application/ksdps",
)

/**
 * Makes a PDF of the Word, Excel or PowerPoint file at [uri]: each page as a picture, its words searchable. Shows the
 * progress page by page, then asks where to save "Name.pdf"; [onDone] gets the saved file, or null.
 */
@Composable
fun OfficeToPdf(uri: Uri, onDone: (Uri?) -> Unit) {
    val context = LocalContext.current
    var name by remember { mutableStateOf("Document") }
    var total by remember { mutableIntStateOf(0) }
    var done by remember { mutableIntStateOf(0) }
    var made by remember { mutableStateOf<Result<ByteArray>?>(null) }
    val save = rememberPdfSaver { onDone(it) }

    val result = made
    when {
        result == null -> {
            LaunchedEffect(uri) {
                made = try {
                    Result.success(withContext(Dispatchers.IO) {
                        val file = context.describe(uri)
                        withContext(Dispatchers.Main) { name = file.name.substringBeforeLast('.').ifBlank { "Document" } }
                        val family = officeFamilyOf(file.ext) ?: error("Pick a Word, Excel or PowerPoint file.")
                        OfficeDoc.open(context.readBytes(file), family).use { doc ->
                            OfficePdf(doc).use { pdf ->
                                val count = pdf.pageCount().toInt()
                                withContext(Dispatchers.Main) { total = count }
                                for (page in 0 until count) {
                                    ensureActive()
                                    pdf.addPage(page.toUInt())
                                    withContext(Dispatchers.Main) { done = page + 1 }
                                }
                                pdf.finish()
                            }
                        }
                    })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }
            AlertDialog(
                onDismissRequest = {},
                properties = DialogProperties(dismissOnClickOutside = false),
                title = { Text("Making PDF…") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            when {
                                total == 0 -> "Reading the file"
                                done < total -> "Page ${done + 1} of $total"
                                else -> "Putting the pages together"
                            },
                        )
                        if (total == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else LinearProgressIndicator({ done / total.toFloat() }, Modifier.fillMaxWidth())
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton({ onDone(null) }) { Text("Cancel") } },
            )
        }
        result.isFailure -> AlertDialog(
            onDismissRequest = { onDone(null) },
            title = { Text("Couldn't make the PDF") },
            text = { Text(friendlyError(result.exceptionOrNull()!!)) },
            confirmButton = { TextButton({ onDone(null) }) { Text("OK") } },
        )
        else -> {
            val bytes = result.getOrThrow()
            val ask = { save("$name.pdf", uri, bytes) }
            LaunchedEffect(bytes) { ask() }
            // Stays up behind the save picker, so backing out of the picker can still save or give up.
            AlertDialog(
                onDismissRequest = {},
                properties = DialogProperties(dismissOnClickOutside = false),
                title = { Text("PDF ready") },
                text = { Text("${if (total == 1) "1 page" else "$total pages"}. Choose where to save it.") },
                confirmButton = { TextButton(ask) { Text("Save") } },
                dismissButton = { TextButton({ onDone(null) }) { Text("Discard") } },
            )
        }
    }
}
