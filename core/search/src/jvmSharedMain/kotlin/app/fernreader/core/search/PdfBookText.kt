package app.fernreader.core.search

import app.fernreader.core.epub.text.ExtractedText
import app.fernreader.core.epub.text.Segment
import app.fernreader.core.epub.text.TextExtractor
import app.fernreader.core.pdf.PdfDocument
import app.fernreader.core.pdf.PdfPriority
import app.fernreader.core.pdf.PdfText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * C-118 (5) / ADR 0002 part 4: a PDF's text as the search index sees it. Section = page; the section's text is the
 * page's text from [PdfDocument.text], the same length: nothing is removed or inserted, so offsets after a word are
 * PDFium's char indices. A word hyphenated across a line break is indexed whole ([PdfText.forIndex], part 5): a hit on
 * it maps back to the page's chars through [PdfText.IndexText] (the reader does that when it shows the hit).
 *
 * Each page is read once, at [priority] (background for the index build, C-113 b), one page at a time on the caller's
 * thread: the engine's own thread does the work and the reader's renders queue between pages. [available] says whether
 * the document is still open: a read that fails after it closed is [BookUnavailableException] (the build stops and
 * resumes later); one that fails while it is open is a damaged page, which then has no hits.
 */
class PdfBookText(
    private val doc: PdfDocument,
    private val priority: PdfPriority = PdfPriority.BACKGROUND,
    private val available: () -> Boolean = { true },
) : BookText {
    override val sectionCount: Int get() = doc.pageCount

    /** Blocks the caller (the index's own background thread) while the engine thread reads the page. */
    override fun section(index: Int): ExtractedText? = runBlocking { page(index) }

    suspend fun page(index: Int): ExtractedText? {
        if (index !in 0 until doc.pageCount) return null
        if (!available()) throw BookUnavailableException("pdf closed")
        val raw = try {
            doc.text(index, priority)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!available()) throw BookUnavailableException("pdf closed", e)
            return null
        }
        return PdfPageText.extract(raw)
    }

    /** Whether any of the first [pages] pages has text (the quick probe for a scanned PDF at open). */
    suspend fun probe(pages: Int = PROBE_PAGES): Boolean {
        for (i in 0 until minOf(pages, doc.pageCount)) if (page(i)?.segments?.isNotEmpty() == true) return true
        return false
    }

    companion object {
        const val PROBE_PAGES = 5
    }
}

/** A page's text as an [ExtractedText]: same length as PDFium's, split into index rows. */
object PdfPageText {
    /**
     * [raw] with each word hyphenated across a line break written whole ([PdfText.forIndex]) and the characters that must
     * not reach the index (controls other than line breaks and tabs, the non-characters PDFium may emit) as spaces, same
     * length; segments of at most [TextExtractor.MAX_SEGMENT] chars, cut
     * after a line break where one is near, none for a page that is blank (a scanned page has no rows at all).
     */
    fun extract(raw: String): ExtractedText {
        val text = clean(PdfText.forIndex(raw).text)
        return ExtractedText(text, segments(text), 0, IntArray(0))
    }

    internal fun clean(raw: String): String {
        if (raw.none(::blank)) return raw
        val b = CharArray(raw.length) { i -> raw[i].let { if (blank(it)) ' ' else it } }
        return String(b)
    }

    private fun blank(c: Char): Boolean = (c < ' ' && c != '\n' && c != '\r' && c != '\t') || c == '￾' || c == '￿'

    internal fun segments(text: String, max: Int = TextExtractor.MAX_SEGMENT): List<Segment> {
        var start = text.indexOfFirst { !it.isWhitespace() }
        if (start < 0) return emptyList()
        val out = ArrayList<Segment>()
        while (start < text.length) {
            var end = minOf(text.length, start + max)
            if (end < text.length) {
                // Prefer the last line break in the second half of the window, else the last space; never mid-word if avoidable.
                val nl = text.lastIndexOf('\n', end - 1).takeIf { it >= start + max / 2 }
                val sp = text.lastIndexOf(' ', end - 1).takeIf { it >= start + max / 2 }
                end = ((nl ?: sp) ?: (end - 1)) + 1
            }
            var e = end
            while (e > start && text[e - 1].isWhitespace()) e--
            if (e > start) out += Segment(start, e)
            start = end
            while (start < text.length && text[start].isWhitespace()) start++
        }
        return out
    }
}
