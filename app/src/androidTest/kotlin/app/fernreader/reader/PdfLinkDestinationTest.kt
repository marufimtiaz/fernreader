package app.fernreader.reader

import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.fernreader.MainActivity
import app.fernreader.core.data.Flow
import app.fernreader.core.data.ReaderSettings
import app.fernreader.core.data.SourceRef
import app.fernreader.core.pdf.PdfDest
import app.fernreader.core.pdf.PdfLocator
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.reader.bridge.FromWeb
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C-132 (5): a PDF internal link lands at its destination's place on the page (not the page's top), with the real
 * engine (PDFium and the destination shim) and view: Scroll mode puts the destination near the top of the screen;
 * Pages mode fitted stays fitted on the destination page; zoomed it keeps the zoom and shows the point at the top left;
 * FitR zooms to its rectangle; a GoTo action's destination is read as a /Dest's; Back returns to where the link was.
 * Pages are 300 x 400 pt; destinations are written in PDF user space (y up from the bottom).
 */
@RunWith(AndroidJUnit4::class)
class PdfLinkDestinationTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dir = File(Environment.getExternalStorageDirectory(), "Documents/C132Links")
    private val run = java.lang.Long.toHexString(System.nanoTime())
    private val book = File(dir, "zq-c132-links-$run.pdf")
    private val density = ctx.resources.displayMetrics.density

    private fun shell(cmd: String) = inst.uiAutomation.executeShellCommand(cmd).use { p ->
        ParcelFileDescriptor.AutoCloseInputStream(p).readBytes().decodeToString()
    }

    @Before fun setUp() {
        shell("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow")
        dir.deleteRecursively(); dir.mkdirs()
        // Page 2 (index 1) holds the links, in a row near its top (y 360..390 from the bottom, i.e. 10..40 from the top).
        book.writeBytes(TestPdfs.bytes(pages = 12, title = "Zq C132 Links", id = "c132b5$run", text = { p -> listOf("Words on page ${p + 1}.") }, links = listOf(
            TestPdfs.Link(page = 1, rect = listOf(10, 360, 60, 390), toPage = 6, view = "/XYZ 0 150 null"), // y 250 from the top
            TestPdfs.Link(page = 1, rect = listOf(70, 360, 120, 390), toPage = 6, view = "/XYZ 150 300 0", goToAction = true), // (150, 100)
            TestPdfs.Link(page = 1, rect = listOf(130, 360, 180, 390), toPage = 8, view = "/FitR 50 250 150 300"), // top-left (50,100)-(150,150)
            TestPdfs.Link(page = 1, rect = listOf(190, 360, 240, 390), toPage = 9, view = "/FitH 180"), // top 220
        )))
        liftAStrayFinger()
    }

    @After fun tearDown() { dir.deleteRecursively() }

    private inner class H(val sc: ActivityScenario<MainActivity>, scope: CoroutineScope) {
        lateinit var a: MainActivity
        private val ch = Channel<FromWeb>(Channel.UNLIMITED)
        private val job: Job
        init {
            sc.onActivity { a = it }
            job = scope.launch(Job(), start = CoroutineStart.UNDISPATCHED) { a.pdfReader.events.collect { ch.send(it) } }
        }
        val view get() = a.pdfReader.view
        /** What the test is waiting for (a timeout names it). */
        var step = ""
        fun stop() = job.cancel()
        fun drain() { while (ch.tryReceive().getOrNull() != null) Unit }
        suspend fun <T : FromWeb> next(ms: Long = 10_000, accept: (FromWeb) -> T?): T = withTimeout(ms) {
            while (true) { accept(ch.receive())?.let { return@withTimeout it } }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
        suspend fun relocate(ms: Long = 10_000, ok: (FromWeb.Relocate) -> Boolean = { true }) = next(ms) { e -> (e as? FromWeb.Relocate)?.takeIf(ok) }
        suspend fun open() {
            drain()
            sc.onActivity { it.openBook(SourceRef.File(book.path)) }
            next(15_000) { it as? FromWeb.Painted }
            withTimeout(10_000) { a.controller.state.first { !it.loading && it.pdf } }
        }
        fun <T> onMain(block: () -> T): T { var r: T? = null; sc.onActivity { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }
        /** Page [p]'s point ([x], [y]) in PDF points from the top-left, in view px now. */
        fun at(p: Int, x: Float, y: Float) = onMain { view.pointOnView(p, x, y)!! }
        /** Shows page 2 (index 1) with its top at the screen's top and waits for its links. */
        suspend fun toLinkPage(pos: PdfLocator.Position = PdfLocator.Position(1)) {
            step = "page 2 shown"
            onMain { view.goTo(pos) }
            relocate { it.cfi.startsWith("pdf:p=1;") }
            withTimeout(5_000) { while (1 !in onMain { view.linkPages }) delay(50) }
        }
        /** Taps the link over [x0]..[x1] of page 2's top row and waits until the view comes to rest at its destination. */
        suspend fun tapLink(x0: Float, x1: Float): FromWeb.Relocate {
            val pt = at(1, (x0 + x1) / 2f, 25f)
            val loc = onMain { IntArray(2).also { view.getLocationOnScreen(it) } }
            // a tap within the double-tap timeout of the last one would be its double tap (no link)
            delay(android.view.ViewConfiguration.getDoubleTapTimeout() + 50L)
            drain()
            step = "history after tapping the link at $x0 (view point $pt)"
            tapAt(loc[0] + pt.x, loc[1] + pt.y)
            assertEquals(1, next { it as? FromWeb.History }.depth)
            step = "relocate after the link at $x0"
            return relocate()
        }
    }

    private fun run(settings: (ReaderSettings) -> ReaderSettings = { it }, block: suspend CoroutineScope.(H) -> Unit): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val h = H(sc, this)
            try {
                withTimeout(15_000) { h.a.reader.isReady.first { it } }
                sc.onActivity { it.controller.updateSettings { s -> settings(ReaderSettings()).copy(sheetTab = s.sheetTab) } }
                h.a.settingsStored()
                h.open()
                block(h)
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("timed out at: ${h.step}", e)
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

    private val margin get() = 16f * density
    private fun near(expected: Float, actual: Float, what: String) = assertEquals(what, expected, actual, 2f)

    @Test fun the_engine_reads_each_destination() = run { h ->
        h.toLinkPage()
        val links = h.onMain { h.view.linksOn(1) }
        assertEquals(listOf(6, 6, 8, 9), links.map { it.page })
        assertEquals(PdfDest(6, PdfDest.Kind.XYZ, left = 0f, top = 250f), links[0].dest)
        assertEquals(PdfDest(6, PdfDest.Kind.XYZ, left = 150f, top = 100f), links[1].dest) // a GoTo action's; zoom 0 = keep
        assertEquals(PdfDest(8, PdfDest.Kind.FIT_R, left = 50f, top = 100f, right = 150f, bottom = 150f), links[2].dest)
        assertEquals(PdfDest(9, PdfDest.Kind.FIT_H, top = 220f), links[3].dest)
    }

    @Test fun scroll_mode_lands_at_the_destination_near_the_top_and_back_returns() = run({ it.copy(flow = Flow.SCROLLED) }) { h ->
        h.toLinkPage()
        h.tapLink(10f, 60f)
        near(margin, h.at(6, 0f, 250f).y, "the destination's top near the screen's top")
        assertTrue("not the page's top", h.at(6, 0f, 0f).y < -100f)
        assertEquals(1.0, (PdfLocator.parse(h.onMain { h.view.position() }.toString()) as PdfLocator.Position).zoom, 0.001)
        // A GoTo action's destination lands the same way.
        h.drain()
        h.step = "back to page 2 (1)"
        h.a.runOnUiThread { h.a.goBack() }
        h.relocate { it.cfi.startsWith("pdf:p=1;") }
        withTimeout(5_000) { while (1 !in h.onMain { h.view.linkPages }) delay(50) }
        h.tapLink(70f, 120f)
        near(margin, h.at(6, 150f, 100f).y, "the action's destination near the top")
        // FitH: its top near the top too.
        h.step = "back to page 2 (2)"
        h.drain()
        h.a.runOnUiThread { h.a.goBack() }
        h.relocate { it.cfi.startsWith("pdf:p=1;") }
        withTimeout(5_000) { while (1 !in h.onMain { h.view.linkPages }) delay(50) }
        h.tapLink(190f, 240f)
        near(margin, h.at(9, 0f, 220f).y, "FitH's top near the screen's top")
        // Back: where the link was tapped (page 2's top).
        h.drain()
        h.step = "back to page 2 (3)"
        h.a.runOnUiThread { h.a.goBack() }
        assertEquals(0, h.next { it as? FromWeb.History }.depth)
        h.relocate { it.cfi.startsWith("pdf:p=1;") }
        near(0f, h.at(1, 0f, 0f).y, "back at page 2's top")
    }

    @Test fun pages_mode_fitted_stays_fitted_on_the_destination_page() = run { h ->
        h.toLinkPage()
        val r = h.tapLink(10f, 60f)
        assertEquals(6, r.sectionIndex)
        val pos = PdfLocator.parse(r.cfi) as PdfLocator.Position
        assertEquals(1.0, pos.zoom, 0.001)
        val pt = h.at(6, 0f, 250f)
        assertTrue("the destination is on screen: $pt", pt.y > 0 && pt.y < h.onMain { h.view.height })
    }

    @Test fun pages_mode_zoomed_keeps_the_zoom_and_shows_the_point_at_the_top_left() = run { h ->
        h.toLinkPage(PdfLocator.Position(1, zoom = 2.5, x = 0.0, y = 0.0))
        val r = h.tapLink(70f, 120f)
        assertEquals(6, r.sectionIndex)
        assertEquals(2.5, (PdfLocator.parse(r.cfi) as PdfLocator.Position).zoom, 0.001)
        val pt = h.at(6, 150f, 100f)
        near(margin, pt.x, "x"); near(margin, pt.y, "y")
    }

    @Test fun fit_r_zooms_to_its_rectangle() = run { h ->
        h.toLinkPage()
        val r = h.tapLink(130f, 180f)
        assertEquals(8, r.sectionIndex)
        val pos = PdfLocator.parse(r.cfi) as PdfLocator.Position
        assertTrue("zoomed in: ${pos.zoom}", pos.zoom > 2.0)
        val a = h.at(8, 50f, 100f); val b = h.at(8, 150f, 150f)
        val w = h.onMain { h.view.width }; val hh = h.onMain { h.view.height }
        assertTrue("the rectangle is on screen: $a $b", a.x >= -2 && a.y >= -2 && b.x <= w + 2 && b.y <= hh + 2)
        near(w / 2f, (a.x + b.x) / 2f, "centred")
    }
}
