package app.fernreader.core.pdf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** C-118 (2): page layout, zoom and pan, tiles, positions and progress of the PDF page view. */
class PdfGeometryTest {
    private val portrait = PdfSize(300f, 400f)
    private val landscape = PdfSize(400f, 300f)
    private fun pages(n: Int, s: PdfSize = portrait) = List(n) { s }
    private fun near(expected: Float, actual: Float, eps: Float = 0.01f) = assertTrue(kotlin.math.abs(expected - actual) <= eps, "expected $expected, got $actual")

    // ---- layout ----

    @Test fun pages_mode_fits_the_whole_page_and_centres_it() {
        val l = PdfLayout(PdfMode.PAGES, listOf(portrait, landscape), 1000, 2000)
        val p = l.pageRect(0) // width-limited: 1000 x 1333
        near(0f, p.left); near(1000f, p.right); near(1333.33f, p.height); near((2000 - 1333.33f) / 2, p.top)
        val q = l.pageRect(1) // 1000 x 750
        near(750f, q.height); near(625f, q.top)
        val tall = PdfLayout(PdfMode.PAGES, listOf(PdfSize(100f, 1000f)), 1000, 2000).pageRect(0) // height-limited
        near(200f, tall.width); near(400f, tall.left); near(0f, tall.top); near(2000f, tall.bottom)
        assertEquals(200 to 2000, PdfLayout(PdfMode.PAGES, listOf(PdfSize(100f, 1000f)), 1000, 2000).bitmapSize(0))
    }

    @Test fun scroll_mode_stacks_width_fitted_pages_with_gaps() {
        val l = PdfLayout(PdfMode.SCROLL, listOf(portrait, landscape, portrait), 900, 1600, gap = 10f)
        near(1200f, l.pageRect(0).height); near(1210f, l.pageRect(1).top); near(675f, l.pageRect(1).height)
        near(1895f, l.pageRect(2).top); near(1895f + 1200f, l.contentHeight)
        assertEquals(0, l.pageAt(0f)); assertEquals(0, l.pageAt(1205f)) // the gap belongs to the page above
        assertEquals(1, l.pageAt(1210f)); assertEquals(2, l.pageAt(99_999f))
        assertEquals(0..1, l.visiblePages(Viewport(1f, 0f, 0f), 0)) // 0..1600 reaches page 1 (1210..1885)
        assertEquals(1..2, l.visiblePages(Viewport(1f, 0f, 1500f), 0))
        assertEquals(0..0, l.visiblePages(Viewport(2f, 0f, 0f), 0), "zoomed 2x: 0..800 of the strip")
        assertEquals(1, l.currentPage(Viewport(1f, 0f, 900f), 0), "the page under the middle of the view")
    }

    // ---- zoom and pan ----

    @Test fun clamp_centres_a_small_content_and_bounds_a_large_one() {
        val l = PdfLayout(PdfMode.PAGES, listOf(portrait), 1000, 2000)
        val c = l.content(0)
        val fit = PdfZoom.clamp(Viewport(1f, 123f, 456f), c, 1000, 2000)
        assertEquals(Viewport(1f, 0f, 0f), fit, "at fit nothing pans: the page stays centred")
        val z = PdfZoom.clamp(Viewport(3f, -50f, 99_999f), c, 1000, 2000)
        near(0f, z.x); near(c.bottom * 3 - 2000, z.y)
        assertEquals(PdfZoom.MAX, PdfZoom.clamp(Viewport(9f), c, 1000, 2000).zoom)
        assertEquals(PdfZoom.MIN, PdfZoom.clamp(Viewport(0.2f), c, 1000, 2000).zoom)
    }

