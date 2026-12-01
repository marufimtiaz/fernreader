package app.fernreader.reader

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import app.fernreader.EpubReaderApp
import app.fernreader.MainActivity
import app.fernreader.TestBooks
import app.fernreader.core.data.ReaderSettings
import app.fernreader.core.data.SourceRef
import app.fernreader.core.pdf.PdfLocator
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.reader.bridge.FromWeb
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
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C-132 (7) and (8), with the real reader, tabs and Back:
 * - (7) each tab keeps its own link-back history across tab switches: a link followed in an EPUB and one in a PDF, a
 *   switch away and back, and Back returns to where each link was followed, then leaves to the library.
 * - (8) after "Open with" and a tab switch, Back follows the reader's own history (the tab's links, then the library)
 *   and only then returns to the calling app, for a cold start (the activity finishes) and for an app already running
 *   (it moves behind the calling app).
 * The EPUB is the corpus book footnotes-links.epub (as LinksFootnotesTest); the PDF is generated, its link on page 2.
 */
@RunWith(AndroidJUnit4::class)
class TabLinkHistoryTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dev = UiDevice.getInstance(inst)
    private val graph get() = (ctx.applicationContext as EpubReaderApp).graph
    private val run = java.lang.Long.toHexString(System.nanoTime())
    private lateinit var epub: File
    private lateinit var pdf: File
    private lateinit var other: File

    @Before fun setUp() {
        inst.uiAutomation.executeShellCommand("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow").close()
        epub = File("/sdcard/Books/generated/footnotes-links.epub").also { check(it.isFile) { "corpus not pushed: $it" } }
        pdf = TestBooks.write(ctx, "c132-tabs-$run.pdf", TestPdfs.bytes(pages = 10, title = "Zq C132 Tab Links", id = "c132t7$run", links = listOf(
            TestPdfs.Link(page = 1, rect = listOf(10, 360, 140, 390), toPage = 7, view = "/XYZ 0 200 null"),
        )))
        other = TestBooks.write(ctx, "c132-ow-$run.epub", TestBooks.epub(id = "urn:uuid:c132-ow-$run", title = "Zq C132 Open With"))
        inst.runOnMainSync { graph.tabs.closeAll() }
        liftAStrayFinger()
    }

    @After fun tearDown() {
        inst.runOnMainSync { graph.tabs.closeAll() }
        pdf.delete(); other.delete()
    }

    private inner class H(val sc: ActivityScenario<MainActivity>, scope: CoroutineScope) {
        lateinit var a: MainActivity
        private val ch = Channel<Pair<String, FromWeb>>(Channel.UNLIMITED)
        private val job: Job
        var step = ""
        init {
            sc.onActivity { a = it }
            job = scope.launch(Job(), start = CoroutineStart.UNDISPATCHED) {
                launch(start = CoroutineStart.UNDISPATCHED) { a.reader.events.collect { ch.send("web" to it) } }
                launch(start = CoroutineStart.UNDISPATCHED) { a.pdfReader.events.collect { ch.send("pdf" to it) } }
            }
        }
        fun stop() = job.cancel()
        fun drain() { while (ch.tryReceive().getOrNull() != null) Unit }
        suspend fun <T> next(ms: Long = 10_000, accept: (Pair<String, FromWeb>) -> T?): T = withTimeout(ms) {
            while (true) { accept(ch.receive())?.let { return@withTimeout it } }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
        suspend fun relocate(view: String, ok: (FromWeb.Relocate) -> Boolean = { true }): FromWeb.Relocate =
            next { (v, e) -> (e as? FromWeb.Relocate)?.takeIf { v == view && ok(it) } }
        fun <T> main(block: (MainActivity) -> T): T { var r: T? = null; sc.onActivity { r = block(it) }; @Suppress("UNCHECKED_CAST") return r as T }
        suspend fun shown(f: File) = withTimeout(15_000) { a.controller.state.first { it.source?.key == f.path && it.open && !it.loading && it.error == null } }
        suspend fun open(f: File) { drain(); main { it.openBook(SourceRef.File(f.path)) }; shown(f) }
        suspend fun switchTo(f: File) { drain(); main { it.switchTab(f.path) }; shown(f) }
        suspend fun js(expr: String): Any? {
            val raw = sc.js("JSON.stringify($expr)")
            return JSONTokener(raw).nextValue().let { if (it is String) JSONTokener(it).nextValue() else null }
        }
        /** The EPUB at its "Notes Test" chapter, then its link to chapter two tapped; returns where the tap was made. */
        suspend fun followEpubLink(): String {
            val item = a.controller.state.value.toc.first { it.label.contains("Notes Test", ignoreCase = true) }
            drain()
            main { it.controller.onTocSelected(item) }
            var at = relocate("web") { it.sectionIndex == 0 }.cfi
            delay(600); drain()
            repeat(15) {
                val r = js("window.__readerTest.linkRect('the target in chapter two')") as? JSONObject
                if (r != null) {
                    val x = r.getDouble("x"); val y = r.getDouble("y"); val w = r.getDouble("w"); val hh = r.getDouble("h")
                    if (x >= 0 && y >= 0 && x + w <= r.getDouble("vw") && y + hh <= r.getDouble("vh")) {
                        val loc = IntArray(2)
                        main { it.reader.webView.getLocationOnScreen(loc) }
                        val dpr = r.getDouble("dpr")
                        drain()
                        step = "the EPUB link's history"
                        tapAt(loc[0] + ((x + w / 2) * dpr).toFloat(), loc[1] + ((y + hh / 2) * dpr).toFloat())
                        assertEquals(1, next { (v, e) -> (e as? FromWeb.History)?.takeIf { v == "web" } }.depth)
                        relocate("web") { it.sectionIndex == 1 }
                        return at
                    }
                }
                drain()
                main { it.controller.turnPage(next = true) }
                at = relocate("web").cfi
                delay(400)
            }
            fail("the link never came on screen"); error("unreachable")
        }
        /** The PDF's page 2 at its top, its link tapped (to page 8); returns the page-2 position. */
        suspend fun followPdfLink(): String {
            main { it.pdfReader.view.goTo(PdfLocator.Position(1)) }
            val from = relocate("pdf") { it.cfi.startsWith("pdf:p=1;") }
            withTimeout(5_000) { while (1 !in main { it.pdfReader.view.linkPages }) delay(50) }
            delay(android.view.ViewConfiguration.getDoubleTapTimeout() + 50L)
            val pt = main { it.pdfReader.view.pointOnView(1, 75f, 25f)!! }
            val loc = main { IntArray(2).also { l -> it.pdfReader.view.getLocationOnScreen(l) } }
            drain()
            step = "the PDF link's history"
            tapAt(loc[0] + pt.x, loc[1] + pt.y)
            assertEquals(1, next { (v, e) -> (e as? FromWeb.History)?.takeIf { v == "pdf" } }.depth)
            relocate("pdf") { it.sectionIndex == 7 }
            return from.cfi
        }
        suspend fun route(r: Route) = withTimeout(5_000) { while (main { it.nav.top } != r) delay(20) }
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

    private suspend fun H.guarded(block: suspend () -> Unit) {
        try {
            withTimeout(15_000) { a.reader.isReady.first { it } }
            main { it.controller.updateSettings { s -> ReaderSettings().copy(sheetTab = s.sheetTab) } }
            a.settingsStored()
            block()
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("timed out at: $step", e)
        } finally {
            stop()
        }
    }

    @Test fun c132_7_each_tab_keeps_its_link_history_across_switches(): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val h = H(sc, this)
            h.guarded {
                h.step = "the EPUB"; h.open(epub)
                withTimeout(10_000) { h.a.controller.state.first { it.toc.isNotEmpty() } }
                val epubFrom = h.followEpubLink()
                h.step = "the PDF"; h.open(pdf)
                val pdfFrom = h.followPdfLink()
                // back to the EPUB's tab: its history is there, Back returns to where its link was tapped
                h.step = "switch to the EPUB"; h.switchTo(epub)
                h.relocate("web")
                assertEquals(1, h.js("window.__readerTest.historyDepth()"))
                h.drain()
                h.step = "Back in the EPUB"; dev.pressBack()
                assertEquals("the EPUB's link origin", epubFrom, h.relocate("web") { it.sectionIndex == 0 }.cfi)
                assertEquals(Route.Reader, h.main { it.nav.top })
                h.step = "leaving the EPUB"; dev.pressBack(); h.route(Route.Library)
                // the PDF's tab (opened again from the library: the same tab) still has its own
                h.step = "the PDF again"; h.open(pdf)
                h.relocate("pdf")
                h.drain()
                h.step = "Back in the PDF"; dev.pressBack()
                assertEquals("the PDF's link origin", pdfFrom, h.relocate("pdf") { it.sectionIndex == 1 }.cfi)
                assertEquals(Route.Reader, h.main { it.nav.top })
                h.step = "leaving the PDF"; dev.pressBack(); h.route(Route.Library)
            }
        }
    }

    private fun viewIntent(uri: Uri) = Intent(Intent.ACTION_VIEW, uri, ctx, MainActivity::class.java).apply { setDataAndType(uri, "application/epub+zip") }

    @Test fun c132_8_cold_open_with_then_a_tab_switch_backs_through_the_tab_history_and_the_library(): Unit = runBlocking {
        TestBooks.write(ctx, "c132-cold-$run.epub", TestBooks.epub(id = "urn:uuid:c132-cold-$run", title = "Zq C132 Cold"))
        val sc = ActivityScenario.launch<MainActivity>(viewIntent(Uri.parse("content://app.fernreader.test.books/c132-cold-$run.epub")))
        val h = H(sc, this)
        try {
            h.guarded {
                withTimeout(20_000) { h.a.controller.state.first { it.open && !it.loading && it.error == null } }
                assertEquals(Route.Reader, h.main { it.nav.top })
                // a tab switch (the PDF, opened in the app), and a link followed there
                h.step = "the PDF tab"; h.open(pdf)
                val from = h.followPdfLink()
                h.drain()
                h.step = "Back: the tab's history"; dev.pressBack()
                assertEquals(from, h.relocate("pdf") { it.sectionIndex == 1 }.cfi)
                assertEquals(Route.Reader, h.main { it.nav.top })
                h.step = "Back: the library"; dev.pressBack(); h.route(Route.Library)
                assertFalse("still here, on the library", h.a.isFinishing)
                h.step = "Back: the calling app"; dev.pressBack()
                withTimeout(5_000) { while (sc.state != Lifecycle.State.DESTROYED) delay(20) }
            }
        } finally {
            File(ctx.cacheDir, "testbooks/c132-cold-$run.epub").delete()
            runCatching { sc.close() }
        }
    }

    @Test fun c132_8_warm_open_with_then_a_tab_switch_backs_through_the_library_then_moves_behind(): Unit = runBlocking {
        TestBooks.write(ctx, "c132-warm-$run.epub", TestBooks.epub(id = "urn:uuid:c132-warm-$run", title = "Zq C132 Warm"))
        // Not closed through the scenario: it cannot follow an activity moved behind another app's task.
        val sc = ActivityScenario.launch(MainActivity::class.java)
        val h = H(sc, this)
        h.guarded {
            h.open(other)
            h.step = "open-with while running"
            ctx.startActivity(viewIntent(Uri.parse("content://app.fernreader.test.books/c132-warm-$run.epub")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            withTimeout(20_000) { h.a.controller.state.first { it.title == "Zq C132 Warm" && !it.loading } }
            h.step = "switch back to the other tab"; h.switchTo(other)
            h.step = "Back: the library"
            inst.runOnMainSync { h.a.goBack() }
            h.route(Route.Library)
            assertTrue("in front, on the library", h.a.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            h.step = "Back: behind the calling app"
            inst.runOnMainSync { assertTrue(h.a.goBack()) }
            withTimeout(5_000) { while (h.a.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) delay(20) }
            assertFalse(h.a.isFinishing)
        }
        inst.runOnMainSync { h.a.finish() }
        withTimeout(5_000) { while (!h.a.isDestroyed) delay(20) }
        File(ctx.cacheDir, "testbooks/c132-warm-$run.epub").delete()
    }
}
