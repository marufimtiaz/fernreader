package app.fernreader.core.search

import app.fernreader.core.epub.text.ExtractedText
import app.fernreader.core.epub.text.TextExtractor
import app.fernreader.core.pdf.PdfDocument
import app.fernreader.core.pdf.PdfLink
import app.fernreader.core.pdf.PdfMetadata
import app.fernreader.core.pdf.PdfOutlineItem
import app.fernreader.core.pdf.PdfPriority
import app.fernreader.core.pdf.PdfRect
import app.fernreader.core.pdf.PdfRenderTarget
import app.fernreader.core.pdf.PdfSize
import app.fernreader.core.pdf.PdfViewport
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** C-118 (5): PdfBookText's sections are the pages, its offsets PDFium's char indices, and a text-less PDF has no rows. */
class PdfBookTextTest {
    /** Pages as PDFium would return their text; [fail] pages throw; the priorities each read asked for are recorded. */
    private class FakePdf(val pages: List<String>, val fail: Set<Int> = emptySet()) : PdfDocument {
        var closed = false
        val priorities = mutableListOf<PdfPriority?>()
        override val pageCount get() = pages.size
        override val metadata = PdfMetadata()
        override suspend fun pageSize(page: Int) = PdfSize(300f, 400f)
        override suspend fun pageSizes() = List(pages.size) { PdfSize(300f, 400f) }
        override suspend fun outline() = emptyList<PdfOutlineItem>()
        override suspend fun render(page: Int, target: PdfRenderTarget, viewport: PdfViewport, priority: PdfPriority?) = Unit
        override suspend fun text(page: Int, priority: PdfPriority?): String {
            priorities += priority
            check(!closed) { "document closed" }
            if (page in fail) throw java.io.IOException("damaged page")
            return pages[page]
        }
        override suspend fun rects(page: Int, start: Int, end: Int) = emptyList<PdfRect>()
        override suspend fun charAt(page: Int, x: Double, y: Double, tolerance: Double) = -1
        override suspend fun links(page: Int) = emptyList<PdfLink>()
        override suspend fun close() { closed = true }
    }

    private val dir = Files.createTempDirectory("pdfidx").toString()
    private val indexes = SearchIndexes(dir, Dispatchers.IO)
    @AfterTest fun close() = indexes.close()

    private fun build(id: String, book: BookText) = runBlocking {
        indexes.ensureBuilt(id, "d") { book }
        withTimeout(30_000) { indexes.progress(id).first { it.complete || it.failed } }
    }

    private fun hits(id: String, q: String, whole: Boolean = false) =
        runBlocking { indexes.search(id, "d", SearchQuery(q, whole)).toList().flatMap { it.hits } }

    @Test fun one_section_per_page_and_text_kept_char_for_char() {
        val pages = listOf("Page one\r\nfirst line", "", "  \r\n ", "Third\u0002page￾end\u0000")
        val b = PdfBookText(FakePdf(pages))
        assertEquals(4, b.sectionCount)
        for (i in pages.indices) assertEquals(pages[i].length, b.section(i)!!.text.length, "page $i keeps its length")
        assertEquals("Page one\r\nfirst line", b.section(0)!!.text)
        // controls blanked, nothing removed; "page\uFFFEend" is PDFium's marked line-end hyphen: the word is indexed whole
        assertEquals("Third pageend  ", b.section(3)!!.text)
        assertNull(b.section(4))
        assertNull(b.section(-1))
    }

    @Test fun blank_pages_have_no_segments_and_text_pages_one_segment() {
        val b = PdfBookText(FakePdf(listOf("  Hello world \r\n", "", " \r\n\t")))
        assertEquals(listOf(app.fernreader.core.epub.text.Segment(2, 13)), b.section(0)!!.segments)
        assertTrue(b.section(1)!!.segments.isEmpty())
        assertTrue(b.section(2)!!.segments.isEmpty())
    }

    @Test fun a_long_page_is_cut_at_line_breaks_and_segments_cover_its_text() {
        val line = "word ".repeat(19) + "end\r\n" // 100 chars
        val text = line.repeat(200) // 20000 chars
        val segs = PdfPageText.segments(text)
        assertTrue(segs.size >= 3, "${segs.size}")
        for (s in segs) {
            assertTrue(s.end - s.start <= TextExtractor.MAX_SEGMENT)
            assertTrue(text.substring(s.start, s.end).endsWith("end"), "cut after a line: ${text.substring(s.end - 5, s.end)}")
        }
        // Every non-space char is in exactly one segment.
        val covered = BooleanArray(text.length)
        for (s in segs) for (i in s.start until s.end) { assertFalse(covered[i]); covered[i] = true }
        for (i in text.indices) if (!text[i].isWhitespace()) assertTrue(covered[i], "char $i")
    }

    @Test fun hits_are_page_and_char_index_of_the_match() {
        val pages = listOf(
            "Introduction\r\nNothing here.",
            "The second page talks about a lighthouse keeper.",
            "Filler.\r\nThe Lighthouse stood; lighthouses too.",
        )
        build("p", PdfBookText(FakePdf(pages)))
        val found = hits("p", "lighthouse", whole = true)
        assertEquals(listOf(1, 2), found.map { it.spineIndex })
        for (h in found) assertEquals("lighthouse", pages[h.spineIndex].substring(h.offset, h.offset + h.length).lowercase())
        assertEquals(pages[2].indexOf("Lighthouse"), found[1].offset)
        assertEquals(3, hits("p", "lighthouse").size) // prefix: "lighthouses" too
        // The snippet collapses the line break, as for EPUB.
        assertTrue(found[1].snippet.contains("Filler. The Lighthouse"), found[1].snippet)
    }

