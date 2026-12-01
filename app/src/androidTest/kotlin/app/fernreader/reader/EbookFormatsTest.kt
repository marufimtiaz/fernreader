package app.fernreader.reader

import android.graphics.BitmapFactory
import android.os.Environment
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.fernreader.EpubReaderApp
import app.fernreader.MainActivity
import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.SettingsStore
import app.fernreader.core.data.SourceRef
import app.fernreader.core.epub.pkg.FailReason
import app.fernreader.core.library.ScanScope
import app.fernreader.library.FormatFilter
import app.fernreader.library.LibrarySort
import app.fernreader.library.LibraryView
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.ui.Copy
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C-131 on the device, with the generated books (tools/gen_ebooks.py, test assets): MOBI 6, KF8 (AZW3) and FB2 are
 * found by the scan with their metadata and covers; each opens in the reader with its contents, finds its planted word
 * through the in-book search, and keeps a highlight on the same word across a reopen; DRM, KFX, Topaz, print replica
 * and broken files are listed in the "couldn't be opened" rows with their reason and give their message when opened;
 * the library's Format filter offers MOBI/AZW3 and FB2. Screenshots go to the app's external files dir (c131-*.png).
 */
@RunWith(AndroidJUnit4::class)
class EbookFormatsTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val dev = UiDevice.getInstance(inst)
    private val graph get() = (ctx.applicationContext as EpubReaderApp).graph
    private val dir = File(Environment.getExternalStorageDirectory(), "Documents/C131Ebooks")

    private val readable = mapOf(
        "voyage.mobi" to "generated-mobi6.mobi", "atlas.azw3" to "generated-kf8.azw3",
        "chronicle.fb2" to "generated-fb2.fb2", "tale.fbz" to "generated-fbz.fbz",
    )
    private val refused = mapOf(
        "locked.azw" to ("drm-mobi6.azw" to FailReason.DRM_PROTECTED), "locked3.azw3" to ("drm-kf8.azw3" to FailReason.DRM_PROTECTED),
        "newer.kfx" to ("kfx-drmion.kfx" to FailReason.KFX), "topaz.azw1" to ("topaz.azw1" to FailReason.TOPAZ),
        "replica.azw4" to ("print-replica.azw4" to FailReason.PRINT_REPLICA), "cut.mobi" to ("broken-truncated.mobi" to FailReason.EBOOK_DAMAGED),
        "bad.fb2" to ("broken-not-wellformed.fb2" to FailReason.EBOOK_DAMAGED),
    )

    private fun shell(cmd: String) = inst.uiAutomation.executeShellCommand(cmd).use { p ->
        android.os.ParcelFileDescriptor.AutoCloseInputStream(p).readBytes().decodeToString()
    }
    private fun asset(name: String) = inst.context.assets.open(name).use { it.readBytes() }
    private fun file(name: String) = File(dir, name)
    private fun shot(name: String) = dev.takeScreenshot(File(ctx.getExternalFilesDir(null), name))

    @Before fun setUp() {
        shell("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow")
        dir.deleteRecursively(); dir.mkdirs()
        for ((n, a) in readable) file(n).writeBytes(asset(a))
        for ((n, a) in refused) file(n).writeBytes(asset(a.first))
        runBlocking {
            graph.settings.put(SettingsStore.LIBRARY_FILTER, "")
            graph.settings.put(SettingsStore.LIBRARY_SORT, LibrarySort.TITLE.name)
            graph.scanner.scan(ScanScope.Folder(dir.path))
        }
    }

    @After fun tearDown() {
        dir.deleteRecursively()
        runBlocking {
            graph.settings.put(SettingsStore.LIBRARY_FILTER, "")
            graph.settings.put(SettingsStore.LIBRARY_SORT, LibrarySort.RECENT.name)
            graph.scanner.scan(ScanScope.Folder(dir.parent!!))
        }
    }

    @Test fun scanned_with_metadata_covers_reasons_and_the_format_filter(): Unit = runBlocking {
        val books = graph.library.library().first().filter { it.path.startsWith(dir.path) }.associateBy { it.title }
        assertEquals(setOf("The Generated Voyage", "The Generated Atlas", "The Generated Chronicle", "A Small Zipped Tale"), books.keys)
        assertEquals(BookFormat.MOBI, books.getValue("The Generated Voyage").format)
        assertEquals(BookFormat.MOBI, books.getValue("The Generated Atlas").format)
        assertEquals(BookFormat.FB2, books.getValue("The Generated Chronicle").format)
        assertEquals(BookFormat.FB2, books.getValue("A Small Zipped Tale").format)
        assertEquals(listOf("Edmund Hale"), books.getValue("The Generated Voyage").authors)
        assertEquals(listOf("Ada Fernley"), books.getValue("The Generated Chronicle").authors)
        val failures = graph.library.failures().first().filter { it.path.startsWith(dir.path) }.associate { it.name to it.reason }
        assertEquals(refused.mapValues { it.value.second.name }, failures)

        // covers from the books' own cover images (the generated ones are 300 x 450)
        graph.covers.setPaused(false)
        graph.covers.fillMissing()
        val thumbs = withTimeout(20_000) {
            while (true) {
                val t = books.values.associate { it.title to graph.db.libraryDao().byId(it.id)!!.coverThumb }
                if (t.values.none { it == null }) return@withTimeout t
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
        for (t in listOf("The Generated Voyage", "The Generated Atlas", "The Generated Chronicle", "A Small Zipped Tale")) {
            val path = thumbs.getValue(t)
            assertTrue("$t has a cover: $path", !path.isNullOrEmpty())
            val bmp = BitmapFactory.decodeFile(path)
            assertNotNull(t, bmp)
            assertEquals(t, 300, bmp.width)
        }

        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            lateinit var a: MainActivity
            sc.onActivity { a = it }
            withTimeout(15_000) { a.library.ui.first { it.loaded } }
            sc.onActivity { it.library.openView(LibraryView.Folder(dir.path)) }
            withTimeout(10_000) { a.library.ui.first { it.books.size == 4 } }
            assertTrue(dev.wait(Until.hasObject(By.text("The Generated Voyage")), 5_000))
            delay(1_000) // covers drawn
            shot("c131-library.png")
            // the "couldn't be opened" bar counts the refused files
            assertTrue("failures bar", dev.wait(Until.hasObject(By.textContains("couldn't be opened")), 5_000))
            // the Format filter: MOBI/AZW3 and FB2 chips narrow the list
            dev.wait(Until.findObject(By.desc(Copy.sortAndFilter)), 5_000)!!.click()
            assertTrue(dev.wait(Until.hasObject(By.text(Copy.formatName(FormatFilter.MOBI))), 5_000))
            assertTrue(dev.hasObject(By.text(Copy.formatName(FormatFilter.FB2))))
            shot("c131-filter.png")
            dev.findObject(By.text(Copy.formatName(FormatFilter.MOBI))).click()
            withTimeout(5_000) { a.library.ui.first { u -> u.books.map { it.title }.toSet() == setOf("The Generated Voyage", "The Generated Atlas") } }
            dev.findObject(By.text(Copy.formatName(FormatFilter.MOBI))).click()
            dev.findObject(By.text(Copy.formatName(FormatFilter.FB2))).click()
            withTimeout(5_000) { a.library.ui.first { u -> u.books.map { it.title }.toSet() == setOf("The Generated Chronicle", "A Small Zipped Tale") } }
            dev.findObject(By.text(Copy.formatName(FormatFilter.FB2))).click()
            dev.pressBack()
        }
    }

    private class Case(val file: String, val chapter: String, val marker: String, val section: Int, val shot: String?)

    @Test fun each_format_opens_shows_contents_searches_and_keeps_a_highlight(): Unit = runBlocking {
        val cases = listOf(
            Case("voyage.mobi", "Chapter 17", "MARKERWORDMOBI", 18, "c131-mobi-page.png"),
            Case("atlas.azw3", "Chapter 3", "MARKERWORDKF", 2, "c131-azw3-page.png"),
            Case("chronicle.fb2", "Chapter 17", "MARKERWORDFB", 18, "c131-fb2-page.png"),
        )
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val hr = ReaderHarness(sc, this)
            hr.ready()
            try {
                for (c in cases) {
                    val f = file(c.file)
                    Log.i("EPR", "C131 ${c.file}: opening")
                    hr.open(f)
                    Log.i("EPR", "C131 ${c.file}: opened, contents ${hr.a.controller.state.value.toc.take(4)}")
                    val st = hr.a.controller.state.value
                    assertTrue("${c.file}: contents ${st.toc.map { it.label }}", st.toc.any { it.label == c.chapter && !it.missing })
                    val bookId = graph.library.knownBookId(SourceRef.File(f.path))!!
                    for (x in graph.annotations.annotations(bookId).first()) graph.annotations.remove(x.id)

                    // contents: jump to the chapter
                    assertEquals(c.file, c.section, hr.tocJump(c.chapter).sectionIndex)
                    hr.quiet()
                    c.shot?.let { shot(it) }
                    Log.i("EPR", "C131 ${c.file}: contents jump ok")
                    // back to the first chapter, so the search jump below moves to another section
                    assertTrue(hr.tocJump("Chapter 1").sectionIndex < c.section)
                    hr.quiet()

                    // search (indexed as for EPUB): one hit, in the converter's section, and the jump lands there
                    sc.onActivity { it.controller.searchFor(c.marker) }
                    val s = withTimeout(30_000) { hr.a.controller.searcher.state.first { it.submitted == c.marker && it.done } }
                    assertEquals("${c.file}: ${s.results}", 1, s.results.size)
                    val hit = s.results.single().hit
                    assertEquals(c.section, hit.spineIndex)
                    sc.onActivity { it.controller.searcher.select(s.results.single()) }
                    hr.relocate(10_000) { it.sectionIndex == c.section }
                    sc.onActivity { it.controller.hideSearch() }
                    hr.quiet()
                    Log.i("EPR", "C131 ${c.file}: search ok")

                    // a highlight on the planted word, kept on the same word after a reopen (the search outline, drawn on
                    // the same range, goes first)
                    hr.send(app.fernreader.reader.bridge.ToWeb.ClearSearchHighlight())
                    hr.quiet()
                    hr.drain()
                    assertEquals("${c.file}: marker on screen", "true", sc.js("window.__readerTest.selectWord(${JSONObject.quote(c.marker)})"))
                    hr.next(5_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi != null } }
                    sc.onActivity { it.controller.highlightSelection("yellow") }
                    val row = withTimeout(5_000) { graph.annotations.annotations(bookId).first { it.size == 1 } }.single()
                    assertEquals(c.marker, row.text)
                    Log.i("EPR", "C131 ${c.file}: highlight stored")
                    assertEquals(c.marker, sc.waitDrawn(row.id).text)
                    Log.i("EPR", "C131 ${c.file}: highlight drawn")
                    sc.onActivity { it.goBack() }
                    delay(500)
                    // reopened where it was left: the highlighted page
                    val stored = graph.library.position(bookId)
                    Log.i("EPR", "C131 ${c.file}: stored position $stored")
                    val back = hr.open(f, withToc = true)
                    Log.i("EPR", "C131 ${c.file}: reopened at ${back.sectionIndex} ${back.cfi}")
                    assertEquals("${c.file}: stored ${stored?.cfi}, reopened at ${back.cfi}", c.section, back.sectionIndex)
                    hr.quiet()
                    val again = sc.waitDrawn(row.id)
                    assertEquals("${c.file}: the highlight is on the same word after reopening", c.marker, again.text)
                    assertEquals(row.cfi, graph.annotations.annotations(bookId).first().single().cfi)
                    sc.onActivity { it.goBack() }
                    delay(500)
                }
            } finally { hr.stop() }
        }
    }

    @Test fun refused_and_broken_files_give_their_message(): Unit = runBlocking {
        val expected = mapOf(
            "locked.azw" to OpenFailure.DRM, "locked3.azw3" to OpenFailure.DRM, "newer.kfx" to OpenFailure.KFX,
            "topaz.azw1" to OpenFailure.TOPAZ, "replica.azw4" to OpenFailure.PRINT_REPLICA,
            "cut.mobi" to OpenFailure.DAMAGED, "bad.fb2" to OpenFailure.DAMAGED,
        )
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            lateinit var a: MainActivity
            sc.onActivity { a = it }
            for ((name, want) in expected) {
                sc.onActivity { it.openBook(SourceRef.File(file(name).path)) }
                withTimeout(10_000) { a.controller.state.first { it.error != null } }
                assertEquals(name, ReaderError.Open(want), a.controller.state.value.error)
                assertTrue("$name: message shown", dev.wait(Until.hasObject(By.text(Copy.openFailure(want))), 5_000))
                if (name == "locked.azw") shot("c131-drm.png")
                sc.onActivity { it.goBack() }
                delay(300)
            }
            assertEquals("This book is protected by DRM and can't be opened.", Copy.openFailure(OpenFailure.DRM))
        }
    }

    /** C-131 (4): open to first page painted for the ~1 MB MOBI and FB2 (log only; run at idle, see AGENTS.md). */
    @Test fun open_to_first_page_timing(): Unit = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val hr = ReaderHarness(sc, this)
            hr.ready()
            try {
                for (name in listOf("voyage.mobi", "chronicle.fb2", "voyage.mobi", "chronicle.fb2")) hr.open(file(name)).also { sc.onActivity { it.goBack() }; delay(300) } // warm-up
                for (name in listOf("voyage.mobi", "chronicle.fb2")) {
                    val ms = (1..5).map {
                        hr.drain()
                        val t0 = SystemClock.uptimeMillis()
                        sc.onActivity { it.openBook(SourceRef.File(file(name).path)) }
                        hr.painted(15_000)
                        val t = SystemClock.uptimeMillis() - t0
                        hr.quiet()
                        sc.onActivity { it.goBack() }
                        delay(500)
                        t
                    }.sorted()
                    Log.i("EPR", "C131 open-to-first-page $name (${file(name).length()} bytes): median ${ms[2]} ms, all $ms")
                }
            } finally { hr.stop() }
        }
    }

    private suspend fun ActivityScenario<MainActivity>.jsValue(expr: String): Any? =
        JSONTokener(js("JSON.stringify($expr)")).nextValue().let { if (it is String) JSONTokener(it).nextValue() else null }

    private class Drawn(val text: String?)
    private suspend fun ActivityScenario<MainActivity>.waitDrawn(id: String, ms: Long = 8_000): Drawn {
        var last: Any? = null
        return kotlinx.coroutines.withTimeoutOrNull(ms) {
            while (true) {
                val o = jsValue("window.__readerTest.annotation(${JSONObject.quote(id)})") as? JSONObject
                last = o
                if (o != null && !o.isNull("text") && !o.isNull("overlay")) return@withTimeoutOrNull Drawn(o.optString("text"))
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE") null
        } ?: throw AssertionError("annotation $id not drawn: probe $last, loaded ${js("JSON.stringify(window.__readerTest.loaded())")}, " +
            "overlays ${js("JSON.stringify(window.__readerTest.loaded().map(i => window.__readerTest.overlayCount(i)))")}")
    }
}
