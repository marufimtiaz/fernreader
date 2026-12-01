package app.fernreader.reader

import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.HybridClock
import app.fernreader.core.data.LibraryRepository
import app.fernreader.core.data.PositionWriter
import app.fernreader.core.data.SettingsPort
import app.fernreader.core.data.SourceRef
import app.fernreader.core.data.buildDatabase
import app.fernreader.core.data.jvmDatabaseBuilder
import app.fernreader.core.epub.meta.BookIdentity
import app.fernreader.core.epub.pages.BookPages
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.reader.bridge.ToWeb
import app.fernreader.reader.bridge.TocItem
import app.fernreader.reader.bridge.WebTexts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * C-118 (2), (3): the controller with a PDF open. The PDF page view speaks the same protocol as the WebView, so these
 * tests drive a fake PDF port: the open goes to it (not to the WebView), the position (`pdf:` locator, page as the
 * spine index) is stored and sent back on reopen, taps turn pages there, the contents jump there, and the indicator
 * shows page n of N.
 */
class PdfControllerTest {
    private class FakePort(ready: Boolean = true) : ReaderPort {
        val sent = mutableListOf<ToWeb>()
        override val events = MutableSharedFlow<FromWeb>(extraBufferCapacity = 64)
        override val isReady = MutableStateFlow(ready)
        override fun send(m: ToWeb) { sent += m }
    }
    private class FakeOpener : BookOpenerPort {
        var next: OpenResult = PDF_OK
        val closed = mutableListOf<String>()
        var pagesAsked = 0
        override suspend fun open(ref: SourceRef) = next
        override suspend fun close(sessionId: String) { closed += sessionId }
        override suspend fun bookPages(sessionId: String, withStats: Boolean, fixedLayout: Boolean): BookPagesResult? {
            pagesAsked++
            return BookPagesResult(BookPages.fixedLayout(PAGES))
        }
    }
    private class MemSettings : SettingsPort {
        val map = mutableMapOf<String, String>()
        override suspend fun get(key: String) = map[key]
        override suspend fun put(key: String, value: String) { map[key] = value }
    }
    private class FakeSearch : SearchPort {
        val ensured = mutableListOf<String>()
        val keys = mutableListOf<String>()
        override fun ensureIndex(bookId: String, digest: String, sessionId: String) { ensured += sessionId; keys += digest }
        override fun search(bookId: String, digest: String, sessionId: String, query: app.fernreader.core.search.SearchQuery) =
            kotlinx.coroutines.flow.emptyFlow<app.fernreader.core.search.SearchUpdate>()
    }

    private val dispatcher = StandardTestDispatcher()
    private val web = FakePort()
    /** Not ready at first in some tests: the PDF view never waits for the WebView. */
    private val pdf = FakePort()
    private val opener = FakeOpener()
    private val db = buildDatabase(jvmDatabaseBuilder(Files.createTempDirectory("db").resolve("t.db").toString()), dispatcher)
    private val clock = HybridClock(System::currentTimeMillis)
    private val library = LibraryRepository(db, clock)
    private val search = FakeSearch()
    private val ref = SourceRef.File("/books/paper.pdf")
    private val crashes = mutableListOf<Throwable>()
    private val scope = CoroutineScope(dispatcher + SupervisorJob() + CoroutineExceptionHandler { _, e -> crashes += e })
    private val appScope = CoroutineScope(dispatcher + SupervisorJob() + CoroutineExceptionHandler { _, e -> crashes += e })
    @AfterTest fun cancelScope() { scope.cancel(); appScope.cancel(); assertEquals(emptyList(), crashes) }

    private suspend fun controller() = ReaderController(
        web, opener, library, CompletableDeferred(PositionWriter.create(db, clock, appScope)), scope, WebTexts("missing"),
        closeScope = appScope, settingsStore = MemSettings(), search = search, pdfReader = pdf,
    )
    private val toc = listOf(TocItem("Intro", "pdf:p=0", 0, index = 0), TocItem("Methods", "pdf:p=3", 1, index = 3), TocItem("Gone", "pdf:p=-1", 0, missing = true))
    private fun opened(sid: String = SID) = FromWeb.Opened(
        sessionId = sid, identifier = "pdf:c0ffee", title = "Paper", authors = listOf("A. Author"), dir = "ltr", fixedLayout = true,
        sections = PAGES, toc = toc, sizes = List(PAGES) { if (it == 0 || it == PAGES - 1) 1L else 2L },
    )
    private fun relocate(page: Int, cfi: String = "pdf:p=$page;z=1.0;x=0;y=0", sid: String = SID) = FromWeb.Relocate(
        sessionId = sid, cfi = cfi, fraction = page / (PAGES - 1.0), sectionIndex = page, page = 1, pages = 1, textOffset = 0, textEnd = 0,
    )