    @Test fun a_word_hyphenated_across_a_line_break_is_found_whole_and_maps_back_to_the_page() {
        val pages = listOf("Filler.\r\nThe light\uFFFEhouse stood; a lighthouse too. Self-\r\nEvident. A docu-\r\nment.")
        build("hy", PdfBookText(FakePdf(pages)))
        val found = hits("hy", "lighthouse", whole = true)
        assertEquals(2, found.size, "the split word and the whole one")
        val x = app.fernreader.core.pdf.PdfText.forIndex(pages[0])
        val split = found[0]
        assertEquals("lighthouse", split.text)
        val start = x.rawStart(split.offset); val end = x.rawEnd(split.offset + split.length)
        assertEquals("light\uFFFEhouse", pages[0].substring(start, end), "the page's chars, the hyphen mark included")
        // the printed form (hyphen, line break) too
        val doc = hits("hy", "document", whole = true).single()
        assertEquals("docu-\r\nment", pages[0].substring(x.rawStart(doc.offset), x.rawEnd(doc.offset + doc.length)))
        // The whole word after it keeps the page's own offsets.
        assertEquals(pages[0].indexOf("a lighthouse") + 2, found[1].offset)
        assertEquals(found[1].offset, x.rawStart(found[1].offset))
        // A real hyphen (upper case after the break) is not joined.
        assertTrue(hits("hy", "selfevident", whole = true).isEmpty())
        assertEquals(1, hits("hy", "evident", whole = true).size)
    }

    @Test fun an_index_built_before_the_hyphen_join_is_rebuilt_once_under_the_pdf_key() = runBlocking {
        val pages = listOf("Filler.\r\nThe light\uFFFEhouse stood.")
        // As built before C-118 part 5: PDFium's text with only the controls blanked, keyed by the bare content digest
        val before = object : BookText {
            override val sectionCount = 1
            override fun section(index: Int) = PdfPageText.clean(pages[index]).let { ExtractedText(it, PdfPageText.segments(it), 0, IntArray(0)) }
        }
        val search = { key: String -> runBlocking { indexes.search("old", key, SearchQuery("lighthouse", true)).toList().flatMap { it.hits } } }
        indexes.ensureBuilt("old", "d") { before }
        withTimeout(30_000) { indexes.progress("old").first { it.complete } }
        assertTrue(search("d").isEmpty(), "the old index does not have the joined word")

        val key = PdfIndexKey.of("d")
        assertEquals("d|pdftext:2", key)
        var reads = 0
        val now = object : BookText by PdfBookText(FakePdf(pages)) { override fun section(index: Int) = PdfBookText(FakePdf(pages)).section(index).also { reads++ } }
        indexes.ensureBuilt("old", key) { now }
        withTimeout(30_000) { indexes.progress("old").first { it.complete && reads == 1 } }
        assertEquals(1, search(key).size, "rebuilt: the hyphen-joined word is found")
        indexes.ensureBuilt("old", key) { now } // a later open: the index is current and is left alone
        kotlinx.coroutines.delay(200)
        assertEquals(1, reads, "rebuilt once")
        assertEquals(1, search(key).size)
    }

    @Test fun a_phrase_matches_across_a_line_break() {
        val pages = listOf("one two\r\nthree four")
        build("ph", PdfBookText(FakePdf(pages)))
        val h = hits("ph", "two three").single()
        assertEquals("two\r\nthree", pages[0].substring(h.offset, h.offset + h.length))
    }

    @Test fun the_index_reads_pages_at_background_priority() {
        val doc = FakePdf(listOf("a b", "c d"))
        build("bg", PdfBookText(doc))
        assertEquals(listOf<PdfPriority?>(PdfPriority.BACKGROUND, PdfPriority.BACKGROUND), doc.priorities)
    }

    @Test fun a_scanned_pdf_has_no_text_and_a_text_pdf_has() = runBlocking {
        build("scan", PdfBookText(FakePdf(List(8) { "" })))
        assertEquals(false, indexes.hasText("scan", "d"))
        assertTrue(hits("scan", "page").isEmpty())
        build("text", PdfBookText(FakePdf(List(7) { "" } + "Late text")))
        assertEquals(true, indexes.hasText("text", "d"))
        assertNull(indexes.hasText("none", "d"))
        assertNull(indexes.hasText("text", "other digest"))
    }

    @Test fun the_probe_looks_at_the_first_five_pages_only() = runBlocking {
        assertFalse(PdfBookText(FakePdf(List(5) { " " } + "text")).probe())
        assertTrue(PdfBookText(FakePdf(listOf("", "", "", "", "x"))).probe())
        assertFalse(PdfBookText(FakePdf(emptyList())).probe())
    }

    @Test fun a_damaged_page_has_no_hits_but_a_closed_document_stops_the_build() {
        val doc = FakePdf(listOf("alpha", "beta", "alpha again"), fail = setOf(1))
        build("dmg", PdfBookText(doc))
        assertEquals(listOf(0, 2), hits("dmg", "alpha").map { it.spineIndex })
        var open = true
        val closing = FakePdf(listOf("x", "y"))
        val b = PdfBookText(closing) { open }
        runBlocking { closing.close() }
        open = false
        assertFailsWith<BookUnavailableException> { b.section(0) }
    }
}
