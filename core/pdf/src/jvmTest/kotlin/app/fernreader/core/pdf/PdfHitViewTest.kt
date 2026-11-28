package app.fernreader.core.pdf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** C-118 (5): the jump to a search hit puts the hit on screen, moving as little as it must. */
class PdfHitViewTest {
    private val sizes = List(10) { PdfSize(300f, 400f) }
    private fun onScreen(l: PdfLayout, v: Viewport, page: Int, rects: List<PdfRect>) {
        val b = PdfHitView.box(l, page, rects)!!.scaled(v.zoom)
        assertTrue(b.left >= v.x - 0.5f && b.right <= v.x + l.viewWidth + 0.5f && b.top >= v.y - 0.5f && b.bottom <= v.y + l.viewHeight + 0.5f, "$b in $v")
    }

    @Test fun the_box_maps_points_to_the_fitted_page() {
        val l = PdfLayout(PdfMode.PAGES, sizes, 600, 1000) // page fitted 600 x 800, top at 100
        val b = PdfHitView.box(l, 3, listOf(PdfRect(30f, 40f, 60f, 50f), PdfRect(10f, 52f, 40f, 62f)))!!
        assertEquals(PdfBox(20f, 180f, 120f, 224f), b)
    }

    @Test fun pages_mode_fitted_goes_to_the_page_fitted() {
        val l = PdfLayout(PdfMode.PAGES, sizes, 600, 1000)
        val hit = listOf(PdfRect(250f, 380f, 290f, 395f)) // bottom right corner
        val (v, p) = PdfHitView.viewport(l, Viewport(), 0, 7, hit)
        assertEquals(7, p)
        assertEquals(PdfPositions.pageTop(l, 7), v)
        onScreen(l, v, 7, hit)
    }

    @Test fun pages_mode_zoomed_keeps_the_zoom_and_pans_to_a_hit_off_screen() {
        val l = PdfLayout(PdfMode.PAGES, sizes, 600, 1000)
        val zoomed = PdfZoom.clamp(Viewport(2.5f, 0f, 0f), l.content(2), 600, 1000) // top left of page 2
        val hit = listOf(PdfRect(250f, 380f, 290f, 395f))
        val (v, p) = PdfHitView.viewport(l, zoomed, 2, 2, hit)
        assertEquals(2, p)
        assertEquals(2.5f, v.zoom)
        onScreen(l, v, 2, hit)
        // A hit already on screen does not move the view.
        val near = listOf(PdfRect(10f, 10f, 40f, 20f))
        assertEquals(zoomed, PdfHitView.viewport(l, zoomed, 2, 2, near).first)
    }

    @Test fun scroll_mode_scrolls_to_a_hit_off_screen_and_stays_for_one_on_screen() {
        val l = PdfLayout(PdfMode.SCROLL, sizes, 600, 1000, gap = 10f)
        val start = PdfPositions.pageTop(l, 0)
        val hit = listOf(PdfRect(20f, 300f, 120f, 312f))
        val (v, p) = PdfHitView.viewport(l, start, 0, 6, hit)
        assertEquals(6, p)
        assertEquals(1f, v.zoom)
        onScreen(l, v, 6, hit)
        assertEquals(6, l.currentPage(v, 0))
        val first = listOf(PdfRect(20f, 30f, 120f, 42f))
        assertEquals(start, PdfHitView.viewport(l, start, 0, 0, first).first)
    }

    @Test fun no_rects_goes_to_the_page() {
        val l = PdfLayout(PdfMode.SCROLL, sizes, 600, 1000)
        assertEquals(PdfPositions.pageTop(l, 4), PdfHitView.viewport(l, Viewport(), 0, 4, emptyList()).first)
    }
}
