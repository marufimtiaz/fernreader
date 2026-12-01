package app.fernreader.reader

import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.SourceRef
import app.fernreader.core.ebook.EbookFiles
import app.fernreader.core.epub.zip.ByteArraySource
import app.fernreader.core.search.BookUnavailableException
import app.fernreader.core.search.EbookBookText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * C-131: the opener recognises MOBI, KF8 and FB2 (plain and zipped) by their bytes and opens them for the WebView with the
 * scanner's identity; refused and broken files fail with their reason; the server serves the book and its pictures.
 */
class BookOpenerEbookTest {
    private val dir = File(System.getProperty("ebooks.dir"))
    private fun bytes(name: String) = File(dir, name).readBytes()

    private class Sources(val files: Map<String, ByteArray>) : app.fernreader.reader.Sources {
        override fun open(ref: SourceRef) = files.getValue(ref.key).let { OpenedSource(ByteArraySource(it), it.size.toLong()) }
        override fun stamp(ref: SourceRef) = "1"
        override fun displayName(ref: SourceRef) = ref.key.substringAfterLast('/')
    }

    private val server = BookContentServer()
    private fun opener(vararg names: String) =
        BookOpener(Sources(names.associate { "/$it" to bytes(it) }), server, Dispatchers.Unconfined, warn = {})
    private fun ref(name: String) = SourceRef.File("/$name")

    @Test fun each_format_opens_for_the_webview_with_the_scanners_identity() = runBlocking {
        for ((name, format) in listOf(
            "generated-mobi6.mobi" to BookFormat.MOBI, "generated-kf8.azw3" to BookFormat.MOBI,
            "generated-fb2.fb2" to BookFormat.FB2, "generated-fbz.fbz" to BookFormat.FB2, "generated-fb2zip.fb2.zip" to BookFormat.FB2,
        )) {
            val o = opener(name)
            val r = o.open(ref(name)) as OpenResult.Ok
            assertEquals(name, format, r.format)
            val scanned = EbookFiles.open(ByteArraySource(bytes(name)))
            assertEquals(name, scanned.identityKey, r.identityKey)
            assertEquals(name, scanned.sessionDigest, r.cdDigest)
            assertEquals(200, server.serve("${r.sessionId}/book").status)
            o.close(r.sessionId)
            assertEquals(410, server.serve("${r.sessionId}/book").status)
        }
    }

    @Test fun the_reader_gets_the_file_or_the_archives_fb2_document() = runBlocking {
        val mobi = opener("generated-mobi6.mobi")
        val m = mobi.open(ref("generated-mobi6.mobi")) as OpenResult.Ok
        assertArrayEquals(bytes("generated-mobi6.mobi"), server.serve("${m.sessionId}/book").body().readBytes())
        val fbz = opener("generated-fbz.fbz")
        val z = fbz.open(ref("generated-fbz.fbz")) as OpenResult.Ok
        val inner = java.util.zip.ZipFile(File(dir, "generated-fbz.fbz")).use { it.getInputStream(it.entries().nextElement()).readBytes() }
        assertArrayEquals(inner, server.serve("${z.sessionId}/book").body().readBytes())
    }

    @Test fun pictures_for_the_image_viewer() = runBlocking {
        val o = opener("generated-mobi6.mobi", "generated-fb2.fb2")
        val m = o.open(ref("generated-mobi6.mobi")) as OpenResult.Ok
        val png = server.entryBytes(m.sessionId, "res/1", 1 shl 20)!!
        assertEquals(0x89.toByte(), png[0])
        assertEquals("image/png", server.serve("${m.sessionId}/res/1").mime)
        assertEquals(404, server.serve("${m.sessionId}/res/999").status)
        assertEquals(404, server.serve("${m.sessionId}/bin/x").status)
        val f = o.open(ref("generated-fb2.fb2")) as OpenResult.Ok
        assertNotNull(server.entryBytes(f.sessionId, "bin/plate.png", 1 shl 20))
        assertEquals("image/png", server.serve("${f.sessionId}/bin/plate.png").mime)
        assertEquals(404, server.serve("${f.sessionId}/bin/none").status)
    }

