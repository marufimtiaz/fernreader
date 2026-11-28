package app.fernreader.core.pdf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** C-118 (5), (6): hyphenated words across a line break as one word; copied text and index text with an offset map. */
class PdfTextTest {
    private val page = "A docu-\r\nment here. Not a self-\r\nEvident end-\r\n2 and don't stop."

    @Test fun a_join_is_a_hyphen_after_a_letter_a_line_break_and_a_lower_case_letter() {
        val h = page.indexOf("-\r\nment")
        assertEquals(h + 3, PdfText.joinEnd(page, h))
        assertEquals(-1, PdfText.joinEnd(page, page.indexOf("-\r\nEvident")), "an upper-case letter after the break is a real hyphen")
        assertEquals(-1, PdfText.joinEnd(page, page.indexOf("-\r\n2")), "a digit after the break")
        assertEquals(-1, PdfText.joinEnd("well-known", 4), "no line break")
        assertEquals(4, PdfText.joinEnd("ab\u00AD\ncd", 2), "soft hyphen + LF")
        assertEquals(3, PdfText.joinEnd("ab\uFFFEcd", 2), "PDFium's line-end hyphen mark, no break")
        assertEquals(-1, PdfText.joinEnd("ab\uFFFECd", 2), "an upper-case letter after the mark")
        assertEquals(-1, PdfText.joinEnd("ab\u0002\ncd", 2), "a control char is no hyphen")
        assertEquals(4, PdfText.joinEnd("ab-\rcd", 2), "a lone CR")
    }

    @Test fun the_word_under_a_long_press_includes_its_join() {
        val d = page.indexOf("docu")
        val whole = d..(page.indexOf("ment") + 3)
        assertEquals(whole, PdfText.wordAt(page, d + 1), "pressed on the first half")
        assertEquals(whole, PdfText.wordAt(page, page.indexOf("ment") + 2), "pressed on the second half")
        assertEquals(whole, PdfText.wordAt(page, page.indexOf("-\r\nment")), "pressed on the hyphen")
        assertEquals(page.indexOf("don't").let { it..it + 4 }, PdfText.wordAt(page, page.indexOf("don't")))
        assertEquals(page.indexOf('.').let { it..it }, PdfText.wordAt(page, page.indexOf('.')), "punctuation is a word of its own")
        assertNull(PdfText.wordAt(page, page.indexOf(' ')), "whitespace: no word")
        assertNull(PdfText.wordAt(page, -1)); assertNull(PdfText.wordAt(page, page.length))
        val self = page.indexOf("self")
        assertEquals(self..self + 3, PdfText.wordAt(page, self), "a real hyphen ends the word")
    }

    @Test fun copied_text_leaves_joins_out_and_keeps_other_breaks_as_newlines() {
        assertEquals("A document here. Not a self-\nEvident end-\n2 and don't stop.", PdfText.copy(page, 0, page.length))
        // A range ending inside the join keeps what it covers.
        val h = page.indexOf("-\r\nment")
        assertEquals("docu-", PdfText.copy(page, page.indexOf("docu"), h + 1))
        assertEquals("a b", PdfText.copy("a\u0001b", 0, 3))
        assertEquals("", PdfText.copy(page, 5, 2))
    }

    @Test fun index_text_keeps_the_length_and_maps_offsets_back() {
        val x = PdfText.forIndex(page)
        assertEquals(page.length, x.text.length, "same length: later offsets need no map")
        assertEquals("A document    here.", x.text.substring(0, 19))
        val start = x.text.indexOf("document")
        val end = start + "document".length
        assertEquals(page.indexOf("docu"), x.rawStart(start))
        assertEquals(page.indexOf("ment") + 4, x.rawEnd(end), "the hit's end is after the raw word's last char")
        // After the joined word, offsets are the page's own.
        val here = x.text.indexOf("here")
        assertEquals(page.indexOf("here"), here)
        assertEquals(here, x.rawStart(here)); assertEquals(here + 4, x.rawEnd(here + 4))
        // Real hyphens stay.
        assertEquals(true, x.text.contains("self-\r\nEvident"))
        // A page without joins is the page itself.
        val plain = PdfText.forIndex("no joins here")
        assertEquals("no joins here", plain.text); assertEquals(3, plain.rawStart(3)); assertEquals(8, plain.rawEnd(8))
    }

    /** What PDFium returns for a hyphen it finds at a line end (seen on the device): U+FFFE in place of hyphen and break. */
    @Test fun pdfiums_marked_hyphen_is_a_join() {
        val t = "Page 2\r\nThe keeper wrote a long docu\uFFFEment about the harbour lamps. Self\uFFFEEvident."
        val d = t.indexOf("docu")
        assertEquals(d..(t.indexOf("ment") + 3), PdfText.wordAt(t, d))
        assertEquals("document", PdfText.copy(t, d, t.indexOf("ment") + 4))
        assertEquals("Self-Evident.", PdfText.copy(t, t.indexOf("Self"), t.length), "not a join: the mark is a hyphen")
        val x = PdfText.forIndex(t)
        assertEquals(t.length, x.text.length)
        val at = x.text.indexOf("document ")
        assertEquals(d, at)
        assertEquals(t.indexOf("ment") + 4, x.rawEnd(at + 8))
    }

    @Test fun a_word_split_over_three_lines() {
        val t = "in-\nter-\nnational law"
        assertEquals(0..(t.indexOf(" ") - 1), PdfText.wordAt(t, 5))
        assertEquals("international law", PdfText.copy(t, 0, t.length))
        val x = PdfText.forIndex(t)
        assertEquals("international" + " ".repeat(4) + " law", x.text)
        assertEquals(t.length, x.text.length)
        assertEquals(0, x.rawStart(0)); assertEquals(t.indexOf(' '), x.rawEnd("international".length))
    }
}
