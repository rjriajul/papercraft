package org.papercraft

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.papercraft.core.CoreException
import org.papercraft.core.PdfFile
import org.papercraft.core.PdfPageSize
import java.nio.ByteBuffer

/** The PDF is locked: ask for its password and call [PdfDoc.open] again. [wrongPassword] is true when the one given didn't fit. */
class PasswordProtectedException(val wrongPassword: Boolean) :
    Exception(if (wrongPassword) "That password doesn't open this PDF." else "This PDF is password-protected.")

/** A PDF drawn by PDFium in the Rust core, the same on every Android version. The core runs one PDFium call at a time. */
class PdfDoc private constructor(internal val file: PdfFile) : Pages {
    override val pageCount = file.pageCount().toInt()

    // Every page's shape is known from opening, so pages not drawn yet already take their real height.
    private val aspects = FloatArray(pageCount) { i -> file.pageSize(i.toUInt())?.let { it.width / it.height } ?: 0f }

    override fun aspect(index: Int): Float? = aspects.getOrNull(index)?.takeIf { it.isFinite() && it > 0f }

    // One call at a time, like the engine: a page that scrolls away before its turn is never drawn, so a fling
    // doesn't queue every page it passed ahead of the one it stops on.
    private val engine = Dispatchers.IO.limitedParallelism(1)

    override suspend fun render(index: Int, width: Int): Bitmap? = withContext(engine) {
        val img = file.render(index.toUInt(), width.toUInt()) ?: return@withContext null
        Bitmap.createBitmap(img.width.toInt(), img.height.toInt(), Bitmap.Config.ARGB_8888)
            .apply { copyPixelsFromBuffer(ByteBuffer.wrap(img.pixels)) }
    }

    /** Page [index]'s size in points as drawn, or null past the last page. */
    fun pageSize(index: Int): PdfPageSize? = file.pageSize(index.toUInt())

    override suspend fun text(index: Int): String? = withContext(engine) { file.pageText(index.toUInt()) }

    override suspend fun links(index: Int): List<PageLink> = withContext(engine) {
        val size = file.pageSize(index.toUInt()) ?: return@withContext emptyList()
        file.pageLinks(index.toUInt()).map {
            val a = it.area
            PageLink(PageBox.fromPoints(a.left, a.top, a.right, a.bottom, size.width, size.height), it.uri, it.page?.toInt())
        }
    }

    /** Boxes over each case-insensitive match of [query], page by page; stops between pages once cancelled. */
    override suspend fun find(query: String, limit: Int): List<PageHit> = withContext(Dispatchers.IO) {
        val hits = ArrayList<PageHit>()
        for (index in 0 until pageCount) {
            ensureActive()
            val size = file.pageSize(index.toUInt()) ?: break
            for (hit in file.searchPage(index.toUInt(), query)) {
                hits += PageHit(index, hit.boxes.map { PageBox.fromPoints(it.left, it.top, it.right, it.bottom, size.width, size.height) })
                if (hits.size >= limit) return@withContext hits
            }
        }
        hits
    }

    override fun closeLater() = file.close()

    companion object {
        /** Blocking: reads the whole file, up to [readBytes]'s cap. Throws [PasswordProtectedException] when [password] is missing or wrong. */
        fun open(context: Context, uri: Uri, password: String? = null): PdfDoc {
            val bytes = context.readBytes(uri)
            return try {
                PdfDoc(PdfFile.open(bytes, password))
            } catch (e: CoreException.PasswordRequired) {
                throw PasswordProtectedException(wrongPassword = false)
            } catch (e: CoreException.WrongPassword) {
                throw PasswordProtectedException(wrongPassword = true)
            }
        }
    }
}
