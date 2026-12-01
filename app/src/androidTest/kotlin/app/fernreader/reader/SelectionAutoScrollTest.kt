package app.fernreader.reader

import android.graphics.PointF
import android.os.Environment
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.fernreader.MainActivity
import app.fernreader.core.data.Flow
import app.fernreader.core.data.ReaderSettings
import app.fernreader.core.data.SourceRef
import app.fernreader.core.pdf.PdfLocator
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.reader.bridge.FromWeb
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C-132 (6): in Scroll mode a selection dragged to the top or bottom edge scrolls the text by itself, so it can grow past
 * the screen: the selecting finger (long press, then moved without lifting) and a handle, EPUB (scrolled flow) and PDF
 * (Scroll mode; C-118 (6): across pages). While the finger is held in the edge zone the text keeps scrolling and the
 * selection keeps growing, the C-128 card stays hidden; on the lift the scrolling stops and the card comes back. The
 * EPUB handle is held as a real finger rests on it (a pixel of movement now and then): the WebView's handle moves the
 * selection's end on its moves, the page only scrolls; the WebView does not report that handle's release after the page
 * scrolled under it, so the card comes back when the handle has been still for a moment (HANDLE_IDLE_MS, 200 ms).
 * Logs the growth (tag EPR, "C132 autoscroll ...").
 */
