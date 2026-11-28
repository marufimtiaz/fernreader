package spike.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import io.legere.pdfiumandroid.PdfDocument
import io.legere.pdfiumandroid.PdfPage
import io.legere.pdfiumandroid.PdfiumCore
import io.legere.pdfiumandroid.api.Bookmark
import java.io.File

fun pdfiumEngine(ctx: Context, file: File): Engine? = PdfiumEngine(file)
fun loadEngineLib() { PdfiumEngine.core }

/** PDFium through io.legere:pdfiumandroid. One thread uses it at a time (the spike's single worker thread). */
class PdfiumEngine(file: File) : Engine {
    companion object {
        /** Loading the two .so files happens here, once per process. */
        val core: PdfiumCore by lazy { PdfiumCore() }
    }
    private val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val doc: PdfDocument = core.newDocument(pfd)
    override val name = "pdfium"
    override val pageCount = doc.getPageCount()
    // Keep a few pages open: PDFium page objects are cheap to keep and parsing a page is the main cost of a first render.
    private val open = object : LinkedHashMap<Int, PdfPage>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, PdfPage>?): Boolean =
            (size > 5).also { if (it) e!!.value.close() }
    }
    private fun page(i: Int) = open.getOrPut(i) { doc.openPage(i)!! }
    override fun pageSize(i: Int) = page(i).let { it.getPageWidthPoint() to it.getPageHeightPoint() }
    override fun render(i: Int, bmp: Bitmap, left: Int, top: Int, drawW: Int, drawH: Int) {
        page(i).renderPageBitmap(bmp, -left, -top, drawW, drawH)
    }
    override fun text(i: Int): String = page(i).openTextPage().use { t -> t.textPageGetText(0, t.textPageCountChars()) ?: "" }
    override fun search(i: Int, q: String): Int = page(i).openTextPage().use { t ->
        t.findStart(q, emptySet(), 0)?.use { f -> var n = 0; while (f.findNext()) n++; n } ?: 0
    }
    override fun selectionRects(i: Int, start: Int, count: Int, drawW: Int, drawH: Int): List<RectF> {
        val p = page(i)
        return p.openTextPage().use { t ->
            val n = t.textPageCountRects(start, count)
            (0 until n).mapNotNull { k -> t.textPageGetRect(k)?.let { RectF(p.mapRectToDevice(0, 0, drawW, drawH, 0, it)) } }
        }
    }
    override fun charAt(i: Int, x: Double, y: Double): Int = page(i).openTextPage().use { it.textPageGetCharIndexAtPos(x, y, 5.0, 5.0) }
    override fun charAtDevice(i: Int, x: Int, y: Int, drawW: Int, drawH: Int): Int {
        val pt = page(i).mapDeviceCoordsToPage(0, 0, drawW, drawH, 0, x, y)
        return charAt(i, pt.x.toDouble(), pt.y.toDouble())
    }
    override fun outlineCount(): Int {
        fun count(l: List<Bookmark>): Int = l.sumOf { 1 + count(it.children) }
        return count(doc.getTableOfContents())
    }
    override fun meta(): String = doc.getDocumentMeta().let { "title=${it.title} author=${it.author}" }
    override fun close() { open.values.forEach { it.close() }; open.clear(); doc.close(); pfd.close() }
}
