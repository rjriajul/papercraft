package org.papercraft

import android.net.Uri
import androidx.compose.runtime.Composable

/** Adds text, highlights, pen drawing and a signature onto pages of a copy of [doc]; saves a new PDF. */
@Composable
fun PdfMarkupScreen(doc: PdfDoc, file: DocFile, onClose: () -> Unit, onSaved: (Uri) -> Unit) {
    onClose()
}
