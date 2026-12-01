package app.fernreader

import app.fernreader.OpenWithBack.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** F-013 / C-132 (8): Back after "Open with": straight back to the calling app, or through the library once the reader moved on. */
class OpenWithBackTest {
    @Test fun without_an_open_with_back_goes_to_the_library_and_then_the_system() {
        val b = OpenWithBack()
        b.openedInApp()
        assertEquals(Action.LIBRARY, b.leaveReader())
        assertNull(b.backFromLibrary())
    }

    @Test fun the_open_with_book_alone_returns_to_the_calling_app() {
        val cold = OpenWithBack().apply { openedFromIntent(cold = true) }
        assertEquals(Action.FINISH, cold.leaveReader())
        val warm = OpenWithBack().apply { openedFromIntent(cold = false) }
        assertEquals(Action.LIBRARY_AND_BACKGROUND, warm.leaveReader())
        // back in the app later: the library, as without an open-with
        warm.openedInApp()
        assertEquals(Action.LIBRARY, warm.leaveReader())
        assertNull(warm.backFromLibrary())
    }

    @Test fun after_a_tab_switch_back_goes_through_the_library_then_to_the_calling_app() {
        val cold = OpenWithBack().apply { openedFromIntent(cold = true); openedInApp() }
        assertEquals(Action.LIBRARY, cold.leaveReader())
        assertEquals(Action.FINISH, cold.backFromLibrary())
        val warm = OpenWithBack().apply { openedFromIntent(cold = false); openedInApp() }
        assertEquals(Action.LIBRARY, warm.leaveReader())
        assertEquals(Action.LIBRARY_AND_BACKGROUND, warm.backFromLibrary())
        assertNull(warm.backFromLibrary()) // done: the next Back on the library is the system's
    }

    @Test fun switching_back_to_the_open_with_book_still_goes_through_the_library() {
        val b = OpenWithBack().apply { openedFromIntent(cold = true); openedInApp(); openedInApp() }
        assertEquals(Action.LIBRARY, b.leaveReader())
        // a book opened from the library meanwhile changes nothing
        b.openedInApp()
        assertEquals(Action.LIBRARY, b.leaveReader())
        assertEquals(Action.FINISH, b.backFromLibrary())
    }

    @Test fun a_new_open_with_starts_over() {
        val b = OpenWithBack().apply { openedFromIntent(cold = true); openedInApp() }
        b.openedFromIntent(cold = false)
        assertEquals(Action.LIBRARY_AND_BACKGROUND, b.leaveReader())
    }
}