    @Test fun zoom_keeps_the_point_under_the_fingers_and_double_tap_toggles() {
        val l = PdfLayout(PdfMode.PAGES, listOf(portrait), 1000, 2000)
        val c = l.content(0)
        val fit = PdfZoom.clamp(Viewport(), c, 1000, 2000)
        val z = PdfZoom.zoomAt(fit, 2f, 400f, 900f, c, 1000, 2000)
        near(2f, z.zoom)
        // content point under (400, 900) before: (400, 900); after: ((z.x + 400) / 2, (z.y + 900) / 2)
        near(400f, (z.x + 400f) / 2f); near(900f, (z.y + 900f) / 2f)
        val d = PdfZoom.doubleTap(fit, 400f, 900f, c, 1000, 2000)
        near(PdfZoom.DOUBLE_TAP, d.zoom); assertTrue(PdfZoom.isZoomed(d))
        near(400f, (d.x + 400f) / d.zoom, 0.5f); near(900f, (d.y + 900f) / d.zoom, 0.5f)
        assertEquals(fit, PdfZoom.doubleTap(d, 10f, 10f, c, 1000, 2000), "a second double tap fits the page again")
        val panned = PdfZoom.pan(d, -10_000f, 30f, c, 1000, 2000)
        near(0f, panned.x); near(d.y + 30f, panned.y)
    }

    @Test fun scroll_zoom_applies_to_the_whole_strip() {
        val l = PdfLayout(PdfMode.SCROLL, pages(10), 1000, 2000, gap = 8f)
        val c = l.content(0)
        val v = PdfZoom.zoomAt(Viewport(1f, 0f, 5000f), 1.5f, 500f, 1000f, c, 1000, 2000)
        // scrolling down keeps the zoom and the horizontal place
        val down = PdfZoom.pan(v, 0f, 4000f, c, 1000, 2000)
        assertEquals(v.zoom, down.zoom); assertEquals(v.x, down.x); near(v.y + 4000f, down.y)
        val end = PdfZoom.pan(v, 0f, 1e9f, c, 1000, 2000)
        near(l.contentHeight * 1.5f - 2000f, end.y)
    }

    // ---- tiles ----

    @Test fun a_tile_is_at_most_the_view_and_names_its_place_in_the_zoomed_page() {
        val l = PdfLayout(PdfMode.PAGES, listOf(portrait), 1080, 2400)
        val c = l.content(0)
        val v = PdfZoom.zoomAt(PdfZoom.clamp(Viewport(), c, 1080, 2400), 5f, 540f, 1200f, c, 1080, 2400)
        val t = assertNotNull(l.tile(0, v))
        assertTrue(t.width <= 1080 && t.height <= 2400, "$t")
        assertEquals(1080 * 5, t.drawWidth)
        val r = l.pageRect(0).scaled(5f)
        assertEquals(kotlin.math.floor(v.x - r.left).toInt(), t.left)
        assertEquals(kotlin.math.floor(v.y - r.top).toInt(), t.top)
        val s = PdfLayout(PdfMode.SCROLL, pages(5), 1000, 2000, 8f)
        assertNull(s.tile(4, Viewport(1f, 0f, 0f)), "an off-screen page has no tile")
        val split = Viewport(2f, 500f, s.pageRect(1).top * 2 - 600f) // the view spans pages 0 and 1
        // page 0 shows its last 600 - 16 px (the zoomed gap is 16 px), page 1 its first 1400
        assertTrue(assertNotNull(s.tile(0, split)).height in 584..585, "${s.tile(0, split)}")
        assertTrue(assertNotNull(s.tile(1, split)).height in 1400..1401, "${s.tile(1, split)}")
    }

    // ---- positions ----

    @Test fun a_position_round_trips_in_both_modes() {
        for (mode in PdfMode.entries) {
            val l = PdfLayout(mode, listOf(portrait, landscape, portrait, portrait), 1080, 2400, gap = 8f)
            val page = 2
            val c = l.content(page)
            val start = PdfPositions.pageTop(l, page)
            val v = PdfZoom.pan(PdfZoom.zoomAt(start, 2.2f, 300f, 700f, c, 1080, 2400), 120f, 340f, c, 1080, 2400)
            val pos = PdfPositions.of(l, v, page)
            val (p2, v2) = PdfPositions.viewport(l, PdfLocator.parse(pos.toString()) as PdfLocator.Position)
            assertEquals(pos.page, p2, "$mode $pos")
            near(v.zoom, v2.zoom, 0.001f); near(v.x, v2.x, 0.5f); near(v.y, v2.y, 0.5f)
        }
    }