    @Test fun a_pdf_opens_in_the_pdf_view_and_is_recorded_as_a_pdf() = runTest(dispatcher) {
        web.isReady.value = false // the WebView still warming up: a PDF does not wait for it
        val c = controller()
        c.open(ref); advanceUntilIdle()
        assertEquals(listOf<ToWeb>(), web.sent)
        assertEquals(SID, (pdf.sent.single() as ToWeb.Open).sessionId)
        assertTrue(c.state.value.pdf, "the surface shows the PDF view")
        pdf.events.emit(opened()); advanceUntilIdle()
        val id = library.knownBookId(ref)!!
        val book = library.library().first().single { it.id == id }
        assertEquals(BookFormat.PDF, book.format)
        assertEquals(BookIdentity.of("pdf:c0ffee", DIGEST), db.libraryDao().byId(id)!!.identityKey, "the scanner's identity (PdfIdentity)")
        assertEquals(toc, c.state.value.toc)
        pdf.events.emit(relocate(0)); pdf.events.emit(FromWeb.Painted(sessionId = SID)); advanceUntilIdle()
        assertFalse(c.state.value.loading)
        assertEquals(listOf(SID), search.ensured, "C-118 (5): a PDF's index starts after the open, as an EPUB's does")
        assertEquals(listOf(app.fernreader.core.search.PdfIndexKey.of(DIGEST)), search.keys, "C-132 (3): keyed with the PDF text version")
    }

    @Test fun the_position_is_stored_as_a_pdf_locator_and_sent_back_on_reopen() = runTest(dispatcher) {
        val c = controller()
        c.open(ref); advanceUntilIdle(); pdf.events.emit(opened()); advanceUntilIdle()
        val at = "pdf:p=7;z=2.5;x=0.31;y=0.12"
        pdf.events.emit(relocate(7, at)); advanceUntilIdle()
        c.close(); advanceUntilIdle()
        val stored = library.position(library.knownBookId(ref)!!)!!
        assertEquals(at, stored.cfi); assertEquals(7, stored.spineIndex)
        assertEquals(ToWeb.Close(), pdf.sent.last(), "close goes to the PDF view")
        assertEquals(listOf(SID), opener.closed)
        pdf.sent.clear()
        c.open(ref); advanceUntilIdle()
        assertEquals(at, (pdf.sent.single() as ToWeb.Open).position, "restored exactly: page, zoom and offset")
    }

    @Test fun flush_stores_the_newest_position_at_once() = runTest(dispatcher) {
        val c = controller()
        c.open(ref); advanceUntilIdle(); pdf.events.emit(opened()); advanceUntilIdle()
        pdf.events.emit(relocate(3)); advanceUntilIdle()
        c.flushPosition(); advanceUntilIdle()
        assertEquals("pdf:p=3;z=1.0;x=0;y=0", library.position(library.knownBookId(ref)!!)!!.cfi)
    }

    @Test fun taps_turn_pages_in_the_pdf_view_and_the_middle_shows_the_controls() = runTest(dispatcher) {
        val c = controller()
        c.updateSettings { it.copy(tapZones = true) } // F-032 tap zones (off by default)
        c.open(ref); advanceUntilIdle(); pdf.events.emit(opened()); advanceUntilIdle(); pdf.sent.clear()
        pdf.events.emit(FromWeb.Tap(sessionId = SID, x = 0.9, y = 0.5)); advanceUntilIdle()
        pdf.events.emit(FromWeb.Tap(sessionId = SID, x = 0.1, y = 0.5)); advanceUntilIdle()
        assertEquals(listOf<ToWeb>(ToWeb.Next(), ToWeb.Prev()), pdf.sent)
        pdf.events.emit(FromWeb.Tap(sessionId = SID, x = 0.5, y = 0.5)); advanceUntilIdle()
        assertTrue(c.state.value.chromeVisible)
        c.turnPage(next = true)
        assertEquals(ToWeb.Next(), pdf.sent.last())
        assertEquals(listOf<ToWeb>(), web.sent)
    }

