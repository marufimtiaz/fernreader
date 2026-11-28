package app.fernreader.reader

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import app.fernreader.EpubReaderApp
import app.fernreader.MainActivity
import app.fernreader.TestBooks
import app.fernreader.core.data.PageAnimation
import app.fernreader.core.data.ReaderSettings
import app.fernreader.core.data.ReaderSheetTab
import app.fernreader.core.data.ReadingThemeId
import app.fernreader.core.data.SourceRef
import app.fernreader.core.pdf.PdfLayout
import app.fernreader.core.pdf.PdfMode
import app.fernreader.core.pdf.PdfSize
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.reader.display.PdfPageColors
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/**
 * C-118 (4) and (7), ADR 0002 part 3, with the real engine and view:
 * - the theme and Extra dim recolour an open PDF page as their colour matrices say (paper, the page's dark square and its
 *   text sampled from a screenshot), each change with one redraw and no render; a still themed and dimmed page draws no
 *   frames;
 * - the settings for flowing text are hidden while a PDF is open and shown again for an EPUB;
 * - Battery Saver (adb) makes the PDF Black with no page-turn animation and the lowest refresh rate, and gives it back;
 * - in the background (C-113) the view renders nothing and comes back where it was; short of memory it keeps only the
 *   visible page.
 */
