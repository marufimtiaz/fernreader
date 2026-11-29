package app.fernreader.reader

import app.fernreader.reader.bridge.FromWeb
import kotlin.test.Test
import kotlin.test.assertEquals

/** C-121: the stored progress is 1 once the reader shows the book's last page ("Finished" in the library). */
class ReadToEndTest {
    private fun at(section: Int, page: Int, pages: Int, fraction: Double) =
        FromWeb.Relocate(sessionId = "s", cfi = "epubcfi(/6/2!/4)", fraction = fraction, sectionIndex = section, page = page, pages = pages)

    @Test fun last_page_of_the_last_section_is_the_end() = assertEquals(1.0, storedFraction(at(4, 7, 7, 0.993), sections = 5))
    @Test fun earlier_pages_keep_their_fraction() {
        assertEquals(0.98, storedFraction(at(4, 6, 7, 0.98), sections = 5))
        assertEquals(0.7, storedFraction(at(3, 9, 9, 0.7), sections = 5)) // the last page of another section
    }
    @Test fun scrolled_mode_and_unknown_sections_keep_their_fraction() {
        assertEquals(0.99, storedFraction(at(4, 0, 0, 0.99), sections = 5))
        assertEquals(0.99, storedFraction(at(0, 1, 1, 0.99), sections = 0))
    }
}
