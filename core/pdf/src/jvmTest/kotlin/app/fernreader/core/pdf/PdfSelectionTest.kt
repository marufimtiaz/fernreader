package app.fernreader.core.pdf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** C-118 (6): selection range math: the word under a long press, handles, word-wise growth, pages, locator and text. */
class PdfSelectionTest {
    private val pages = listOf("Alpha beta gamma.\r\nDelta epsi-\r\nlon zeta.", "Eta theta iota.\r\nKappa lambda.", "Mu nu xi.")
    private fun pos(p: Int, word: String, k: Int = 0) = PdfCharPos(p, pages[p].indexOf(word) + k)

    @Test fun a_long_press_selects_the_word_and_maps_to_a_range_locator() {
        val s = PdfSelection.word(pages[0], pos(0, "beta", 2))!!
        assertEquals(pos(0, "beta"), s.first); assertEquals(pos(0, "beta", 3), s.last)
        assertEquals("pdf:p=0;c=6-10", s.locator.toString())
        assertEquals("beta", s.text(pages::get))
        assertNull(PdfSelection.word(pages[0], PdfCharPos(0, 5)), "a space")
        val split = PdfSelection.word(pages[0], pos(0, "lon"))!!
        assertEquals("epsilon", split.text(pages::get), "the word across the line break, without the hyphen")
    }

    @Test fun handles_move_their_end_and_never_cross() {
        val s = PdfSelection.word(pages[0], pos(0, "beta"))!!
        val longer = s.moveLast(pos(0, "gamma", 4), singlePage = true, pageLength = pages[0].length)
        assertEquals("beta gamma", longer.text(pages::get))
        val earlier = longer.moveFirst(pos(0, "Alpha"), singlePage = true)
        assertEquals("Alpha beta gamma", earlier.text(pages::get))
        // dragged past the other handle: stops at it (one char stays selected)
        assertEquals(earlier.last, earlier.moveFirst(pos(0, "zeta"), singlePage = true).first)
        assertEquals(earlier.first, earlier.moveLast(PdfCharPos(0, 0), singlePage = true).last)
    }

    @Test fun pages_mode_keeps_the_selection_on_its_page() {
        val s = PdfSelection.word(pages[0], pos(0, "zeta"))!!
        val toNext = s.moveLast(pos(1, "theta"), singlePage = true, pageLength = pages[0].length)
        assertFalse(toNext.spansPages)
        assertEquals(PdfCharPos(0, pages[0].length - 1), toNext.last, "clamped to the page's last char")
        val toPrev = PdfSelection.word(pages[1], pos(1, "Eta"))!!.moveFirst(pos(0, "zeta"), singlePage = true)
        assertEquals(PdfCharPos(1, 0), toPrev.first)
        assertEquals(PdfSelection.word(pages[0], pos(0, "zeta")), PdfSelection.extend(s, pos(1, "Eta"), null, singlePage = true))
    }

    @Test fun scroll_mode_drags_across_a_page_break_into_one_range() {
        val s = PdfSelection.word(pages[0], pos(0, "zeta"))!!
        val across = s.moveLast(pos(1, "theta", 4), singlePage = false)
        assertTrue(across.spansPages)
        assertEquals(0..1, across.pages)
        val loc = across.locator
        assertEquals("pdf:p=0;c=${pages[0].indexOf("zeta")}-1:${pages[1].indexOf("theta") + 5}", loc.toString())
        assertEquals(loc, PdfLocator.parse(loc.toString()))
        assertEquals("zeta.\nEta theta", across.text(pages::get), "pages joined by a line break")
        // per page: the start page from the start char to its end, the end page from 0 to the end char
        assertEquals(pages[0].indexOf("zeta") until pages[0].length, across.onPage(0, pages[0].length))
        assertEquals(0 until pages[1].indexOf("theta") + 5, across.onPage(1, pages[1].length))
        assertNull(across.onPage(2, pages[2].length))
        // three pages: the middle one whole
        val long = PdfSelection(pos(0, "zeta"), pos(2, "nu", 1))
        assertEquals(0 until pages[1].length, long.onPage(1, pages[1].length))
        assertEquals("zeta.\nEta theta iota.\nKappa lambda.\nMu nu", long.text(pages::get))
        // dragging the start handle back across the break works too
        val back = PdfSelection.word(pages[1], pos(1, "Eta"))!!.moveFirst(pos(0, "zeta"), singlePage = false)
        assertEquals(pos(0, "zeta"), back.first)
    }

    @Test fun after_a_long_press_the_selection_grows_by_words_both_ways() {
        val w = PdfSelection.word(pages[0], pos(0, "beta"))!!
        val fwd = PdfSelection.extend(w, pos(0, "gamma", 1), PdfSelection.word(pages[0], pos(0, "gamma", 1)), singlePage = true)
        assertEquals("beta gamma", fwd.text(pages::get))
        val bwd = PdfSelection.extend(w, pos(0, "Alpha", 3), PdfSelection.word(pages[0], pos(0, "Alpha", 3)), singlePage = true)
        assertEquals("Alpha beta", bwd.text(pages::get))
        assertEquals(w, PdfSelection.extend(w, pos(0, "beta", 1), null, singlePage = true), "inside the pressed word")
        val next = PdfSelection.extend(w, pos(1, "Eta"), PdfSelection.word(pages[1], pos(1, "Eta")), singlePage = false)
        assertEquals("beta gamma.\nDelta epsilon zeta.\nEta", next.text(pages::get))
        // no word under the finger (a space): up to that char
        assertEquals(pos(0, "beta", 5), PdfSelection.extend(w, pos(0, "beta", 5), null, singlePage = true).last)
    }

    @Test fun segments_clamp_to_the_page() {
        val r = PdfLocator.Range(3, 10, 4, endPage = 4)
        assertEquals(10 until 20, PdfSelection.segment(r, 3, 20))
        assertNull(PdfSelection.segment(r, 3, 8), "the start lies past the page's text")
        assertEquals(0 until 4, PdfSelection.segment(r, 4, 50))
        assertNull(PdfSelection.segment(PdfLocator.Range(1, 5, 5), 1, 50), "empty")
    }
}
