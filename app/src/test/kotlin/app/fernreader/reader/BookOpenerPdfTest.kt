package app.fernreader.reader

import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.SourceRef
import app.fernreader.core.epub.zip.ByteArraySource
import app.fernreader.core.pdf.PdfDocument
import app.fernreader.core.pdf.PdfIdentity
import app.fernreader.core.pdf.PdfLink
import app.fernreader.core.pdf.PdfMetadata
import app.fernreader.core.pdf.PdfOpenResult
import app.fernreader.core.pdf.PdfOutlineItem
import app.fernreader.core.pdf.PdfPriority
import app.fernreader.core.pdf.PdfRect
import app.fernreader.core.pdf.PdfRenderTarget
import app.fernreader.core.pdf.PdfSize
import app.fernreader.core.pdf.PdfViewport
import app.fernreader.core.pdf.TestPdfs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** C-118 (2): the opener recognises a PDF by its bytes and opens it for the PDF page view, with the scanner's identity. */
class BookOpenerPdfTest {
    private class FakeDoc(override val pageCount: Int, override val metadata: PdfMetadata) : PdfDocument {
        var closed = false
        override suspend fun pageSize(page: Int) = PdfSize(300f, 400f)
        override suspend fun pageSizes() = List(pageCount) { PdfSize(300f, 400f) }
        override suspend fun outline() = emptyList<PdfOutlineItem>()
        override suspend fun render(page: Int, target: PdfRenderTarget, viewport: PdfViewport, priority: PdfPriority?) = Unit
        override suspend fun text(page: Int, priority: app.fernreader.core.pdf.PdfPriority?) = ""
        override suspend fun rects(page: Int, start: Int, end: Int) = emptyList<PdfRect>()
        override suspend fun charAt(page: Int, x: Double, y: Double, tolerance: Double) = -1
        override suspend fun links(page: Int) = emptyList<PdfLink>()
        override suspend fun close() { closed = true }
    }

    private class Sources(val bytes: ByteArray, val name: String = "Paper Draft.pdf") : app.fernreader.reader.Sources {
        override fun open(ref: SourceRef) = OpenedSource(ByteArraySource(bytes), bytes.size.toLong())
        override fun stamp(ref: SourceRef) = "1"
        override fun displayName(ref: SourceRef) = name
    }

    private val pdfBytes = TestPdfs.bytes(pages = 4, author = "A. Writer", id = "a1b2c3")
    private val ref = SourceRef.Content("content://provider/doc/9")

    private fun opener(bytes: ByteArray, result: () -> PdfOpenResult, pdf: Boolean = true): BookOpener =
        BookOpener(Sources(bytes), BookContentServer(), Dispatchers.Unconfined, warn = {}, pdf = if (pdf) PdfOpener { result() } else null)

    @Test fun a_pdf_opens_for_the_page_view_with_the_scanners_identity() = runBlocking {
        val doc = FakeDoc(4, PdfMetadata(title = null, author = "A. Writer"))
        val o = opener(pdfBytes, { PdfOpenResult.Ok(doc) })
        val r = o.open(ref) as OpenResult.Ok
        assertEquals(BookFormat.PDF, r.format)
        val (identifier, digest) = PdfIdentity.parts(ByteArraySource(pdfBytes))
        assertEquals(digest, r.cdDigest)
        val book = o.pdfBook(r.sessionId)!!
        assertEquals(identifier, book.identifier)
        assertEquals("pdf:a1b2c3", book.identifier)
        assertEquals("Paper Draft", book.title) // no title in the metadata: the file name
        assertEquals(listOf("A. Writer"), book.authors)
        assertEquals(4, o.bookPages(r.sessionId, fixedLayout = true)!!.pages.count)
        assertNull(o.sectionStats(r.sessionId))
        // C-118 (5): the search index reads the PDF's pages as its sections
        val text = o.bookText(r.sessionId)!!
        assertTrue(text is app.fernreader.core.search.PdfBookText)
        assertEquals(4, text.sectionCount)
        o.close(r.sessionId)
        assertTrue(doc.closed)
        // a build still reading it stops (and resumes later), as for a closed EPUB session
        org.junit.Assert.assertThrows(app.fernreader.core.search.BookUnavailableException::class.java) { text.section(0) }
        assertNull(o.pdfBook(r.sessionId))
    }