    @Test fun the_contents_jump_to_a_page_and_a_missing_entry_says_so() = runTest(dispatcher) {
        val c = controller()
        c.open(ref); advanceUntilIdle(); pdf.events.emit(opened()); advanceUntilIdle(); pdf.sent.clear()
        c.showToc()
        c.onTocSelected(toc[1])
        assertEquals(ToWeb.GoTo(target = "pdf:p=3"), pdf.sent.single())
        assertFalse(c.state.value.tocVisible)
        c.onTocSelected(toc[2])
        assertEquals(Notice.MissingTarget, c.state.value.notice)
        assertEquals(1, pdf.sent.size)
    }

    @Test fun the_indicator_shows_page_n_of_N() = runTest(dispatcher) {
        val c = controller()
        c.open(ref); advanceUntilIdle(); pdf.events.emit(opened()); advanceUntilIdle()
        pdf.events.emit(relocate(4)); advanceUntilIdle()
        assertEquals("Page 5 of 10", app.fernreader.ui.Copy.pageLabel(c.shownPage.value))
        pdf.events.emit(FromWeb.Painted(sessionId = SID)); advanceUntilIdle()
        assertEquals(1, opener.pagesAsked)
        pdf.events.emit(relocate(9)); advanceUntilIdle()
        assertEquals("Page 10 of 10", app.fernreader.ui.Copy.pageLabel(c.shownPage.value))
        assertEquals(1.0, c.state.value.fraction)
    }

    @Test fun the_webviews_events_do_not_reach_an_open_pdf_and_an_epub_goes_back_to_the_webview() = runTest(dispatcher) {
        val c = controller()
        c.open(ref); advanceUntilIdle(); pdf.events.emit(opened()); advanceUntilIdle()
        web.events.emit(FromWeb.Error(sessionId = null, kind = "bridge", message = "late")); advanceUntilIdle()
        assertEquals(null, c.state.value.error)
        opener.next = OpenResult.Ok("e-1", "e".repeat(64), 100)
        c.open(SourceRef.File("/books/b.epub")); advanceUntilIdle()
        assertFalse(c.state.value.pdf)
        assertEquals("e-1", (web.sent.last() as ToWeb.Open).sessionId)
        assertEquals(ToWeb.Close(), pdf.sent.last(), "the PDF closed")
    }

    /**
     * C-118 (6): the PDF view's settled selection (a `pdf:` range, possibly across pages) goes through the same menu path
     * as EPUB: Highlight stores it (start page as the spine index, the outline entry of its own page as the chapter) and
     * draws it in the PDF view; Copy copies the view's text; a tap on the mark opens the annotation sheet; the list is in
     * page order.
     */
    @Test fun a_pdf_selection_is_highlighted_copied_listed_and_opened_like_an_epub_one() = runTest(dispatcher) {
        val copied = mutableListOf<String>()
        val store = app.fernreader.core.data.AnnotationStore(db, clock)
        val c = ReaderController(
            web, opener, library, CompletableDeferred(PositionWriter.create(db, clock, appScope)), scope, WebTexts("missing"),
            closeScope = appScope, settingsStore = MemSettings(), search = search, pdfReader = pdf, annotations = store,
            textActions = object : TextActions { override fun copy(text: String) { copied += text }; override fun share(text: String) = Unit },
        )
        c.open(ref); advanceUntilIdle(); pdf.events.emit(opened()); advanceUntilIdle()
        pdf.events.emit(relocate(1)); pdf.events.emit(FromWeb.Painted(sessionId = SID)); advanceUntilIdle()
        assertTrue(pdf.sent.any { it is ToWeb.SetAnnotations }, "the marks go to the PDF view once painted")
        // Scroll mode: the indicator shows page 2 while the selection runs from page 4 onto page 5 ("Methods" starts on page 4).
        pdf.events.emit(FromWeb.Selection(sessionId = SID, text = "end of four\nstart of five", cfi = "pdf:p=3;c=500-4:12", sectionIndex = 3)); advanceUntilIdle()
        pdf.sent.clear()
        c.highlightSelection(); advanceUntilIdle()
        assertEquals(ToWeb.ClearSelection(), pdf.sent.first(), "the view ends the selection")
        val add = pdf.sent.filterIsInstance<ToWeb.AddAnnotation>().single()
        assertEquals("pdf:p=3;c=500-4:12", add.cfi)
        val a = store.annotations(library.knownBookId(ref)!!).first().single()
        assertEquals("pdf:p=3;c=500-4:12", a.cfi); assertEquals(3, a.spineIndex)
        assertEquals("Methods", a.chapter, "the selection's own page's outline entry")
        assertEquals("end of four start of five", a.text)
        assertEquals(listOf<ToWeb>(), web.sent.filterIsInstance<ToWeb.AddAnnotation>())
        // An earlier one on page 1 lists first.
        pdf.events.emit(FromWeb.Selection(sessionId = SID, text = "intro", cfi = "pdf:p=0;c=3-8", sectionIndex = 0)); advanceUntilIdle()
        c.underlineSelection(); advanceUntilIdle()
        assertEquals(listOf("pdf:p=0;c=3-8", "pdf:p=3;c=500-4:12"), c.state.value.annotations.map { it.cfi })
        assertEquals("Intro", c.state.value.annotations.first().chapter)
        // Copy: the view's text, exactly.
        pdf.events.emit(FromWeb.Selection(sessionId = SID, text = "document", cfi = "pdf:p=2;c=10-23", sectionIndex = 2)); advanceUntilIdle()
        c.copySelection(); advanceUntilIdle()
        assertEquals(listOf("document"), copied)
        // A tap on the mark in the view opens the sheet.
        pdf.events.emit(FromWeb.AnnotationTapped(sessionId = SID, id = a.id)); advanceUntilIdle()
        assertEquals(a.id, c.state.value.annotationSheet?.id)
    }

