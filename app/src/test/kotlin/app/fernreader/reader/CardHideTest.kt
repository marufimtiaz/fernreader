package app.fernreader.reader

import android.view.ActionMode
import org.junit.Assert.assertEquals
import org.junit.Test

/** C-126: the WebView's action-mode hides as the selection card's: long hides hold, the short "show again soon" shows now. */
class CardHideTest {
    private val default = 2_000L

    @Test fun the_show_delay_after_a_drag_or_scroll_shows_at_once() {
        assertEquals(0L, cardHideMs(300, default))
        assertEquals(0L, cardHideMs(1, default))
        assertEquals(0L, cardHideMs(default - 1, default))
    }

    @Test fun zero_and_negative_show_at_once() {
        assertEquals(0L, cardHideMs(0, default))
        assertEquals(0L, cardHideMs(-5, default))
    }

    @Test fun the_hide_while_dragging_or_scrolling_holds() {
        assertEquals(default, cardHideMs(default, default))
        assertEquals(default, cardHideMs(ActionMode.DEFAULT_HIDE_DURATION.toLong(), default))
        assertEquals(2_500L, cardHideMs(2_500, default))
    }

    @Test fun a_longer_hide_is_cut_to_the_limit() {
        assertEquals(MAX_HIDE, cardHideMs(60_000, default))
    }
}
