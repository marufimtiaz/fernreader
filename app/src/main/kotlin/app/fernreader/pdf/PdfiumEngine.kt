package app.fernreader.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import app.fernreader.BackgroundThreads
import app.fernreader.core.pdf.PdfDocument
import app.fernreader.core.pdf.PdfEngine
import app.fernreader.core.pdf.PdfLink
import app.fernreader.core.pdf.PdfMetadata
import app.fernreader.core.pdf.PdfOpenResult
import app.fernreader.core.pdf.PdfOutlineItem
import app.fernreader.core.pdf.PdfPriority
import app.fernreader.core.pdf.PdfRect
import app.fernreader.core.pdf.PdfRenderTarget
import app.fernreader.core.pdf.PdfSize
import app.fernreader.core.pdf.PdfViewport
import io.legere.pdfiumandroid.PdfPage
import io.legere.pdfiumandroid.PdfiumCore
import io.legere.pdfiumandroid.api.Bookmark
import io.legere.pdfiumandroid.api.PdfPasswordException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import io.legere.pdfiumandroid.PdfDocument as PdfiumDocument

/** An Android bitmap as a [PdfRenderTarget]. */
class BitmapTarget(val bitmap: Bitmap) : PdfRenderTarget {
    override val width: Int get() = bitmap.width
    override val height: Int get() = bitmap.height
}

/**
 * C-118 / ADR 0002: [PdfEngine] over PDFium (io.legere:pdfiumandroid 2.0.3, pinned). PDFium is not thread-safe, so every
 * call runs on one dedicated thread ([thread], made by [BackgroundThreads]; it ends when idle). A document opened at
 * [PdfPriority.BACKGROUND] (scan, covers) lowers that thread to background priority for the length of each call
 * (C-113 b); [PdfPriority.USER] calls (the reader) run at normal priority, and a render may name its own priority (the
 * reader's neighbour pages: background). The native libraries load on the first open, on that thread.
 *
 * PDFium parses untrusted files in our process: every failure while opening is caught and reported as a result (R-002).
 */
