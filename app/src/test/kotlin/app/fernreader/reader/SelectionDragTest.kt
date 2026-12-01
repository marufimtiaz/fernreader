package app.fernreader.reader

import app.fernreader.reader.SelectionDrag.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** C-132 (6): what the WebView reports as a selection drag (the page's edge auto-scroll follows it). */
class SelectionDragTest {
    @Test fun the_long_press_finger_moving_on_is_a_finger_drag_until_it_lifts() {
        val d = SelectionDrag()
        d.down(modeAlive = false)
        d.modeStarted() // the long press selected a word
        assertEquals(Kind.NONE, d.kind) // held still: no drag
        d.moved()
        assertEquals(Kind.FINGER, d.kind)
        assertTrue(d.changed()); assertFalse(d.changed())
        d.modeFinished(); d.modeStarted() // the WebView restarting its mode does not end it
        assertEquals(Kind.FINGER, d.kind)
        d.up()
        assertEquals(Kind.NONE, d.kind)
        assertTrue(d.changed())
    }

    @Test fun the_webviews_mode_restart_under_a_handle_drag_keeps_it() {
        val d = SelectionDrag()
        d.handle(long = true)
        d.modeFinished(); d.modeStarted(); d.modeGone()
        assertEquals(Kind.HANDLE, d.kind)
    }

    @Test fun a_pan_without_a_selection_is_no_drag() {
        val d = SelectionDrag()
        d.down(modeAlive = false); d.moved()
        assertEquals(Kind.NONE, d.kind)
    }

    @Test fun a_handle_drag_is_read_from_the_long_hide_and_ends_with_the_short_one() {
        val d = SelectionDrag()
        d.handle(long = true)
        assertEquals(Kind.HANDLE, d.kind)
        d.handle(long = false)
        assertEquals(Kind.NONE, d.kind)
    }

    @Test fun a_handle_drag_ends_with_the_mode_or_a_finger_on_the_page() {
        val d = SelectionDrag()
        d.handle(long = true); d.modeFinished()
        assertEquals(Kind.HANDLE, d.kind) // a restart may follow
        d.modeGone()
        assertEquals(Kind.NONE, d.kind)
        d.handle(long = true); d.down(modeAlive = true)
        assertEquals(Kind.NONE, d.kind)
        // the page panned with the selection (its finger down): a scroll hide, not a handle
        d.handle(long = true)
        assertEquals(Kind.NONE, d.kind)
    }
}
