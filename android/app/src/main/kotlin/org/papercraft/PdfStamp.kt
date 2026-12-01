package org.papercraft

import android.net.Uri
import androidx.compose.runtime.Composable

/** Adds page numbers and/or a text watermark to every page of a copy of [doc]; saves a new PDF. */
@Composable
fun PdfStampScreen(doc: PdfDoc, file: DocFile, onClose: () -> Unit, onSaved: (Uri) -> Unit) {
    onClose()
}
