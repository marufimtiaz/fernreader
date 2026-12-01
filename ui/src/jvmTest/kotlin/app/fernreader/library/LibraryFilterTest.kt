package app.fernreader.library

import app.fernreader.core.data.BookActivity
import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.LibraryBook
import app.fernreader.core.data.SettingsPort
import app.fernreader.core.data.SettingsStore
import app.fernreader.core.library.ScanState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** C-121: the library's filters: each group alone and combined, the count, clearing, saving, search and folder views. */
class LibraryFilterTest {
    private val root = "/storage/emulated/0"
    private fun book(id: String, dir: String = "Books", format: String = BookFormat.EPUB, opened: Long? = null) =
        LibraryBook(id, id, listOf("A"), "auto", null, 1, opened, id, "a", "$root/$dir/$id.$format", listOf("$root/$dir/$id.$format"), format = format)

    // epub: new (never opened), half (reading), done (finished), opened0 (opened, still at 0), marked (highlights + bookmark)
    // pdf: paper (reading, bookmarked), report (finished, a note), scan (never opened)
    private val books = listOf(
        book("new"), book("half", opened = 5), book("done", opened = 6), book("opened0", opened = 7), book("marked", "Other", opened = 8),
        book("paper", format = BookFormat.PDF, opened = 9), book("report", "Other", format = BookFormat.PDF, opened = 10), book("scan", format = BookFormat.PDF),
    )
    private val activity = mapOf(
        "half" to BookActivity(0.5), "done" to BookActivity(1.0), "opened0" to BookActivity(0.0),
        "marked" to BookActivity(0.3, annotated = true, bookmarked = true),
        "paper" to BookActivity(0.2, bookmarked = true), "report" to BookActivity(1.0, annotated = true),
    )
    private val facts = activity.mapValues { BookFacts.of(it.value) }

    private fun ids(f: LibraryFilter, from: List<LibraryBook> = books) = LibraryState.filter(from, f, facts).map { it.id }.toSet()

    @Test fun no_choice_filters_nothing() = assertEquals(books.map { it.id }.toSet(), ids(LibraryFilter()))

    @Test fun format_alone() {
        assertEquals(setOf("new", "half", "done", "opened0", "marked"), ids(LibraryFilter(formats = setOf(FormatFilter.EPUB))))
        assertEquals(setOf("paper", "report", "scan"), ids(LibraryFilter(formats = setOf(FormatFilter.PDF))))
        assertEquals(books.map { it.id }.toSet(), ids(LibraryFilter(formats = setOf(FormatFilter.EPUB, FormatFilter.PDF)))) // alternatives
    }

    /** C-131: MOBI/AZW3 and FB2 are their own choices, alternatives with EPUB and PDF like those two. */
    @Test fun mobi_and_fb2_formats() {
        val more = books + book("voyage", format = BookFormat.MOBI) + book("atlas", format = BookFormat.MOBI, opened = 11) + book("tale", format = BookFormat.FB2)
        assertEquals(setOf("voyage", "atlas"), ids(LibraryFilter(formats = setOf(FormatFilter.MOBI)), more))
        assertEquals(setOf("tale"), ids(LibraryFilter(formats = setOf(FormatFilter.FB2)), more))
        assertEquals(setOf("voyage", "atlas", "tale", "paper", "report", "scan"), ids(LibraryFilter(formats = setOf(FormatFilter.MOBI, FormatFilter.FB2, FormatFilter.PDF)), more))
        assertEquals(setOf("voyage", "atlas", "tale"), ids(LibraryFilter(formats = setOf(FormatFilter.MOBI, FormatFilter.FB2), progress = setOf(ProgressFilter.NOT_STARTED)), more))
        assertEquals(emptySet(), ids(LibraryFilter(formats = setOf(FormatFilter.MOBI, FormatFilter.FB2), progress = setOf(ProgressFilter.READING)), more))
        assertEquals(LibraryFilter(formats = setOf(FormatFilter.MOBI, FormatFilter.FB2)), LibraryFilter.decode(LibraryFilter(formats = setOf(FormatFilter.MOBI, FormatFilter.FB2)).encode()))
        assertEquals(listOf("EPUB", "PDF", "MOBI/AZW3", "FB2"), FormatFilter.entries.map { app.fernreader.ui.Copy.formatName(it) })
    }

