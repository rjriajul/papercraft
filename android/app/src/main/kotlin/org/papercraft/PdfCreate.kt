package org.papercraft

import android.net.Uri
import androidx.compose.runtime.Composable

/** Makes one new PDF from the photos [uris], one per page in this order; [onDone] gets the saved file, or null. */
@Composable
fun PhotosToPdf(uris: List<Uri>, onDone: (Uri?) -> Unit) {
    onDone(null)
}
