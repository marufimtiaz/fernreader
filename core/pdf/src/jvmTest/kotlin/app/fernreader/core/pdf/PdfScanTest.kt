package app.fernreader.core.pdf

import app.fernreader.core.epub.zip.ByteArraySource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PdfScanTest {
    @Test fun title_and_author_from_metadata() {
        val m = PdfMetadata(title = "  The Voyage\u0000 ", author = "A. Writer")
        assertEquals("The Voyage", PdfTitles.title(m, "/sdcard/Download/voyage-scan.pdf"))
        assertEquals(listOf("A. Writer"), PdfTitles.authors(m))
    }

    @Test fun file_name_when_metadata_is_missing_or_blank() {
        assertEquals("voyage-scan", PdfTitles.title(PdfMetadata(), "/sdcard/Download/voyage-scan.pdf"))
        assertEquals("notes.v2", PdfTitles.title(PdfMetadata(title = " \t\u0000"), "/x/notes.v2.PDF"))
        assertEquals(emptyList(), PdfTitles.authors(PdfMetadata(author = "")))
        assertEquals(emptyList(), PdfTitles.authors(PdfMetadata(author = null)))
    }

    @Test fun placeholder_titles_fall_back_to_the_file_name() { // C-123 (3)
        val path = "/sdcard/Download/Ek Nojore Quran.pdf"
        for (t in listOf(
            "Scanned Image", "scanned image 3", "SCANNED DOCUMENT", "Untitled", "untitled-2", "Untitled document", "Document",
            "Document1", "New Document", "Microsoft Word - Thesis final.docx", "Microsoft PowerPoint - deck", "Title", "No title",
            "Ek Nojore Quran.pdf", "report_v2.docx", "C:\\Users\\a\\notes.doc", "IMG_0042.jpg", "scan0001.tif", "Scan", "untitled.pdf",
        )) assertEquals("Ek Nojore Quran", PdfTitles.title(PdfMetadata(title = t), path), t)
    }

    @Test fun real_titles_are_kept() { // C-123 (3): not mistaken for placeholders
        for (t in listOf(
            "Documents of the Revolution", "Untitled Love Poems", "The Scanned Image Problem", "Node.js in Action", "ASP.NET Core",
            "Word Power Made Easy", "Document Engineering", "Title IX Explained", "Version 2.0",
        )) assertEquals(t, PdfTitles.title(PdfMetadata(title = t), "/x/some-file.pdf"), t)
    }

    @Test fun placeholder_rule() {
        assertTrue(PdfTitles.isPlaceholder("untitled", "/x/a.pdf"))
        assertTrue(PdfTitles.isPlaceholder("A.PDF", "/x/a.pdf"))
        assertFalse(PdfTitles.isPlaceholder("a", "/x/a.pdf")) // the file name itself, without extension: what the fallback gives
        assertFalse(PdfTitles.isPlaceholder("Moby-Dick", "/x/a.pdf"))
    }

    @Test fun document_id_is_the_first_id_element() {
        assertEquals("0123456789abcdef0123456789abcdef", PdfIdentity.documentId(TestPdfs.bytes()))
        assertNull(PdfIdentity.documentId(TestPdfs.bytes(id = null)))
        assertEquals("aabb01", PdfIdentity.documentId("trailer << /ID[ <AA BB 01> <ff> ] >>".encodeToByteArray()))
        assertEquals("615c2962", PdfIdentity.documentId("<< /ID [(a\\)b)(z)] >>".encodeToByteArray())) // escapes kept as written
        assertNull(PdfIdentity.documentId("<< /IDTree 4 0 R >>".encodeToByteArray()))
        // The last /ID wins (an incremental update appends a newer trailer); a broken later one falls back to an earlier one.
        assertEquals("02", PdfIdentity.documentId("/ID [<01><01>] ... /ID [<02><03>]".encodeToByteArray()))
        assertEquals("01", PdfIdentity.documentId("/ID [<01><01>] ... /ID [<zz>]".encodeToByteArray()))
    }

    @Test fun identity_follows_the_id_and_the_content() {
        val a = PdfIdentity.of(ByteArraySource(TestPdfs.bytes(title = "A")))
        assertEquals(a, PdfIdentity.of(ByteArraySource(TestPdfs.bytes(title = "A"))))
        val b = PdfIdentity.of(ByteArraySource(TestPdfs.bytes(title = "B")))
        assertNotEquals(a, b)
        assertEquals(a.substringBefore('-'), b.substringBefore('-')) // same /ID: same identifier half
        val noId = PdfIdentity.of(ByteArraySource(TestPdfs.bytes(title = "A", id = null)))
        assertNotEquals(a.substringBefore('-'), noId.substringBefore('-'))
        // No /ID: the identifier half is the shared "no identifier" one, which the scanner never uses for continuity.
        assertEquals(app.fernreader.core.epub.meta.BookIdentity.of(null, "").substringBefore('-'), noId.substringBefore('-'))
    }

    @Test fun identity_of_a_large_file_reads_both_ends_only() {
        val body = ByteArray(1 shl 20) { (it % 251).toByte() }
        val base = PdfIdentity.of(ByteArraySource(body))
        val middle = body.copyOf().also { it[500_000] = 1; it[500_001] = 2 }
        assertEquals(base, PdfIdentity.of(ByteArraySource(middle))) // the documented limit: the middle is not read
        val end = body.copyOf().also { it[it.size - 3] = 9 }
        assertNotEquals(base, PdfIdentity.of(ByteArraySource(end)))
        val start = body.copyOf().also { it[10] = 9 }
        assertNotEquals(base, PdfIdentity.of(ByteArraySource(start)))
        assertNotEquals(base, PdfIdentity.of(ByteArraySource(body.copyOf(body.size - 1))))
    }
}
