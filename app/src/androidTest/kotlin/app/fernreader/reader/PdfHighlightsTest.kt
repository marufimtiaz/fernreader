package app.fernreader.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import app.fernreader.settled
import app.fernreader.waitFresh
import androidx.test.uiautomator.Until
import app.fernreader.EpubReaderApp
import app.fernreader.MainActivity
import app.fernreader.core.data.Flow
import app.fernreader.core.data.ReaderSettings
import app.fernreader.core.data.SourceRef
import app.fernreader.core.pdf.PdfDocument
import app.fernreader.core.pdf.PdfLocator
import app.fernreader.core.pdf.PdfOpenResult
import app.fernreader.core.pdf.PdfRect
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.pdf.PdfiumEngine
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.reader.search.SearchResult
import app.fernreader.ui.Copy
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections

/**
 * C-118 (6) with the real engine and view: a long press selects the word (a hyphenated one whole, copied without the
 * hyphen), the end handle extends it, Highlight stores it and it is drawn again after a reopen, a tap on it opens the
 * annotation sheet, the backup export carries it, a Scroll-mode selection dragged across a page break is one highlight
 * drawn on both pages, and search finds a word hyphenated across a line break.
 */
@RunWith(AndroidJUnit4::class)
class PdfHighlightsTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dev = UiDevice.getInstance(inst)
    private val graph get() = (ctx.applicationContext as EpubReaderApp).graph
    private val dir = File(Environment.getExternalStorageDirectory(), "Documents/C118Marks")
    private val run = java.lang.Long.toHexString(System.nanoTime())
    private val paper = File(dir, "zq-c118-marks-$run.pdf")
    private val other = File(dir, "zq-c118-other-$run.pdf")

    /** Page n's lines (10 pt Helvetica from (20, 100) down, 12 pt apart): page 2 has a word hyphenated over a line break. */
    private fun lines(p: Int): List<String> = when (p) {
        1 -> listOf("The keeper wrote a long docu-", "ment about the harbour lamps.")
        else -> listOf("Quiet words on page ${p + 1} here.", "Second line ends the page ${p + 1}.")
    }

    private fun shell(cmd: String) = inst.uiAutomation.executeShellCommand(cmd).use { p ->
        ParcelFileDescriptor.AutoCloseInputStream(p).readBytes().decodeToString()
    }

    @Before fun setUp() {
        shell("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow")
        dir.deleteRecursively(); dir.mkdirs()
        paper.writeBytes(TestPdfs.bytes(pages = 6, title = "Zq C118 Marks", id = "c1185a$run", text = ::lines))
        other.writeBytes(TestPdfs.bytes(pages = 2, title = "Zq C118 Other", id = "c1185b$run"))
        liftAStrayFinger()
    }

    @After fun tearDown() { dir.deleteRecursively() }

    // ---- harness (as PdfSearchLinksTest's) ----

    private inner class H(val sc: ActivityScenario<MainActivity>, scope: CoroutineScope) {
        lateinit var a: MainActivity
        private val ch = Channel<FromWeb>(Channel.UNLIMITED)
        private val job: Job
        init {
            sc.onActivity { a = it }
            job = scope.launch(Job(), start = CoroutineStart.UNDISPATCHED) { a.pdfReader.events.collect { ch.send(it) } }
        }
        val view get() = a.pdfReader.view
        val c get() = a.controller
        fun stop() = job.cancel()
        fun drain() { while (ch.tryReceive().getOrNull() != null) Unit }
        suspend fun <T : FromWeb> next(ms: Long = 10_000, accept: (FromWeb) -> T?): T = withTimeout(ms) {
            while (true) { accept(ch.receive())?.let { return@withTimeout it } }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
        suspend fun relocate(ms: Long = 10_000, ok: (FromWeb.Relocate) -> Boolean = { true }) = next(ms) { e -> (e as? FromWeb.Relocate)?.takeIf(ok) }
        suspend fun open(f: File) {
            drain()
            sc.onActivity { it.openBook(SourceRef.File(f.path)) }
            next(15_000) { it as? FromWeb.Painted }
            withTimeout(10_000) { c.state.first { !it.loading && it.pdf } }
        }
        fun <T> onMain(block: () -> T): T { var r: T? = null; sc.onActivity { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }
        fun screen(): IntArray = onMain { IntArray(2).also { view.getLocationOnScreen(it) } }
        suspend fun bookId(f: File): String = withTimeout(10_000) {
            var id: String? = null
            while (id == null) { id = graph.library.knownBookId(SourceRef.File(f.path)); if (id == null) delay(50) }
            id
        }
        /** Page [p]'s point (PDF points, top-left origin) on the screen. */
        fun onScreen(p: Int, x: Float, y: Float): PointF {
            val pt = onMain { view.pointOnView(p, x, y)!! }
            val (sx, sy) = screen()
            return PointF(sx + pt.x, sy + pt.y)
        }
        suspend fun searchDone(text: String): List<SearchResult> {
            sc.onActivity { it.controller.searchFor(text) }
            return withTimeout(60_000) { c.searcher.state.first { it.submitted == text && it.done } }.results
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
    private fun tapAt(p: PointF) {
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, p.x, p.y, 0))
        inject(MotionEvent.obtain(down, down + 40, MotionEvent.ACTION_UP, p.x, p.y, 0))
    }
    private suspend fun longPress(p: PointF) {
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, p.x, p.y, 0))
        delay(ViewConfiguration.getLongPressTimeout() + 400L)
        inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, p.x, p.y, 0))
    }
    /** A finger down at [from], moved to [to] in steps, then up. */
    private suspend fun drag(from: PointF, to: PointF, steps: Int = 12) {
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, from.x, from.y, 0))
        for (i in 1..steps) {
            delay(20)
            val t = i / steps.toFloat()
            inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t, 0))
        }
        delay(120)
        inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, to.x, to.y, 0))
    }

    /** The test's own engine on the same file: the page texts and char rects the view will see. */
    private suspend fun <T> withDoc(f: File, block: suspend (PdfDocument) -> T): T {
        val doc = (PdfiumEngine().open(f.path) as PdfOpenResult.Ok).document
        try { return block(doc) } finally { doc.close() }
    }

    /** The union of the rects of chars [start, end) of [p]. */
    private suspend fun PdfDocument.box(p: Int, start: Int, end: Int): PdfRect {
        val r = rects(p, start, end)
        assertTrue("rects for $start-$end on page $p", r.isNotEmpty())
        return PdfRect(r.minOf { it.left }, r.minOf { it.top }, r.maxOf { it.right }, r.maxOf { it.bottom })
    }
    private fun PdfRect.center() = PointF((left + right) / 2, (top + bottom) / 2)
    private fun H.at(p: Int, r: PdfRect) = r.center().let { onScreen(p, it.x, it.y) }

    /** The view's and the controller's state, for a failure message. */
    private fun H.state(): String = onMain {
        val st = c.state.value
        "selection=${view.marks.selection} card=${view.marks.cardWanted}/${c.selectionCard.shown} handles=${view.marks.handleRects()} page=${view.currentPage()} " +
            "pos=${view.position()} size=${view.width}x${view.height} at=${screen().toList()} toc=${st.tocVisible} chrome=${st.chromeVisible} " +
            "sheet=${st.annotationSheet?.id} notice=${st.notice} annotations=${st.annotations.map { it.cfi }}"
    }

    private suspend fun <T> H.within(what: String, ms: Long = 5_000, block: suspend () -> T): T = try {
        withTimeout(ms) { block() }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("timed out waiting for $what: ${state()}", e)
    }

    private suspend fun H.selection(ms: Long = 5_000): FromWeb.Selection = within("a selection", ms) { next(ms + 1_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi != null } } }

    private suspend fun H.waitMarks(page: Int, id: String) =
        within("mark $id on page $page (drawn: ${onMain { view.marks.marksOn(page) }})") { while (id !in onMain { view.marks.marksOn(page) }) delay(50) }

    /** Some pixel inside [r] (page [p]) on the view is tinted (white paper under a yellow 0.3 fill: blue well below red). */
    private fun H.tinted(p: Int, r: PdfRect): Boolean {
        val bmp = onMain { Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) } }
        val a = onMain { view.pointOnView(p, r.left, r.top)!! }; val b = onMain { view.pointOnView(p, r.right, r.bottom)!! }
        val box = RectF(a.x, a.y, b.x, b.y)
        var hit = false
        var y = box.top + 1
        while (y < box.bottom - 1 && !hit) {
            var x = box.left + 1
            while (x < box.right - 1 && !hit) {
                val c = bmp.getPixel(x.toInt().coerceIn(0, bmp.width - 1), y.toInt().coerceIn(0, bmp.height - 1))
                if (Color.red(c) > 200 && Color.blue(c) < Color.red(c) - 25) hit = true
                x += 2f
            }
            y += 2f
        }
        bmp.recycle()
        return hit
    }

    /** Battery: nothing redraws the view while it sits still (after letting the last frame land). */
    private suspend fun H.assertStill(what: String) {
        delay(400)
        val before = onMain { view.draws }
        delay(1_500)
        assertEquals("no frames on $what", before, onMain { view.draws })
    }

    // ---- the selection card (C-124) ----

    private fun card(ms: Long = 5_000): UiObject2 = dev.settled(By.desc(Copy.selCard), ms) ?: error("no selection card; screen: ${screenTexts()}")
    private fun cardBounds(): Rect { if (Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache(); return card().visibleBounds }
    private fun cardGone(ms: Long = 3_000): Boolean = dev.wait(Until.gone(By.desc(Copy.selCard)), ms)
    /** The More list has gone (UiAutomator's node cache can keep a node Compose removed: [waitFresh]). */
    private fun listGone(ms: Long = 3_000): Boolean = waitFresh(ms) { !dev.hasObject(By.desc("C124 Test Action")) }
    /** The More list's test entry, once shown. */
    private fun listEntry(): UiObject2 { assertTrue("the More list shows", waitFresh(3_000) { dev.hasObject(By.desc("C124 Test Action")) }); return button("C124 Test Action") }
    private fun button(label: String): UiObject2 = dev.settled(By.desc(label), 3_000) ?: error("card button \"$label\" not found; screen: ${screenTexts()}")
    private fun screenTexts() = dev.findObjects(By.textStartsWith("")).mapNotNull { it.text }.filter { it.isNotBlank() }
    /** No system floating toolbar: none of its usual item titles on screen (our card's buttons have no text nodes). */
    private fun assertNoSystemToolbar() {
        val texts = screenTexts()
        for (t in listOf("Copy", "Share", "Select all", "Web search", "Highlight")) assertTrue("system toolbar item \"$t\": $texts", texts.none { it.equals(t, ignoreCase = true) })
    }
    /** The rect [r] of page [p] on the screen. */
    private fun H.screenRect(p: Int, r: PdfRect): Rect {
        val a = onScreen(p, r.left, r.top); val b = onScreen(p, r.right, r.bottom)
        return Rect(a.x.toInt(), a.y.toInt(), b.x.toInt(), b.y.toInt())
    }
    private fun block(action: String): Pair<Instrumentation.ActivityMonitor, MutableList<Intent>> {
        val seen = Collections.synchronizedList(mutableListOf<Intent>())
        val m = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? =
                if (intent.action == action) { seen += Intent(intent); Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null) } else null
        }
        inst.addMonitor(m)
        return m to seen
    }

    // ---- tests ----

    @Test fun long_press_shows_our_card_above_the_word_and_no_system_toolbar_and_underline_uses_the_last_colour() = run({ it.copy(highlightColor = "pink") }) { h ->
        h.open(paper)
        val text = withDoc(paper) { it.text(0) }
        val second = text.indexOf("Second")
        val box = withDoc(paper) { it.box(0, second, second + 6) }
        h.drain()
        longPress(h.at(0, box))
        assertEquals("Second", h.selection().text)
        val b = cardBounds()
        File(ctx.getExternalFilesDir(null), "C125-pdf.png").also { dev.takeScreenshot(it) }
        assertNoSystemToolbar()
        val word = h.screenRect(0, box)
        assertTrue("above the word (room above it on a fitted page): card $b, word $word", b.bottom <= word.top)
        for (l in listOf(Copy.selUnderline, Copy.selCopy, Copy.selSearch, Copy.selShare, Copy.selMore)) {
            val o = button(l)
            assertTrue("$l is icon only (C-125)", o.text.isNullOrEmpty() && o.findObjects(By.textStartsWith("")).all { it.text.isNullOrEmpty() })
        }
        assertTrue("pink (last used) is marked and still a button", button(Copy.highlightColorName("pink")).let { it.isChecked && it.isClickable })
        button(Copy.selUnderline).click()
        val id = h.bookId(paper)
        val a = h.within("the stored underline") { graph.annotations.annotations(id).first { it.isNotEmpty() } }.single()
        assertEquals("underline" to "pink", a.style to a.color)
        assertEquals("Second", a.text)
        assertTrue(cardGone())
        assertEquals(null, h.onMain { h.view.marks.selection })
    }

    @Test fun the_card_hides_while_a_handle_is_dragged_and_comes_back_at_the_new_place() = run { h ->
        h.open(paper)
        val text = withDoc(paper) { it.text(0) }
        // mid-line words: a handle at the screen's left edge is in the contents panel's edge strip
        val second = text.indexOf("ends"); val words = text.indexOf("page")
        val secondBox = withDoc(paper) { it.box(0, second, second + 4) }
        val wordsFirst = withDoc(paper) { it.box(0, words, words + 1) }
        val firstChar = withDoc(paper) { it.box(0, second, second + 1) }
        h.drain()
        longPress(h.at(0, secondBox))
        h.selection()
        val before = cardBounds()
        // The start handle dragged up onto "words" (the line above), by hand: the card is hidden mid-drag.
        val start = h.onMain { h.view.marks.handleRects()!!.first }
        val (sx, sy) = h.screen()
        val from = PointF(sx + start.exactCenterX(), sy + start.exactCenterY())
        val a = h.at(0, firstChar); val t = h.at(0, wordsFirst)
        val to = PointF(from.x + (t.x - a.x), from.y + (t.y - a.y))
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, from.x, from.y, 0))
        for (i in 1..16) {
            delay(20)
            val f = i / 16f
            inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * f, from.y + (to.y - from.y) * f, 0))
            if (i == 8) { delay(100); assertTrue("hidden while the handle moves: ${h.state()}", !h.onMain { h.c.selectionCard.shown }) }
        }
        delay(120)
        inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, to.x, to.y, 0))
        val grown = h.selection()
        assertTrue("grown up to \"page\": ${grown.text}", grown.text.startsWith("page") && grown.text.endsWith("ends"))
        val after = cardBounds()
        assertTrue("the card came back higher, with the selection's new top: before $before, after $after", after.top < before.top)
        assertTrue("clear of the selection", !Rect.intersects(after, h.screenRect(0, wordsFirst)))
    }

    @Test fun near_the_top_of_the_screen_the_card_goes_below_the_selection_and_its_handles() = run({ it.copy(flow = Flow.SCROLLED) }) { h ->
        h.open(paper)
        // page 1's first line panned up to just under the screen's top (a slow drag: no fling)
        val text = withDoc(paper) { it.text(0) }
        val words = text.indexOf("words")
        val box = withDoc(paper) { it.box(0, words, words + 5) }
        val (sx0, sy0) = h.screen()
        val dy = h.screenRect(0, box).top - (sy0 + 60)
        val vh0 = h.onMain { h.view.height }
        val x0 = sx0 + 540f; val y0 = sy0 + vh0 * 0.85f
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x0, y0, 0))
        for (i in 1..30) { delay(16); inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x0, y0 - dy * i / 30f, 0)) }
        delay(300)
        inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x0, y0 - dy, 0))
        h.relocate()
        delay(300)
        val word = h.screenRect(0, box)
        assertTrue("the line near the top: $word", word.top < sy0 + 200)
        h.drain()
        longPress(h.at(0, box))
        h.selection()
        val b = cardBounds()
        val handles = h.onMain { h.view.marks.handleRects()!! }
        val (sx, sy) = h.screen()
        val handleBottom = sy + maxOf(handles.first.bottom, handles.second.bottom)
        assertTrue("below the word ($word) and its handles (to $handleBottom): card $b", b.top >= word.bottom && b.top >= handleBottom - 2)
        assertTrue("inside the screen", b.left >= 0 && b.right <= dev.displayWidth && b.bottom <= dev.displayHeight)
        assertTrue(sx >= 0)
    }

    @Test fun a_tap_outside_the_card_closes_it_without_a_page_turn_or_the_controls() = run { h ->
        h.open(paper)
        val text = withDoc(paper) { it.text(0) }
        val words = text.indexOf("words")
        h.drain()
        longPress(h.at(0, withDoc(paper) { it.box(0, words, words + 5) }))
        h.selection()
        val b = cardBounds()
        val page = h.onMain { h.view.currentPage() }
        val (sx, sy) = h.screen()
        val (vw, vh) = h.onMain { h.view.width to h.view.height }
        val p = PointF(sx + vw / 2f, sy + vh * 0.8f) // the page's middle band: would show the controls
        assertTrue(!b.contains(p.x.toInt(), p.y.toInt()))
        h.drain()
        tapAt(p)
        h.within("the selection's end") { h.next { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi == null } } }
        assertTrue("the card closes", cardGone())
        delay(500)
        assertEquals("no page turn", page, h.onMain { h.view.currentPage() })
        assertTrue("no controls", !h.c.state.value.chromeVisible)
    }

    @Test fun more_lists_the_text_action_and_launches_it_with_the_text() = run { h ->
        h.open(paper)
        val text = withDoc(paper) { it.text(0) }
        val words = text.indexOf("words")
        h.drain()
        longPress(h.at(0, withDoc(paper) { it.box(0, words, words + 5) }))
        h.selection()
        button(Copy.selMore).click()
        var entry = listEntry()
        assertTrue(card().visibleBounds.contains(entry.visibleBounds))
        File(ctx.getExternalFilesDir(null), "C125-pdf-more-list.png").also { dev.takeScreenshot(it) }
        // C-125 (3): Back returns to the colours and buttons, with the selection kept; More opens the list again.
        dev.pressBack()
        assertTrue("Back leaves the list", listGone())
        cardBounds() // the card has shrunk back (200 ms) and stands still
        assertTrue("the selection stays", h.onMain { h.view.marks.selection } != null)
        button(Copy.selMore).click()
        entry = listEntry()
        val (m, seen) = block(Intent.ACTION_PROCESS_TEXT)
        try {
            entry.click()
            h.within("the launch") { while (seen.isEmpty()) delay(50) }
            assertEquals("words", seen.single().getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString())
        } finally { inst.removeMonitor(m) }
        assertTrue(cardGone())
        assertEquals(null, h.onMain { h.view.marks.selection })
    }

    @Test fun long_press_selects_a_word_the_handle_extends_it_and_the_highlight_survives_a_reopen() = run { h ->
        h.open(paper)
        val text = withDoc(paper) { it.text(0) }
        val quiet = text.indexOf("Quiet"); val words = text.indexOf("words"); val on = text.indexOf("on page")
        val (quietBox, wordsBox) = withDoc(paper) { d -> d.box(0, quiet, quiet + 5) to d.box(0, words, words + 5) }
        val onBox = withDoc(paper) { d -> d.box(0, on, on + 2) }
        // 1. A long press on "words": that word, reported as a pdf: range, and the selection card.
        h.drain()
        longPress(h.at(0, wordsBox))
        val sel = h.selection()
        assertEquals("words", sel.text)
        assertEquals(PdfLocator.Range(0, words, words + 5), PdfLocator.parse(sel.cfi!!))
        assertEquals(0, sel.sectionIndex)
        card()
        // 2. The end handle dragged onto "on": the selection grows to "words on".
        val (_, end) = withTimeout(3_000) { var r: Pair<android.graphics.Rect, android.graphics.Rect>? = null; while (r == null) { r = h.onMain { h.view.marks.handleRects() }; if (r == null) delay(50) }; r }
        val (sx, sy) = h.screen()
        val from = PointF(sx + end.exactCenterX(), sy + end.exactCenterY())
        val lastChar = h.at(0, withDoc(paper) { it.box(0, words + 4, words + 5) })
        val target = h.at(0, onBox)
        drag(from, PointF(from.x + (target.x - lastChar.x), from.y + (target.y - lastChar.y)))
        val grown = h.selection()
        assertEquals("words on", grown.text)
        assertEquals(PdfLocator.Range(0, words, on + 2), PdfLocator.parse(grown.cfi!!))
        h.assertStill("a selection with its card open")
        // 3. The yellow dot: a highlight stored with the range, drawn on the page.
        button(Copy.highlightColorName("yellow")).click()
        val id = h.bookId(paper)
        val a = h.within("the stored highlight") { graph.annotations.annotations(id).first { it.isNotEmpty() } }.single()
        assertEquals(grown.cfi, a.cfi); assertEquals(0, a.spineIndex); assertEquals("words on", a.text)
        assertEquals(null, h.onMain { h.view.marks.selection })
        h.waitMarks(0, a.id)
        assertTrue("the highlight's tint over \"words\"", h.tinted(0, wordsBox))
        assertTrue("no tint over \"Quiet\"", !h.tinted(0, quietBox))
        assertTrue("the card closes", cardGone())
        // 4. Reopen (another book in between): drawn again from the database.
        h.open(other)
        h.open(paper)
        h.waitMarks(0, a.id)
        assertTrue(h.tinted(0, wordsBox))
        h.assertStill("a page with a highlight")
        // 5. A tap on it opens the annotation sheet (not the controls).
        h.drain()
        tapAt(h.at(0, wordsBox))
        withTimeout(5_000) { h.c.state.first { it.annotationSheet?.id == a.id } }
        assertTrue(!h.c.state.value.chromeVisible)
        h.onMain { h.c.closeAnnotationSheet() }
        // 6. The Highlights tab lists it; the backup export carries it.
        h.onMain { h.c.showToc(); h.c.selectContentsTab(ContentsTab.Highlights) }
        assertNotNull("listed", dev.wait(Until.findObject(By.text("words on")), 5_000))
        val backup = graph.backup.export("test")
        assertTrue("the export holds the pdf: range", backup.contains(a.cfi))
    }

    @Test fun a_hyphenated_word_is_selected_and_copied_whole_and_found_by_search() = run { h ->
        h.open(paper)
        h.onMain { h.view.goToPage(1) }
        h.relocate { it.sectionIndex == 1 }
        val text = withDoc(paper) { it.text(1) }
        val docu = text.indexOf("docu")
        // PDFium marks the line-end hyphen (U+FFFE): the page's text does not have the word whole
        assertTrue("split: ${text.replace("\r", "\\r").replace("\n", "\\n")}", !text.contains("document") && text.indexOf("ment") > docu + 4)
        val firstHalf = withDoc(paper) { it.box(1, docu, docu + 4) }
        h.drain()
        longPress(h.at(1, firstHalf))
        val sel = h.selection()
        assertEquals("document", sel.text)
        val r = PdfLocator.parse(sel.cfi!!) as PdfLocator.Range
        assertEquals(docu, r.start); assertEquals(text.indexOf("ment") + 4, r.end)
        // The card's Copy puts the word on the clipboard without the hyphen.
        h.onMain { ctx.getSystemService(android.content.ClipboardManager::class.java).clearPrimaryClip() }
        button(Copy.selCopy).click()
        val clip = withTimeout(3_000) {
            var t: String? = null
            while (t == null) { t = h.onMain { ctx.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString() }; if (t == null) delay(50) }
            t
        }
        assertEquals("document", clip)
        // Search finds it as one word, and the hit is drawn over both halves.
        val results = h.searchDone("document")
        assertEquals(listOf(1), results.map { it.hit.spineIndex })
        h.onMain { h.c.searcher.select(results.single()) }
        withTimeout(5_000) { while (h.onMain { h.view.shownHitPage } != 1) delay(50) }
        val lines = h.onMain { h.view.hitOnScreen() }.map { it.top.toInt() }.distinct()
        assertTrue("outlined on both lines: $lines", lines.size >= 2)
    }

    @Test fun scroll_mode_drags_a_selection_across_a_page_break_into_one_highlight() = run({ it.copy(flow = Flow.SCROLLED) }) { h ->
        h.open(paper)
        // Page 3's last line near the top of the screen, page 4's top below it.
        h.onMain { h.view.goTo(PdfLocator.Position(2, 1.0, 0.0, 0.62)) }
        h.relocate()
        val t2 = withDoc(paper) { it.text(2) }; val t3 = withDoc(paper) { it.text(3) }
        val ends = t2.indexOf("ends"); val quiet = t3.indexOf("Quiet")
        val endsBox = withDoc(paper) { it.box(2, ends, ends + 4) }
        val quietBox = withDoc(paper) { it.box(3, quiet, quiet + 5) }
        val (_, vh) = h.onMain { h.view.width to h.view.height }
        val (_, sy) = h.screen()
        assertTrue("page 4's first line on screen", h.at(3, quietBox).y < sy + vh - 50)
        h.drain()
        longPress(h.at(2, endsBox))
        assertEquals("ends", h.selection().text)
        val end = withTimeout(3_000) { var r: android.graphics.Rect? = null; while (r == null) { r = h.onMain { h.view.marks.handleRects()?.second }; if (r == null) delay(50) }; r }
        val (sx, _) = h.screen()
        val from = PointF(sx + end.exactCenterX(), sy + end.exactCenterY())
        val lastChar = h.at(2, withDoc(paper) { it.box(2, ends + 3, ends + 4) })
        val target = h.at(3, withDoc(paper) { it.box(3, quiet + 4, quiet + 5) })
        drag(from, PointF(from.x + (target.x - lastChar.x), from.y + (target.y - lastChar.y)), steps = 20)
        val sel = h.selection()
        val r = PdfLocator.parse(sel.cfi!!) as PdfLocator.Range
        assertEquals(2, r.page); assertEquals(3, r.endPage)
        assertEquals(ends, r.start); assertEquals(quiet + 5, r.end)
        assertTrue(sel.text, sel.text.startsWith("ends the page 3.") && sel.text.endsWith("\nQuiet"))
        assertEquals(setOf(2, 3), h.onMain { h.view.marks.selectionPagesDrawn })
        button(Copy.highlightColorName("yellow")).click()
        val id = h.bookId(paper)
        val a = h.within("the stored highlight") { graph.annotations.annotations(id).first { it.isNotEmpty() } }.single()
        assertEquals(sel.cfi, a.cfi)
        h.within("one listed highlight") { h.c.state.first { it.annotations.size == 1 } }
        assertEquals("one entry in the list", 1, h.c.state.value.annotations.size)
        h.waitMarks(2, a.id); h.waitMarks(3, a.id)
        assertTrue("drawn on page 3", h.tinted(2, endsBox))
        assertTrue("drawn on page 4", h.tinted(3, quietBox))
    }
}
