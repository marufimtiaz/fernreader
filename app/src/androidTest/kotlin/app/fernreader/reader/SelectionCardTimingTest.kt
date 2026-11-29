package app.fernreader.reader

import android.graphics.PointF
import android.graphics.Rect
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
import app.fernreader.core.pdf.PdfOpenResult
import app.fernreader.core.pdf.PdfRect
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.pdf.PdfiumEngine
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.reader.selection.SelectionCardUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C-128 (amending C-124 (4) and C-126): the selection card shows as soon as a long press selects a word, the finger still
 * down, and stays put through that finger's lift (no flicker, no second appear); when the finger moves on to grow the
 * selection, or a handle is dragged, or the page pans, it hides and shows at once when the finger lifts. EPUB (paged and
 * scrolled) and PDF. Touches are injected with known event times; the card's frames come from the card model's test hook
 * (called from its layer with its alpha).
 *
 * - Held long press: from the selection (EPUB: the page's first `selectionchange` with text, PDF: the word's rects drawn)
 *   to the first frame drawing the card at [SEEN_ALPHA] or more, the finger still down: median ≤ [HELD_LIMIT_MS].
 *   Logged too: from the long press itself (down + the long-press timeout).
 * - After a drag (the same finger growing the selection, a handle, a pan): from the finger-up event to that frame: median
 *   ≤ [LIMIT_MS] (C-126 asks for ≤ ~50 ms on a phone; the emulator gets a wide margin), none [WORST_MS] or more.
 * Three tries per case.
 */
