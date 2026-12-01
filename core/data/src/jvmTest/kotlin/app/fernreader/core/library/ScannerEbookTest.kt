package app.fernreader.core.library

import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.HybridClock
import app.fernreader.core.data.LibraryRepository
import app.fernreader.core.data.testDb
import app.fernreader.core.epub.pkg.FailReason
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * C-131 (1), (3): MOBI, AZW3 and FB2 (plain and zipped) are found and listed like EPUBs with their own metadata, else the
 * file name; DRM, KFX, Topaz, print replica and broken files are not added but counted with their reason.
 */
class ScannerEbookTest {
    private val db = testDb()
    private val clock = HybridClock(System::currentTimeMillis)
    private val repo = LibraryRepository(db, clock)
    private val root = Files.createTempDirectory("ebookscan").toFile()
    private val ebooks = File(System.getProperty("ebooks.dir"))

    private fun put(src: String, rel: String) = File(ebooks, src).copyTo(File(root, rel))
    private suspend fun scan() = Scanner(db, clock, FileStorageWalker(root.path)).scan(ScanScope.Everywhere)
    private suspend fun library() = repo.library().first()

    @Test fun readable_books_are_listed_with_their_metadata_and_format() = runBlocking {
        put("generated-mobi6.mobi", "Download/voyage.mobi")
        put("generated-kf8.azw3", "Books/Atlas.AZW3")
        put("generated-fb2.fb2", "Books/chronicle.fb2")
        put("generated-fbz.fbz", "Books/tale.fbz")
        put("generated-fb2zip.fb2.zip", "Books/another.fb2.zip")
        val done = scan()
        assertEquals(5, done.added); assertEquals(0, done.failed)
        val byTitle = library().associateBy { it.title }
        assertEquals(setOf("The Generated Voyage", "The Generated Atlas", "The Generated Chronicle", "A Small Zipped Tale", "Another Zipped Tale"), byTitle.keys)
        assertEquals(BookFormat.MOBI, byTitle.getValue("The Generated Voyage").format)
        assertEquals(BookFormat.MOBI, byTitle.getValue("The Generated Atlas").format)
        assertEquals(BookFormat.FB2, byTitle.getValue("The Generated Chronicle").format)
        assertEquals(BookFormat.FB2, byTitle.getValue("A Small Zipped Tale").format)
        assertEquals(listOf("Edmund Hale"), byTitle.getValue("The Generated Voyage").authors)
        assertEquals(listOf("Ada Fernley"), byTitle.getValue("The Generated Chronicle").authors)
        assertEquals("en", db.libraryDao().byId(byTitle.getValue("The Generated Chronicle").id)!!.language)
        assertEquals(setOf(BookFormat.MOBI, BookFormat.FB2), repo.coverJobs().map { it.format }.toSet())
        // a rescan of unchanged files reads nothing and changes nothing
        assertEquals(0, scan().added); assertEquals(5, library().size)
    }

    @Test fun refused_and_broken_files_are_counted_with_their_reason_and_not_added() = runBlocking {
        put("drm-mobi6.azw", "Kindle/locked.azw")
        put("drm-kf8.azw3", "Kindle/locked2.azw3")
        put("kfx-drmion.kfx", "Kindle/book.kfx")
        put("kfx-container.azw", "Kindle/newer.azw")
        put("topaz.azw1", "Kindle/topaz.azw1")
        put("print-replica.azw4", "Kindle/replica.azw4")
        put("broken-truncated.mobi", "Download/cut.mobi")
        put("broken-not-wellformed.fb2", "Download/bad.fb2")
        put("broken-notzip.fbz", "Download/bad.fbz")
        val done = scan()
        assertEquals(0, done.added); assertEquals(9, done.failed)
        assertTrue(library().isEmpty())
        val reasons = db.libraryDao().failureRows().associate { it.path.substringAfterLast('/') to it.reason }
        assertEquals(FailReason.DRM_PROTECTED.name, reasons["locked.azw"])
        assertEquals(FailReason.DRM_PROTECTED.name, reasons["locked2.azw3"])
        assertEquals(FailReason.KFX.name, reasons["book.kfx"])
        assertEquals(FailReason.KFX.name, reasons["newer.azw"])
        assertEquals(FailReason.TOPAZ.name, reasons["topaz.azw1"])
        assertEquals(FailReason.PRINT_REPLICA.name, reasons["replica.azw4"])
        for (n in listOf("cut.mobi", "bad.fb2", "bad.fbz")) assertEquals(FailReason.EBOOK_DAMAGED.name, reasons[n], n)
    }

    @Test fun a_book_without_a_title_gets_its_file_name() = runBlocking {
        val noTitle = File(ebooks, "generated-fbz.fbz").let { java.util.zip.ZipFile(it) }.use { z ->
            String(z.getInputStream(z.entries().nextElement()).readBytes()).replace(Regex("<book-title>[^<]*</book-title>"), "<book-title> </book-title>")
        }
        File(root, "Books").mkdirs(); File(root, "Books/untitled tale.fb2").writeText(noTitle)
        scan()
        assertEquals(listOf("untitled tale"), library().map { it.title })
    }
}