    @Test fun progress_alone() {
        assertEquals(setOf("new", "opened0", "scan"), ids(LibraryFilter(progress = setOf(ProgressFilter.NOT_STARTED)))) // never opened or at 0
        assertEquals(setOf("half", "marked", "paper"), ids(LibraryFilter(progress = setOf(ProgressFilter.READING))))
        assertEquals(setOf("done", "report"), ids(LibraryFilter(progress = setOf(ProgressFilter.FINISHED))))
        assertEquals(setOf("half", "marked", "paper", "done", "report"), ids(LibraryFilter(progress = setOf(ProgressFilter.READING, ProgressFilter.FINISHED))))
    }

    @Test fun highlights_and_bookmarked_alone() {
        assertEquals(setOf("marked", "report"), ids(LibraryFilter(highlights = true))) // highlights or notes
        assertEquals(setOf("marked", "paper"), ids(LibraryFilter(bookmarked = true)))
    }

    @Test fun groups_combine() {
        assertEquals(setOf("paper"), ids(LibraryFilter(formats = setOf(FormatFilter.PDF), progress = setOf(ProgressFilter.READING))))
        assertEquals(setOf("report"), ids(LibraryFilter(formats = setOf(FormatFilter.PDF), highlights = true)))
        assertEquals(setOf("marked"), ids(LibraryFilter(highlights = true, bookmarked = true)))
        assertEquals(setOf("marked", "paper"), ids(LibraryFilter(progress = setOf(ProgressFilter.READING), bookmarked = true)))
        assertEquals(emptySet(), ids(LibraryFilter(formats = setOf(FormatFilter.EPUB), progress = setOf(ProgressFilter.FINISHED), bookmarked = true)))
    }

    @Test fun progress_of_a_fraction() {
        assertEquals(ProgressFilter.NOT_STARTED, ProgressFilter.of(0.0))
        assertEquals(ProgressFilter.READING, ProgressFilter.of(0.0001))
        assertEquals(ProgressFilter.READING, ProgressFilter.of(0.999))
        assertEquals(ProgressFilter.FINISHED, ProgressFilter.of(1.0))
    }

    @Test fun count_is_the_choices_made() {
        assertEquals(0, LibraryFilter().count)
        assertFalse(LibraryFilter().active)
        assertEquals(4, LibraryFilter(setOf(FormatFilter.PDF), setOf(ProgressFilter.READING, ProgressFilter.FINISHED), highlights = true).count)
        assertEquals(1, LibraryFilter(bookmarked = true).count)
        assertEquals(LibraryFilter(formats = setOf(FormatFilter.PDF)), LibraryFilter().toggle(FormatFilter.PDF))
        assertEquals(LibraryFilter(), LibraryFilter().toggle(ProgressFilter.READING).toggle(ProgressFilter.READING))
    }

    @Test fun saved_form_round_trips() {
        val all = LibraryFilter(FormatFilter.entries.toSet(), ProgressFilter.entries.toSet(), highlights = true, bookmarked = true)
        for (f in listOf(LibraryFilter(), all, LibraryFilter(setOf(FormatFilter.PDF), setOf(ProgressFilter.FINISHED)), LibraryFilter(bookmarked = true)))
            assertEquals(f, LibraryFilter.decode(f.encode()))
        assertEquals("", LibraryFilter().encode())
        assertEquals(LibraryFilter(formats = setOf(FormatFilter.EPUB)), LibraryFilter.decode("EPUB SOMETHING_NEW")) // unknown names skipped
    }

    // --- in the library state ---------------------------------------------------------------------------------

    private class FakeSettings : SettingsPort {
        val map = mutableMapOf<String, String>()
        override suspend fun get(key: String) = map[key]
        override suspend fun put(key: String, value: String) { map[key] = value }
    }

