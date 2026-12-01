package org.papercraft

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import org.papercraft.core.JpegPage
import org.papercraft.core.PhotoPageSize
import org.papercraft.core.pdfFromJpegs
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import kotlin.math.max
import kotlin.math.roundToInt

/** Makes one new PDF from the photos [uris], one per page in this order; [onDone] gets the saved file, or null. */
@Composable
fun PhotosToPdf(uris: List<Uri>, onDone: (Uri?) -> Unit) {
    val context = LocalContext.current
    var size by remember { mutableStateOf<PhotoPageSize?>(null) }
    var done by remember { mutableIntStateOf(0) }
    var made by remember { mutableStateOf<Result<ByteArray>?>(null) }
    val save = rememberPdfSaver { onDone(it) }
    val count = uris.size
    val photos = if (count == 1) "1 photo" else "$count photos"

    val chosen = size
    val result = made
    when {
        chosen == null -> {
            var pick by remember { mutableStateOf(PhotoPageSize.FIT) }
            AlertDialog(
                onDismissRequest = { onDone(null) },
                title = { Text("Photos to PDF") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("$photos, one per page. Page size:")
                        Segmented(listOf(PhotoPageSize.FIT to "Fit photo", PhotoPageSize.A4 to "A4", PhotoPageSize.LETTER to "Letter"), pick) { pick = it }
                        Text(
                            if (pick == PhotoPageSize.FIT) "Each page takes the shape of its photo." else "Wide photos go on landscape pages, with a white margin.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = { TextButton({ size = pick }) { Text("Make PDF") } },
                dismissButton = { TextButton({ onDone(null) }) { Text("Cancel") } },
            )
        }
        result == null -> {
            LaunchedEffect(chosen) {
                made = try {
                    Result.success(withContext(Dispatchers.IO) {
                        val pages = uris.map { uri ->
                            ensureActive()
                            jpegPage(context, uri).also { withContext(Dispatchers.Main) { done++ } }
                        }
                        pdfFromJpegs(pages, chosen)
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
                        Text(if (done < count) "Adding photo ${done + 1} of $count" else "Putting the pages together")
                        LinearProgressIndicator({ done / count.toFloat() }, Modifier.fillMaxWidth())
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton({ onDone(null) }) { Text("Cancel") } },
            )
        }
        result.isFailure -> AlertDialog(
            onDismissRequest = { onDone(null) },
            title = { Text("Couldn't make the PDF") },
            text = { Text(photoError(result.exceptionOrNull()!!)) },
            confirmButton = { TextButton({ onDone(null) }) { Text("OK") } },
        )
        else -> {
            val bytes = result.getOrThrow()
            val ask = { save("Photos.pdf", null, bytes) }
            LaunchedEffect(bytes) { ask() }
            // Stays up behind the save picker, so backing out of the picker can still save or give up.
            AlertDialog(
                onDismissRequest = {},
                properties = DialogProperties(dismissOnClickOutside = false),
                title = { Text("PDF ready") },
                text = { Text("$photos on ${if (count == 1) "1 page" else "$count pages"}. Choose where to save it.") },
                confirmButton = { TextButton(ask) { Text("Save") } },
                dismissButton = { TextButton({ onDone(null) }) { Text("Discard") } },
            )
        }
    }
}

private fun photoError(t: Throwable): String = when (t) {
    is FileNotFoundException, is SecurityException -> "Papercraft can't reach one of the photos anymore."
    is OutOfMemoryError -> "There are too many photos to put in one PDF. Try fewer at a time."
    else -> t.message ?: "One of the photos couldn't be read."
}

/** Longest side of a photo in the PDF: sharp on a printed page, about 1 MB as a JPEG. */
private const val MAX_SIDE = 2400

/**
 * Photo [uri] as an upright JPEG at most [MAX_SIDE] pixels long, transparency on white. Decodes one photo at a time,
 * shrunk while decoding where it can, so a 50 MP photo never sits in memory at full size.
 */
private fun jpegPage(context: Context, uri: Uri): JpegPage {
    val resolver = context.contentResolver
    fun open() = resolver.openInputStream(uri) ?: throw FileNotFoundException(uri.toString())
    val orientation = runCatching {
        open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, bounds) }
    val long = max(bounds.outWidth, bounds.outHeight)
    if (long <= 0) error("One of the photos couldn't be read.")
    var sample = 1
    while (long / (sample * 2) >= MAX_SIDE) sample *= 2
    val src = open().use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        ?: error("One of the photos couldn't be read.")
    try {
        val scale = minOf(1f, MAX_SIDE.toFloat() / max(src.width, src.height))
        val m = exifMatrix(orientation).apply { preScale(scale, scale) }
        val box = RectF(0f, 0f, src.width.toFloat(), src.height.toFloat()).also(m::mapRect)
        m.postTranslate(-box.left, -box.top)
        val out = Bitmap.createBitmap(box.width().roundToInt().coerceAtLeast(1), box.height().roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            Canvas(out).apply {
                drawColor(Color.WHITE)
                drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
            }
            val jpeg = ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
            return JpegPage(jpeg, out.width.toUInt(), out.height.toUInt())
        } finally {
            out.recycle()
        }
    } finally {
        src.recycle()
    }
}

/** The turn and flip that EXIF [orientation] asks for to show the photo upright. */
private fun exifMatrix(orientation: Int) = Matrix().apply {
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(-90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
    }
}