    @Test fun opening_another_book_closes_the_pdf() = runBlocking {
        val doc = FakeDoc(4, PdfMetadata())
        val o = opener(pdfBytes, { PdfOpenResult.Ok(doc) })
        val first = o.open(ref) as OpenResult.Ok
        val second = o.open(ref) as OpenResult.Ok
        assertTrue("the first document closed", doc.closed)
        assertNull(o.pdfBook(first.sessionId))
        assertNotNull(o.pdfBook(second.sessionId))
    }

    /** C-122: switching tabs between an EPUB and a PDF reuses the EPUB's warm session; another EPUB still closes it. */
    @Test fun the_warm_epub_stays_warm_while_a_pdf_is_open() = runBlocking {
        fun epub(id: String) = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { z ->
                fun put(name: String, data: String) { z.putNextEntry(java.util.zip.ZipEntry(name)); z.write(data.toByteArray()); z.closeEntry() }
                put("mimetype", "application/epub+zip")
                put("META-INF/container.xml", """<?xml version="1.0"?><container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="p.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
                put("p.opf", """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="u"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="u">$id</dc:identifier><dc:title>$id</dc:title></metadata><manifest><item id="c0" href="c0.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c0"/></spine></package>""")
                put("c0.xhtml", """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>c</title></head><body><p>x</p></body></html>""")
            }
        }.toByteArray()
        val files = mapOf("/a.epub" to epub("a"), "/b.epub" to epub("b"), "/p.pdf" to pdfBytes)
        val sources = object : app.fernreader.reader.Sources {
            override fun open(ref: SourceRef) = files.getValue(ref.key).let { OpenedSource(ByteArraySource(it), it.size.toLong()) }
            override fun stamp(ref: SourceRef) = "1"
        }
        val o = BookOpener(sources, BookContentServer(), Dispatchers.Unconfined, warn = {}, pdf = PdfOpener { PdfOpenResult.Ok(FakeDoc(4, PdfMetadata())) })
        val a = (o.open(SourceRef.File("/a.epub")) as OpenResult.Ok).sessionId
        o.close(a)
        val p = (o.open(SourceRef.File("/p.pdf")) as OpenResult.Ok).sessionId
        o.close(p)
        assertEquals("back to the EPUB from the PDF: its warm session", a, (o.open(SourceRef.File("/a.epub")) as OpenResult.Ok).sessionId)
        // opened straight from the EPUB (no close first, as a switch does), too
        assertNotNull(o.open(SourceRef.File("/p.pdf")) as? OpenResult.Ok)
        assertEquals(a, (o.open(SourceRef.File("/a.epub")) as OpenResult.Ok).sessionId)
        o.close(a)
        val b = (o.open(SourceRef.File("/b.epub")) as OpenResult.Ok).sessionId
        o.close(b)
        assertTrue("another EPUB closed the warm one", (o.open(SourceRef.File("/a.epub")) as OpenResult.Ok).sessionId != a)
    }

    @Test fun a_locked_damaged_or_unreadable_pdf_is_a_reason() = runBlocking {
        assertEquals(OpenResult.Failed(OpenFailure.PDF_PASSWORD), opener(pdfBytes, { PdfOpenResult.PasswordRequired }).open(ref))
        assertEquals(OpenResult.Failed(OpenFailure.DAMAGED), opener(pdfBytes, { PdfOpenResult.Damaged("x") }).open(ref))
        assertEquals(OpenResult.Failed(OpenFailure.NO_ACCESS), opener(pdfBytes, { PdfOpenResult.Unreadable("gone") }).open(ref))
        assertEquals(OpenResult.Failed(OpenFailure.NO_ACCESS), opener(pdfBytes, { throw IllegalStateException("provider died") }).open(ref))
    }

    @Test fun recognised_by_its_bytes_not_its_name_and_only_with_a_pdf_engine() = runBlocking {
        val junkFirst = "garbage before the header\n".encodeToByteArray() + pdfBytes
        assertTrue(looksLikePdf(ByteArraySource(junkFirst)))
        assertTrue(!looksLikePdf(ByteArraySource("PK\u0003\u0004not a pdf".encodeToByteArray())))
        assertTrue(!looksLikePdf(ByteArraySource(ByteArray(0))))
        // without a PDF engine a PDF is what it was before part 2: not a zip
        assertEquals(OpenResult.Failed(OpenFailure.NOT_A_ZIP), opener(pdfBytes, { error("unused") }, pdf = false).open(ref))
    }
}