@RunWith(AndroidJUnit4::class)
class PdfDisplayTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dev = UiDevice.getInstance(inst)
    private val graph get() = (ctx.applicationContext as EpubReaderApp).graph
    private val dir = File(Environment.getExternalStorageDirectory(), "Documents/C118Display")
    private val run = java.lang.Long.toHexString(System.nanoTime())
    private val pdf = File(dir, "zq-c118-display-$run.pdf")

    private fun shell(cmd: String) = inst.uiAutomation.executeShellCommand(cmd).use { p ->
        ParcelFileDescriptor.AutoCloseInputStream(p).readBytes().decodeToString()
    }

    @Before fun setUp() {
        shell("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow")
        dir.deleteRecursively(); dir.mkdirs()
        pdf.writeBytes(TestPdfs.bytes(pages = 12, title = "Zq C118 Display", id = "c118d$run"))
        val now = SystemClock.uptimeMillis() // a finger left down by an earlier test
        MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, 0f, 0f, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            .also { inst.uiAutomation.injectInputEvent(it, true); it.recycle() }
    }

    @After fun tearDown() { dir.deleteRecursively() }

    // ---- harness ----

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
        suspend fun open(f: File) {
            drain()
            sc.onActivity { it.openBook(SourceRef.File(f.path)) }
            next(15_000) { it as? FromWeb.Painted }
            withTimeout(10_000) { a.controller.state.first { !it.loading && it.pdf } }
        }
        fun <T> onMain(block: () -> T): T { var r: T? = null; sc.onActivity { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }
        fun renders() = onMain { view.renders + view.tileRenders }
        fun draws() = onMain { view.draws }
        suspend fun idle(quietMs: Long = 400) = withTimeout(10_000) {
            var last = -1; var since = SystemClock.uptimeMillis()
            while (true) {
                val n = renders()
                if (n != last) { last = n; since = SystemClock.uptimeMillis() }
                else if (SystemClock.uptimeMillis() - since >= quietMs) break
                delay(50)
            }
        }
        suspend fun settings(change: (ReaderSettings) -> ReaderSettings) {
            onMain { a.controller.updateSettings(change) }
            a.settingsStored()
        }

        /** A screenshot and where page 0's (300 x 400 pt) points land on it, in Pages mode. */
        inner class Shot {
            val bmp: Bitmap = inst.uiAutomation.takeScreenshot()!!
            private val loc = onMain { IntArray(2).also { view.getLocationOnScreen(it) } }
            private val w = onMain { view.width }; private val hh = onMain { view.height }
            val r = PdfLayout(PdfMode.PAGES, listOf(PdfSize(300f, 400f)), w, hh).pageRect(0)
            /** The pixel at page point ([x], [y]) (PDF points, origin bottom-left as in the file). */
            fun at(x: Float, y: Float) = bmp.getPixel((loc[0] + r.left + r.width * x / 300).toInt(), (loc[1] + r.top + r.height * (1 - y / 400)).toInt())
            /** The pixels of the page area [x0]..[x1], [y0]..[y1] (points). */
            fun area(x0: Float, y0: Float, x1: Float, y1: Float): List<Int> {
                val out = ArrayList<Int>()
                var y = y0
                while (y <= y1) { var x = x0; while (x <= x1) { out += at(x, y); x += 0.5f }; y += 0.5f }
                return out
            }
            /** Paper, the dark square, the text's extreme pixel (darkest on a light page, lightest on a dark one) and the surround. */
            fun paper() = at(20f, 20f)
            fun square() = at(150f, 300f)
            fun text(lightPage: Boolean): Int = area(80f, 118f, 200f, 150f).let { px -> if (lightPage) px.minBy { lum(it) } else px.maxBy { lum(it) } }
            fun surround(): Int? = if (r.top >= 8) bmp.getPixel(loc[0] + w / 2, loc[1] + 3) else null
        }
    }

    private fun lum(c: Int) = Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)
    private fun hex(c: Int) = "#%06X".format(c and 0xFFFFFF)
    private fun near(what: String, want: Int, got: Int, tol: Int = 6) = assertTrue(
        "$what: want ${hex(want)}, got ${hex(got)}",
        abs(Color.red(want) - Color.red(got)) <= tol && abs(Color.green(want) - Color.green(got)) <= tol && abs(Color.blue(want) - Color.blue(got)) <= tol,
    )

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

    // ---- tests ----

    @Test fun theme_and_extra_dim_recolour_the_page_with_one_redraw_and_no_render() = run { h ->
        h.open(pdf); h.idle(); delay(300)
        val square = 0xFF1A4D33.toInt() // the page's square, 0.1 0.3 0.2 rg
        var shot = h.Shot()
        near("light paper", Color.WHITE, shot.paper(), 2)
        near("light square", square, shot.square())
        assertTrue("light text is dark: ${hex(shot.text(true))}", lum(shot.text(true)) < 300)
        shot.surround()?.let { near("light surround", PdfPageColors.surround("light"), it, 2) }
        val renders = h.renders()

        suspend fun change(what: String, c: (ReaderSettings) -> ReaderSettings) {
            val d0 = h.draws()
            h.settings(c)
            withTimeout(5_000) { while (h.draws() == d0) delay(10) }
            delay(400)
            assertEquals("$what: one redraw", 1, h.draws() - d0)
            assertEquals("$what: no render", renders, h.renders())
        }
        fun expect(theme: String, dim: Double, lightPage: Boolean) {
            val m = PdfPageColors.matrix(theme, dim)
            shot = h.Shot()
            near("$theme/$dim paper", PdfPageColors.apply(m, Color.WHITE), shot.paper(), 2)
            near("$theme/$dim square", PdfPageColors.apply(m, square), shot.square())
            near("$theme/$dim text", PdfPageColors.apply(m, Color.BLACK), shot.text(lightPage), 10)
            shot.surround()?.let { near("$theme/$dim surround", PdfPageColors.surround(theme, dim), it, 2) }
        }

        change("Black") { it.copy(theme = ReadingThemeId.BLACK) }
        expect("black", 1.0, lightPage = false)
        assertEquals("true black paper", 0xFF000000.toInt(), shot.paper())
        change("Extra dim") { it.copy(extraDim = true, extraDimLevel = 0.3) }
        expect("black", 0.3, lightPage = false)
        assertEquals("black stays black", 0xFF000000.toInt(), shot.paper())
        change("Extra dim level") { it.copy(extraDimLevel = 0.5) }
        expect("black", 0.5, lightPage = false)
        change("Sepia") { it.copy(theme = ReadingThemeId.WARM, extraDim = false) }
        expect("warm", 1.0, lightPage = true)
        change("Dark") { it.copy(theme = ReadingThemeId.DARK) }
        expect("dark", 1.0, lightPage = false)
        change("Light, dimmed") { it.copy(theme = ReadingThemeId.LIGHT, extraDim = true, extraDimLevel = 0.5) }
        expect("light", 0.5, lightPage = true)
        change("Light") { it.copy(extraDim = false) }
        shot = h.Shot()
        assertEquals("the exact colours come back", Color.WHITE, shot.paper())
        near("light square again", square, shot.square(), 2)
        assertEquals("the page never moved", 0, h.onMain { h.view.currentPage() })
    }

    @Test fun a_still_black_dimmed_page_draws_no_frames() = run({ it.copy(theme = ReadingThemeId.BLACK, extraDim = true, extraDimLevel = 0.4) }) { h ->
        withTimeout(30_000) { graph.scans.state.first { !it.running } }
        h.open(pdf); h.idle()
        delay(2_000)
        val pkg = ctx.packageName
        val renders = h.renders()
        shell("dumpsys gfxinfo $pkg reset")
        delay(4_000)
        val g = shell("dumpsys gfxinfo $pkg")
        val frames = Regex("Total frames rendered: ?([0-9]+)").find(g)?.groupValues?.get(1)?.toInt()
        assertEquals("frames on a still Black, dimmed PDF page over 4 s: ${g.take(2000)}", 0, frames)
        assertEquals("nothing rendered while still", renders, h.renders())
    }

    /**
     * The colour filter's draw cost, for the report: frame times over animated turns with no filter (Light) and with the
     * dark theme's matrix plus Extra dim (one filter; plain and hue-keeping inversion are the same filter with other
     * numbers). Logged ("C118P3 ..."), not asserted: a timing, run at ≥ 70 % host idle.
     */
    @Test fun frame_times_with_and_without_the_colour_filter() = run { h ->
        withTimeout(30_000) { graph.scans.state.first { !it.running } }
        h.open(pdf); h.idle()
        val pkg = ctx.packageName
        for ((name, c) in listOf<Pair<String, (ReaderSettings) -> ReaderSettings>>(
            "light" to { it.copy(theme = ReadingThemeId.LIGHT, extraDim = false) },
            "black+dim" to { it.copy(theme = ReadingThemeId.BLACK, extraDim = true, extraDimLevel = 0.5) },
            "light" to { it.copy(theme = ReadingThemeId.LIGHT, extraDim = false) },
            "black+dim" to { it.copy(theme = ReadingThemeId.BLACK, extraDim = true, extraDimLevel = 0.5) },
        )) {
            h.settings(c); h.idle(); delay(300)
            shell("dumpsys gfxinfo $pkg reset")
            // a finger dragging the page sideways (snapping back): one frame per move, two pages drawn through the filter
            // (the slide's own animator runs at duration scale 0 under `am instrument --no-window-animation`)
            val loc = h.onMain { IntArray(2).also { h.view.getLocationOnScreen(it) } }
            val w = h.onMain { h.view.width }.toFloat(); val hh = h.onMain { h.view.height }.toFloat()
            repeat(4) { drag(loc[0] + w * 0.7f, loc[1] + hh / 2, loc[0] + w * 0.45f, loc[1] + hh / 2, steps = 30); delay(300) }
            val g = shell("dumpsys gfxinfo $pkg")
            fun pct(p: Int) = Regex("$p" + "th percentile: ([0-9]+)ms").find(g)?.groupValues?.get(1)
            val gpu = Regex("50th gpu percentile: ([0-9]+)ms").find(g)?.groupValues?.get(1)
            val frames = Regex("Total frames rendered: ?([0-9]+)").find(g)?.groupValues?.get(1)
            Log.i("EPR", "C118P3 frames $name: frames=$frames p50=${pct(50)}ms p90=${pct(90)}ms p99=${pct(99)}ms gpu50=${gpu}ms")
        }
    }

    private suspend fun drag(x0: Float, y0: Float, x1: Float, y1: Float, steps: Int) {
        fun inject(e: MotionEvent) { e.source = InputDevice.SOURCE_TOUCHSCREEN; inst.uiAutomation.injectInputEvent(e, true); e.recycle() }
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x0, y0, 0))
        for (i in 1..steps) {
            delay(16)
            inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * i / steps, y0 + (y1 - y0) * i / steps, 0))
        }
        delay(200)
        inject(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x1, y1, 0))
    }

    private fun shown(text: String) = assertTrue("'$text' on screen", waitFresh(5_000) { dev.hasObject(By.text(text)) })
    private fun absent(text: String) = assertFalse("'$text' not on screen", dev.hasObject(By.text(text)))

    @Test fun settings_for_flowing_text_are_hidden_for_a_pdf_and_shown_for_an_epub() = run { h ->
        h.open(pdf); h.idle()
        h.onMain { h.a.controller.showSheet(ReaderSheetTab.DISPLAY) }
        shown(Copy.layout); shown(Copy.brightness); shown(Copy.extraDim); shown(Copy.themeName(ReadingThemeId.BLACK))
        for (t in listOf(Copy.textSize, Copy.font, Copy.lineSpacing, Copy.margins, Copy.alignment, Copy.pageNumbers)) absent(t)
        h.onMain { h.a.controller.selectSheetTab(ReaderSheetTab.GENERAL) }
        shown(Copy.pageAnimation); shown(Copy.swipeDirection); shown(Copy.tapZones)
        h.onMain { h.a.controller.selectSheetTab(ReaderSheetTab.DISPLAY) }
        shown(Copy.layout)
        h.onMain { h.a.controller.hideSheet() }
        h.onMain { h.a.goBack() }
        withTimeout(5_000) { while (h.onMain { h.a.nav.top } == Route.Reader) delay(20) }
        val epub = TestBooks.write(ctx, "zq-c118-display-$run.epub")
        try {
            h.onMain { h.a.openBook(SourceRef.File(epub.path)) }
            withTimeout(15_000) { h.a.controller.state.first { it.open && !it.loading && !it.pdf } }
            h.onMain { h.a.controller.showSheet(ReaderSheetTab.DISPLAY) }
            shown(Copy.textSize); shown(Copy.font); shown(Copy.lineSpacing)
            h.onMain { h.a.controller.hideSheet() }
        } finally { epub.delete() }
    }

    private fun powerSave(on: Boolean) {
        shell("cmd power set-mode ${if (on) 1 else 0}")
        val pm = ctx.getSystemService(PowerManager::class.java)
        val end = System.currentTimeMillis() + 5_000
        while (pm.isPowerSaveMode != on && System.currentTimeMillis() < end) Thread.sleep(50)
        assertEquals("the phone's power save mode", on, pm.isPowerSaveMode)
    }

    @Test fun battery_saver_makes_a_pdf_black_without_animation() {
        shell("dumpsys battery unplug"); powerSave(false) // the system keeps Battery Saver off while charging
        try {
            run({ it.copy(theme = ReadingThemeId.LIGHT, pageAnimation = PageAnimation.SLIDE) }) { h ->
                h.open(pdf); h.idle()
                assertTrue(h.onMain { h.view.animatesTurns })
                assertEquals(RefreshRate.READING, h.onMain { h.a.requestedRefresh })
                val renders = h.renders()
                powerSave(true)
                withTimeout(5_000) { while (h.onMain { h.view.animatesTurns }) delay(20) }
                withTimeout(5_000) { while (h.onMain { h.a.requestedRefresh } != RefreshRate.LOWEST) delay(20) }
                delay(400)
                assertEquals("Black paper", 0xFF000000.toInt(), h.Shot().paper())
                assertEquals("recoloured, not rendered", renders, h.renders())
                assertEquals("the saved settings are untouched", ReadingThemeId.LIGHT, h.a.controller.settings.value.theme)
                // C-116: the theme is greyed with its note; Page numbers is not shown for a PDF at all
                h.onMain { h.a.controller.showSheet(ReaderSheetTab.DISPLAY) }
                shown(Copy.saverTheme)
                absent(Copy.pageNumbers)
                h.onMain { h.a.controller.hideSheet() }
                // a turn without the slide; only the next page is rendered ahead
                h.onMain { h.a.controller.turnPage(next = true) }
                h.next { (it as? FromWeb.Relocate)?.takeIf { r -> r.sectionIndex == 1 } }
                h.idle()
                assertTrue("no slide: ${h.onMain { h.view.lastTurnDoneMs }} ms", h.onMain { h.view.lastTurnDoneMs } in 0..150)
                h.onMain { h.view.goToPage(6) }
                h.idle()
                val rendered = h.onMain { h.view.renderedPages.toSortedSet() }
                assertTrue("the page and the next one ahead, not the previous one: $rendered", 6 in rendered && 7 in rendered && 5 !in rendered)
                powerSave(false)
                withTimeout(5_000) { while (!h.onMain { h.view.animatesTurns }) delay(20) }
                delay(400)
                assertEquals("white paper again", Color.WHITE, h.Shot().paper())
                assertEquals(RefreshRate.READING, h.onMain { h.a.requestedRefresh })
            }
        } finally { powerSave(false); shell("dumpsys battery reset") }
    }

    @Test fun in_the_background_nothing_renders_and_the_page_comes_back_where_it_was() = run { h ->
        h.open(pdf); h.idle()
        h.onMain { h.view.goToPage(5) }
        h.idle()
        val before = h.onMain { h.view.position() }
        // the next jump's renders are cut off by the stop
        h.onMain { h.view.goToPage(8) }
        h.sc.moveToState(Lifecycle.State.CREATED) // onStop
        assertTrue(h.onMain { h.view.isPaused })
        val renders = h.renders(); val draws = h.draws()
        delay(1_500)
        assertEquals("no render in the background", renders, h.renders())
        assertEquals("no draw in the background", draws, h.draws())
        val at = h.onMain { h.view.position() }
        assertEquals(8, at!!.page)
        // short of memory: only the visible page stays
        @Suppress("DEPRECATION") h.onMain { h.a.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) }
        assertTrue("kept ${h.onMain { h.view.cachedPages }}", h.onMain { h.view.cachedPages }.all { it == 8 })
        delay(300)
        assertEquals("trimming renders nothing", renders, h.renders())
        h.sc.moveToState(Lifecycle.State.RESUMED)
        assertFalse(h.onMain { h.view.isPaused })
        h.idle()
        assertEquals("back where it was", at, h.onMain { h.view.position() })
        assertTrue("the page and its neighbours are there again: ${h.onMain { h.view.cachedPages }}", h.onMain { h.view.cachedPages }.containsAll(listOf(7, 8, 9)))
        Log.i("EPR", "C118P3 background: renders after the return ${h.renders() - renders} (before $before)")
    }
}