@RunWith(AndroidJUnit4::class)
class SelectionAutoScrollTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dir = File(Environment.getExternalStorageDirectory(), "Documents/C132Scroll")
    private val run = java.lang.Long.toHexString(System.nanoTime())
    private val paper = File(dir, "zq-c132-scroll-$run.pdf")

    @Before fun setUp() {
        inst.uiAutomation.executeShellCommand("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow").close()
        dir.deleteRecursively(); dir.mkdirs()
        // 8 text lines per page, from 100 pt above the bottom down, 12 pt apart (TestPdfs)
        paper.writeBytes(TestPdfs.bytes(pages = 8, title = "Zq C132 Scroll", id = "c132s6$run", text = { p ->
            List(8) { i -> "Line ${i + 1} of page ${p + 1} with several plain words" }
        }))
        liftAStrayFinger()
    }

    @After fun tearDown() { dir.deleteRecursively() }

    // ---- touches ----

    private fun inject(e: MotionEvent) { e.source = InputDevice.SOURCE_TOUCHSCREEN; assertTrue("injected", inst.uiAutomation.injectInputEvent(e, true)); e.recycle() }
    private fun liftAStrayFinger() {
        val now = SystemClock.uptimeMillis()
        val e = MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, 0f, 0f, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        inst.uiAutomation.injectInputEvent(e, true); e.recycle()
    }

    /** A finger held down at [p] from [down] (uptime). */
    private class Finger(val down: Long, var at: PointF)

    private fun press(p: PointF): Finger {
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, p.x, p.y, 0))
        return Finger(down, p)
    }
    private suspend fun Finger.moveTo(to: PointF, steps: Int = 12) {
        val from = at
        for (i in 1..steps) {
            delay(20)
            val f = i / steps.toFloat()
            inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * f, from.y + (to.y - from.y) * f, 0))
        }
        at = to
    }
    private fun Finger.lift() = inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, at.x, at.y, 0))
    /** Holds the finger for [ms] as a real one rests: a move of a pixel or two every 50 ms around where it is. */
    private suspend fun Finger.rest(ms: Long) {
        val end = SystemClock.uptimeMillis() + ms
        var i = 0
        while (SystemClock.uptimeMillis() < end) {
            delay(50)
            val dx = if (i++ % 2 == 0) 1f else -1f
            inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, at.x + dx, at.y, 0))
        }
    }

    private val density = ctx.resources.displayMetrics.density
    private fun handleHeight(): Int {
        val a = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.textSelectHandle))
        return try { a.getDrawable(0)?.intrinsicHeight ?: 60 } finally { a.recycle() }
    }

    /**
     * Holds the finger still in the zone for [ms]: the text must scroll meanwhile ([running] true, [grown] growing) with the
     * card hidden; then lifts and checks the scroll stopped and the card came back. Returns the growth while held.
     */
    private suspend fun holdAndLift(
        f: Finger, what: String, ms: Long, running: suspend () -> Boolean, grown: suspend () -> Int, cardShown: () -> Boolean,
        why: suspend () -> String = { "" }, resting: Boolean = false,
    ): Int {
        assertNotNull("$what: the text starts scrolling at the edge (stopped: ${why()})", withTimeoutOrNull(2_000) { while (!running()) delay(20); true })
        val g0 = grown()
        if (resting) f.rest(ms) else delay(ms)
        assertTrue("$what: still scrolling while the finger is held (stopped: ${why()})", running())
        assertFalse("$what: the card is hidden while the text scrolls", cardShown())
        val g1 = grown()
        f.lift()
        assertNotNull("$what: the scrolling stops on the lift", withTimeoutOrNull(1_000) { while (running()) delay(10); true })
        assertNotNull("$what: the card comes back after the lift", withTimeoutOrNull(2_000) { while (!cardShown()) delay(20); true })
        Log.i("EPR", "C132 autoscroll $what: grew $g0 -> $g1 in $ms ms")
        assertTrue("$what: the selection grew while held ($g0 -> $g1)", g1 > g0)
        return g1 - g0
    }

    // ---- EPUB ----

    private suspend fun ActivityScenario<MainActivity>.jsValue(expr: String): Any? =
        JSONTokener(js("JSON.stringify($expr)")).nextValue().let { if (it is String) JSONTokener(it).nextValue() else null }

    private suspend fun ReaderHarness.wordCentre(word: String): PointF {
        val r = sc.jsValue("window.__readerTest.wordRect(${JSONObject.quote(word)})") as? JSONObject
        assertNotNull("\"$word\" on screen", r)
        val loc = IntArray(2)
        sc.onActivity { it.reader.webView.getLocationOnScreen(loc) }
        val dpr = r!!.getDouble("dpr")
        return PointF(loc[0] + ((r.getDouble("x") + r.getDouble("w") / 2) * dpr).toFloat(), loc[1] + ((r.getDouble("y") + r.getDouble("h") / 2) * dpr).toFloat())
    }

    /** The WebView's bottom edge on screen, minus [inset] px. */
    private fun ReaderHarness.webBottom(inset: Float): Float {
        val loc = IntArray(2); var h = 0
        sc.onActivity { it.reader.webView.getLocationOnScreen(loc); h = it.reader.webView.height }
        return loc[1] + h - inset
    }

    private suspend fun ReaderHarness.epubAutoScrolling() = sc.jsValue("window.__readerTest.autoScrolling()") == true
    private suspend fun ReaderHarness.stopReason() = sc.jsValue("window.__readerTest.autoScrollStopped()").toString()
    private suspend fun ReaderHarness.selectionLength() = (sc.jsValue("window.__readerTest.selectionLength()") as Number).toInt()
    private fun ReaderHarness.modeAlive(): Boolean { var alive = false; sc.onActivity { alive = (it.reader.webView as ReaderWebView).selectionModeAlive }; return alive }

    @Test fun epub_scrolled_the_finger_and_a_handle_at_the_bottom_edge_scroll_and_grow_the_selection(): Unit = runBlocking {
        val wp = warAndPeace()
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val hr = ReaderHarness(sc, this)
            hr.ready()
            try {
                sc.onActivity { it.controller.updateSettings { s -> ReaderSettings().copy(flow = Flow.SCROLLED, sheetTab = s.sheetTab) } }
                hr.a.settingsStored()
                hr.open(wp)
                hr.tocJump("CHAPTER I"); hr.quiet()
                val card = { hr.a.controller.selectionCard.shown }
                val dpr = (sc.jsValue("window.devicePixelRatio") as Number).toFloat()
                val loc = IntArray(2); sc.onActivity { it.reader.webView.getLocationOnScreen(loc) }
                // 1. The end handle: a long press on "Genoa", lifted; the handle under the word's end dragged to the bottom
                // edge and held.
                val p = press(hr.wordCentre("Genoa"))
                delay(ViewConfiguration.getLongPressTimeout() + 300L)
                withTimeout(3_000) { while (!hr.modeAlive()) delay(20) }
                p.lift()
                withTimeout(3_000) { while (!card()) delay(20) }
                delay(400)
                val r = sc.jsValue("window.__readerTest.selectionRect()") as JSONObject
                val hh = handleHeight()
                val handle = PointF(loc[0] + ((r.getDouble("x") + r.getDouble("w")) * dpr).toFloat() + hh / 4f, loc[1] + ((r.getDouble("y") + r.getDouble("h")) * dpr).toFloat() + hh / 2f)
                val g = press(handle)
                g.moveTo(PointF(handle.x, hr.webBottom(2f * density)), steps = 16)
                holdAndLift(g, "epub end handle", 1_200, { hr.epubAutoScrolling() }, { hr.selectionLength() }, card, { hr.stopReason() }, resting = true)
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                withTimeout(3_000) { while (hr.modeAlive() || card()) delay(20) }
                // 2. The selecting finger: a long press on "Genoa" again, then moved to the bottom edge without lifting, held.
                hr.tocJump("CHAPTER I"); hr.quiet()
                val f = press(hr.wordCentre("Genoa"))
                delay(ViewConfiguration.getLongPressTimeout() + 300L)
                withTimeout(3_000) { while (!hr.modeAlive()) delay(20) }
                f.moveTo(PointF(f.at.x, hr.webBottom(4f * density)))
                holdAndLift(f, "epub finger", 1_200, { hr.epubAutoScrolling() }, { hr.selectionLength() }, card, { hr.stopReason() })
            } finally {
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); hr.still()
                sc.onActivity { it.controller.updateSettings { ReaderSettings() } }
                hr.a.settingsStored()
                hr.stop()
            }
        }
    }

    // ---- PDF ----

    @Test fun pdf_scroll_the_finger_and_a_handle_at_an_edge_scroll_and_grow_the_selection_across_pages(): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            lateinit var a: MainActivity
            sc.onActivity { a = it }
            val events = kotlinx.coroutines.channels.Channel<FromWeb>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val job = launch(Job(), start = CoroutineStart.UNDISPATCHED) { a.pdfReader.events.collect { events.send(it) } }
            fun <T> onMain(block: () -> T): T { var r: T? = null; sc.onActivity { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }
            val view = { a.pdfReader.view }
            fun screen(x: Float, y: Float): PointF { val l = onMain { IntArray(2).also { view().getLocationOnScreen(it) } }; return PointF(l[0] + x, l[1] + y) }
            val card = { a.controller.selectionCard.shown }
            val running = { onMain { view().isAutoScrolling } }
            /** How far the selection reaches: its last char as (page, index) folded into one number. */
            val reach = { onMain { view().marks.selection?.let { it.last.page * 100_000 + it.last.index } ?: -1 } }
            val start = { onMain { view().marks.selection?.let { it.first.page * 100_000 + it.first.index } ?: -1 } }
            try {
                withTimeout(15_000) { a.reader.isReady.first { it } }
                sc.onActivity { it.controller.updateSettings { s -> ReaderSettings().copy(flow = Flow.SCROLLED, sheetTab = s.sheetTab) } }
                a.settingsStored()
                while (events.tryReceive().getOrNull() != null) Unit
                sc.onActivity { it.openBook(SourceRef.File(paper.path)) }
                withTimeout(15_000) { while (events.receive() !is FromWeb.Painted) Unit }
                withTimeout(10_000) { a.controller.state.first { !it.loading && it.pdf } }
                /** Page [pg]'s text line [line] (1-based), on screen: a word near its start. */
                fun lineOnScreen(pg: Int, line: Int): PointF {
                    val pt = onMain { view().pointOnView(pg, 40f, 400f - 100f + 12f * (line - 1) - 4f)!! }
                    return screen(pt.x, pt.y)
                }
                suspend fun longPress(at: PointF): Finger {
                    val f = press(at)
                    delay(ViewConfiguration.getLongPressTimeout() + 300L)
                    withTimeout(3_000) { while (onMain { view().marks.selection } == null) delay(20) }
                    return f
                }
                val h = onMain { view().height }
                // 1. The selecting finger: a long press on page 1's first text line, moved to the bottom edge and held.
                val f = longPress(lineOnScreen(0, 1))
                f.moveTo(PointF(f.at.x, screen(0f, h - 4f * density).y))
                holdAndLift(f, "pdf finger", 1_200, { running() }, { reach() }, card)
                val sel = onMain { view().marks.selection!! }
                assertEquals("it starts where the long press was", 0, sel.first.page)
                assertTrue("it runs on past page 1 (Scroll mode: across pages): $sel", sel.last.page >= 1)
                assertTrue("the strip scrolled", onMain { view().position()!!.page } >= 1)
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                withTimeout(3_000) { while (onMain { view().marks.selection != null } || card()) delay(20) }
                // 2. The start handle: a word on page 4 selected (lifted), its start handle dragged to the top edge and held:
                // the strip scrolls back up and the start moves to an earlier page.
                onMain { view().goTo(PdfLocator.Position(3)) }
                delay(500)
                longPress(lineOnScreen(3, 5)).lift()
                withTimeout(3_000) { while (!card()) delay(20) }
                delay(400)
                val s0 = onMain { view().marks.selection!! }
                val hr = onMain { view().marks.handleRects()!!.first }
                val g = press(screen(hr.exactCenterX(), hr.exactCenterY()))
                g.moveTo(PointF(g.at.x, screen(0f, 2f * density).y), steps = 16)
                holdAndLift(g, "pdf start handle", 800, { running() }, { -start() }, card)
                val s1 = onMain { view().marks.selection!! }
                assertTrue("the start moved to an earlier page ($s0 -> $s1)", s1.first.page < s0.first.page)
            } finally {
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                sc.onActivity { it.controller.updateSettings { ReaderSettings() } }
                a.settingsStored()
                job.cancel()
            }
        }
    }
}