    @Test fun a_position_holds_on_another_screen_size_and_a_bad_one_is_clamped() {
        val a = PdfLayout(PdfMode.SCROLL, pages(6), 1080, 2400, 8f)
        val v = PdfPositions.pageTop(a, 3, zoom = 2f).let { PdfZoom.pan(it, 200f, 500f, a.content(3), 1080, 2400) }
        val pos = PdfPositions.of(a, v, 3)
        val b = PdfLayout(PdfMode.SCROLL, pages(6), 720, 1600, 8f)
        val (p, w) = PdfPositions.viewport(b, pos)
        assertEquals(pos.page, b.currentPage(w, p))
        near((v.x / v.zoom) / 1080f, (w.x / w.zoom) / 720f, 0.001f)
        val (bp, bv) = PdfPositions.viewport(b, PdfLocator.Position(99, zoom = 40.0, x = -3.0, y = 7.0))
        assertEquals(5, bp); assertEquals(PdfZoom.MAX, bv.zoom)
        assertEquals(PdfZoom.clamp(bv, b.content(5), 720, 1600), bv)
    }

    @Test fun pages_mode_position_of_a_fitted_page_is_its_page_at_zoom_1() {
        val l = PdfLayout(PdfMode.PAGES, pages(3), 1080, 2400)
        val pos = PdfPositions.of(l, PdfPositions.pageTop(l, 1), 1)
        assertEquals(1, pos.page); assertEquals(1.0, pos.zoom); assertEquals(0.0, pos.x)
    }

    // ---- progress and outline ----

    @Test fun progress_fraction_and_the_slider_mapping_agree() {
        assertEquals(0.0, PdfProgress.fraction(0, 1)); assertEquals(1.0, PdfProgress.fraction(9, 10))
        for (n in listOf(1, 2, 3, 10, 374)) {
            val sizes = PdfProgress.sectionSizes(n)
            assertEquals(n, sizes.size)
            for (page in 0 until n) assertEquals(page, PdfProgress.pageAt(PdfProgress.fraction(page, n), n))
            // the controller's section at a fraction: the first whose cumulative size passes fraction * total
            val total = sizes.sum().toDouble()
            for (k in 0..200) {
                val f = k / 200.0
                var acc = 0.0; var section = n - 1
                for ((i, s) in sizes.withIndex()) { acc += s; if (f * total < acc) { section = i; break } }
                assertEquals(PdfProgress.pageAt(f, n), section, "n=$n f=$f")
            }
        }
    }

    @Test fun the_outline_flattens_in_reading_order_with_depths() {
        val tree = listOf(
            PdfOutlineItem(" Part I ", 0, listOf(PdfOutlineItem("Chapter 1", 1), PdfOutlineItem("Chapter 2", 3, listOf(PdfOutlineItem("2.1", 4))))),
            PdfOutlineItem("Nowhere", -1),
        )
        assertEquals(
            listOf(PdfOutlineEntry("Part I", 0, 0), PdfOutlineEntry("Chapter 1", 1, 1), PdfOutlineEntry("Chapter 2", 3, 1), PdfOutlineEntry("2.1", 4, 2), PdfOutlineEntry("Nowhere", -1, 0)),
            tree.flatten(),
        )
        assertEquals(emptyList(), emptyList<PdfOutlineItem>().flatten())
    }

    @Test fun test_pdfs_can_carry_an_outline_and_an_annotation() {
        val s = TestPdfs.bytes(pages = 3, outline = listOf(PdfOutlineItem("A", 0, listOf(PdfOutlineItem("B", 2)))), annotation = true).decodeToString()
        assertTrue("/Outlines" in s && "/Title (B)" in s && "/Subtype /Square" in s, s)
    }
}
