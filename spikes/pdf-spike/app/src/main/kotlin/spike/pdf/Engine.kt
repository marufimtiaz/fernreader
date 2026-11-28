package spike.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File

/** SPIKE: the operations C-118 needs, behind one interface so PDFium and the platform renderer are measured alike. */
interface Engine : Closeable {
    val name: String
    val pageCount: Int
    /** Page size in PDF points. */
    fun pageSize(i: Int): Pair<Int, Int>
    /**
     * Draws page [i] scaled to [drawW] x [drawH] px into [bmp], offset so that page pixel ([left], [top]) lands at the
     * bitmap's (0, 0): a full page when the bitmap is the draw size, a viewport tile when it is smaller.
     */
    fun render(i: Int, bmp: Bitmap, left: Int, top: Int, drawW: Int, drawH: Int)
    /** The page's text (null: not supported here). */
    fun text(i: Int): String?
    /** Number of matches of [q] on page [i] using the engine's own search (-1: not supported). */
    fun search(i: Int, q: String): Int
    /** Rects (page px at [drawW] x [drawH]) covering chars [start, start+count) of page [i] (null: not supported). */
    fun selectionRects(i: Int, start: Int, count: Int, drawW: Int, drawH: Int): List<RectF>?
    /** Char index at page point (x, y) in PDF points (-2: not supported). */
    fun charAt(i: Int, x: Double, y: Double): Int = -2
    /** Char index at a device point of the page drawn at [drawW] x [drawH] (-2: not supported). */
    fun charAtDevice(i: Int, x: Int, y: Int, drawW: Int, drawH: Int): Int = -2
    /** Outline entries (all depths), -1 if not supported. */
    fun outlineCount(): Int
    fun meta(): String
}

object Engines {
    fun open(ctx: Context, name: String, file: File): Engine = when (name) {
        "platform" -> PlatformEngine(file)
        else -> pdfiumEngine(ctx, file) ?: error("pdfium not in this flavour")
    }
}

/** android.graphics.pdf.PdfRenderer: render everywhere (API 21+); text, search, selection only on API 35+. */
class PlatformEngine(file: File) : Engine {
    private val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val r = PdfRenderer(pfd)
    override val name = "platform"
    override val pageCount = r.pageCount
    // PdfRenderer allows one open page at a time per renderer.
    private inline fun <T> page(i: Int, f: (PdfRenderer.Page) -> T): T = r.openPage(i).use(f)
    override fun pageSize(i: Int) = page(i) { it.width to it.height }
    override fun render(i: Int, bmp: Bitmap, left: Int, top: Int, drawW: Int, drawH: Int) = page(i) { p ->
        bmp.eraseColor(Color.WHITE)
        val m = Matrix().apply { setScale(drawW.toFloat() / p.width, drawH.toFloat() / p.height); postTranslate(-left.toFloat(), -top.toFloat()) }
        p.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
    }
    override fun text(i: Int): String? = if (Build.VERSION.SDK_INT < 35) null else page(i) { p -> p.textContents.joinToString("") { it.text } }
    override fun search(i: Int, q: String): Int = if (Build.VERSION.SDK_INT < 35) -1 else page(i) { it.searchText(q).size }
    override fun selectionRects(i: Int, start: Int, count: Int, drawW: Int, drawH: Int): List<RectF>? =
        if (Build.VERSION.SDK_INT < 35) null else page(i) { p ->
            val sel = p.selectContent(SelectionBoundary(start), SelectionBoundary(start + count)) ?: return@page emptyList()
            val sx = drawW.toFloat() / p.width; val sy = drawH.toFloat() / p.height
            sel.selectedTextContents.flatMap { it.bounds }.map { RectF(it.left * sx, it.top * sy, it.right * sx, it.bottom * sy) }
        }
    override fun outlineCount() = -1 // no outline API in the platform renderer
    override fun meta() = "n/a"
    override fun close() { r.close(); pfd.close() }
}
