package org.papercraft

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.papercraft.core.CompressLevel
import org.papercraft.core.CoreException
import org.papercraft.core.pdfCompress
import org.papercraft.core.pdfProtect
import org.papercraft.core.pdfUnlock

/** Whether the ⋮ menu offers [this] for a file opened with a password ([locked]) or without one. */
fun PdfTool.fits(locked: Boolean) = when (this) {
    PdfTool.Protect -> !locked
    PdfTool.Unlock -> locked
    else -> true
}

/** Runs [make] off the main thread. A failure shows why in a toast, as the other tools do, and gives null. */
private suspend fun made(context: Context, make: () -> ByteArray): ByteArray? = try {
    withContext(Dispatchers.IO) { make() }
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Toast.makeText(context, if (e is CoreException) e.message else "The PDF couldn't be made.", Toast.LENGTH_LONG).show()
    null
}

/**
 * Saves a copy of [doc] that needs a password to open. The password is typed twice and lives only in memory
 * (plain `remember`), never in saved state, on disk or in logs.
 */
@Composable
fun PdfProtectDialog(doc: PdfDoc, file: DocFile, onClose: () -> Unit, onSaved: (Uri) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val save = rememberPdfSaver(onSaved)
    var password by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val mismatch = again.isNotEmpty() && again != password
    val ready = password.isNotEmpty() && again == password && !busy
    val protect = {
        if (ready) {
            busy = true
            scope.launch {
                made(context) { pdfProtect(doc.file, password) }?.let { save(pdfCopyName(file.name, "protected"), file.uri, it) }
                busy = false
            }
        }
    }
    val hidden = if (shown) VisualTransformation.None else PasswordVisualTransformation()
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(PdfTool.Protect.label) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Saves a copy that opens only with this password. This file stays as it is.")
                OutlinedTextField(
                    password, { password = it },
                    Modifier.fillMaxWidth(),
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = hidden,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                    trailingIcon = { TextButton({ shown = !shown }) { Text(if (shown) "Hide" else "Show") } },
                )
                OutlinedTextField(
                    again, { again = it },
                    Modifier.fillMaxWidth(),
                    label = { Text("Type it again") },
                    singleLine = true,
                    isError = mismatch,
                    supportingText = if (mismatch) ({ Text("The passwords don't match.") }) else null,
                    visualTransformation = hidden,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { protect() }),
                )
                Text(
                    "Keep the password somewhere safe. Without it, nobody can open the copy, Papercraft included.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(protect, enabled = ready) { Text(if (busy) "Saving…" else "Save copy") } },
        dismissButton = { TextButton(onClose, enabled = !busy) { Text("Cancel") } },
    )
}

/** Saves a copy of [doc], opened with its password ([locked]), that opens without one. */
@Composable
fun PdfUnlockDialog(doc: PdfDoc, file: DocFile, locked: Boolean, onClose: () -> Unit, onSaved: (Uri) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val save = rememberPdfSaver(onSaved)
    var busy by remember { mutableStateOf(false) }
    if (!locked) {
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text(PdfTool.Unlock.label) },
            text = { Text("This PDF doesn't have a password, so there's nothing to remove.") },
            confirmButton = { TextButton(onClose) { Text("OK") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(PdfTool.Unlock.label) },
        text = { Text("Saves a copy that opens without a password. This file keeps its password.") },
        confirmButton = {
            TextButton({
                busy = true
                scope.launch {
                    made(context) { pdfUnlock(doc.file) }?.let { save(pdfCopyName(file.name, "unlocked"), file.uri, it) }
                    busy = false
                }
            }, enabled = !busy) { Text(if (busy) "Saving…" else "Save copy") }
        },
        dismissButton = { TextButton(onClose, enabled = !busy) { Text("Cancel") } },
    )
}

/** What [PdfCompressDialog] has made: the copy, and the file's size before. */
private class Compressed(val bytes: ByteArray, val before: Long)

/** Makes a smaller copy of [doc] at the chosen strength, shows the sizes before and after, and saves it if smaller. */
@Composable
fun PdfCompressDialog(doc: PdfDoc, file: DocFile, onClose: () -> Unit, onSaved: (Uri) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val save = rememberPdfSaver(onSaved)
    var level by remember { mutableStateOf(CompressLevel.RECOMMENDED) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Compressed?>(null) }
    val size = { bytes: Long -> Formatter.formatShortFileSize(context, bytes) }

    val done = result
    when {
        done == null -> AlertDialog(
            onDismissRequest = { if (!busy) onClose() },
            properties = DialogProperties(dismissOnClickOutside = false),
            title = { Text(PdfTool.Compress.label) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (busy) {
                        Text("Making the copy smaller…", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        Text("Saves a smaller copy. Photos are made smaller; text, links and forms stay as they are.")
                        Segmented(listOf(CompressLevel.RECOMMENDED to "Recommended", CompressLevel.STRONG to "Strong"), level) { level = it }
                        Text(
                            if (level == CompressLevel.RECOMMENDED) "Photos stay sharp on screen and on paper."
                            else "The smallest file. Photos look softer when zoomed in.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton({
                    busy = true
                    val chosen = level
                    scope.launch {
                        made(context) { pdfCompress(doc.file, chosen) }?.let { bytes ->
                            val before = withContext(Dispatchers.IO) {
                                file.size.takeIf { it >= 0 } ?: runCatching { context.readBytes(file.uri).size.toLong() }.getOrDefault(-1)
                            }
                            result = Compressed(bytes, before)
                        }
                        busy = false
                    }
                }, enabled = !busy) { Text("Compress") }
            },
            dismissButton = { TextButton(onClose) { Text("Cancel") } },
        )
        // Not smaller than the file (or its size is unknown and can't be compared): nothing worth saving.
        done.before < 0 || done.bytes.size >= done.before -> AlertDialog(
            onDismissRequest = onClose,
            title = { Text(PdfTool.Compress.label) },
            text = { Text("This PDF is already as small as Papercraft can make it.") },
            confirmButton = { TextButton(onClose) { Text("OK") } },
        )
        else -> {
            val after = done.bytes.size.toLong()
            val saved = (100 * (done.before - after) / done.before).toInt().coerceAtLeast(1)
            AlertDialog(
                onDismissRequest = {},
                properties = DialogProperties(dismissOnClickOutside = false),
                title = { Text("$saved% smaller") },
                text = { Text("${size(done.before)} before, ${size(after)} after. Choose where to save the copy.") },
                confirmButton = { TextButton({ save(pdfCopyName(file.name, "compressed"), file.uri, done.bytes) }) { Text("Save copy") } },
                dismissButton = { TextButton(onClose) { Text("Discard") } },
            )
        }
    }
}
