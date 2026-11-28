package app.fernreader.library

import android.content.Intent
import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.fernreader.MainActivity
import app.fernreader.TestBooks
import app.fernreader.ui.Route
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** F-013 open-with, Review Focus 2 (content:// with no file path). R-002 via open-with: robustness/MalformedBooksTest. */
@RunWith(AndroidJUnit4::class)
class OpenWithTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun view(uri: Uri, type: String = "application/epub+zip") = Intent(Intent.ACTION_VIEW, uri, ctx, MainActivity::class.java).setType(null).apply { setDataAndType(uri, type) }

    private fun opens(uri: Uri, pdf: Boolean = false) = runBlocking {
        ActivityScenario.launch<MainActivity>(view(uri, if (pdf) "application/pdf" else "application/epub+zip")).use { sc ->
            lateinit var a: MainActivity
            sc.onActivity { a = it; assertEquals(Route.Reader, it.nav.top) } // straight to the reader, no library first
            withTimeout(20_000) { a.controller.state.first { it.open && !it.loading && it.error == null } }
            assertEquals("shown by the PDF page view", pdf, a.controller.state.value.pdf)
            sc.onActivity { it.goBack() } // Back returns to the caller: the activity finishes
            withTimeout(5_000) { while (sc.state != Lifecycle.State.DESTROYED) kotlinx.coroutines.delay(20) }
        }
    }

    @Test fun fileUri() {
        inst.uiAutomation.executeShellCommand("appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow").close()
        val f = TestBooks.write(ctx, "ow-file.epub", TestBooks.epub(id = "urn:uuid:ow-file"))
        opens(Uri.fromFile(f))
    }

    @Test fun contentUriWithoutPath() {
        TestBooks.write(ctx, "ow-content.epub", TestBooks.epub(id = "urn:uuid:ow-content"))
        opens(Uri.parse("content://app.fernreader.test.books/ow-content.epub?pipe=1"))
    }

    /** C-118 (2): a PDF from another app opens in the PDF page view, from a seekable descriptor or a pipe (copied). */
    @Test fun pdfContentUri() {
        TestBooks.write(ctx, "ow-paper.pdf", app.fernreader.core.pdf.TestPdfs.bytes(pages = 2, title = "Ow Paper", id = "c118ow1"))
        opens(Uri.parse("content://app.fernreader.test.books/ow-paper.pdf"), pdf = true)
        opens(Uri.parse("content://app.fernreader.test.books/ow-paper.pdf?pipe=1"), pdf = true)
    }

    // Final review I4: open-with while the app runs reuses the one activity (one reader engine, one opener); Back
    // returns to the library and moves the app behind the calling app.
    @Test fun whileRunning_reusesTheActivity(): Unit = runBlocking {
        val a1 = TestBooks.write(ctx, "ow-a.epub", TestBooks.epub(id = "urn:uuid:ow-a"))
        TestBooks.write(ctx, "ow-b.epub", TestBooks.epub(id = "urn:uuid:ow-b", title = "Book B"))
        // Not closed through the scenario: it cannot follow an activity moved behind another app's task.
        val sc = ActivityScenario.launch(MainActivity::class.java)
        lateinit var first: MainActivity
        sc.onActivity { first = it; it.openBook(app.fernreader.core.data.SourceRef.File(a1.path)) }
        withTimeout(20_000) { first.controller.state.first { it.open && !it.loading && it.error == null } }
        ctx.startActivity(view(Uri.parse("content://app.fernreader.test.books/ow-b.epub")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(20_000) { first.controller.state.first { it.title == "Book B" && !it.loading } }
        inst.runOnMainSync { assertEquals(Route.Reader, first.nav.top); first.goBack() }
        inst.runOnMainSync { assertTrue(first.nav.top != Route.Reader); assertTrue(!first.isFinishing); first.finish() }
        withTimeout(5_000) { while (!first.isDestroyed) kotlinx.coroutines.delay(20) }
    }
}