    @Test fun refused_and_broken_files_fail_with_their_reason() = runBlocking {
        val cases = mapOf(
            "drm-mobi6.azw" to OpenFailure.DRM, "drm-kf8.azw3" to OpenFailure.DRM,
            "kfx-drmion.kfx" to OpenFailure.KFX, "kfx-container.azw" to OpenFailure.KFX,
            "topaz.azw1" to OpenFailure.TOPAZ, "print-replica.azw4" to OpenFailure.PRINT_REPLICA,
            "broken-truncated.mobi" to OpenFailure.DAMAGED,
            "broken-header.mobi" to OpenFailure.DAMAGED, "broken-notmobi.mobi" to OpenFailure.DAMAGED,
            "broken-not-wellformed.fb2" to OpenFailure.DAMAGED, "broken-entity.fb2" to OpenFailure.DAMAGED,
            "broken-no-body.fb2" to OpenFailure.DAMAGED, "broken-notzip.fbz" to OpenFailure.DAMAGED,
        )
        val o = opener(*cases.keys.toTypedArray())
        for ((name, want) in cases) assertEquals(name, OpenResult.Failed(want), o.open(ref(name)))
        // with a PDF engine too: a print replica's embedded PDF never sends it to the PDF view
        val withPdf = BookOpener(Sources(mapOf("/r.azw4" to bytes("print-replica.azw4"))), server, Dispatchers.Unconfined, warn = {},
            pdf = PdfOpener { error("not a PDF book") })
        assertEquals(OpenResult.Failed(OpenFailure.PRINT_REPLICA), withPdf.open(SourceRef.File("/r.azw4")))
    }

    /** Bytes flipped inside the text records: the headers are sound, so it opens; every section pass survives it. */
    @Test fun a_corrupt_text_never_crashes_the_passes_over_it() = runBlocking {
        val o = opener("broken-corrupt.mobi")
        val r = o.open(ref("broken-corrupt.mobi")) as OpenResult.Ok
        assertNotNull(o.sectionStats(r.sessionId))
        assertNotNull(o.bookPages(r.sessionId, withStats = true))
        val text = o.bookText(r.sessionId)!!
        for (i in 0 until text.sectionCount) text.section(i)
    }

    @Test fun search_text_stats_and_pages_come_from_the_converter_sections() = runBlocking {
        val o = opener("generated-fb2.fb2")
        val r = o.open(ref("generated-fb2.fb2")) as OpenResult.Ok
        val text = o.bookText(r.sessionId)!!
        assertTrue(text is EbookBookText)
        assertEquals(103, text.sectionCount)
        assertTrue(text.section(18)!!.text.contains("MARKERWORDFB"))
        val stats = o.sectionStats(r.sessionId)!!
        assertEquals(103, stats.size)
        val pages = o.bookPages(r.sessionId, withStats = true)!!
        assertTrue(pages.pages.count > 10)
        assertEquals(stats, pages.stats)
        o.close(r.sessionId)
        assertThrows(BookUnavailableException::class.java) { text.section(0) }
        assertNull(o.sectionStats(r.sessionId))
    }

    @Test fun an_epub_still_opens_as_an_epub() = runBlocking {
        val epub = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { z ->
                fun put(name: String, data: String) { z.putNextEntry(java.util.zip.ZipEntry(name)); z.write(data.toByteArray()); z.closeEntry() }
                put("mimetype", "application/epub+zip")
                put("META-INF/container.xml", """<?xml version="1.0"?><container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="p.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
                put("p.opf", "<package/>")
                put("notes.fb2", "<FictionBook/>") // an EPUB carrying an .fb2 file is still an EPUB
            }
        }.toByteArray()
        val o = BookOpener(Sources(mapOf("/a.epub" to epub)), server, Dispatchers.Unconfined, warn = {})
        val r = o.open(SourceRef.File("/a.epub")) as OpenResult.Ok
        assertEquals(BookFormat.EPUB, r.format)
        assertNull(r.identityKey)
    }
}
