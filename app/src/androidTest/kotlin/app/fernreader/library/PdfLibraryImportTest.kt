package app.fernreader.library

import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Environment
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import app.fernreader.EpubReaderApp
import app.fernreader.MainActivity
import app.fernreader.ui.Route
import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.SettingsStore
import app.fernreader.core.epub.pkg.FailReason
import app.fernreader.core.library.ScanScope
import app.fernreader.core.pdf.PdfOpenResult
import app.fernreader.core.pdf.TestPdfs
import app.fernreader.waitFresh
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C-118 (1), with the real engine (PDFium): PDFs placed in a library folder are found and listed like EPUBs, with the
 * title and author from their metadata (else the file name) and the first page as the cover; a password-protected PDF
 * is a scan failure with its own reason; tapping a listed PDF opens it in the PDF page view (part 2). The PDFs are
 * generated (TestPdfs).
 */
@RunWith(AndroidJUnit4::class)
class PdfLibraryImportTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private val graph get() = (ctx.applicationContext as EpubReaderApp).graph
    private val dir = File(Environment.getExternalStorageDirectory(), "Documents/C118Pdf")

    private fun shell(cmd: String) = inst.uiAutomation.executeShellCommand(cmd).use { p ->
        android.os.ParcelFileDescriptor.AutoCloseInputStream(p).readBytes().decodeToString()
    }

    @Before fun setUp() {
        shell("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow")
        dir.deleteRecursively(); dir.mkdirs()
        File(dir, "titled.pdf").writeBytes(TestPdfs.bytes(pages = 3, title = "Zq C118 Titled Paper", author = "Zq C118 Author", id = "c118a1"))
        File(dir, "zq-c118-untitled-scan.pdf").writeBytes(TestPdfs.bytes(id = "c118b2"))
        File(dir, "zq-c118-locked.pdf").writeBytes(TestPdfs.bytes(title = "Locked", encrypted = true))
        runBlocking { graph.settings.put(SettingsStore.LIBRARY_SORT, LibrarySort.RECENT.name) }
    }

    @After fun tearDown() {
        dir.deleteRecursively()
        runBlocking { graph.scanner.scan(ScanScope.Everywhere) }
    }

    @Test fun engine_reads_metadata_pages_text_and_refuses_the_locked_file(): Unit = runBlocking {
        val ok = graph.pdf.open(File(dir, "titled.pdf").path) as PdfOpenResult.Ok
        try {
            assertEquals(3, ok.document.pageCount)
            assertEquals("Zq C118 Titled Paper", ok.document.metadata.title)
            assertEquals("Zq C118 Author", ok.document.metadata.author)
            assertEquals(300f, ok.document.pageSize(0).width, 0.5f)
            assertEquals(List(3) { app.fernreader.core.pdf.PdfSize(300f, 400f) }, ok.document.pageSizes()) // no page parsed
            assertTrue(ok.document.text(1), ok.document.text(1).contains("Page 2"))
        } finally { ok.document.close() }
        assertEquals(PdfOpenResult.PasswordRequired, graph.pdf.open(File(dir, "zq-c118-locked.pdf").path))
        assertTrue(graph.pdf.open(File(dir, "missing.pdf").path) is PdfOpenResult.Unreadable)
    }

    @Test fun pdfs_in_the_library_folder_are_listed_with_title_and_cover(): Unit = runBlocking {
        graph.scanner.scan(ScanScope.Everywhere)
        val books = graph.library.library().first().filter { it.path.startsWith(dir.path) }.associateBy { it.title }
        assertEquals(setOf("Zq C118 Titled Paper", "zq-c118-untitled-scan"), books.keys)
        val titled = books.getValue("Zq C118 Titled Paper")
        assertEquals(listOf("Zq C118 Author"), titled.authors)
        assertEquals(BookFormat.PDF, titled.format)
        assertEquals(emptyList<String>(), books.getValue("zq-c118-untitled-scan").authors)
        val failure = graph.library.failures().first().single { it.path.startsWith(dir.path) }
        assertEquals("zq-c118-locked.pdf" to FailReason.PDF_PASSWORD.name, failure.name to failure.reason)

        // Covers: the first page, rendered at the thumbnail width (a 300 x 400 pt page: 360 x 480 px).
        graph.covers.setPaused(false) // a reader test before this one may have left it paused
        graph.covers.fillMissing()
        val thumbs = withTimeout(20_000) {
            var t: List<String?>
            while (true) {
                t = books.values.map { graph.db.libraryDao().byId(it.id)!!.coverThumb }
                if (t.none { it == null }) break
                delay(100)
            }
            t
        }
        for (path in thumbs) {
            assertTrue("a cover was made: $thumbs", !path.isNullOrEmpty())
            val bmp = BitmapFactory.decodeFile(path)
            assertNotNull(path, bmp)
            assertEquals(360, bmp.width); assertEquals(480, bmp.height)
            // The page's dark square (x 50..250 pt, 30..180 pt from the top) and its white paper below the text.
            val square = bmp.getPixel(180, 120)
            assertTrue("square pixel ${Integer.toHexString(square)}", Color.red(square) < 80 && Color.green(square) < 120 && Color.blue(square) < 100)
            val paper = bmp.getPixel(20, 470)
            assertTrue("paper pixel ${Integer.toHexString(paper)}", Color.red(paper) > 240 && Color.green(paper) > 240 && Color.blue(paper) > 240)
        }

        // On screen: the library lists it by its title; a tap opens it in the PDF page view.
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            lateinit var a: MainActivity
            sc.onActivity { a = it }
            withTimeout(15_000) { a.library.ui.first { it.loaded && it.books.any { b -> b.id == titled.id } } }
            assertTrue("title shown", waitFresh(5_000) { device.hasObject(By.text("Zq C118 Titled Paper")) })
            device.findObject(By.text("Zq C118 Titled Paper")).click()
            withTimeout(10_000) { a.controller.state.first { it.pdf && !it.loading } }
            sc.onActivity { assertEquals(Route.Reader, it.nav.top) }
            assertEquals("Zq C118 Titled Paper", a.controller.state.value.title)
            sc.onActivity { it.goBack() }
        }
    }
}
