package app.fernreader.reader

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
import app.fernreader.EpubReaderApp
import app.fernreader.MainActivity
import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.Flow
import app.fernreader.core.data.PageAnimation
import app.fernreader.core.data.ReaderSettings
import app.fernreader.core.data.SourceRef
import app.fernreader.core.pdf.PdfLayout
import app.fernreader.core.pdf.PdfLocator
import app.fernreader.core.pdf.PdfMode
import app.fernreader.core.pdf.PdfOutlineItem
import app.fernreader.core.pdf.PdfSize
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.ui.Copy
import app.fernreader.ui.Route
import app.fernreader.waitFresh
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/**
 * C-118 (2), (3) with the real engine (PDFium) and the real view: a generated PDF opens to its first page, turns by tap
 * and swipe (and with animation None), Scroll mode scrolls a strip, pinch and double tap zoom (a tile is rendered),
 * the position (page, zoom, offset) comes back after a reopen, the Contents panel lists the outline and jumps, a PDF
 * without one says so, the page's own annotation is drawn, and a still page draws no frames. Also logs open, turn and
 * zoom times (tag EPR, "C118P2 ..."; asserted only against the spec's 1 s open).
 */
@RunWith(AndroidJUnit4::class)
class PdfReaderTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dev = UiDevice.getInstance(inst)
    private val graph get() = (ctx.applicationContext as EpubReaderApp).graph
    private val dir = File(Environment.getExternalStorageDirectory(), "Documents/C118Read")
    /** New files and identities for each test: a position stored by an earlier test must not be restored here. */
    private val run = java.lang.Long.toHexString(System.nanoTime())
    private val paper = File(dir, "zq-c118-paper-$run.pdf")
    private val plain = File(dir, "zq-c118-plain-$run.pdf")
    private val big = File(dir, "zq-c118-300-$run.pdf")
    private val outline = listOf(
        PdfOutlineItem("Introduction", 0),
        PdfOutlineItem("Part One", 2, listOf(PdfOutlineItem("Chapter 3", 6), PdfOutlineItem("Chapter 4", 8))),
        PdfOutlineItem("Appendix", 11),
    )

    private fun shell(cmd: String) = inst.uiAutomation.executeShellCommand(cmd).use { p ->
        ParcelFileDescriptor.AutoCloseInputStream(p).readBytes().decodeToString()
    }

    @Before fun setUp() {
        shell("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow")
        dir.deleteRecursively(); dir.mkdirs()
        paper.writeBytes(TestPdfs.bytes(pages = 12, title = "Zq C118 Paper", id = "c118a${run}", outline = outline, annotation = true))
        plain.writeBytes(TestPdfs.bytes(pages = 3, id = "c118b${run}"))
        big.writeBytes(TestPdfs.bytes(pages = 300, title = "Zq C118 Long", id = "c118c${run}"))
        liftAStrayFinger()
    }

    @After fun tearDown() { dir.deleteRecursively() }

    // ---- harness ----

    private inner class H(val sc: ActivityScenario<MainActivity>, scope: CoroutineScope) {
        lateinit var a: MainActivity
        private val ch = Channel<FromWeb>(Channel.UNLIMITED)
        private val job: Job
        var at: FromWeb.Relocate? = null
        init {
            sc.onActivity { a = it }
            job = scope.launch(Job(), start = CoroutineStart.UNDISPATCHED) { a.pdfReader.events.collect { ch.send(it) } }
        }
        val view get() = a.pdfReader.view
        fun stop() = job.cancel()
        fun drain() { while (true) { val e = ch.tryReceive().getOrNull() ?: return; if (e is FromWeb.Relocate) at = e } }
        suspend fun <T : FromWeb> next(ms: Long = 10_000, accept: (FromWeb) -> T?): T = withTimeout(ms) {
            while (true) { val e = ch.receive(); if (e is FromWeb.Relocate) at = e; accept(e)?.let { return@withTimeout it } }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
        suspend fun relocate(ms: Long = 10_000, ok: (FromWeb.Relocate) -> Boolean = { true }) = next(ms) { e -> (e as? FromWeb.Relocate)?.takeIf(ok) }
        /** Opens [f] and waits until its first page is drawn; returns the ms from the open to `painted`. */
        suspend fun open(f: File): Long {
            drain()
            val t0 = SystemClock.uptimeMillis()
            sc.onActivity { it.openBook(SourceRef.File(f.path)) }
            next(15_000) { it as? FromWeb.Painted }
            val ms = SystemClock.uptimeMillis() - t0
            withTimeout(10_000) { a.controller.state.first { !it.loading && it.pdf } }
            return ms
        }
        fun pos(): PdfLocator.Position = onMain { view.position()!! }
        fun <T> onMain(block: () -> T): T { var r: T? = null; sc.onActivity { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }
        /** The view's place on screen. */
        fun screen(): IntArray = onMain { IntArray(2).also { view.getLocationOnScreen(it) } }
        /** Until the view has rendered everything it wants and nothing moves (no render for [quietMs]). */
        suspend fun idle(quietMs: Long = 400) = withTimeout(10_000) {
            var last = -1; var since = SystemClock.uptimeMillis()
            while (true) {
                val n = onMain { view.renders + view.tileRenders }
                if (n != last) { last = n; since = SystemClock.uptimeMillis() }
                else if (SystemClock.uptimeMillis() - since >= quietMs) break
                delay(50)
            }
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

    // ---- input ----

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
    private suspend fun doubleTapAt(x: Float, y: Float) { tapAt(x, y); delay(90); tapAt(x, y) }
    /** One finger from ([x0], [y0]) to ([x1], [y1]) in [steps], held still before the lift when [hold]. */
    private suspend fun drag(x0: Float, y0: Float, x1: Float, y1: Float, steps: Int = 14, stepMs: Long = 16, hold: Boolean = true) {
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x0, y0, 0))
        for (i in 1..steps) {
            delay(stepMs)
            inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * i / steps, y0 + (y1 - y0) * i / steps, 0))
        }
        if (hold) delay(200)
        inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x1, y1, 0))
    }
    /** Two fingers about ([cx], [cy]) moving apart from [from] to [to] px between them. */
    private suspend fun pinch(cx: Float, cy: Float, from: Float, to: Float, steps: Int = 12) {
        val down = SystemClock.uptimeMillis()
        val props = Array(2) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        fun coords(d: Float) = Array(2) { i -> MotionEvent.PointerCoords().apply { x = cx + (if (i == 0) -d else d) / 2; y = cy; pressure = 1f; size = 1f } }
        fun ev(action: Int, n: Int, d: Float) = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, n, props, coords(d), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        inject(ev(MotionEvent.ACTION_DOWN, 1, from))
        inject(ev(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, from))
        for (i in 1..steps) { delay(16); inject(ev(MotionEvent.ACTION_MOVE, 2, from + (to - from) * i / steps)) }
        delay(100)
        inject(ev(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, to))
        inject(ev(MotionEvent.ACTION_UP, 1, to))
    }

    // ---- tests ----

    @Test fun a_pdf_opens_and_turns_by_tap_and_swipe() = run({ it.copy(tapZones = true) }) { h ->
        h.open(paper)
        assertEquals(Route.Reader, h.onMain { h.a.nav.top })
        assertTrue(h.a.controller.state.value.pdf)
        assertEquals("Zq C118 Paper", h.a.controller.state.value.title)
        val id = graph.library.knownBookId(SourceRef.File(paper.path))!!
        assertEquals(BookFormat.PDF, graph.db.libraryDao().byId(id)!!.format)
        h.idle()
        assertEquals(0, h.pos().page)
        withTimeout(5_000) { h.a.controller.shownPage.first { Copy.pageLabel(it) == "Page 1 of 12" } }
        val (x, y) = h.screen()
        val w = h.onMain { h.view.width }.toFloat(); val hh = h.onMain { h.view.height }.toFloat()
        // a tap on the right edge turns at once (tap zones), the left edge goes back
        tapAt(x + w * 0.92f, y + hh / 2)
        assertEquals(1, h.relocate { it.sectionIndex == 1 }.sectionIndex)
        // the controller collects the same event on its own: wait for it, not just for the view's message
        withTimeout(5_000) { h.a.controller.shownPage.first { Copy.pageLabel(it) == "Page 2 of 12" } }
        h.idle(); tapAt(x + w * 0.08f, y + hh / 2)
        h.relocate { it.sectionIndex == 0 }
        // a slow leftward drag past a third finishes the turn; a short one snaps back
        h.idle(); drag(x + w * 0.85f, y + hh / 2, x + w * 0.25f, y + hh / 2)
        h.relocate { it.sectionIndex == 1 }
        h.idle(); h.drain()
        drag(x + w * 0.6f, y + hh / 2, x + w * 0.5f, y + hh / 2)
        delay(700); h.drain()
        assertEquals("a short drag snaps back", 1, h.pos().page)
        // rightward: back
        drag(x + w * 0.15f, y + hh / 2, x + w * 0.8f, y + hh / 2)
        h.relocate { it.sectionIndex == 0 }
        // nothing before the first page
        h.idle(); h.drain()
        drag(x + w * 0.15f, y + hh / 2, x + w * 0.8f, y + hh / 2)
        delay(700)
        assertEquals(0, h.pos().page)
        // the controller's turns (volume keys, the bench) go to the page view too
        h.onMain { h.a.controller.turnPage(next = true) }
        h.relocate { it.sectionIndex == 1 }
    }

    @Test fun with_animation_none_a_swipe_and_a_tap_turn_without_a_slide() = run({ it.copy(tapZones = true, pageAnimation = PageAnimation.NONE) }) { h ->
        h.open(paper); h.idle()
        val (x, y) = h.screen()
        val w = h.onMain { h.view.width }.toFloat(); val hh = h.onMain { h.view.height }.toFloat()
        drag(x + w * 0.8f, y + hh / 2, x + w * 0.3f, y + hh / 2, steps = 6, hold = false)
        h.relocate { it.sectionIndex == 1 }
        h.idle()
        tapAt(x + w * 0.92f, y + hh / 2)
        h.relocate { it.sectionIndex == 2 }
        h.idle()
        assertTrue("turned in a frame or two, no 300 ms slide: ${h.onMain { h.view.lastTurnDoneMs }} ms", h.onMain { h.view.lastTurnDoneMs } in 0..150)
    }

    @Test fun scroll_mode_is_one_strip_that_scrolls() = run({ it.copy(flow = Flow.SCROLLED) }) { h ->
        h.open(paper); h.idle()
        val (x, y) = h.screen()
        val w = h.onMain { h.view.width }.toFloat(); val hh = h.onMain { h.view.height }.toFloat()
        val before = h.pos()
        drag(x + w / 2, y + hh * 0.8f, x + w / 2, y + hh * 0.2f, steps = 10, hold = true) // 60 % of a view: no fling
        val r = h.relocate { it.cfi != before.toString() }
        val p = PdfLocator.parse(r.cfi) as PdfLocator.Position
        assertTrue("scrolled down within the strip: $before -> $p", p.page > before.page || p.y > before.y)
        // a fling goes further, across pages
        drag(x + w / 2, y + hh * 0.85f, x + w / 2, y + hh * 0.15f, steps = 4, stepMs = 8, hold = false)
        val far = h.relocate { it.sectionIndex >= 2 }
        assertTrue("a fling crossed pages: ${far.cfi}", far.sectionIndex >= 2)
        h.idle()
        // only pages that came on screen and their neighbours were rendered: none past the one after the last shown
        val rendered = h.onMain { h.view.renderedPages.toSortedSet() }
        val shown = h.onMain { h.view.currentPage() }
        assertTrue("rendered $rendered, at $shown", rendered.last() <= shown + 2 && rendered.size <= shown + 3)
    }

    @Test fun pinch_and_double_tap_zoom_with_a_sharp_tile() = run { h ->
        h.open(paper); h.idle()
        val (x, y) = h.screen()
        val w = h.onMain { h.view.width }.toFloat(); val hh = h.onMain { h.view.height }.toFloat()
        val tiles0 = h.onMain { h.view.tileRenders }
        val t0 = SystemClock.uptimeMillis()
        doubleTapAt(x + w * 0.3f, y + hh * 0.4f)
        withTimeout(5_000) { while (h.onMain { h.view.tileRenders } == tiles0) delay(10) }
        val tileMs = SystemClock.uptimeMillis() - t0
        val z = h.pos()
        assertEquals("double tap zooms", 2.5, z.zoom, 0.01)
        Log.i(TAG, "C118P2 double-tap to sharp tile: $tileMs ms")
        h.idle()
        // pan while zoomed
        drag(x + w * 0.6f, y + hh * 0.6f, x + w * 0.4f, y + hh * 0.4f)
        h.idle()
        val panned = h.pos()
        assertTrue("panned: $z -> $panned", abs(panned.x - z.x) > 0.01 || abs(panned.y - z.y) > 0.01)
        assertEquals("a pan keeps the page", 0, panned.page)
        // double tap again: fitted
        doubleTapAt(x + w / 2, y + hh / 2)
        h.relocate { (PdfLocator.parse(it.cfi) as PdfLocator.Position).zoom == 1.0 }
        h.idle()
        // pinch out: zoomed, a tile rendered at the new zoom
        val tiles1 = h.onMain { h.view.tileRenders }
        pinch(x + w / 2, y + hh / 2, w * 0.15f, w * 0.85f)
        h.idle()
        val pinched = h.pos()
        assertTrue("pinch zoomed: $pinched", pinched.zoom > 1.3)
        assertTrue("a tile at the pinch's zoom", h.onMain { h.view.tileRenders } > tiles1)
        // never a full-page bitmap at the zoom: the tile is at most the view
        assertTrue(h.onMain { h.view.renders } <= 3)
    }

    @Test fun the_position_is_restored_exactly_after_a_reopen() = run { h ->
        h.open(paper); h.idle()
        h.onMain { h.view.goToPage(5) }
        h.relocate { it.sectionIndex == 5 }; h.idle()
        val (x, y) = h.screen()
        val w = h.onMain { h.view.width }.toFloat(); val hh = h.onMain { h.view.height }.toFloat()
        doubleTapAt(x + w * 0.7f, y + hh * 0.3f)
        h.idle()
        drag(x + w * 0.5f, y + hh * 0.5f, x + w * 0.6f, y + hh * 0.35f)
        h.idle()
        val saved = h.pos()
        assertTrue(saved.zoom > 1.0)
        h.onMain { h.a.goBack() } // leaves the reader: the position is stored at once (C-108 e)
        withTimeout(5_000) { while (h.onMain { h.a.nav.top } == Route.Reader) delay(20) }
        val bookId = graph.library.knownBookId(SourceRef.File(paper.path))!!
        withTimeout(5_000) { while (graph.library.position(bookId)?.cfi != saved.toString()) delay(50) }
        assertEquals(5, graph.library.position(bookId)!!.spineIndex)
        h.open(paper); h.idle()
        val back = h.pos()
        assertEquals(saved.page, back.page)
        assertEquals(saved.zoom, back.zoom, 1e-3)
        assertEquals(saved.x, back.x, 1e-3); assertEquals(saved.y, back.y, 1e-3)
    }

    @Test fun the_contents_list_the_outline_and_jump_and_a_pdf_without_one_says_so() = run { h ->
        h.open(paper); h.idle()
        val toc = h.a.controller.state.value.toc
        assertEquals(listOf("Introduction" to 0, "Part One" to 0, "Chapter 3" to 1, "Chapter 4" to 1, "Appendix" to 0), toc.map { it.label to it.depth })
        h.onMain { h.a.controller.showToc() }
        assertTrue(waitFresh(5_000) { dev.hasObject(By.text("Appendix")) })
        dev.findObject(By.text("Appendix")).click()
        assertEquals(11, h.relocate { it.sectionIndex == 11 }.sectionIndex)
        assertEquals("pdf:p=11", h.at!!.tocHref)
        h.onMain { h.a.controller.onTocSelected(h.a.controller.state.value.toc.single { it.label == "Chapter 3" }) } // a nested entry
        assertEquals(6, h.relocate { it.sectionIndex == 6 }.sectionIndex)
        assertEquals("pdf:p=6", h.at!!.tocHref)
        assertFalse(h.a.controller.state.value.tocVisible)
        h.onMain { h.a.goBack() }
        h.open(plain); h.idle()
        assertEquals(emptyList<Any>(), h.a.controller.state.value.toc)
        h.onMain { h.a.controller.showToc() }
        assertTrue("No contents", waitFresh(5_000) { dev.hasObject(By.text(Copy.noContents)) })
    }

    @Test fun the_pages_own_annotation_is_drawn() = run { h ->
        h.open(paper); h.idle(); delay(300)
        val (x, y) = h.screen()
        val w = h.onMain { h.view.width }; val hh = h.onMain { h.view.height }
        val r = PdfLayout(PdfMode.PAGES, listOf(PdfSize(300f, 400f)), w, hh).pageRect(0)
        val shot = inst.uiAutomation.takeScreenshot()!!
        fun at(fx: Float, fy: Float) = shot.getPixel((x + r.left + r.width * fx).toInt(), (y + r.top + r.height * fy).toInt())
        val annot = at(240f / 300, 1 - 50f / 400) // the red box (x 200..280, y 20..80 pt from the bottom)
        assertTrue("annotation pixel ${Integer.toHexString(annot)}", Color.red(annot) > 200 && Color.green(annot) < 60 && Color.blue(annot) < 60)
        val square = at(150f / 300, 1 - 300f / 400) // the page's own dark square
        assertTrue("page pixel ${Integer.toHexString(square)}", Color.red(square) < 80 && Color.green(square) < 120)
        val blank = at(20f / 300, 1 - 20f / 400)
        assertTrue("paper ${Integer.toHexString(blank)}", Color.red(blank) > 240 && Color.green(blank) > 240 && Color.blue(blank) > 240)
    }

    @Test fun a_still_page_draws_no_frames() = run { h ->
        // the start-up scan (it finds this test's new files) and its library updates settle first
        withTimeout(30_000) { graph.scans.state.first { !it.running } }
        h.open(paper); h.idle()
        delay(2_000)
        val pkg = ctx.packageName
        val renders = h.onMain { h.view.renders + h.view.tileRenders }
        val draws = h.onMain { h.view.draws }
        shell("dumpsys gfxinfo $pkg reset")
        delay(4_000)
        val g = shell("dumpsys gfxinfo $pkg")
        val frames = Regex("Total frames rendered: ?([0-9]+)").find(g)?.groupValues?.get(1)?.toInt()
        assertEquals("frames on a still PDF page over 4 s (page view draws ${h.onMain { h.view.draws } - draws}): ${g.take(3000)}", 0, frames)
        assertEquals("nothing rendered while still", renders, h.onMain { h.view.renders + h.view.tileRenders })
    }

    /** P-002-style numbers for the report: open of a 300-page PDF, turns with and without the slide, at ≥ 70 % idle. */
    @Test fun open_and_turn_times() = run { h ->
        val opens = mutableListOf<Long>()
        repeat(5) {
            opens += h.open(big)
            h.idle()
            h.onMain { h.a.goBack() }
            withTimeout(5_000) { while (h.onMain { h.a.nav.top } == Route.Reader) delay(20) }
            delay(300)
        }
        Log.i(TAG, "C118P2 open 300-page PDF to painted (ms): $opens")
        assertTrue("C-118: a 300-page PDF opens in under 1 s: $opens", opens.sorted()[2] < 1_000)
        h.open(big); h.idle()
        for (anim in listOf(PageAnimation.SLIDE, PageAnimation.NONE)) {
            h.onMain { h.a.controller.updateSettings { it.copy(pageAnimation = anim) } }
            delay(200)
            val first = mutableListOf<Long>(); val done = mutableListOf<Long>()
            repeat(10) {
                h.drain()
                h.onMain { h.a.controller.turnPage(next = true) }
                h.relocate()
                h.idle(200)
                first += h.onMain { h.view.lastTurnMs }; done += h.onMain { h.view.lastTurnDoneMs }
            }
            Log.i(TAG, "C118P2 turn ($anim) command to first frame (ms): $first; to done: $done")
            assertTrue(first.all { it >= 0 })
        }
    }

    private companion object { const val TAG = "EPR" }
}
