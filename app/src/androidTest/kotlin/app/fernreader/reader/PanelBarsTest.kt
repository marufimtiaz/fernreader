package app.fernreader.reader

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import app.fernreader.EpubReaderApp
import app.fernreader.MainActivity
import app.fernreader.TestBooks
import app.fernreader.core.data.PageAnimation
import app.fernreader.core.data.ReaderSettings
import app.fernreader.core.data.ReadingThemeId
import app.fernreader.core.data.SourceRef
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.reader.display.ReadingTheme
import app.fernreader.ui.Copy
import app.fernreader.waitFresh
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import kotlin.math.roundToInt

/**
 * C-123: the full-screen panels' top bars follow Material 3: the Contents and search panels close with a plain close icon
 * at the start of the bar (48 dp, spoken "Close"; no "Close" text button left) and with Back; the tab switcher goes back
 * with the back arrow at its start and with Back, and its "Close all" is plain text. The switcher's progress bar is a thin
 * bar with its track visible (1 % and 50 %, on a plain row and on the current one's tinted row; no stray dot). A Contents
 * panel screenshot has nothing drawn along the left edge. A PDF whose metadata title is "Scanned Image" is named after its
 * file.
 */
@RunWith(AndroidJUnit4::class)
class PanelBarsTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dev = UiDevice.getInstance(inst)
    private val graph get() = (ctx.applicationContext as EpubReaderApp).graph
    private val run = java.lang.Long.toHexString(System.nanoTime())
    private val dp = ctx.resources.displayMetrics.density
    private lateinit var book: File
    private lateinit var scan: File

    @Before fun setUp() {
        book = TestBooks.write(ctx, "c123-book-$run.epub", TestBooks.epub(id = "urn:uuid:c123-$run", title = "Zq Panel Book", chapters = 3, paragraphs = 40))
        scan = TestBooks.write(ctx, "c123-scan-$run.pdf", TestPdfs.bytes(pages = 4, title = "Scanned Image", id = "c123s$run"))
        inst.runOnMainSync { graph.tabs.closeAll() }
    }

    @After fun tearDown() {
        inst.runOnMainSync { graph.tabs.closeAll() }
        listOf(book, scan).forEach { it.delete() }
    }

    private class H(val sc: ActivityScenario<MainActivity>) {
        lateinit var a: MainActivity
        init { sc.onActivity { a = it } }
        val c get() = a.controller
        fun main(block: (MainActivity) -> Unit) = sc.onActivity(block)
    }

    private fun withReader(block: suspend H.() -> Unit): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val h = H(sc)
            withTimeout(15_000) { h.a.reader.isReady.first { it } }
            h.main { it.controller.updateSettings { s -> ReaderSettings().copy(pageAnimation = PageAnimation.NONE, theme = ReadingThemeId.LIGHT, sheetTab = s.sheetTab) } }
            h.block()
        }
    }

    private suspend fun H.open(f: File) {
        main { it.openBook(SourceRef.File(f.path)) }
        withTimeout(15_000) { c.state.first { it.source?.key == f.path && it.open && !it.loading && it.error == null } }
        delay(300)
    }

    private fun has(sel: BySelector) = waitFresh(3_000) { dev.hasObject(sel) }
    private fun find(sel: BySelector, what: String) = checkNotNull(dev.findObject(sel)) { "no $what" }

    /** The start icon: a 48 dp target at the bar's start, before [title]'s left edge, spoken [label]. */
    private fun assertStartIcon(label: String, title: Rect) {
        // The label is on the icon (24 dp); the target is the button around it, its clickable ancestor.
        var node = find(By.desc(label), "'$label' icon")
        while (!node.isClickable) node = checkNotNull(node.parent) { "'$label' is in no button" }
        val icon = node.visibleBounds
        assertTrue("48 dp target: $icon", icon.width() >= (48 * dp).roundToInt() - 1 && icon.height() >= (48 * dp).roundToInt() - 1)
        assertTrue("at the start: $icon", icon.left < 16 * dp)
        assertTrue("before the title: $icon vs $title", icon.right <= title.left)
        assertTrue("same row: $icon vs $title", abs(icon.centerY() - title.centerY()) < 12 * dp)
    }

    @Test fun contents_panel_closes_with_the_start_icon_and_back() = withReader {
        open(book)
        main { it.controller.showToc() }
        assertTrue(has(By.text(Copy.bookmarksTab)))
        assertFalse("no 'Close' text button", dev.hasObject(By.text(Copy.close)))
        assertStartIcon(Copy.close, find(By.text("Zq Panel Book"), "title").visibleBounds)
        find(By.desc(Copy.close), "close").click()
        withTimeout(3_000) { c.state.first { !it.tocVisible } }
        main { it.controller.showToc() }
        assertTrue(has(By.text(Copy.bookmarksTab)))
        dev.pressBack()
        withTimeout(3_000) { c.state.first { !it.tocVisible } }
        assertTrue("the book stays open", c.state.value.open)
    }

    @Test fun search_panel_closes_with_the_start_icon_and_back() = withReader {
        open(book)
        // A query already typed: the field is not focused on opening, so Back is not taken by the keyboard.
        main { it.controller.searcher.setQuery("paragraph"); it.controller.showSearch() }
        assertTrue(has(By.text("paragraph")))
        assertFalse("no 'Close' text button", dev.hasObject(By.text(Copy.close)))
        assertStartIcon(Copy.close, find(By.clazz("android.widget.EditText"), "search field").visibleBounds)
        find(By.desc(Copy.close), "close").click()
        withTimeout(3_000) { c.state.first { !it.searchVisible } }
        main { it.controller.showSearch() }
        assertTrue(has(By.text("paragraph")))
        dev.pressBack()
        withTimeout(3_000) { c.state.first { !it.searchVisible } }
    }

    @Test fun switcher_goes_back_with_the_start_arrow_and_back_and_close_all_is_text() = withReader {
        open(book); open(scan)
        main { it.controller.showTabs() }
        assertTrue(has(By.text(Copy.openBooks)))
        assertStartIcon(Copy.back, find(By.text(Copy.openBooks), "title").visibleBounds)
        val closeAll = find(By.text(Copy.closeAllTabs), "Close all").visibleBounds
        assertTrue("Close all at the end of the bar: $closeAll", closeAll.right > dev.displayWidth - 24 * dp)
        assertFalse("no 'Close' text button", dev.hasObject(By.text(Copy.close)))
        find(By.desc(Copy.back), "back").click()
        withTimeout(3_000) { c.state.first { !it.tabsVisible } }
        main { it.controller.showTabs() }
        assertTrue(has(By.text(Copy.openBooks)))
        dev.pressBack()
        withTimeout(3_000) { c.state.first { !it.tabsVisible } }
        assertEquals("both books stay open", 2, graph.tabs.state.value.tabs.size)
    }

    @Test fun a_placeholder_pdf_title_gives_the_file_name() = withReader {
        open(scan)
        assertEquals(scan.name.removeSuffix(".pdf"), c.state.value.title)
    }

    @Test fun switcher_progress_bar_at_1_and_50_percent() = withReader {
        open(book); open(scan) // the EPUB's row is a plain one, the PDF's (current) row is tinted
        val bookId = checkNotNull(graph.library.knownBookId(SourceRef.File(book.path))) { "the EPUB is not in the library" }
        val theme = ReadingTheme.Light
        for (fraction in listOf(0.01, 0.5)) {
            val dao = graph.db.positionDao()
            val row = checkNotNull(dao.get(bookId)) { "no stored position" }
            dao.upsert(row.copy(fraction = fraction, updatedAt = row.updatedAt + 1))
            main { it.controller.showTabs() }
            assertTrue(has(By.text(Copy.openBooks)))
            val label = find(By.text(Copy.tabProgress(fraction)), "progress of the EPUB").visibleBounds
            delay(400) // the switcher's first frames
            val shot = inst.uiAutomation.takeScreenshot()!!
            val bar = measureBar(shot, label, theme.link.toArgbInt())
            assertTrue("at ${fraction * 100} %: the track is a bar, ${bar.length} px", bar.length >= 100 * dp)
            if (fraction < 0.05) {
                assertTrue("at 1 %: a short read part, ${bar.filled} px", bar.filled in 1..(6 * dp).roundToInt())
                assertTrue("at 1 %: no dot further along, read part ends at ${bar.lastFilled}", bar.lastFilled < 8 * dp)
            } else {
                assertEquals("at 50 %: half the bar read", 0.5, bar.filled.toDouble() / bar.length, 0.08)
            }
            // The current book's row is tinted: its track shows there too.
            val current = dev.findObjects(By.textEndsWith("% read")).map { it.visibleBounds }.first { abs(it.top - label.top) > 24 * dp }
            assertTrue("the current row's track is a bar", measureBar(shot, current, theme.link.toArgbInt()).length >= 100 * dp)
            shot.recycle()
            dev.pressBack()
            withTimeout(3_000) { c.state.first { !it.tabsVisible } }
        }
    }

    @Test fun nothing_is_drawn_along_the_left_edge_of_the_contents_panel() = withReader {
        open(scan) // no table of contents: the panel is empty below its tabs, as in the owner's screenshot
        main { it.controller.showToc() }
        assertTrue(has(By.text(Copy.noContents)))
        delay(600) // the slide in
        val tabs = find(By.text(Copy.bookmarksTab), "tabs").visibleBounds
        val shot = inst.uiAutomation.takeScreenshot()!!
        val y0 = tabs.bottom + (32 * dp).toInt() // below the tab row and its indicator (the label is the tab's text only)
        val y1 = (shot.height * 0.45).toInt() // above the empty-list message
        val bg = shot.getPixel((40 * dp).toInt(), y0)
        var worst = 0; var at = ""
        for (y in y0 until y1 step 2) for (x in 0 until (16 * dp).toInt()) {
            val d = dist(shot.getPixel(x, y), bg)
            if (d > worst) { worst = d; at = "($x, $y)" }
        }
        shot.recycle()
        assertTrue("something drawn at the left edge: colour distance $worst at $at", worst <= 12)
    }

    private class Bar(val length: Int, val filled: Int, val lastFilled: Int)

    /**
     * The bar under a progress label at [label]: the row (in the 14 dp below the label) whose run of pixels unlike the row's
     * background, from the label's left, is longest; [Bar.filled] its pixels nearer [fill] than the track's colour.
     */
    private fun measureBar(shot: Bitmap, label: Rect, fill: Int): Bar {
        var best = Bar(0, 0, -1)
        for (y in label.bottom until minOf(shot.height, label.bottom + (14 * dp).toInt())) {
            val bg = shot.getPixel(label.left - (6 * dp).toInt(), y)
            var x = label.left
            while (x < shot.width && dist(shot.getPixel(x, y), bg) > 10) x++
            val len = x - label.left
            if (len <= best.length) continue
            val track = shot.getPixel(label.left + (len * 0.95).toInt(), y)
            var filled = 0; var last = -1
            for (i in 0 until len) {
                val p = shot.getPixel(label.left + i, y)
                if (dist(p, fill) < dist(p, track)) { filled++; last = i }
            }
            best = Bar(len, filled, last)
        }
        return best
    }

    private fun dist(a: Int, b: Int) = maxOf(abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
    private fun androidx.compose.ui.graphics.Color.toArgbInt() = Color.argb((alpha * 255).roundToInt(), (red * 255).roundToInt(), (green * 255).roundToInt(), (blue * 255).roundToInt())
}