    /**
     * C-127 (2) for PDFs, with the real store: in Scroll mode a highlight over a cross-page one joins it into one across the
     * break (the PDF view reads the union's text); in single-page mode the union stays on the page; an underline is its own
     * layer.
     */
    @Test fun pdf_highlights_join_across_a_page_break_only_in_scroll_mode() = runTest(dispatcher) {
        val store = app.fernreader.core.data.AnnotationStore(db, clock)
        val c = ReaderController(
            web, opener, library, CompletableDeferred(PositionWriter.create(db, clock, appScope)), scope, WebTexts("missing"),
            closeScope = appScope, settingsStore = MemSettings(), search = search, pdfReader = pdf, annotations = store,
        )
        c.open(ref); advanceUntilIdle(); pdf.events.emit(opened()); advanceUntilIdle()
        pdf.events.emit(relocate(3)); pdf.events.emit(FromWeb.Painted(sessionId = SID)); advanceUntilIdle()
        val bookId = library.knownBookId(ref)!!
        suspend fun select(cfi: String, page: Int) { pdf.events.emit(FromWeb.Selection(sessionId = SID, text = "t", cfi = cfi, sectionIndex = page)); advanceUntilIdle() }
        suspend fun answer(text: String) {
            runCurrent()
            val ask = pdf.sent.filterIsInstance<ToWeb.RangeText>().last()
            pdf.events.emit(FromWeb.RangeText(sessionId = SID, id = ask.id, text = text)); advanceUntilIdle()
        }
        c.updateSettings { it.copy(flow = app.fernreader.core.data.Flow.SCROLLED) }; advanceUntilIdle()
        select("pdf:p=3;c=500-4:12", 3); c.highlightSelection(); advanceUntilIdle()
        val first = store.annotations(bookId).first().single()
        select("pdf:p=4;c=5-40", 4); c.highlightSelection("green"); answer("end of four\nstart of five and more")
        val merged = store.annotations(bookId).first().single()
        assertEquals(first.id, merged.id)
        assertEquals("pdf:p=3;c=500-4:40", merged.cfi)
        assertEquals("end of four start of five and more", merged.text)
        assertEquals("green", merged.color)
        assertEquals("pdf:p=3;c=500-4:40", pdf.sent.filterIsInstance<ToWeb.AddAnnotation>().last().cfi, "redrawn in the PDF view")
        // Single-page mode: overlapping the cross-page one on page 5 does not join it; one on the page itself does.
        c.updateSettings { it.copy(flow = app.fernreader.core.data.Flow.PAGED) }; advanceUntilIdle()
        select("pdf:p=4;c=60-80", 4); c.highlightSelection(); advanceUntilIdle()
        select("pdf:p=4;c=30-70", 4); c.highlightSelection(); answer("page five text")
        val list = store.annotations(bookId).first()
        assertEquals(listOf("pdf:p=3;c=500-4:40", "pdf:p=4;c=30-80"), list.map { it.cfi })
        // An underline over the merged highlight: both stay.
        select("pdf:p=4;c=0-10", 4); c.underlineSelection(); advanceUntilIdle()
        assertEquals(listOf("highlight", "highlight", "underline"), store.annotations(bookId).first().map { it.style }.sorted())
    }

