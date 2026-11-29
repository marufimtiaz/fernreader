package app.fernreader.core.library

import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.HybridClock
import app.fernreader.core.data.LibraryRepository
import app.fernreader.core.data.testDb
import app.fernreader.core.epub.pkg.FailReason
import app.fernreader.core.pdf.PdfInfo
import app.fernreader.core.pdf.PdfMetadata
import app.fernreader.core.pdf.PdfMetadataReader
import app.fernreader.core.pdf.TestPdfs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** C-118 (1): PDFs are found, imported and listed like EPUBs; title and author from the metadata, else the file name. */
class ScannerPdfTest {
    private val db = testDb()
    private val clock = HybridClock(System::currentTimeMillis)
    private val repo = LibraryRepository(db, clock)
    private val root = Files.createTempDirectory("pdfscan").toFile()
    private val reads = AtomicInteger()

    /**
     * Stands in for PDFium (the instrumented PdfLibraryImportTest covers the real engine): reads the generated PDFs'
     * plain Info dictionary, as the engine would report it.
     */
    private val reader = PdfMetadataReader { path ->
        reads.incrementAndGet()
        val text = File(path).readBytes().toString(Charsets.ISO_8859_1)
        when {
            !text.startsWith("%PDF-") -> PdfInfo.Damaged
            "/Encrypt" in text -> PdfInfo.PasswordProtected
            else -> PdfInfo.Ok(PdfMetadata(field(text, "Title"), field(text, "Author")), Regex("/Count (\\d+)").find(text)!!.groupValues[1].toInt())
        }
    }
    private fun field(text: String, key: String) = Regex("/$key \\(([^)]*)\\)").find(text)?.groupValues?.get(1)

    private fun pdf(rel: String, bytes: ByteArray) = File(root, rel).apply { parentFile.mkdirs(); writeBytes(bytes) }
    private suspend fun scan(r: PdfMetadataReader? = reader) = Scanner(db, clock, FileStorageWalker(root.path), pdf = r).scan(ScanScope.Everywhere)
    private suspend fun library() = repo.library().first()

    @Test fun pdfs_are_listed_with_metadata_title_or_file_name() = runBlocking {
        pdf("Download/voyage.pdf", TestPdfs.bytes(pages = 3, title = "The Voyage", author = "A. Writer"))
        pdf("Documents/Scans/tax-2025.PDF", TestPdfs.bytes(id = "77", title = null))
        val done = scan()
        assertEquals(2, done.added); assertEquals(0, done.failed)
        val byTitle = library().associateBy { it.title }
        assertEquals(setOf("The Voyage", "tax-2025"), byTitle.keys)
        val voyage = byTitle.getValue("The Voyage")
        assertEquals(listOf("A. Writer"), voyage.authors)
        assertEquals(BookFormat.PDF, voyage.format)
        assertTrue(voyage.path.endsWith("Download/voyage.pdf"))
        assertEquals(emptyList(), byTitle.getValue("tax-2025").authors)
        val row = db.libraryDao().byId(voyage.id)!!
        assertEquals("voyage", row.sortTitle) // MetadataReader.sortKey, as for EPUBs; assertEquals("a. writer", row.sortAuthor); assertEquals(BookFormat.PDF, row.format)
        // Covers: the job carries the format, so the extractor renders the first page.
        assertEquals(setOf(BookFormat.PDF), repo.coverJobs().map { it.format }.toSet())
    }

    @Test fun placeholder_metadata_titles_give_the_file_name() = runBlocking { // C-123 (3)
        pdf("Download/Ek Nojore Quran.pdf", TestPdfs.bytes(title = "Scanned Image"))
        pdf("Download/thesis.pdf", TestPdfs.bytes(id = "42", title = "Microsoft Word - thesis.docx"))
        scan()
        assertEquals(setOf("Ek Nojore Quran", "thesis"), library().map { it.title }.toSet())
    }

    @Test fun a_placeholder_title_stored_before_the_rule_is_replaced_on_the_next_scan_without_reading_the_file() = runBlocking {
        pdf("Download/Ek Nojore Quran.pdf", TestPdfs.bytes(title = "Kept"))
        pdf("Download/real.pdf", TestPdfs.bytes(id = "42", title = "A Real Title"))
        scan()
        val old = library().first { it.title == "Kept" }
        db.libraryDao().setTitle(old.id, "Scanned Image", "scanned image", "auto", clock.now()) // as an earlier version stored it
        val readsBefore = reads.get()
        scan()
        assertEquals(readsBefore, reads.get()) // unchanged files: no PDF opened
        assertEquals(setOf("Ek Nojore Quran", "A Real Title"), library().map { it.title }.toSet())
        assertEquals("ek nojore quran", db.libraryDao().byId(old.id)!!.sortTitle)
    }

    @Test fun password_protected_and_damaged_pdfs_are_failures_with_their_reasons() = runBlocking {
        pdf("Download/locked.pdf", TestPdfs.bytes(title = "Locked", encrypted = true))
        pdf("Download/broken.pdf", "this is not a pdf".toByteArray())
        pdf("Download/ok.pdf", TestPdfs.bytes(title = "Fine"))
        val done = scan()
        assertEquals(1, done.added); assertEquals(2, done.failed)
        assertEquals(listOf("Fine"), library().map { it.title })
        assertEquals(
            listOf("broken.pdf" to FailReason.PDF_DAMAGED.name, "locked.pdf" to FailReason.PDF_PASSWORD.name),
            repo.failures().first().map { it.name to it.reason }.sortedBy { it.first },
        )
    }

    @Test fun epubs_and_pdfs_side_by_side_and_unchanged_files_are_not_read_again() = runBlocking {
        ScanFixtures.book("download.epub").copyTo(File(root, "Books/book.epub"))
        pdf("Books/paper.pdf", TestPdfs.bytes(title = "Paper"))
        scan()
        assertEquals(mapOf("Folder Test download" to BookFormat.EPUB, "Paper" to BookFormat.PDF), library().associate { it.title to it.format })
        assertEquals(1, reads.get())
        val again = scan()
        assertEquals(0, again.added); assertEquals(1, reads.get()) // same path, size and mtime: no PDF opened
        assertEquals(2, library().size)
    }

    @Test fun the_same_pdf_in_two_folders_is_one_book_and_a_different_one_is_not() = runBlocking {
        val bytes = TestPdfs.bytes(title = "Twin")
        pdf("Download/twin.pdf", bytes); pdf("Books/twin-copy.pdf", bytes)
        pdf("Books/other.pdf", TestPdfs.bytes(title = "Twin", id = "99")) // same title, different file
        scan()
        val books = library()
        assertEquals(2, books.size)
        assertEquals(listOf(1, 2), books.map { it.paths.size }.sorted())
    }

    @Test fun pdf_removed_from_disk_leaves_the_library() = runBlocking {
        val f = pdf("Download/gone.pdf", TestPdfs.bytes(title = "Gone"))
        scan()
        assertEquals(1, library().size)
        f.delete()
        assertEquals(1, scan().removed)
        assertEquals(0, library().size)
    }

    @Test fun without_a_pdf_engine_pdfs_are_skipped() = runBlocking {
        pdf("Download/x.pdf", TestPdfs.bytes(title = "X"))
        val done = scan(r = null)
        assertEquals(0, done.files); assertEquals(0, done.failed)
        assertEquals(0, library().size)
    }
}
