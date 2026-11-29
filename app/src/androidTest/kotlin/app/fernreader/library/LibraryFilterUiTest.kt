package app.fernreader.library

import android.os.Environment
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.fernreader.EpubReaderApp
import app.fernreader.MainActivity
import app.fernreader.TestBooks
import app.fernreader.core.data.AnnotationStyle
import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.HighlightColors
import app.fernreader.core.data.SettingsStore
import app.fernreader.core.library.ScanScope
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.ui.Copy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C-121 through the real screen, in a folder view of five books: the "Sort and filter" button opens one sheet; chips
 * narrow the list (format, reading progress, highlights, bookmarks; alone and combined), the button counts the filters
 * on, the filters work with the search, "No books match these filters" offers Clear filters, and the filters are back
 * after the app restarts.
 */
@RunWith(AndroidJUnit4::class)
class LibraryFilterUiTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private val graph get() = (ctx.applicationContext as EpubReaderApp).graph
    private val dir = File(Environment.getExternalStorageDirectory(), "Download/c121-filter-test")

    // Alpha: EPUB, not started. Beta: EPUB, reading, a highlight. Gamma: EPUB, finished, a bookmark.
    // Paper: PDF, reading, a bookmark. Report: PDF, not started.
    private val alpha = "Zf Alpha"; private val beta = "Zf Beta"; private val gamma = "Zf Gamma"
    private val paper = "Zf Paper"; private val report = "Zf Report"
    private val all = listOf(alpha, beta, gamma, paper, report)

    @Before fun setUp() {
        inst.uiAutomation.executeShellCommand("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow").close()
        dir.deleteRecursively(); dir.mkdirs()
        listOf(alpha, beta, gamma).forEach { t -> File(dir, "${t.substringAfter(' ').lowercase()}.epub").writeBytes(TestBooks.epub(id = "urn:uuid:c121-$t", title = t)) }
        File(dir, "paper.pdf").writeBytes(TestPdfs.bytes(pages = 3, title = paper, id = "c121p1"))
        File(dir, "report.pdf").writeBytes(TestPdfs.bytes(pages = 3, title = report, id = "c121r2"))
        runBlocking {
            graph.scanner.scan(ScanScope.Folder(dir.path))
            val books = graph.library.library().first().filter { it.title in all }.associateBy { it.title }
            assertEquals(all.toSet(), books.keys)
            assertEquals(BookFormat.PDF, books.getValue(paper).format)
            val now = graph.clock.now()
            graph.db.positionDao().put(books.getValue(beta).id, "epubcfi(/6/4!/4)", 0.4, 1, now)
            graph.db.positionDao().put(books.getValue(gamma).id, "epubcfi(/6/8!/4)", 1.0, 3, now)
            graph.db.positionDao().put(books.getValue(paper).id, "pdf:1", 0.5, 1, now)
            graph.annotations.add(books.getValue(beta).id, "epubcfi(/6/4!/4/2,/1:0,/1:5)", 1, "Hello", "One", HighlightColors.YELLOW, AnnotationStyle.HIGHLIGHT)
            graph.bookmarks.add(books.getValue(gamma).id, "epubcfi(/6/8!/4)", 3, 1.0, "Three")
            graph.bookmarks.add(books.getValue(paper).id, "pdf:1", 1, 0.5, "")
            graph.settings.put(SettingsStore.LIBRARY_FILTER, "")
            graph.settings.put(SettingsStore.LIBRARY_SORT, LibrarySort.TITLE.name)
        }
    }

    @After fun tearDown() {
        dir.deleteRecursively()
        runBlocking {
            graph.settings.put(SettingsStore.LIBRARY_FILTER, "")
            graph.settings.put(SettingsStore.LIBRARY_SORT, LibrarySort.RECENT.name)
            graph.scanner.scan(ScanScope.Folder(dir.parent!!)) // prune its rows (the deleted folder itself can't be listed)
        }
    }

    private fun obj(sel: BySelector, what: String, ms: Long = 5_000): UiObject2 = checkNotNull(device.wait(Until.findObject(sel), ms)) { "not shown: $what" }
    private fun shown(vararg titles: String) {
        titles.forEach { obj(By.text(it), it) }
        (all - titles.toSet()).forEach { t -> assertTrue("not shown: $t", device.wait(Until.gone(By.text(t)), 5_000)) }
    }
    // The sheet is told by its "Reading progress" group: "Clear filters" is also the no-match state's action (C-121).
    private fun openSheet() { obj(By.desc(Copy.sortAndFilter), "sort and filter button").click(); obj(By.text(Copy.progressGroup), "the sheet") }
    private fun closeSheet() { device.pressBack(); assertTrue("sheet closed", device.wait(Until.gone(By.text(Copy.progressGroup)), 5_000)) }
    /** The label may be a child text node of the button (always enabled itself): the button decides. */
    private fun clearEnabled(): Boolean = obj(By.text(Copy.clearFilters), "clear").let { it.isEnabled && it.parent?.isEnabled != false }
    private fun chip(label: String) = obj(By.text(label), label).click()

    @Test fun filters_badge_search_empty_state_clear_and_restart(): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            lateinit var a: MainActivity
            sc.onActivity { a = it }
            withTimeout(15_000) { a.library.ui.first { it.loaded } }
            sc.onActivity { it.library.openView(LibraryView.Folder(dir.path)) }
            withTimeout(5_000) { a.library.ui.first { it.books.size == 5 } }
            shown(*all.toTypedArray())
            assertFalse("no badge without filters", device.hasObject(By.descStartsWith("1 filter")))

            // the sheet: the sort part (current order checked) and the filter part
            openSheet()
            val title = obj(By.text(Copy.sortName(LibrarySort.TITLE)), "Title order")
            assertTrue("current order checked", title.isChecked || title.parent?.isChecked == true)
            listOf(Copy.formatGroup, Copy.progressGroup, Copy.hasHighlights, Copy.bookmarked).forEach { obj(By.text(it), it) }
            assertFalse("nothing to clear yet", clearEnabled())

            // format alone, then combined with reading progress
            chip("PDF")
            withTimeout(5_000) { a.library.ui.first { it.filter.count == 1 } }
            closeSheet()
            shown(paper, report)
            obj(By.desc(Copy.filtersOn(1)), "badge 1")
            openSheet(); chip(Copy.progressName(ProgressFilter.READING)); closeSheet()
            shown(paper)
            obj(By.desc(Copy.filtersOn(2)), "badge 2")

            // with the search: the search's own empty state when it is the search that leaves nothing
            obj(By.desc(Copy.search), "search icon").click()
            obj(By.clazz("android.widget.EditText"), "search field").text = "report"
            obj(By.text(Copy.noMatch("report")), "search empty state")
            assertFalse(device.hasObject(By.text(Copy.noFilterMatch)))
            obj(By.desc(Copy.closeSearch), "close search").click()
            withTimeout(5_000) { a.library.ui.first { !it.searchOpen && it.query.isEmpty() } }
            shown(paper)

            // each of the other choices: Finished (alternatives within the group), highlights, bookmarks
            openSheet()
            chip("PDF"); chip(Copy.progressName(ProgressFilter.READING)); chip(Copy.progressName(ProgressFilter.FINISHED))
            withTimeout(5_000) { a.library.ui.first { it.filter == LibraryFilter(progress = setOf(ProgressFilter.FINISHED)) } }
            closeSheet(); shown(gamma)
            openSheet(); chip(Copy.progressName(ProgressFilter.FINISHED)); chip(Copy.hasHighlights); closeSheet(); shown(beta)
            openSheet(); chip(Copy.hasHighlights); chip(Copy.bookmarked); closeSheet(); shown(gamma, paper)

            // nothing matches: the filters' empty state; its Clear filters brings every book back and the badge goes
            openSheet(); chip(Copy.hasHighlights); closeSheet()
            obj(By.text(Copy.noFilterMatch), "filters' empty state")
            obj(By.desc(Copy.filtersOn(2)), "badge 2")
            obj(By.text(Copy.clearFilters), "clear filters action").click()
            shown(*all.toTypedArray())
            assertTrue(device.wait(Until.gone(By.descStartsWith("2 filters")), 5_000))
            assertEquals("", graph.settings.get(SettingsStore.LIBRARY_FILTER))

            // the sheet's Clear filters, after choosing again
            openSheet(); chip(Copy.formatName(FormatFilter.EPUB)); chip(Copy.bookmarked)
            withTimeout(5_000) { a.library.ui.first { it.filter.count == 2 } }
            assertTrue("something to clear", clearEnabled())
            obj(By.text(Copy.clearFilters), "clear").click()
            withTimeout(5_000) { a.library.ui.first { !it.filter.active } }
            // a sort choice in the sheet applies at once and the sheet stays for filters
            obj(By.text(Copy.sortName(LibrarySort.ADDED)), "Date added").click()
            withTimeout(5_000) { a.library.ui.first { it.sort == LibrarySort.ADDED } }
            obj(By.text(Copy.progressGroup), "the sheet stays")
            chip("PDF")
            closeSheet(); shown(paper, report)
        }

        // after a restart: the same filters and order, in every view (here all books)
        assertEquals("PDF", graph.settings.get(SettingsStore.LIBRARY_FILTER))
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            lateinit var a: MainActivity
            sc.onActivity { a = it }
            val u = withTimeout(15_000) { a.library.ui.first { it.loaded && it.books.isNotEmpty() } }
            assertEquals(LibraryFilter(formats = setOf(FormatFilter.PDF)), u.filter)
            assertEquals(LibrarySort.ADDED, u.sort)
            assertEquals(LibraryView.All, u.view)
            assertTrue("only PDFs", u.books.all { it.format == BookFormat.PDF })
            assertTrue(u.books.any { it.title == paper } && u.books.none { it.title == alpha })
            obj(By.desc(Copy.filtersOn(1)), "badge after restart")
        }
    }
}
