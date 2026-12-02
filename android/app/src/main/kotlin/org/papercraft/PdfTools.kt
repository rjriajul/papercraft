package org.papercraft

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The PDF tools that open over the viewer, from its menu. */
enum class PdfTool(val label: String) {
    Pages("Edit pages"),
    Markup("Mark up"),
    Stamp("Page numbers & watermark"),
    Jpg("Save as JPG"),
    Crop("Crop"),
    Protect("Protect with password"),
    Unlock("Remove password"),
    Compress("Compress"),
}

/** The name to suggest for a new PDF made from [name]: "Report.pdf" and "signed" give "Report (signed).pdf". */
fun pdfCopyName(name: String, what: String): String = "${name.substringBeforeLast('.').ifBlank { "Document" }} ($what).pdf"

/**
 * Asks where to save a new PDF, writes it there and calls [onSaved] with its Uri. Every tool saves a new file;
 * the original is never overwritten. The returned function takes the suggested name, a file to open the picker
 * next to (or null) and the PDF's bytes. A failed write shows why in a toast.
 */
@Composable
fun rememberPdfSaver(onSaved: (Uri) -> Unit): (name: String, near: Uri?, bytes: ByteArray) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<ByteArray?>(null) }
    val picker = rememberLauncherForActivityResult(CreateDocumentAs()) { uri ->
        val bytes = pending
        pending = null
        if (uri == null || bytes == null) return@rememberLauncherForActivityResult
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { SaveService(context).saveAs(null, uri, bytes) } }
                .onSuccess { onSaved(uri) }
                .onFailure { Toast.makeText(context, it.message ?: "The PDF couldn't be saved.", Toast.LENGTH_LONG).show() }
        }
    }
    return { name, near, bytes ->
        pending = bytes
        picker.launch(SaveAsRequest(name, "application/pdf", near))
    }
}
