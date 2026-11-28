package app.fernreader.reader

import android.os.Environment
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import app.fernreader.MainActivity
import app.fernreader.TestBooks
import app.fernreader.core.data.SourceRef
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.reader.controls.BarTrace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * C-119: the controls' bars open and close in one smooth motion with the system bars (fullscreen, the default): each bar's
 * height is the same from its first frame to its last (laid out against the bars' fixed size, not the animating insets),
 * and its place changes monotonically, from off its edge to its resting place (closing: the reverse), with no pause
 * mid-way. EPUB and PDF. Also logs the time from the tap to the bars' first frame (tag EPR, "C119 ...").
 */
@RunWith(AndroidJUnit4::class)
class BarsSlideTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val dev = UiDevice.getInstance(inst)

    private data class Frame(val t: Long, val name: String, val y: Float, val h: Float)

    private val frames = CopyOnWriteArrayList<Frame>()
    /** Failed checks, reported together at the end (both rounds still run and log their times). */
    private val failures = mutableListOf<String>()

    @Test fun epub_bars_slide_with_the_system_bars(): Unit = runBlocking {
        val f = TestBooks.write(inst.targetContext, "bars.epub", TestBooks.epub(id = "urn:uuid:bars-${System.nanoTime()}", chapters = 3, paragraphs = 60))
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val h = ReaderHarness(sc, this)
            h.ready()
            h.open(f)
            h.drain()
            check(sc, "epub")
            h.stop()
        }
    }

    @Test fun pdf_bars_slide_with_the_system_bars(): Unit = runBlocking {
        inst.uiAutomation.executeShellCommand("appops set ${inst.targetContext.packageName} MANAGE_EXTERNAL_STORAGE allow").close()
        val dir = File(Environment.getExternalStorageDirectory(), "Documents/C119Bars").apply { deleteRecursively(); mkdirs() }
        val run = java.lang.Long.toHexString(System.nanoTime())
        val pdf = File(dir, "zq-c119-$run.pdf").apply { writeBytes(TestPdfs.bytes(pages = 3, id = "c119$run")) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { sc ->
                lateinit var a: MainActivity
                sc.onActivity { a = it }
                withTimeout(15_000) { a.reader.isReady.first { it } }
                sc.onActivity { it.openBook(SourceRef.File(pdf.path)) }
                withTimeout(15_000) { a.controller.state.first { !it.loading && it.pdf } }
                delay(1_500) // the first page drawn and the window settled
                check(sc, "pdf")
            }
        } finally { dir.deleteRecursively() }
    }

    private suspend fun CoroutineScope.check(sc: ActivityScenario<MainActivity>, kind: String) {
        lateinit var a: MainActivity
        sc.onActivity { a = it }
        assertTrue("fullscreen by default", a.controller.settings.value.fullscreen)
        assertTrue(waitStatusBar(sc, false))
        // The suite runs with animations off (am instrument --no-window-animation); the slide needs them, as on a phone.
        val scale = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale 1")
        delay(500)
        BarTrace.sink = { n, y, hgt -> frames += Frame(SystemClock.uptimeMillis(), n, y, hgt) }
        try {
            // Twice: the first show composes the bars for the first time.
            for (round in 1..2) {
                // Open.
                frames.clear()
                val shownAt = shownAt(a, true)
                val tap = tap()
                withTimeout(3_000) { a.controller.state.first { it.chromeVisible } }
                assertTrue("bars shown with the controls", waitStatusBar(sc, true))
                delay(800)
                val first = frames.minOf { it.t }
                val state = shownAt.await()
                Log.i("EPR", "C119 $kind round=$round tap_to_first_bar_frame_ms=${first - tap} tap_to_state_ms=${state - tap} state_to_first_frame_ms=${first - state}")
                soft { assertSlide("open $kind round $round", "top", frames.filter { it.name == "top" }, opening = true) }
                soft { assertSlide("open $kind round $round", "bottom", frames.filter { it.name == "bottom" }, opening = true) }
                // Close.
                frames.clear()
                tap()
                withTimeout(3_000) { a.controller.state.first { !it.chromeVisible } }
                assertTrue("bars hidden with the controls", waitStatusBar(sc, false))
                delay(800)
                soft { assertSlide("close $kind round $round", "top", frames.filter { it.name == "top" }, opening = false) }
                soft { assertSlide("close $kind round $round", "bottom", frames.filter { it.name == "bottom" }, opening = false) }
                delay(500)
            }
        } finally {
            BarTrace.sink = null
            shell("settings put global animator_duration_scale ${scale.takeUnless { it == "null" } ?: "1"}")
        }
        if (failures.isNotEmpty()) throw AssertionError(failures.joinToString("\n"))
    }

    private fun soft(check: () -> Unit) = try { check() } catch (e: AssertionError) { failures += e.message ?: "$e" }

    /**
     * The bar's frames: one height throughout; the distance from its resting place never grows while opening (never
     * shrinks while closing), from at least most of the bar's height (it comes from off its edge, no pop-in) to 0 (to off
     * its edge); a slide, not a jump (a frame mid-way); and no pause mid-way: no gap between two frames (one is reported
     * only when the bar moves) much longer than this run's usual frame time (the debug build on the emulator draws the
     * slide's frames slowly, 100-300 ms, for the WebView under it; the benchmark build at the display's rate).
     */
    private fun assertSlide(phase: String, name: String, fs: List<Frame>, opening: Boolean) {
        val trace = fs.joinToString(" ") { "%d:%.0f/%.0f".format(it.t - fs.first().t, it.y, it.h) }
        Log.i("EPR", "C119 $phase $name $trace")
        assertTrue("$phase $name: frames: $trace", fs.size >= 2)
        val h0 = fs.first().h
        fs.forEach { assertEquals("$phase $name: height constant from the first frame: $trace", h0, it.h, 0.5f) }
        val d = fs.map { abs(it.y) }
        d.zipWithNext().forEach { (x, y) ->
            if (opening) assertTrue("$phase $name: monotonic toward its place: $trace", y <= x + 0.5f)
            else assertTrue("$phase $name: monotonic away from its place: $trace", y >= x - 0.5f)
        }
        if (opening) {
            assertTrue("$phase $name: from off its edge: $trace", d.first() >= 0.8f * h0)
            assertEquals("$phase $name: ends in place: $trace", 0f, d.last(), 0.5f)
        } else {
            assertEquals("$phase $name: starts in place: $trace", 0f, d.first(), 0.5f)
            assertTrue("$phase $name: ends off its edge: $trace", d.last() >= h0 - 0.5f)
        }
        // A slide, not a jump: a frame mid-way, where this run's frames are short enough to show one (the debug build draws
        // EPUB frames during the system bars' animation in 100-300 ms, for the WebView: a slide can fit in one frame).
        val all = fs.zipWithNext { p, q -> q.t - p.t }.sorted()
        if (all.isNotEmpty() && all[all.size / 2] <= 100) assertTrue("$phase $name: slides (a frame mid-way): $trace", d.any { it > 1f && it < h0 - 1f })
        else Log.i("EPR", "C119 $phase $name: frames too long to show the slide mid-way: $trace")
        // Opening: from the first frame in which the bar shows (its first frame, wholly off its edge, may wait for the bars'
        // first draw; nothing shows meanwhile). Closing starts in place.
        val shownFs = if (opening) fs.dropWhile { abs(it.y) >= h0 } else fs
        val gaps = shownFs.zipWithNext { p, q -> q.t - p.t }.sorted()
        if (gaps.isNotEmpty()) assertTrue("$phase $name: no pause mid-way (gaps $gaps ms): $trace", gaps.last() <= maxOf(100L, 2 * gaps[gaps.size / 2]))
    }

    /** When the controller's state first has [visible] controls (uptime ms), watched off the main thread. */
    private fun CoroutineScope.shownAt(a: MainActivity, visible: Boolean): Deferred<Long> =
        async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { a.controller.state.first { it.chromeVisible == visible }; SystemClock.uptimeMillis() }

    /** A tap in the middle of the page; returns its up time. */
    private fun tap(): Long {
        val x = dev.displayWidth / 2f; val y = dev.displayHeight / 2f
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, t: Long) {
            val e = MotionEvent.obtain(down, t, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            assertTrue(inst.uiAutomation.injectInputEvent(e, true))
            e.recycle()
        }
        send(MotionEvent.ACTION_DOWN, down)
        Thread.sleep(40)
        val up = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_UP, up)
        return up
    }

    private fun shell(cmd: String): String =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(cmd)).use { it.readBytes().decodeToString() }.trim()

    private fun waitStatusBar(sc: ActivityScenario<MainActivity>, visible: Boolean): Boolean {
        val end = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < end) {
            var v = !visible
            sc.onActivity { v = ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: !visible }
            if (v == visible) return true
            Thread.sleep(50)
        }
        return false
    }
}
