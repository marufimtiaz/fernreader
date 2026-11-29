package app.fernreader.reader

import android.os.SystemClock
import android.util.Log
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
import app.fernreader.core.data.SourceRef
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.reader.tabs.ReaderTabs
import app.fernreader.reader.tabs.TabSet
import app.fernreader.ui.Copy
import app.fernreader.ui.Route
import app.fernreader.waitFresh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C-122 tabs with generated EPUB and PDF books: two books switch both ways and each comes back where it was left (EPUB↔EPUB,
 * EPUB↔PDF); opening an open book switches to its tab instead of adding one; the switcher closes one tab (button and
 * swipe) and all of them; the tabs survive leaving the reader and a restart (stored, read back by a new instance); an
 * inactive tab does no work (no events, renders or open document). Logs switch times (tag EPR, "C122 switch ...").
 */
@RunWith(AndroidJUnit4::class)
class TabsTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dev = UiDevice.getInstance(inst)
    private val graph get() = (ctx.applicationContext as EpubReaderApp).graph
    private val run = java.lang.Long.toHexString(System.nanoTime())
    private lateinit var a: File
    private lateinit var b: File
    private lateinit var p: File

    @Before fun setUp() {
        a = TestBooks.write(ctx, "c122-a-$run.epub", TestBooks.epub(id = "urn:uuid:c122-a-$run", title = "Zq Tabs Alpha", chapters = 3, paragraphs = 60))
        b = TestBooks.write(ctx, "c122-b-$run.epub", TestBooks.epub(id = "urn:uuid:c122-b-$run", title = "Zq Tabs Beta", chapters = 3, paragraphs = 60))
        p = TestBooks.write(ctx, "c122-p-$run.pdf", TestPdfs.bytes(pages = 8, title = "Zq Tabs Paper", id = "c122p$run"))
        inst.runOnMainSync { graph.tabs.closeAll() }
    }

    @After fun tearDown() {
        inst.runOnMainSync { graph.tabs.closeAll() }
        listOf(a, b, p).forEach { it.delete() }
    }

    private fun key(f: File) = f.path

    /** Events of both views, tagged by view, in arrival order. */
    private inner class H(val sc: ActivityScenario<MainActivity>, scope: CoroutineScope) {
        lateinit var act: MainActivity
        val ch = Channel<Pair<String, FromWeb>>(Channel.UNLIMITED)
        private val job: Job
        /** The last location each session reported. */
        val at = HashMap<String, FromWeb.Relocate>()
        /** The last location each view ("web", "pdf") reported since [forget]. */
        val lastByView = HashMap<String, String>()
        fun forget() { drain(); lastByView.clear() }
        init {
            sc.onActivity { act = it }
            job = scope.launch(Job(), start = CoroutineStart.UNDISPATCHED) {
                launch(start = CoroutineStart.UNDISPATCHED) { act.reader.events.collect { ch.send("web" to it) } }
                launch(start = CoroutineStart.UNDISPATCHED) { act.pdfReader.events.collect { ch.send("pdf" to it) } }
            }
        }
        fun stop() = job.cancel()
        private fun see(e: Pair<String, FromWeb>) { (e.second as? FromWeb.Relocate)?.let { at[it.sessionId] = it; lastByView[e.first] = it.cfi } }
        /** Everything received so far. */
        fun drain(): List<Pair<String, FromWeb>> = buildList { while (true) { val e = ch.tryReceive().getOrNull() ?: break; see(e); add(e) } }
        suspend fun <T> next(ms: Long = 10_000, accept: (Pair<String, FromWeb>) -> T?): T = withTimeout(ms) {
            while (true) { val e = ch.receive(); see(e); accept(e)?.let { return@withTimeout it } }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
        fun <T> main(block: (MainActivity) -> T): T { var r: T? = null; sc.onActivity { r = block(it) }; @Suppress("UNCHECKED_CAST") return r as T }
        val tabs: TabSet get() = main { graph.tabs.state.value }
        /** Until the book from [f] is shown (its first page painted) in the reader; the ms it took. */
        suspend fun shown(f: File, t0: Long = SystemClock.uptimeMillis()): Long {
            withTimeout(15_000) { act.controller.state.first { it.source?.key == key(f) && it.open && !it.loading && it.error == null } }
            return SystemClock.uptimeMillis() - t0
        }
        suspend fun open(f: File): Long { forget(); val t0 = SystemClock.uptimeMillis(); main { it.openBook(SourceRef.File(f.path)) }; return shown(f, t0) }
        suspend fun switch(f: File): Long { forget(); val t0 = SystemClock.uptimeMillis(); main { it.switchTab(key(f)) }; return shown(f, t0) }
        /** [n] page turns in the shown book; returns where it ended (its last relocate). */
        suspend fun turn(n: Int): FromWeb.Relocate {
            val view = if (act.controller.state.value.pdf) "pdf" else "web"
            var last: FromWeb.Relocate? = null
            repeat(n) {
                drain()
                main { it.controller.turnPage(next = true) }
                last = next { (v, e) -> (e as? FromWeb.Relocate)?.takeIf { v == view && it.cfi != last?.cfi } }
            }
            delay(600); drain()
            return at[last!!.sessionId]!!
        }
        /** The newest location [view] reported since the last open or switch, once it has stood still for 700 ms. */
        suspend fun newestLocation(view: String): String = withTimeout(10_000) {
            while (true) {
                delay(700)
                val got = drain().filter { it.first == view && it.second is FromWeb.Relocate }
                if (got.isEmpty()) lastByView[view]?.let { return@withTimeout it }
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }

    private fun runTabs(block: suspend CoroutineScope.(H) -> Unit): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val h = H(sc, this)
            try {
                withTimeout(15_000) { h.act.reader.isReady.first { it } }
                h.main { it.controller.updateSettings { s -> ReaderSettings().copy(pageAnimation = PageAnimation.NONE, sheetTab = s.sheetTab) } }
                h.act.settingsStored()
                block(h)
            } finally {
                h.stop()
                val now = h.main { it } // the activity may have been recreated
                h.main { it.controller.updateSettings { ReaderSettings() } }
                now.settingsStored()
            }
        }
    }

    private suspend fun storedCfi(f: File): String? = withContext(Dispatchers.IO) {
        graph.library.knownBookId(SourceRef.File(f.path))?.let { graph.library.position(it)?.cfi }
    }

    /** Until the stored position of [f] is [cfi] (close stores the last location, R-009). */
    private suspend fun stored(f: File, cfi: String) = withTimeout(5_000) { while (storedCfi(f) != cfi) delay(20) }

    @Test fun two_books_switch_both_ways_and_each_comes_back_where_it_was() = runTabs { h ->
        h.open(a)
        val atA = h.turn(3)
        h.open(b)
        val atB = h.turn(2)
        assertEquals(listOf(key(a), key(b)), h.tabs.tabs.map { it.key })
        assertEquals(key(b), h.tabs.current)
        assertNotEquals(atA.cfi, atB.cfi)

        val times = HashMap<String, MutableList<Long>>()
        fun log(kind: String, ms: Long) { times.getOrPut(kind) { mutableListOf() } += ms; Log.i("EPR", "C122 switch $kind ms=$ms") }

        // EPUB -> EPUB, both ways, twice: each book where it was left, and stored there when left
        repeat(2) {
            log("epub->epub", h.switch(a))
            stored(b, atB.cfi)
            assertEquals("Alpha where it was left", atA.cfi, h.newestLocation("web"))
            log("epub->epub", h.switch(b))
            stored(a, atA.cfi)
            assertEquals("Beta where it was left", atB.cfi, h.newestLocation("web"))
        }
        // EPUB <-> PDF
        h.open(p)
        val atP = h.turn(3)
        assertEquals(3, h.main { it.pdfReader.view.position()!!.page })
        repeat(3) {
            log("pdf->epub", h.switch(a))
            assertEquals("Alpha where it was left, after the PDF", atA.cfi, h.newestLocation("web"))
            log("epub->pdf", h.switch(p))
            stored(p, atP.cfi)
            assertEquals("the PDF on its page", 3, h.main { it.pdfReader.view.position()!!.page })
            assertEquals(atP.cfi, h.newestLocation("pdf"))
        }
        assertEquals(listOf(key(a), key(b), key(p)), h.tabs.tabs.map { it.key })
        Log.i("EPR", "C122 switch summary " + times.entries.joinToString { (k, v) -> "$k median=${v.sorted()[v.size / 2]} all=$v" })
        // the switcher shows them all, the current one marked, and a tap switches
        h.main { it.controller.toggleChrome() }
        assertTrue(has(By.desc(Copy.tabsButton(3))))
        dev.findObject(By.desc(Copy.tabsButton(3))).click()
        assertTrue(has(By.text(Copy.openBooks)))
        assertTrue(dev.hasObject(By.text("Zq Tabs Alpha"))); assertTrue(dev.hasObject(By.text("Zq Tabs Beta"))); assertTrue(dev.hasObject(By.text("Zq Tabs Paper")))
        assertTrue(dev.hasObject(By.text(Copy.currentTab)))
        h.forget()
        dev.findObject(By.text("Zq Tabs Beta")).click()
        h.shown(b)
        assertTrue(gone(By.text(Copy.openBooks)))
        assertEquals("Beta where it was left, from the switcher", atB.cfi, h.newestLocation("web"))
    }

    @Test fun reopening_an_open_book_switches_to_its_tab() = runTabs { h ->
        h.open(a); h.open(b)
        h.open(a) // from the library again
        assertEquals(listOf(key(a), key(b)), h.tabs.tabs.map { it.key })
        assertEquals(key(a), h.tabs.current)
        // the same book through another source (another app's content URI stands in as a second path to the same file)
        val copy = File(a.parentFile, "c122-a-copy-$run.epub").apply { writeBytes(a.readBytes()) }
        try {
            h.open(copy)
            withTimeout(5_000) { while (h.tabs.tabs.size != 2) delay(20) } // one tab once the book is known
            assertEquals(listOf(key(a), key(b)), h.tabs.tabs.map { it.key }) // the merged tab keeps Alpha's place and file
            assertEquals(key(a), h.tabs.current)
        } finally { copy.delete() }
    }

    @Test fun the_switcher_closes_one_tab_by_button_and_by_swipe_and_all_of_them() = runTabs { h ->
        h.open(a); h.open(b); h.open(p)
        h.main { it.controller.toggleChrome() }
        assertTrue(has(By.desc(Copy.tabsButton(3))))
        dev.findObject(By.desc(Copy.tabsButton(3))).click()
        assertTrue(has(By.text(Copy.openBooks)))
        // a tab that is not current: its close button; the PDF stays shown
        dev.findObject(By.desc(Copy.closeTab("Zq Tabs Alpha"))).click()
        assertTrue(dump("Alpha gone"), gone(By.text("Zq Tabs Alpha")))
        assertEquals(listOf(key(b), key(p)), h.tabs.tabs.map { it.key })
        assertEquals(key(p), h.tabs.current)
        // the current one, by a swipe: the most recently used other tab opens, the switcher stays
        val y = dev.findObject(By.text("Zq Tabs Paper")).visibleBounds.centerY()
        dev.swipe(dev.displayWidth / 10, y, dev.displayWidth * 9 / 10, y, 12)
        h.shown(b)
        assertEquals(listOf(key(b)), h.tabs.tabs.map { it.key })
        assertTrue("the switcher stays open", has(By.text(Copy.openBooks)))
        assertTrue(gone(By.text("Zq Tabs Paper")))
        // Close all: back to the library, no tabs
        dev.findObject(By.text(Copy.closeAllTabs)).click()
        withTimeout(5_000) { while (h.main { it.nav.top } != Route.Library) delay(20) }
        assertEquals(TabSet(), h.tabs.copy(clock = 0))
        assertTrue(!h.act.controller.state.value.open)
    }

    /** Until the screen shows / no longer shows [sel] (a fresh read: the accessibility cache lags, see [waitFresh]). */
    private fun has(sel: androidx.test.uiautomator.BySelector) = waitFresh(3_000) { dev.hasObject(sel) }
    private fun gone(sel: androidx.test.uiautomator.BySelector) = waitFresh(3_000) { !dev.hasObject(sel) }

    /** The screen's accessibility tree, for a failure's message. */
    private fun dump(what: String): String = what + "\n" + java.io.ByteArrayOutputStream().also { dev.dumpWindowHierarchy(it) }.toString()
        .lines().filter { "text=\"\"" !in it || "content-desc=\"\"" !in it }.joinToString("\n") { it.trim().take(220) }

    @Test fun closing_the_last_tab_returns_to_the_library() = runTabs { h ->
        h.open(a)
        h.main { it.closeTab(key(a)) }
        withTimeout(5_000) { while (h.main { it.nav.top } != Route.Library) delay(20) }
        assertEquals(emptyList<Any>(), h.tabs.tabs)
    }

    @Test fun the_tabs_survive_leaving_the_reader_and_a_restart() = runTabs { h ->
        h.open(a); h.open(p); h.open(b); h.switch(a)
        h.main { it.goBack() } // Back to the library: the tabs stay
        withTimeout(5_000) { while (h.main { it.nav.top } != Route.Library) delay(20) }
        val expected = h.tabs
        assertEquals(listOf(key(a), key(p), key(b)), expected.tabs.map { it.key })
        assertEquals(key(a), expected.current)
        // stored: a new instance (the next process) reads the same tabs back
        val stored = withTimeout(5_000) {
            var s: TabSet
            do { delay(20); s = TabSet.decode(withContext(Dispatchers.IO) { graph.settings.get(ReaderTabs.KEY) }) } while (s != expected)
            s
        }
        assertEquals(expected, stored)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val next = withContext(Dispatchers.Main) { ReaderTabs(graph.settings, scope).also { it.load() } }
            withTimeout(5_000) { next.state.first { it == expected } }
        } finally { scope.cancel() }
        // a restarted activity shows them in the switcher; opening the current one from the library keeps the order
        h.stop()
        h.sc.recreate()
        val h2 = H(h.sc, this)
        try {
            h2.open(a)
            assertEquals(listOf(key(a), key(p), key(b)), h2.tabs.tabs.map { it.key })
            h2.main { it.controller.toggleChrome() }
            assertTrue(has(By.desc(Copy.tabsButton(3))))
        } finally { h2.stop() }
    }

    @Test fun an_inactive_tab_does_no_work() = runTabs { h ->
        h.open(a)
        val aSession = h.turn(2).sessionId
        h.open(p)
        val pSession = h.turn(1).sessionId
        assertNotNull(graph.opener.pdfBook(pSession))
        // EPUB inactive (PDF shown): the WebView reports nothing, and Alpha is not the opener's book
        h.drain(); delay(3_000)
        val fromWeb = h.drain().filter { it.first == "web" }
        assertEquals("the inactive EPUB's view reported: $fromWeb", emptyList<Any>(), fromWeb)
        assertNull("the inactive EPUB is not the open book", graph.opener.bookText(aSession))
        // PDF inactive (EPUB shown): its document is closed and its view renders nothing
        h.switch(a)
        val aNow = h.turn(1).sessionId
        assertNull("the inactive PDF's document is closed", graph.opener.pdfBook(pSession))
        val renders = h.main { it.pdfReader.view.renders + it.pdfReader.view.tileRenders }
        h.drain(); delay(3_000)
        assertEquals("the inactive PDF's view rendered", renders, h.main { it.pdfReader.view.renders + it.pdfReader.view.tileRenders })
        assertEquals("the inactive PDF's view reported", emptyList<Any>(), h.drain().filter { it.first == "pdf" })
        // another EPUB inactive (EPUB shown): its session is not the opener's book and sends nothing
        h.open(b)
        h.turn(1)
        h.drain(); delay(3_000)
        val fromA = h.drain().filter { (it.second as? FromWeb.Relocate)?.sessionId == aNow || (it.second as? FromWeb.Painted)?.sessionId == aNow }
        assertEquals("the inactive EPUB's session reported", emptyList<Any>(), fromA)
        assertNull(graph.opener.bookText(aNow))
        assertTrue(h.main { it.controller.state.value.source?.key } == key(b))
    }
}