    private val activityFlow = MutableStateFlow(activity)
    private var collecting = 0
    private val counted: Flow<Map<String, BookActivity>> = activityFlow.onStart { collecting++ }.onCompletion { collecting-- }

    private fun TestScope.state(settings: SettingsPort = FakeSettings()) = LibraryState(MutableStateFlow(books), MutableStateFlow(emptyList()),
        MutableStateFlow(ScanState()), settings, {}, backgroundScope, compute = Dispatchers.Unconfined, activity = counted).also { runCurrent() }

    @Test fun state_filters_counts_and_clears() = runTest {
        val s = state()
        assertEquals(8, s.ui.value.books.size)
        s.setFilter(s.ui.value.filter.toggle(FormatFilter.PDF)); runCurrent()
        assertEquals(setOf("paper", "report", "scan"), s.ui.value.books.map { it.id }.toSet())
        s.setFilter(s.ui.value.filter.toggle(ProgressFilter.READING)); runCurrent()
        assertEquals(listOf("paper"), s.ui.value.books.map { it.id })
        assertEquals(2, s.ui.value.filter.count)
        s.clearFilters(); runCurrent()
        assertEquals(0, s.ui.value.filter.count)
        assertEquals(8, s.ui.value.books.size)
    }

    @Test fun facts_are_read_only_while_a_filter_needs_them_and_follow_changes() = runTest {
        val s = state()
        assertEquals(0, collecting, "no filter: progress, annotations and bookmarks are not queried")
        s.setFilter(LibraryFilter(formats = setOf(FormatFilter.EPUB))); runCurrent()
        assertEquals(0, collecting, "a format filter needs only the book rows")
        s.setFilter(LibraryFilter(progress = setOf(ProgressFilter.FINISHED))); runCurrent()
        assertEquals(1, collecting)
        assertEquals(setOf("done", "report"), s.ui.value.books.map { it.id }.toSet())
        activityFlow.update { it + ("half" to BookActivity(1.0)) } // read to the end
        runCurrent()
        assertEquals(setOf("done", "report", "half"), s.ui.value.books.map { it.id }.toSet())
        s.clearFilters(); runCurrent()
        assertEquals(0, collecting)
    }

    @Test fun filters_persist_across_restart() = runTest {
        val settings = FakeSettings()
        val a = state(settings)
        a.setFilter(LibraryFilter(setOf(FormatFilter.PDF), setOf(ProgressFilter.FINISHED), bookmarked = false, highlights = true)); runCurrent()
        assertEquals("PDF FINISHED HIGHLIGHTS", settings.map[SettingsStore.LIBRARY_FILTER])
        val b = state(settings)
        assertEquals(LibraryFilter(setOf(FormatFilter.PDF), setOf(ProgressFilter.FINISHED), highlights = true), b.ui.value.filter)
        assertEquals(listOf("report"), b.ui.value.books.map { it.id })
        assertTrue(b.ui.value.loaded)
    }

    @Test fun with_search_and_in_a_folder_view() = runTest {
        val s = state()
        s.setFilter(LibraryFilter(formats = setOf(FormatFilter.PDF))); runCurrent()
        s.openSearch(); s.setQuery("pa"); runCurrent()
        assertEquals(listOf("paper"), s.ui.value.books.map { it.id })
        assertEquals(3, s.ui.value.filtered) // the search, not the filters, left one: its own empty state
        s.setQuery("half"); runCurrent()
        assertEquals(emptyList(), s.ui.value.books)
        assertEquals(3, s.ui.value.filtered)
        s.closeSearch()
        s.pushView(LibraryView.Folder("$root/Other")); runCurrent()
        assertEquals(listOf("report"), s.ui.value.books.map { it.id }) // marked (EPUB) is in Other too
        assertEquals(2, s.ui.value.inView)
        s.setFilter(LibraryFilter(formats = setOf(FormatFilter.PDF), bookmarked = true)); runCurrent()
        assertEquals(emptyList(), s.ui.value.books)
        assertEquals(0, s.ui.value.filtered) // the filters' empty state
        assertEquals(2, s.ui.value.inView)
    }
}
