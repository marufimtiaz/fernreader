package app.fernreader.core.pdf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** C-132 (5): a followed link lands at its destination's position on the page, with a sensible zoom; C-132 (6): edge speed. */
class PdfLinkViewTest {
    private val sizes = List(10) { PdfSize(300f, 400f) }
    private val margin = 20f

    /** The destination point (PDF points of [page]) in view px under [v]. */
    private fun onView(l: PdfLayout, v: Viewport, page: Int, x: Float, y: Float): Pair<Float, Float> {
        val r = l.pageRect(page); val s = l.sizes[page]
        return ((r.left + x * r.width / s.width) * v.zoom - v.x) to ((r.top + y * r.height / s.height) * v.zoom - v.y)
    }

    // ---- from PDFium ----

    @Test fun xyz_flips_y_and_drops_what_is_not_given() {
        val d = PdfDest.fromPdfium(4, 1, FloatArray(3), 400f, hasX = true, hasY = true, hasZoom = false, x = 30f, y = 300f, zoom = 2f)
        assertEquals(PdfDest(4, PdfDest.Kind.XYZ, left = 30f, top = 100f), d)
        val onlyY = PdfDest.fromPdfium(4, 1, FloatArray(3), 400f, hasX = false, hasY = true, hasZoom = true, x = 0f, y = 250f, zoom = 1.5f)
        assertEquals(PdfDest(4, PdfDest.Kind.XYZ, top = 150f, zoom = 1.5f), onlyY)
        val zeroZoom = PdfDest.fromPdfium(4, 1, FloatArray(3), 400f, hasY = true, hasZoom = true, y = 250f, zoom = 0f)
        assertNull(zeroZoom.zoom, "zoom 0 means unchanged")
    }

    @Test fun fit_kinds_and_their_params() {
        assertEquals(PdfDest(1, PdfDest.Kind.FIT), PdfDest.fromPdfium(1, 2, FloatArray(0), 400f))
        assertEquals(PdfDest(1, PdfDest.Kind.FIT_H, top = 80f), PdfDest.fromPdfium(1, 3, floatArrayOf(320f), 400f))
        assertEquals(PdfDest(1, PdfDest.Kind.FIT_H), PdfDest.fromPdfium(1, 3, floatArrayOf(0f), 400f), "a null top (0) is not the page's bottom")
        assertEquals(PdfDest(1, PdfDest.Kind.FIT_V, left = 40f), PdfDest.fromPdfium(1, 4, floatArrayOf(40f), 400f))
        assertEquals(PdfDest(1, PdfDest.Kind.FIT_R, left = 10f, top = 100f, right = 110f, bottom = 200f), PdfDest.fromPdfium(1, 5, floatArrayOf(10f, 200f, 110f, 300f), 400f))
        assertEquals(PdfDest(1, PdfDest.Kind.FIT), PdfDest.fromPdfium(1, 5, floatArrayOf(10f, 200f, 10f, 300f), 400f), "an empty rect fits the page")
        assertEquals(PdfDest(1, PdfDest.Kind.FIT_B), PdfDest.fromPdfium(1, 6, FloatArray(0), 400f))
        assertEquals(PdfDest(1, PdfDest.Kind.FIT_BH, top = 50f), PdfDest.fromPdfium(1, 7, floatArrayOf(350f), 400f))
        assertEquals(PdfDest(1, PdfDest.Kind.FIT_BV, left = 5f), PdfDest.fromPdfium(1, 8, floatArrayOf(5f), 400f))
        assertEquals(PdfDest(1, PdfDest.Kind.UNKNOWN), PdfDest.fromPdfium(1, 0, FloatArray(0), 400f))
    }

    // ---- Scroll mode ----

    @Test fun scroll_mode_puts_the_destination_near_the_top_not_the_page_top() {
        val l = PdfLayout(PdfMode.SCROLL, sizes, 600, 1000, gap = 10f)
        val (v, p) = PdfLinkView.viewport(l, PdfPositions.pageTop(l, 0), PdfDest(6, PdfDest.Kind.XYZ, top = 250f), margin)
        assertEquals(6, p)
        assertEquals(1f, v.zoom)
        val (_, y) = onView(l, v, 6, 0f, 250f)
        assertEquals(margin, y, 0.5f)
        assertTrue(v.y > PdfPositions.pageTop(l, 6).y, "below the page's top")
    }

    @Test fun scroll_mode_zoomed_keeps_the_zoom_and_pans_to_the_point() {
        val l = PdfLayout(PdfMode.SCROLL, sizes, 600, 1000, gap = 10f)
        val zoomed = PdfZoom.clamp(Viewport(2f, 0f, 0f), l.content(0), 600, 1000)
        val (v, _) = PdfLinkView.viewport(l, zoomed, PdfDest(3, PdfDest.Kind.XYZ, left = 100f, top = 300f), margin)
        assertEquals(2f, v.zoom)
        val (x, y) = onView(l, v, 3, 100f, 300f)
        assertEquals(margin, y, 0.5f)
        assertEquals(margin, x, 0.5f)
    }

    @Test fun xyz_without_a_left_keeps_the_horizontal_position() {
        val l = PdfLayout(PdfMode.SCROLL, sizes, 600, 1000)
        val zoomed = PdfZoom.clamp(Viewport(2f, 300f, 0f), l.content(0), 600, 1000)
        val (v, _) = PdfLinkView.viewport(l, zoomed, PdfDest(3, PdfDest.Kind.XYZ, top = 100f), margin)
        assertEquals(300f, v.x)
    }