class PdfiumEngine(
    private val thread: CoroutineDispatcher = BackgroundThreads.dispatcher("pdfium", 1, keepAliveSeconds = 30, factory = BackgroundThreads("pdfium") {}),
) : PdfEngine {
    private val core: PdfiumCore by lazy { PdfiumCore() }

    internal suspend fun <T> call(priority: PdfPriority, block: () -> T): T = withContext(thread) {
        if (priority == PdfPriority.BACKGROUND) Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        try { block() } finally {
            if (priority == PdfPriority.BACKGROUND) Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        }
    }

    override suspend fun open(path: String, password: String?, priority: PdfPriority): PdfOpenResult = call(priority) {
        val pfd = try {
            ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (e: FileNotFoundException) { return@call PdfOpenResult.Unreadable(e.message ?: "not found") } catch (e: SecurityException) {
            return@call PdfOpenResult.Unreadable(e.message ?: "no access")
        }
        openOn(pfd, password, priority, path)
    }

    /**
     * C-118 (2): opens the PDF behind [pfd] (a content:// book from another app or the picker), which the document then
     * owns: it is closed with the document, or here when the open fails.
     */
    suspend fun open(pfd: ParcelFileDescriptor, password: String? = null, priority: PdfPriority = PdfPriority.USER): PdfOpenResult =
        try { call(priority) { openOn(pfd, password, priority, "fd") } } catch (e: CancellationException) { runCatching { pfd.close() }; throw e }

    /** Engine thread. */
    private fun openOn(pfd: ParcelFileDescriptor, password: String?, priority: PdfPriority, name: String): PdfOpenResult = try {
        val doc = if (password == null) core.newDocument(pfd) else core.newDocument(pfd, password)
        try {
            val meta = doc.getDocumentMeta()
            PdfOpenResult.Ok(Document(this, doc, pfd, priority, doc.getPageCount(), PdfMetadata(meta.title, meta.author)))
        } catch (e: Exception) {
            doc.close(); throw e
        }
    } catch (e: PdfPasswordException) {
        pfd.close(); PdfOpenResult.PasswordRequired
    } catch (e: CancellationException) {
        pfd.close(); throw e
    } catch (e: Exception) { // IOException "not a PDF / damaged", or anything the binding throws on a hostile file
        pfd.close(); Log.w("EPR", "pdf open failed: $name: $e"); PdfOpenResult.Damaged(e.message ?: e.toString())
    }

    private class Document(
        private val engine: PdfiumEngine,
        private val doc: PdfiumDocument,
        private val pfd: ParcelFileDescriptor,
        private val priority: PdfPriority,
        override val pageCount: Int,
        override val metadata: PdfMetadata,
    ) : PdfDocument {
        /**
         * Recently used pages, kept open: parsing a page is the main cost of its first render (spike). Reading needs the
         * visible page(s) and their neighbours, which the reader renders again on a zoom or a tile: in Scroll mode up to
         * three visible pages and one on each side, so [OPEN_PAGES] holds them all and the oldest closes. Engine thread only.
         */
        private val pages = object : LinkedHashMap<Int, PdfPage>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PdfPage>): Boolean =
                (size > OPEN_PAGES).also { if (it) eldest.value.close() }
        }
        private var closed = false

        private fun page(i: Int): PdfPage {
            check(!closed) { "document closed" }
            require(i in 0 until pageCount) { "page $i of $pageCount" }
            return pages.getOrPut(i) { doc.openPage(i) ?: throw IOException("page $i did not open") }
        }

        private suspend fun <T> call(block: () -> T): T = engine.call(priority, block)

        override suspend fun pageSize(page: Int): PdfSize = call { page(page).let { PdfSize(it.getPageWidthPoint().toFloat(), it.getPageHeightPoint().toFloat()) } }

        /** FPDF_GetPageSizeByIndex for each page: no page is parsed. At 720 dpi, so the sizes keep a tenth of a point. */
        override suspend fun pageSizes(): List<PdfSize> = call {
            check(!closed) { "document closed" }
            (0 until pageCount).map { i -> doc.getPageSize(i, 720).let { PdfSize(it.width / 10f, it.height / 10f) } }
        }

        override suspend fun outline(): List<PdfOutlineItem> = call {
            check(!closed) { "document closed" }
            fun map(l: List<Bookmark>): List<PdfOutlineItem> = l.map { b ->
                PdfOutlineItem(b.title.orEmpty(), b.pageIdx.toInt().takeIf { it in 0 until pageCount } ?: -1, map(b.children))
            }
            map(doc.getTableOfContents())
        }

        override suspend fun render(page: Int, target: PdfRenderTarget, viewport: PdfViewport, priority: PdfPriority?) =
            engine.call(priority ?: this.priority) {
                val bmp = (target as BitmapTarget).bitmap
                bmp.eraseColor(Color.WHITE)
                // renderAnnot: the page's own annotations (FPDF_ANNOT), so comments and highlights made elsewhere show.
                page(page).renderPageBitmap(bmp, -viewport.left, -viewport.top, viewport.drawWidth, viewport.drawHeight, true, false, Color.WHITE, Color.WHITE)
            }

        override suspend fun text(page: Int, priority: PdfPriority?): String = engine.call(priority ?: this.priority) {
            check(!closed) { "document closed" }
            require(page in 0 until pageCount) { "page $page of $pageCount" }
            val open = pages[page]
            val p = open ?: doc.openPage(page) ?: throw IOException("page $page did not open")
            try {
                p.openTextPage().use { t -> t.textPageCountChars().let { n -> if (n <= 0) "" else t.textPageGetText(0, n) ?: "" } }
            } finally {
                if (open == null) p.close() // not one of the reader's pages: the LRU stays as it was
            }
        }

        override suspend fun rects(page: Int, start: Int, end: Int): List<PdfRect> = call {
            val p = page(page)
            val h = p.getPageHeightPoint().toFloat()
            p.openTextPage().use { t ->
                // an end past the page's text (a highlight running on to the next page) stops at its last char
                val e = minOf(end, t.textPageCountChars())
                if (e <= start) return@use emptyList()
                val n = t.textPageCountRects(start, e - start)
                (0 until n).mapNotNull { k -> t.textPageGetRect(k)?.let { toTopLeft(it, h) } }
            }
        }

        override suspend fun charAt(page: Int, x: Double, y: Double, tolerance: Double): Int = call {
            val p = page(page)
            p.openTextPage().use { it.textPageGetCharIndexAtPos(x, p.getPageHeightPoint() - y, tolerance, tolerance) }
        }

        override suspend fun links(page: Int): List<PdfLink> = call {
            val p = page(page)
            val h = p.getPageHeightPoint().toFloat()
            val links = p.getPageLinks()
            // C-132 (5): where on its page each link points (null: unreadable, the page's top as before)
            val dests = PdfDests.of(p) { i -> if (i in 0 until pageCount) doc.getPageSize(i, 720).height / 10f else null }?.takeIf { it.size == links.size }
            // The binding boxes FPDFLink_GetDest's page even when there is none (-1, a URI link): that is "no page" here.
            links.mapIndexed { i, l ->
                val target = l.destPageIdx?.takeIf { it in 0 until pageCount }
                PdfLink(toTopLeft(l.bounds, h), target, l.uri?.takeIf { it.isNotBlank() }, dests?.get(i)?.takeIf { it.page == target })
            }
        }

        override suspend fun releasePages() = call {
            pages.values.forEach { runCatching { it.close() } }
            pages.clear()
        }

        override suspend fun close() = call {
            if (closed) return@call
            closed = true
            pages.values.forEach { runCatching { it.close() } }
            pages.clear()
            runCatching { doc.close() }
            runCatching { pfd.close() }
            Unit
        }

        /** PDF page space (origin bottom-left, y up) to the interface's top-left origin, y down. */
        private fun toTopLeft(r: RectF, pageHeight: Float) =
            PdfRect(minOf(r.left, r.right), pageHeight - maxOf(r.top, r.bottom), maxOf(r.left, r.right), pageHeight - minOf(r.top, r.bottom))
    }

    private companion object { const val OPEN_PAGES = 6 }
}
