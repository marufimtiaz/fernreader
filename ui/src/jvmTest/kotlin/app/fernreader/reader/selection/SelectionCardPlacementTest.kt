package app.fernreader.reader.selection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** C-124 (1): the card above the selection, below it when there is no room above, always inside the bounds. */
class SelectionCardPlacementTest {
    private val screen = WindowRect(0, 80, 1080, 2300) // below the status bar, above the navigation bar
    private val w = 900; private val h = 300; private val ph = 24; private val gap = 10; private val margin = 20; private val inset = 60

    private fun place(sel: WindowRect, belowGap: Int = 50, cardW: Int = w, cardH: Int = h, bounds: WindowRect = screen) =
        placeSelectionCard(CardAnchor(sel, belowGap), cardW, cardH, ph, gap, margin, inset, bounds)

    private fun overlaps(p: CardPlacement, sel: WindowRect, cardH: Int = h) = p.y < sel.bottom && p.y + cardH > sel.top

    @Test fun above_the_selection_when_there_is_room_with_the_pointer_under_its_centre() {
        val sel = WindowRect(400, 1000, 600, 1050)
        val p = place(sel)
        assertTrue(p.above)
        assertEquals(1000 - gap - ph - h, p.y)
        assertEquals(500 - w / 2, p.x) // centred on the selection
        assertEquals(500, p.x + p.pointerX)
        assertFalse(overlaps(p, sel))
    }

    @Test fun below_the_selection_and_its_handles_when_there_is_no_room_above() {
        val sel = WindowRect(400, 150, 600, 200) // near the top of the page
        val p = place(sel)
        assertFalse(p.above)
        assertEquals(200 + 50 + gap + ph, p.y) // clear of the handles under the text
        assertFalse(overlaps(p, sel))
    }

    @Test fun exactly_enough_room_above_stays_above() {
        val top = screen.top + margin + h + ph + gap
        assertTrue(place(WindowRect(400, top, 600, top + 40)).above)
        assertFalse(place(WindowRect(400, top - 1, 600, top + 40)).above)
    }

    @Test fun clamped_inside_the_left_and_right_edges_with_the_pointer_still_at_the_selection_where_it_can() {
        val left = place(WindowRect(0, 1000, 60, 1050))
        assertEquals(margin, left.x)
        assertEquals(inset, left.pointerX) // as far left as the rounded corner allows
        val right = place(WindowRect(1000, 1000, 1080, 1050))
        assertEquals(1080 - margin - w, right.x)
        assertEquals(w - inset, right.pointerX)
    }

    @Test fun a_card_wider_than_the_room_starts_at_the_margin() {
        val p = place(WindowRect(400, 1000, 600, 1050), cardW = 1200)
        assertEquals(margin, p.x)
    }

    @Test fun a_selection_taller_than_the_room_puts_the_card_inside_the_bounds_on_the_roomier_side() {
        val sel = WindowRect(0, 300, 1080, 2250) // more room above (300 - 100) than below (2280 - 2300)
        val p = place(sel)
        assertTrue(p.above)
        assertTrue(p.y >= screen.top + margin && p.y + h <= screen.bottom - margin)
        val low = place(WindowRect(0, 100, 1080, 1700))
        assertFalse(low.above)
        assertTrue(low.y >= screen.top + margin && low.y + h <= screen.bottom - margin, "inside: ${low.y}")
    }

    @Test fun a_selection_running_off_the_top_of_the_screen_gets_the_card_below() {
        val p = place(WindowRect(100, -400, 900, 400))
        assertFalse(p.above)
        assertEquals(400 + 50 + gap + ph, p.y)
    }

    @Test fun the_model_shows_and_hides_and_reads_the_apps_when_it_opens() {
        var reads = 0
        val m = SelectionCardModel(apps = { reads++; listOf(TextAppAction("a/b", "Translate")) })
        assertFalse(m.shown)
        m.show(CardAnchor(WindowRect(0, 0, 10, 10)))
        m.show(CardAnchor(WindowRect(0, 20, 10, 30))) // moved: the same list
        assertEquals(1, reads)
        assertEquals(20, m.ui.value!!.anchor.text.top)
        m.hide()
        assertFalse(m.shown)
        m.show(CardAnchor(WindowRect(0, 0, 10, 10)))
        assertEquals(2, reads)
    }
}