    @Test fun xyz_zoom_of_the_file_is_not_used() {
        val l = PdfLayout(PdfMode.SCROLL, sizes, 600, 1000)
        val (v, _) = PdfLinkView.viewport(l, PdfPositions.pageTop(l, 0), PdfDest(3, PdfDest.Kind.XYZ, top = 100f, zoom = 4f), margin)
        assertEquals(1f, v.zoom)
    }

    @Test fun the_last_page_lands_as_close_as_the_content_allows() {
        val l = PdfLayout(PdfMode.SCROLL, sizes, 600, 1000)
        val (v, _) = PdfLinkView.viewport(l, Viewport(), PdfDest(9, PdfDest.Kind.XYZ, top = 390f), margin)
        assertEquals(l.contentHeight - 1000f, v.y, 0.5f)
    }

    @Test fun fit_h_goes_back_to_fit_and_puts_its_top_near_the_top() {
        val l = PdfLayout(PdfMode.SCROLL, sizes, 600, 1000)
        val zoomed = PdfZoom.clamp(Viewport(3f, 100f, 0f), l.content(0), 600, 1000)
        val (v, _) = PdfLinkView.viewport(l, zoomed, PdfDest(2, PdfDest.Kind.FIT_H, top = 200f), margin)
        assertEquals(1f, v.zoom)
        assertEquals(margin, onView(l, v, 2, 0f, 200f).second, 0.5f)
    }

    @Test fun fit_without_coordinates_is_the_page_top_fitted() {
        val l = PdfLayout(PdfMode.SCROLL, sizes, 600, 1000)
        val zoomed = PdfZoom.clamp(Viewport(2f, 100f, 0f), l.content(0), 600, 1000)
        assertEquals(PdfPositions.pageTop(l, 5), PdfLinkView.viewport(l, zoomed, PdfDest(5, PdfDest.Kind.FIT), margin).first)
    }

    // ---- Pages mode ----

    @Test fun pages_mode_fitted_stays_fitted_and_shows_the_whole_page() {
        val l = PdfLayout(PdfMode.PAGES, sizes, 600, 1000)
        val (v, p) = PdfLinkView.viewport(l, PdfPositions.pageTop(l, 0), PdfDest(7, PdfDest.Kind.XYZ, left = 20f, top = 300f), margin)
        assertEquals(7, p)
        assertEquals(PdfPositions.pageTop(l, 7), v)
        val (x, y) = onView(l, v, 7, 20f, 300f)
        assertTrue(x in 0f..600f && y in 0f..1000f, "the point is on screen")
    }

    @Test fun pages_mode_zoomed_keeps_the_zoom_and_shows_the_point_at_the_top_left() {
        val l = PdfLayout(PdfMode.PAGES, sizes, 600, 1000)
        val zoomed = PdfZoom.clamp(Viewport(2.5f, 0f, 0f), l.content(2), 600, 1000)
        val (v, p) = PdfLinkView.viewport(l, zoomed, PdfDest(5, PdfDest.Kind.XYZ, left = 100f, top = 200f), margin)
        assertEquals(5, p)
        assertEquals(2.5f, v.zoom)
        val (x, y) = onView(l, v, 5, 100f, 200f)
        assertEquals(margin, x, 0.5f)
        assertEquals(margin, y, 0.5f)
    }

    @Test fun fit_r_zooms_to_the_rectangle_and_centres_it() {
        val l = PdfLayout(PdfMode.PAGES, sizes, 600, 1000) // fitted: 2 px per point
        val (v, _) = PdfLinkView.viewport(l, Viewport(), PdfDest(1, PdfDest.Kind.FIT_R, left = 50f, top = 100f, right = 150f, bottom = 150f), margin)
        assertEquals(3f, v.zoom, 0.001f) // 100 pt = 200 px wide at fit: 600 / 200
        val (cx, cy) = onView(l, v, 1, 100f, 125f)
        assertEquals(300f, cx, 0.5f)
        assertEquals(500f, cy, 0.5f)
        // A tiny rect is capped at the largest zoom.
        val tiny = PdfLinkView.viewport(l, Viewport(), PdfDest(1, PdfDest.Kind.FIT_R, left = 50f, top = 100f, right = 52f, bottom = 101f), margin).first
        assertEquals(PdfZoom.MAX, tiny.zoom)
    }

    @Test fun a_page_out_of_range_is_clamped() {
        val l = PdfLayout(PdfMode.PAGES, sizes, 600, 1000)
        assertEquals(9, PdfLinkView.viewport(l, Viewport(), PdfDest(42, PdfDest.Kind.FIT), margin).second)
    }

    // ---- C-132 (6) edge auto-scroll ----

    @Test fun edge_speed_is_zero_in_the_middle_and_grows_into_each_zone() {
        val s = { y: Float -> EdgeScroll.speed(y, 0f, 1000f, 100f, 2000f) }
        assertEquals(0f, s(100f)); assertEquals(0f, s(500f)); assertEquals(0f, s(900f))
        assertEquals(-1000f, s(50f), 0.01f)
        assertEquals(-2000f, s(0f), 0.01f)
        assertEquals(-2000f, s(-40f), 0.01f) // past the edge: full speed, no more
        assertEquals(500f, s(925f), 0.01f)
        assertEquals(2000f, s(1000f), 0.01f)
        assertEquals(2000f, s(1100f), 0.01f)
        assertTrue(s(960f) > s(940f), "deeper is faster")
    }

    @Test fun edge_speed_is_zero_when_the_area_is_too_small_for_two_zones() {
        assertEquals(0f, EdgeScroll.speed(10f, 0f, 150f, 100f, 2000f))
        assertEquals(0f, EdgeScroll.speed(10f, 0f, 1000f, 0f, 2000f))
    }
}