    /**
     * C-129 for PDFs, with the real store: overlapping highlights already in the store merge once the first page shows; an
     * underline inside the merged highlight switched to highlight from its sheet joins it in its colour; deleting that
     * leaves nothing; a highlight and an underline on the same words stay two.
     */
    @Test fun pdf_overlaps_merge_at_opening_and_on_a_style_switch() = runTest(dispatcher) {
        val store = app.fernreader.core.data.AnnotationStore(db, clock)
        val c = ReaderController(
            web, opener, library, CompletableDeferred(PositionWriter.create(db, clock, appScope)), scope, WebTexts("missing"),
            closeScope = appScope, settingsStore = MemSettings(), search = search, pdfReader = pdf, annotations = store,
        )
        c.open(ref); advanceUntilIdle(); pdf.events.emit(opened()); advanceUntilIdle()
        val bookId = library.knownBookId(ref)!!
        val a = store.add(bookId, "pdf:p=3;c=500-4:20", 3, "a", "Methods", "yellow", "highlight")
        val b = store.add(bookId, "pdf:p=4;c=10-60", 4, "b", "Methods", "green", "highlight")
        store.add(bookId, "pdf:p=4;c=10-25", 4, "b", "Methods", "blue", "underline")
        pdf.events.emit(relocate(3)); pdf.events.emit(FromWeb.Painted(sessionId = SID)); runCurrent()
        val ask = pdf.sent.filterIsInstance<ToWeb.RangeText>().single()
        assertEquals("pdf:p=3;c=500-4:60", ask.cfi)
        pdf.events.emit(FromWeb.RangeText(sessionId = SID, id = ask.id, text = "end of four\nstart of five")); advanceUntilIdle()
        val merged = store.annotations(bookId).first().single { it.style == "highlight" }
        assertEquals(a.id, merged.id)
        assertEquals("pdf:p=3;c=500-4:60", merged.cfi)
        assertEquals("green", merged.color, "the most recently updated one's colour")
        assertEquals("end of four start of five", merged.text)
        assertTrue(ToWeb.RemoveAnnotation(sessionId = SID, id = b.id) in pdf.sent)
        assertEquals(listOf("highlight", "underline"), store.annotations(bookId).first().map { it.style }.sorted(), "the other layer stays")
        // An underline inside it, switched to highlight from its sheet: joins it, single-page mode too (it lies inside).
        pdf.events.emit(FromWeb.Selection(sessionId = SID, text = "five", cfi = "pdf:p=4;c=40-44", sectionIndex = 4)); advanceUntilIdle()
        c.underlineSelection(); advanceUntilIdle()
        val u = store.annotations(bookId).first().last { it.cfi == "pdf:p=4;c=40-44" }
        pdf.events.emit(FromWeb.AnnotationTapped(sessionId = SID, id = u.id)); advanceUntilIdle()
        c.setAnnotationStyle("highlight"); runCurrent()
        val ask2 = pdf.sent.filterIsInstance<ToWeb.RangeText>().last()
        pdf.events.emit(FromWeb.RangeText(sessionId = SID, id = ask2.id, text = "end of four\nstart of five")); advanceUntilIdle()
        val highlights = store.annotations(bookId).first().filter { it.style == "highlight" }
        assertEquals(listOf(a.id), highlights.map { it.id })
        assertEquals(u.color, highlights.single().color)
        assertEquals(a.id, c.state.value.annotationSheet?.id)
        c.removeAnnotation(a.id); advanceUntilIdle()
        assertEquals(listOf("pdf:p=4;c=10-25"), store.annotations(bookId).first().map { it.cfi }, "only the separate underline is left")
    }

    companion object {
        const val SID = "p-1"
        const val PAGES = 10
        val DIGEST = "f".repeat(64)
        val PDF_OK = OpenResult.Ok(SID, DIGEST, 1234, format = BookFormat.PDF)
    }
}