@RunWith(AndroidJUnit4::class)
class SelectionCardTimingTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dir = File(Environment.getExternalStorageDirectory(), "Documents/C126Timing")
    private val run = java.lang.Long.toHexString(System.nanoTime())
    private val paper = File(dir, "zq-c126-timing-$run.pdf")

    @Before fun setUp() {
        inst.uiAutomation.executeShellCommand("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow").close()
        dir.deleteRecursively(); dir.mkdirs()
        paper.writeBytes(TestPdfs.bytes(pages = 2, title = "Zq C126 Timing", id = "c126a$run", text = { p: Int ->
            listOf("Quiet words on page ${p + 1} here.", "Second line ends the page ${p + 1}.")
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

    /**
     * A finger down at [from], moved to [to] in steps (the card checked hidden halfway), held, then up. Returns the up's
     * time. [pan]: the first move goes past the touch slop at once, so the page pans even when the emulator's frames are
     * slow (each injected move waits for the app; a pan that crossed the slop only after the long-press timeout would be a
     * long press).
     */
    private suspend fun drag(from: PointF, to: PointF, pan: Boolean = false, shown: () -> Boolean): Long {
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, from.x, from.y, 0))
        if (pan) {
            val slop = 2f * ViewConfiguration.get(ctx).scaledTouchSlop
            val len = kotlin.math.hypot(to.x - from.x, to.y - from.y).coerceAtLeast(1f)
            inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * slop / len, from.y + (to.y - from.y) * slop / len, 0))
        }
        for (i in 1..16) {
            delay(20)
            val f = i / 16f
            inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * f, from.y + (to.y - from.y) * f, 0))
            if (i == 8) { delay(100); assertFalse("the card is hidden while the handle moves", shown()) }
        }
        delay(150)
        assertFalse("the card is hidden while the finger holds the handle", shown())
        val up = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, up, MotionEvent.ACTION_UP, to.x, to.y, 0))
        return up
    }

    // ---- the clock: the first frame that draws the card visibly ----

    private inner class CardClock(private val a: MainActivity) {
        @Volatile private var armed = false
        /** The frames that drew the card since [arm] (time, alpha; an earlier card's appear may still be running then). */
        private val frames = java.util.Collections.synchronizedList(ArrayList<Pair<Long, Float>>())
        init { inst.runOnMainSync { a.controller.selectionCard.onDrawn = { alpha -> if (armed) frames += SystemClock.uptimeMillis() to alpha } } }
        fun arm() { frames.clear(); armed = true }
        fun stop() = inst.runOnMainSync { a.controller.selectionCard.onDrawn = null }
        /** The first frame at or after [t] that draws the card visibly, waited for; its time. */
        suspend fun firstFrom(t: Long): Long {
            var frame = 0L
            withTimeout(5_000) { while (true) { frame = synchronized(frames) { frames.firstOrNull { it.first >= t && it.second >= SEEN_ALPHA }?.first } ?: 0L; if (frame != 0L) break; delay(5) } }
            return frame
        }
        /** Waits for the first frame at or after [up] that draws the card visibly; ms from [up] to it. */
        suspend fun after(up: Long, what: String): Long {
            val ms = firstFrom(up) - up
            armed = false
            Log.i(TAG, "$what: card frame $ms ms after the finger lifted")
            return ms
        }
        /** The alphas the card was drawn with at or after [t] (C-128: a card that stayed put draws at 1 or not at all). */
        fun alphasFrom(t: Long): List<Float> = synchronized(frames) { frames.filter { it.first >= t }.map { it.second } }
        fun disarm() { armed = false }
    }

    private fun card(a: MainActivity) = a.controller.selectionCard
    private fun cardUi(a: MainActivity): SelectionCardUi? { var u: SelectionCardUi? = null; inst.runOnMainSync { u = card(a).ui.value }; return u }

    /**
     * C-128: a long press at [p] held for [holdMs] past the long-press timeout, then lifted. [selectedAt]: the selection's
     * time (uptime), read after the lift. Checks that the card showed with the finger down and stayed put through the lift
     * (no hide, no new appear: drawn at full alpha only, same session) and that the lift did not close it.
     * Returns ms from the selection to the card's first visible frame.
     */
    private suspend fun heldLongPress(a: MainActivity, clock: CardClock, p: PointF, what: String, selectedAt: suspend () -> Long, holdMs: Long = 700): Long {
        clock.arm()
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, p.x, p.y, 0))
        delay(ViewConfiguration.getLongPressTimeout() + holdMs)
        val whileDown = cardUi(a)
        val up = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, up, MotionEvent.ACTION_UP, p.x, p.y, 0))
        val sel = selectedAt()
        val frame = clock.firstFrom(down)
        val ms = frame - sel
        val fromPress = frame - (down + ViewConfiguration.getLongPressTimeout())
        Log.i(TAG, "$what: card frame $ms ms after the selection, $fromPress ms after the long press, ${frame - up} ms from the lift; shown while down: ${whileDown != null}")
        delay(400) // the lift is not a tap: the card stays
        val after = cardUi(a)
        val alphas = clock.alphasFrom(up)
        clock.disarm()
        if (whileDown == null) failures += "$what: the card was not shown with the finger still down (it came ${frame - up} ms after the lift)"
        else {
            if (after == null) failures += "$what: the card went after the finger lifted"
            else if (after.session != whileDown.session) failures += "$what: the lift opened a new card (session ${whileDown.session} -> ${after.session})"
            if (alphas.any { it < 0.99f }) failures += "$what: the card faded or appeared again after the lift: alphas $alphas"
        }
        return ms
    }

    /**
     * C-128: a long press at [p], the card waited for with the finger down, then the same finger moved to [to] in steps (the
     * card checked hidden halfway and before the lift), held, lifted. Checks the card came back at a new place. Returns ms
     * from the lift to the card's first visible frame.
     */
    private suspend fun longPressAndGrow(a: MainActivity, clock: CardClock, p: PointF, to: PointF, what: String): Long {
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, p.x, p.y, 0))
        delay(ViewConfiguration.getLongPressTimeout().toLong())
        var before: SelectionCardUi? = null
        withTimeout(3_000) { while (true) { before = cardUi(a); if (before != null) break; delay(10) } }
        delay(200) // the appear done
        for (i in 1..8) {
            delay(20)
            val f = i / 8f
            inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, p.x + (to.x - p.x) * f, p.y + (to.y - p.y) * f, 0))
            if (i == 4) { delay(100); if (cardUi(a) != null) failures += "$what: the card stayed while the finger grew the selection" }
        }
        delay(150)
        if (cardUi(a) != null) failures += "$what: the card was shown with the finger held after growing the selection"
        clock.arm()
        val up = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, up, MotionEvent.ACTION_UP, to.x, to.y, 0))
        val ms = clock.after(up, what)
        delay(300) // the selection's last report
        val after = cardUi(a)
        if (after == null) failures += "$what: no card after the lift"
        else if (after.anchor.text == before!!.anchor.text) failures += "$what: the card did not move with the grown selection (${after.anchor.text})"
        return ms
    }

    /** C-128 checks that are not times, collected and asserted with the times at the end (all are logged first). */
    private val failures = ArrayList<String>()

    /** The measured cases' times, checked together at the end of a test (all are logged first). */
    private val results = LinkedHashMap<String, List<Long>>()
    private val held = LinkedHashMap<String, List<Long>>()

    private fun check(what: String, samples: List<Long>) {
        val median = samples.sorted()[samples.size / 2]
        Log.i(TAG, "$what: $samples ms, median $median")
        results[what] = samples
    }

    private fun checkHeld(what: String, samples: List<Long>) {
        val median = samples.sorted()[samples.size / 2]
        Log.i(TAG, "$what: $samples ms after the selection, median $median")
        held[what] = samples
    }

    private fun assertTimes() {
        for (f in failures) Log.e(TAG, f)
        for ((what, samples) in held) {
            val median = samples.sorted()[samples.size / 2]
            assertTrue("$what: the card's first frame $samples ms after the selection, median $median, want ≤ $HELD_LIMIT_MS", median <= HELD_LIMIT_MS)
        }
        for ((what, samples) in results) {
            val median = samples.sorted()[samples.size / 2]
            assertTrue("$what: the card's first frame ${samples} ms after the finger lifted, median $median, want ≤ $LIMIT_MS", median <= LIMIT_MS)
            assertTrue("$what: a try took ${samples.max()} ms (≥ $WORST_MS)", samples.max() < WORST_MS)
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    // ---- EPUB ----

    private suspend fun ActivityScenario<MainActivity>.jsValue(expr: String): Any? =
        JSONTokener(js("JSON.stringify($expr)")).nextValue().let { if (it is String) JSONTokener(it).nextValue() else null }

    private suspend fun ReaderHarness.wordOnScreen(word: String): Rect? {
        val r = sc.jsValue("window.__readerTest.wordRect(${JSONObject.quote(word)})") as? JSONObject ?: return null
        val loc = IntArray(2)
        sc.onActivity { it.reader.webView.getLocationOnScreen(loc) }
        val dpr = r.getDouble("dpr")
        val x = r.getDouble("x"); val y = r.getDouble("y")
        return Rect(loc[0] + (x * dpr).toInt(), loc[1] + (y * dpr).toInt(), loc[0] + ((x + r.getDouble("w")) * dpr).toInt(), loc[1] + ((y + r.getDouble("h")) * dpr).toInt())
    }

    private fun ReaderHarness.modeAlive(): Boolean { var alive = false; sc.onActivity { alive = (it.reader.webView as ReaderWebView).selectionModeAlive }; return alive }

    /** Ends the selection (Back) and waits until the WebView's mode and the card are gone. */
    private suspend fun ReaderHarness.endSelection() {
        inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        withTimeout(3_000) { while (modeAlive() || a.controller.selectionCard.shown) delay(20) }
        delay(300)
    }

    private fun epub(settings: (ReaderSettings) -> ReaderSettings = { it }, block: suspend CoroutineScope.(ReaderHarness, CardClock) -> Unit): Unit = runBlocking {
        val wp = warAndPeace()
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val hr = ReaderHarness(sc, this)
            hr.ready()
            val clock = CardClock(hr.a)
            try {
                sc.onActivity { it.controller.updateSettings { s -> settings(ReaderSettings()).copy(sheetTab = s.sheetTab) } }
                hr.a.settingsStored()
                hr.open(wp)
                hr.tocJump("CHAPTER I"); hr.quiet()
                block(hr, clock)
            } finally {
                clock.stop()
                inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); hr.still()
                sc.onActivity { it.controller.updateSettings { ReaderSettings() } }
                hr.a.settingsStored()
                hr.stop()
            }
        }
    }

    private suspend fun ReaderHarness.wordCentre(word: String): PointF = wordOnScreen(word).let {
        assertNotNull("\"$word\" on screen", it)
        PointF(it!!.exactCenterX(), it.exactCenterY())
    }

    /** C-128: a held long press on [word]; ms from the page's selection to the card. */
    private suspend fun ReaderHarness.epubLongPress(clock: CardClock, word: String): Long {
        val p = wordCentre(word)
        drain()
        return heldLongPress(a, clock, p, "epub long press on $word", selectedAt = {
            next(5_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi != null } }
            val wall = (sc.jsValue("window.__readerTest.selectionStartedAt()") as Number).toLong()
            assertTrue("the page saw the selection", wall > 0)
            wall - (System.currentTimeMillis() - SystemClock.uptimeMillis())
        })
    }

    /** C-128: a long press on [word], then the same finger grows the selection to [toWord]; ms from the lift to the card. */
    private suspend fun ReaderHarness.epubLongPressAndGrow(clock: CardClock, word: String, toWord: String): Long {
        val p = wordCentre(word); val to = wordCentre(toWord)
        drain()
        val ms = longPressAndGrow(a, clock, p, to, "epub long press on $word grown to $toWord")
        next(5_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi != null } }
        return ms
    }

    @Test fun epub_paged_long_press_grow_and_handle_drag(): Unit = epub { hr, clock ->
        val press = ArrayList<Long>(); val handle = ArrayList<Long>(); val grow = ArrayList<Long>()
        val handleH = handleHeight()
        repeat(TRIES) {
            press += hr.epubLongPress(clock, "Genoa")
            // the start handle hangs under the selection's start: drag it up a line, onto the word above
            val w = hr.wordOnScreen("Genoa")!!
            val from = PointF(w.left - handleH / 4f, w.bottom + handleH / 2f)
            val to = PointF(from.x, from.y - w.height() * 1.5f)
            clock.arm()
            val up = drag(from, to) { hr.a.controller.selectionCard.shown }
            handle += clock.after(up, "epub handle drag")
            hr.endSelection()
            grow += hr.epubLongPressAndGrow(clock, "Lucca", "Genoa")
            hr.endSelection()
        }
        checkHeld("epub paged long press, finger held", press)
        check("epub paged handle drag", handle)
        check("epub paged long press and move", grow)
        assertTimes()
    }

    @Test fun epub_scrolled_long_press_handle_drag_and_page_pan(): Unit = epub({ it.copy(flow = Flow.SCROLLED) }) { hr, clock ->
        val press = ArrayList<Long>(); val handle = ArrayList<Long>(); val pan = ArrayList<Long>()
        val handleH = handleHeight()
        repeat(TRIES) { i ->
            press += hr.epubLongPress(clock, "Genoa")
            val w = hr.wordOnScreen("Genoa")!!
            val from = PointF(w.right + handleH / 4f, w.bottom + handleH / 2f) // the end handle: drag it a line down
            val to = PointF(from.x, from.y + w.height() * 1.5f)
            clock.arm()
            val up = drag(from, to) { hr.a.controller.selectionCard.shown }
            handle += clock.after(up, "epub scrolled handle drag")
            // the page panned slowly (held before the lift: no fling), up then back down on the next try (at the chapter's
            // top a pan down would not scroll, and the held finger would make a long press)
            // the card's appear animation ends first: on the emulator a frame of it over the scrolled page takes 100-250 ms
            // with animations on, and a pan started meanwhile reaches the WebView only after its long-press timeout
            delay(400)
            val x = w.left - handleH.toFloat(); val y = w.bottom + 4f * w.height()
            val dy = (if (i % 2 == 0) -1 else 1) * 3f * w.height()
            clock.arm()
            val upPan = drag(PointF(x.coerceAtLeast(handleH.toFloat()), y), PointF(x.coerceAtLeast(handleH.toFloat()), y + dy), pan = true) { hr.a.controller.selectionCard.shown }
            pan += clock.after(upPan, "epub scrolled page pan")
            hr.endSelection()
        }
        checkHeld("epub scrolled long press, finger held", press)
        check("epub scrolled handle drag", handle)
        check("epub scrolled page pan", pan)
        assertTimes()
    }

    private fun handleHeight(): Int {
        val a = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.textSelectHandle))
        return try { a.getDrawable(0)?.intrinsicHeight ?: 60 } finally { a.recycle() }
    }

    // ---- PDF ----

    @Test fun pdf_long_press_grow_and_handle_drag(): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            lateinit var a: MainActivity
            sc.onActivity { a = it }
            val events = kotlinx.coroutines.channels.Channel<FromWeb>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val job = launch(Job(), start = CoroutineStart.UNDISPATCHED) { a.pdfReader.events.collect { events.send(it) } }
            val clock = CardClock(a)
            fun <T> onMain(block: () -> T): T { var r: T? = null; sc.onActivity { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }
            fun onScreen(p: Int, r: PdfRect, atStart: Boolean = false): PointF {
                val pt = onMain { a.pdfReader.view.pointOnView(p, if (atStart) r.left + 1f else (r.left + r.right) / 2, (r.top + r.bottom) / 2)!! }
                val loc = onMain { IntArray(2).also { a.pdfReader.view.getLocationOnScreen(it) } }
                return PointF(loc[0] + pt.x, loc[1] + pt.y)
            }
            suspend fun selection() = withTimeout(5_000) { while (true) { val e = events.receive(); if (e is FromWeb.Selection && e.cfi != null) break } }
            try {
                withTimeout(15_000) { a.reader.isReady.first { it } }
                sc.onActivity { it.controller.updateSettings { s -> ReaderSettings().copy(sheetTab = s.sheetTab) } }
                a.settingsStored()
                while (events.tryReceive().getOrNull() != null) Unit
                sc.onActivity { it.openBook(SourceRef.File(paper.path)) }
                withTimeout(15_000) { while (events.receive() !is FromWeb.Painted) Unit }
                withTimeout(10_000) { a.controller.state.first { !it.loading && it.pdf } }
                val doc = (PdfiumEngine().open(paper.path) as PdfOpenResult.Ok).document
                val (endsBox, pageFirst) = try {
                    val text = doc.text(0)
                    val ends = text.indexOf("ends"); val page = text.indexOf("page")
                    suspend fun box(s: Int, e: Int) = doc.rects(0, s, e).let { r -> PdfRect(r.minOf { it.left }, r.minOf { it.top }, r.maxOf { it.right }, r.maxOf { it.bottom }) }
                    box(ends, ends + 4) to box(page, page + 1)
                } finally { doc.close() }
                val press = ArrayList<Long>(); val handle = ArrayList<Long>(); val grow = ArrayList<Long>()
                repeat(TRIES) {
                    while (events.tryReceive().getOrNull() != null) Unit
                    press += heldLongPress(a, clock, onScreen(0, endsBox), "pdf long press", selectedAt = {
                        selection()
                        onMain { a.pdfReader.view.marks.selectionDrawnAt }
                    })
                    val start = onMain { a.pdfReader.view.marks.handleRects()!!.first }
                    val loc = onMain { IntArray(2).also { a.pdfReader.view.getLocationOnScreen(it) } }
                    val from = PointF(loc[0] + start.exactCenterX(), loc[1] + start.exactCenterY())
                    val p0 = onScreen(0, endsBox, atStart = true); val p1 = onScreen(0, pageFirst, atStart = true)
                    clock.arm()
                    val upDrag = drag(from, PointF(from.x + (p1.x - p0.x), from.y + (p1.y - p0.y))) { a.controller.selectionCard.shown }
                    selection()
                    handle += clock.after(upDrag, "pdf handle drag")
                    suspend fun endSelection() {
                        inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        withTimeout(3_000) { while (onMain { a.pdfReader.view.marks.selection != null || a.controller.selectionCard.shown }) delay(20) }
                        delay(300)
                    }
                    endSelection()
                    // C-128: the long press's finger grows the selection from "ends" over "the" to "page"
                    while (events.tryReceive().getOrNull() != null) Unit
                    grow += longPressAndGrow(a, clock, onScreen(0, endsBox), onScreen(0, pageFirst), "pdf long press grown to page")
                    selection()
                    endSelection()
                }
                checkHeld("pdf long press, finger held", press)
                check("pdf handle drag", handle)
                check("pdf long press and grow", grow)
                assertTimes()
            } finally {
                clock.stop()
                sc.onActivity { it.controller.updateSettings { ReaderSettings() } }
                a.settingsStored()
                job.cancel()
            }
        }
    }

    companion object {
        private const val TAG = "C126Timing"
        private const val TRIES = 3
        const val LIMIT_MS = 150L
        /** C-128: the card within 100 ms of the long press selecting the word, the finger still down. */
        const val HELD_LIMIT_MS = 100L
        const val WORST_MS = 300L
        /** Clearly seen: C-126's appear starts at 0.4. */
        const val SEEN_ALPHA = 0.3f
    }
}
