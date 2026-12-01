package app.fernreader.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.fernreader.EpubReaderApp
import app.fernreader.MainActivity
import app.fernreader.core.data.Flow
import app.fernreader.core.data.ReaderSettings
import app.fernreader.core.data.SourceRef
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.reader.search.SearchResult
import app.fernreader.ui.Copy
import app.fernreader.ui.Route
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C-118 (5) and PDF links, with the real engine, index and view: a search finds text on a later page (also while the
 * index is still being built), tapping a result goes to its page and outlines the hit, a scanned PDF says it has no
 * searchable text, an internal link jumps and Back returns, an external link asks first (F-044), and a tap beside a
 * link still turns the page. Logs the index and query times of a 300-page text PDF (tag EPR, "C118P4 ...").
 */
@RunWith(AndroidJUnit4::class)
class PdfSearchLinksTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dev = UiDevice.getInstance(inst)
    private val graph get() = (ctx.applicationContext as EpubReaderApp).graph
    private val dir = File(Environment.getExternalStorageDirectory(), "Documents/C118Search")
    private val run = java.lang.Long.toHexString(System.nanoTime())
    private val paper = File(dir, "zq-c118-search-$run.pdf")
    private val scan = File(dir, "zq-c118-scan-$run.pdf")
    private val dense = File(dir, "zq-c118-dense-$run.pdf")
    private val linked = File(dir, "zq-c118-links-$run.pdf")

    private fun shell(cmd: String) = inst.uiAutomation.executeShellCommand(cmd).use { p ->
        ParcelFileDescriptor.AutoCloseInputStream(p).readBytes().decodeToString()
    }

    /** About 3 KB of text per page, like a typical book page; "zephyrine" only on page 251. */
    private fun denseText(p: Int) = List(30) { i ->
        "Line ${i + 1} of page ${p + 1}: the quiet harbour town kept its lamps lit through the winter" + if (p == 250 && i == 12) " zephyrine" else ""
    }

    @Before fun setUp() {
        shell("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow")
        dir.deleteRecursively(); dir.mkdirs()
        paper.writeBytes(TestPdfs.bytes(pages = 12, title = "Zq C118 Search", id = "c1184a$run", text = { p ->
            when (p) { 8 -> listOf("Nothing much here.", "The lighthouse keeper wrote a letter."); else -> listOf("Ordinary words on this page.") }
        }))
        scan.writeBytes(TestPdfs.bytes(pages = 6, title = "Zq C118 Scan", id = "c1184b$run", scanned = true))
        dense.writeBytes(TestPdfs.bytes(pages = 300, title = "Zq C118 Dense", id = "c1184c$run", text = ::denseText))
        linked.writeBytes(TestPdfs.bytes(pages = 12, title = "Zq C118 Links", id = "c1184d$run", links = listOf(
            TestPdfs.Link(page = 1, rect = listOf(200, 30, 295, 60), toPage = 8),
            TestPdfs.Link(page = 1, rect = listOf(20, 300, 140, 330), uri = "https://example.com/fern"),
        )))
        liftAStrayFinger()
    }

    @After fun tearDown() { dir.deleteRecursively() }

    // ---- harness (as PdfReaderTest's) ----

    private inner class H(val sc: ActivityScenario<MainActivity>, scope: CoroutineScope) {
        lateinit var a: MainActivity
        private val ch = Channel<FromWeb>(Channel.UNLIMITED)
        private val job: Job
        init {
            sc.onActivity { a = it }
            job = scope.launch(Job(), start = CoroutineStart.UNDISPATCHED) { a.pdfReader.events.collect { ch.send(it) } }
        }
        val view get() = a.pdfReader.view
        fun stop() = job.cancel()
        fun drain() { while (ch.tryReceive().getOrNull() != null) Unit }
        suspend fun <T : FromWeb> next(ms: Long = 10_000, accept: (FromWeb) -> T?): T = withTimeout(ms) {
            while (true) { accept(ch.receive())?.let { return@withTimeout it } }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
        suspend fun relocate(ms: Long = 10_000, ok: (FromWeb.Relocate) -> Boolean = { true }) = next(ms) { e -> (e as? FromWeb.Relocate)?.takeIf(ok) }
        /** Opens [f], waits for its first page; returns the open's start (uptime ms). */
        suspend fun open(f: File): Long {
            drain()
            val t0 = SystemClock.uptimeMillis()
            sc.onActivity { it.openBook(SourceRef.File(f.path)) }
            next(15_000) { it as? FromWeb.Painted }
            withTimeout(10_000) { a.controller.state.first { !it.loading && it.pdf } }
            return t0
        }
        fun <T> onMain(block: () -> T): T { var r: T? = null; sc.onActivity { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }
        fun screen(): IntArray = onMain { IntArray(2).also { view.getLocationOnScreen(it) } }
        suspend fun bookId(f: File): String = withTimeout(10_000) {
            var id: String? = null
            while (id == null) { id = graph.library.knownBookId(SourceRef.File(f.path)); if (id == null) delay(50) }
            id
        }
        suspend fun searchDone(text: String): List<SearchResult> {
            sc.onActivity { it.controller.searchFor(text) }
            return withTimeout(60_000) { a.controller.searcher.state.first { it.submitted == text && it.done } }.results
        }
        /** Taps page [p]'s point ([x], [y]) in PDF points from the bottom-left, as the PDF's rects are written. */
        fun tapPdf(p: Int, x: Float, y: Float) {
            val pt = onMain { view.pointOnView(p, x, 400f - y)!! }
            val (sx, sy) = screen()
            tapAt(sx + pt.x, sy + pt.y)
        }
    }

    private fun run(settings: (ReaderSettings) -> ReaderSettings = { it }, block: suspend CoroutineScope.(H) -> Unit): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val h = H(sc, this)
            try {
                withTimeout(15_000) { h.a.reader.isReady.first { it } }
                sc.onActivity { it.controller.updateSettings { s -> settings(ReaderSettings()).copy(sheetTab = s.sheetTab) } }
                h.a.settingsStored()
                block(h)
            } finally {
                sc.onActivity { it.controller.updateSettings { ReaderSettings() } }
                h.a.settingsStored()
                h.stop()
            }
        }
    }

    private fun inject(e: MotionEvent) { e.source = InputDevice.SOURCE_TOUCHSCREEN; assertTrue("injected", inst.uiAutomation.injectInputEvent(e, true)); e.recycle() }
    private fun liftAStrayFinger() {
        val now = SystemClock.uptimeMillis()
        val e = MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, 0f, 0f, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        inst.uiAutomation.injectInputEvent(e, true); e.recycle()
    }
    private fun tapAt(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0))
        inject(MotionEvent.obtain(down, down + 40, MotionEvent.ACTION_UP, x, y, 0))
    }

    /** The view as drawn now. */
    private fun H.snapshot(): Bitmap = onMain {
        Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
    }

    private fun orange(c: Int) = Color.red(c) > 200 && Color.green(c) in 110..200 && Color.blue(c) < 90

    /** Waits until the view outlines a hit on [page] that lies wholly on screen, and the outline's pixels are orange. */
    private suspend fun H.assertHitShown(page: Int) {
        withTimeout(5_000) { while (onMain { view.shownHitPage != page || view.hitOnScreen().isEmpty() }) delay(50) }
        val w = onMain { view.width }; val hh = onMain { view.height }
        val rects = onMain { view.hitOnScreen() }
        for (r in rects) assertTrue("hit $r on screen ${w}x$hh", r.left >= 0 && r.top >= 0 && r.right <= w && r.bottom <= hh && r.width() > 2 && r.height() > 2)
        val bmp = snapshot()
        val r = rects.first()
        val pad = 2 * ctx.resources.displayMetrics.density
        val y = (r.top - pad).toInt().coerceIn(0, hh - 1)
        val found = (-3..3).any { dy -> (y + dy).coerceIn(0, hh - 1).let { yy -> orange(bmp.getPixel(r.centerX().toInt(), yy)) } }
        assertTrue("an orange outline along the hit's top edge at y=$y", found)
        bmp.recycle()
    }

    // ---- search ----

    @Test fun a_search_finds_text_on_a_later_page_and_tapping_the_result_shows_the_hit() = run { h ->
        h.open(paper)
        val results = h.searchDone("lighthouse")
        assertEquals("one hit, on page 9", listOf(8), results.map { it.hit.spineIndex })
        val hit = results.single().hit
        assertTrue(hit.snippet, hit.snippet.contains("lighthouse keeper"))
        assertEquals("lighthouse", hit.text)
        assertFalse(h.a.controller.searcher.state.value.noText)
        assertTrue(h.a.controller.state.value.searchVisible)
        // Tap the result row in the panel (its snippet).
        h.drain()
        val row = dev.wait(Until.findObject(By.textContains("keeper")), 5_000)
        assertNotNull("result row", row)
        row.click()
        val at = h.relocate { it.sectionIndex == 8 }
        assertEquals(8, at.sectionIndex)
        withTimeout(5_000) { h.a.controller.state.first { !it.searchVisible } }
        h.assertHitShown(8)
        // The query is kept in the history, as for EPUB.
        assertEquals("lighthouse", h.a.controller.searcher.state.value.history.first())
        // The outline stays across a turn and back (EPUB keeps its hit until the next jump), and goes with the next hit.
        h.onMain { h.a.controller.turnPage(next = true) }
        h.relocate { it.sectionIndex == 9 }
        h.onMain { h.a.controller.turnPage(next = false) }
        h.relocate { it.sectionIndex == 8 }
        assertEquals(8, h.onMain { h.view.shownHitPage })
        val again = h.searchDone("ordinary")
        assertEquals(11, again.size)
        h.onMain { h.a.controller.searcher.select(again[2]) }
        h.relocate { it.sectionIndex == again[2].hit.spineIndex }
        h.assertHitShown(again[2].hit.spineIndex)
    }

    @Test fun scroll_mode_scrolls_to_the_hit() = run({ it.copy(flow = Flow.SCROLLED) }) { h ->
        h.open(paper)
        val r = h.searchDone("lighthouse").single()
        h.onMain { h.a.controller.searcher.select(r) }
        h.relocate { it.sectionIndex == 8 }
        h.assertHitShown(8)
    }

    @Test fun a_search_while_the_index_is_built_finds_its_hit() = run { h ->
        h.open(dense)
        val id = h.bookId(dense)
        val early = graph.search.progress(id).value
        // Started at once, before the index (begun at open, as for EPUB) is complete: the search waits for it and finds the hit.
        val results = h.searchDone("zephyrine")
        assertFalse("the index was not complete when the search started: $early", early.complete)
        assertEquals(listOf(250), results.map { it.hit.spineIndex })
        val done = withTimeout(120_000) { graph.search.progress(id).first { it.complete } }
        assertEquals(300, done.sections)
        assertEquals(true, graph.search.hasText(id, digestOf(dense)))
        val common = h.searchDone("harbour")
        assertEquals(5000, common.size) // 9000 hits, capped at 5000 as for EPUB
        assertTrue(h.a.controller.searcher.state.value.capped)
    }

    /**
     * Not a pass/fail check: the build of a 300-page text PDF's index (about 3 KB of text per page), started by a search
     * on a deleted index, and the query times on the complete index; three rounds, logged as "C118P4 ...".
     */
    @Test fun index_and_query_times_of_a_300_page_pdf() = run { h ->
        h.open(dense)
        val id = h.bookId(dense)
        withTimeout(120_000) { graph.search.progress(id).first { it.complete } }
        val build = ArrayList<Long>(); val rare = ArrayList<Long>(); val common = ArrayList<Long>(); val phrase = ArrayList<Long>()
        repeat(3) {
            graph.search.delete(id)
            val t0 = SystemClock.uptimeMillis()
            h.searchDone("zephyrine") // starts the build (ensureIndex) and waits for it
            withTimeout(120_000) { graph.search.progress(id).first { it.complete } }
            build += SystemClock.uptimeMillis() - t0
            var t = SystemClock.uptimeMillis(); assertEquals(1, h.searchDone("zephyrine").size); rare += SystemClock.uptimeMillis() - t
            t = SystemClock.uptimeMillis(); assertEquals(5000, h.searchDone("harbour").size); common += SystemClock.uptimeMillis() - t
            t = SystemClock.uptimeMillis(); assertEquals(30, h.searchDone("of page 77").size); phrase += SystemClock.uptimeMillis() - t
        }
        Log.i("EPR", "C118P4 index300 build ms=$build queryRare ms=$rare queryPhrase ms=$phrase queryCommon5000 ms=$common")
    }

    /** The key the PDF's index is tied to: its content digest with the PDF text version (C-132 (3), PdfIndexKey). */
    private fun digestOf(f: File): String = app.fernreader.core.epub.openFileSource(f.path).let { src ->
        try { app.fernreader.core.search.PdfIndexKey.of(app.fernreader.core.pdf.PdfIdentity.parts(src).second) } finally { src.close() }
    }

    @Test fun a_scanned_pdf_says_it_has_no_searchable_text() = run { h ->
        h.open(scan)
        withTimeout(15_000) { h.a.controller.searcher.state.first { it.noText } }
        h.onMain { h.a.controller.showSearch() }
        assertTrue("the message in the panel", dev.wait(Until.hasObject(By.textContains("no searchable text")), 5_000))
        val results = h.searchDone("page")
        assertTrue(results.isEmpty())
        assertTrue(dev.wait(Until.hasObject(By.textContains("no searchable text")), 2_000))
        val id = h.bookId(scan)
        withTimeout(30_000) { graph.search.progress(id).first { it.complete } }
        assertEquals(false, graph.search.hasText(id, digestOf(scan)))
        assertTrue("still no text once the index is complete", h.a.controller.searcher.state.value.noText)
    }

    @Test fun a_text_pdf_does_not_say_it() = run { h ->
        h.open(paper)
        val id = h.bookId(paper)
        withTimeout(30_000) { graph.search.progress(id).first { it.complete } }
        delay(300)
        assertFalse(h.a.controller.searcher.state.value.noText)
        h.onMain { h.a.controller.showSearch() }
        assertFalse(dev.wait(Until.hasObject(By.textContains("no searchable text")), 1_000))
    }

    // ---- links ----

    @Test fun an_internal_link_jumps_and_back_returns_and_a_tap_beside_it_turns() = run({ it.copy(tapZones = true) }) { h ->
        h.open(linked)
        h.onMain { h.view.goToPage(1) }
        h.relocate { it.sectionIndex == 1 }
        withTimeout(5_000) { while (1 !in h.onMain { h.view.linkPages }) delay(50) }
        // On the right edge, above the link: a tap-zone turn, not the link.
        h.drain()
        h.tapPdf(1, 290f, 250f)
        h.relocate { it.sectionIndex == 2 }
        h.onMain { h.view.goToPage(1) }
        h.relocate { it.sectionIndex == 1 }
        // Just beside the link's box (right edge, 20 pt below it): still a turn.
        h.tapPdf(1, 290f, 10f)
        h.relocate { it.sectionIndex == 2 }
        h.onMain { h.view.goToPage(1) }
        h.relocate { it.sectionIndex == 1 }
        withTimeout(5_000) { while (1 !in h.onMain { h.view.linkPages }) delay(50) }
        // On the link: page 9, with a history entry.
        h.tapPdf(1, 247f, 45f)
        val history = h.next { it as? FromWeb.History }
        assertEquals(1, history.depth)
        h.relocate { it.sectionIndex == 8 }
        assertFalse("a link is not a tap: the controls stay closed", h.a.controller.state.value.chromeVisible)
        // Back: where the link was tapped, still in the reader.
        dev.pressBack()
        assertEquals(0, h.next { it as? FromWeb.History }.depth)
        h.relocate { it.sectionIndex == 1 }
        assertEquals(Route.Reader, h.onMain { h.a.nav.top })
        // With the history empty, Back leaves the book.
        dev.pressBack()
        withTimeout(5_000) { while (h.onMain { h.a.nav.top } == Route.Reader) delay(50) }
    }

    @Test fun an_external_link_asks_first() = run { h ->
        h.open(linked)
        h.onMain { h.view.goToPage(1) }
        h.relocate { it.sectionIndex == 1 }
        withTimeout(5_000) { while (1 !in h.onMain { h.view.linkPages }) delay(50) }
        h.tapPdf(1, 80f, 315f)
        val title = Copy.openLinkTitle("example.com", mail = false)
        assertTrue("confirmation naming the host", dev.wait(Until.hasObject(By.text(title)), 5_000))
        assertEquals("https://example.com/fern", h.a.controller.state.value.externalLink?.url)
        dev.findObject(By.text(Copy.cancel)).click()
        withTimeout(5_000) { h.a.controller.state.first { it.externalLink == null } }
        assertFalse(dev.wait(Until.hasObject(By.text(title)), 1_000))
        assertEquals(1, h.onMain { h.view.currentPage() })
        assertNull(h.a.controller.state.value.externalLink)
        assertNotEquals(Route.Library, h.onMain { h.a.nav.top })
    }
}
