package org.papercraft

import android.net.Uri
import androidx.compose.runtime.Composable

/** Rotate, delete, reorder and extract pages of [doc], and add pages from other PDFs; saves a new PDF. */
@Composable
fun PdfPagesScreen(doc: PdfDoc, file: DocFile, onClose: () -> Unit, onSaved: (Uri) -> Unit) {
    onClose()
}

/** Joins [uris] (PDFs, in this order) into one new PDF; [onDone] gets the saved file, or null when cancelled or failed. */
@Composable
fun MergePdfs(uris: List<Uri>, onDone: (Uri?) -> Unit) {
    onDone(null)
}
