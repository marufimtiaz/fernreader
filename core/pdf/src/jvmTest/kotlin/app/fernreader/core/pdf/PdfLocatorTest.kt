package app.fernreader.core.pdf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PdfLocatorTest {
    @Test fun position_format_matches_the_adr_and_round_trips() {
        val p = PdfLocator.Position(12)
        assertEquals("pdf:p=12;z=1.0;x=0;y=0", p.toString())
        assertEquals(p, PdfLocator.parse(p.toString()))
        val q = PdfLocator.Position(3, zoom = 2.5, x = 0.125, y = 0.75)
        assertEquals("pdf:p=3;z=2.5;x=0.125;y=0.75", q.toString())
        assertEquals(q, PdfLocator.parse(q.toString()))
    }

    @Test fun range_format_matches_the_adr_and_round_trips() {
        val r = PdfLocator.Range(12, 100, 240)
        assertEquals("pdf:p=12;c=100-240", r.toString())
        assertEquals(r, PdfLocator.parse(r.toString()))
        assertEquals(PdfLocator.Range(0, 5, 5), PdfLocator.parse("pdf:p=0;c=5-5")) // empty range is still a range
    }

    @Test fun range_across_pages_carries_its_end_page() {
        val r = PdfLocator.Range(12, 100, 40, endPage = 13)
        assertTrue(r.spansPages)
        assertEquals("pdf:p=12;c=100-13:40", r.toString())
        assertEquals(r, PdfLocator.parse(r.toString()))
        // An end on a later page may be before the start char (it is another page's text).
        assertEquals(PdfLocator.Range(2, 900, 3, endPage = 5), PdfLocator.parse("pdf:p=2;c=900-5:3"))
        // An end page equal to the start page is the short form, written and read the same.
        assertEquals(PdfLocator.Range(4, 1, 9), PdfLocator.parse("pdf:p=4;c=1-4:9"))
        assertEquals("pdf:p=4;c=1-9", PdfLocator.parse("pdf:p=4;c=1-4:9").toString())
        for (s in listOf("pdf:p=4;c=1-3:9", "pdf:p=4;c=9-4:1", "pdf:p=4;c=1-x:9", "pdf:p=4;c=1-5:", "pdf:p=4;c=1-5:-2")) assertNull(PdfLocator.parse(s), s)
        assertFailsWith<IllegalArgumentException> { PdfLocator.Range(4, 1, 9, endPage = 3) }
    }

    @Test fun missing_view_keys_default_and_unknown_keys_are_ignored() {
        assertEquals(PdfLocator.Position(7), PdfLocator.parse("pdf:p=7"))
        assertEquals(PdfLocator.Position(7, 1.0, 0.0, 0.5), PdfLocator.parse("pdf:p=7;y=0.5;rot=90"))
        assertEquals(PdfLocator.Range(1, 2, 3), PdfLocator.parse("pdf:c=2-3;p=1;v=2"))
    }

    @Test fun malformed_strings_do_not_parse() {
        for (s in listOf("", "pdf:", "pdf:p=", "pdf:p=-1", "pdf:p=x", "pdf:z=1.0", "pdf:p=1;c=5", "pdf:p=1;c=9-3", "pdf:p=1;c=-3-4",
            "pdf:p=1;z=0", "pdf:p=1;z=NaN", "pdf:p=1;x=abc", "pdf:p=1;junk", "epubcfi(/6/4!/4/2/1:0)", "PDF:p=1")) {
            assertNull(PdfLocator.parse(s), s)
        }
        assertTrue(PdfLocator.isPdf("pdf:p=1"))
        assertFalse(PdfLocator.isPdf("epubcfi(/6/2)"))
    }

    @Test fun order_is_page_then_position_before_ranges_then_char() {
        val sorted = listOf(
            "pdf:p=0;z=1.0;x=0;y=0",
            "pdf:p=0;z=2.0;x=0.5;y=0",
            "pdf:p=0;z=1.0;x=0;y=0.5",
            "pdf:p=0;c=3-10",
            "pdf:p=0;c=3-12",
            "pdf:p=0;c=3-1:0", // same start, ends on the next page: after the ones that end on page 0
            "pdf:p=0;c=3-1:7",
            "pdf:p=0;c=40-41",
            "pdf:p=0;c=500-2:5",
            "pdf:p=1;c=0-1", // starts on page 1: after every range that starts on page 0, however far those run
            "pdf:p=2;c=0-1",
            "pdf:p=10;z=1.0;x=0;y=0", // numeric, not string, order of pages
            "pdf:p=10;c=0-5",
            "pdf:garbage",
        )
        assertEquals(sorted, sorted.reversed().sortedWith(PdfLocatorOrder))
        assertEquals(sorted, sorted.shuffled(kotlin.random.Random(7)).sortedWith(PdfLocatorOrder))
        assertEquals(0, PdfLocatorOrder.compare("pdf:x", "pdf:y"))
    }
}
