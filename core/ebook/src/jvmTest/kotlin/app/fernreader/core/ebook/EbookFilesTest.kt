package app.fernreader.core.ebook

import app.fernreader.core.ebook.mobi.MobiBook
import app.fernreader.core.epub.text.TextExtractor
import app.fernreader.core.epub.zip.ByteArraySource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** C-131: detection, metadata, covers, identity, the formats refused, and each section's text. */
class EbookFilesTest {
    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())

    private fun text(b: Ebook, i: Int) = TextExtractor.extract(b.sectionMarkup(i)!!).text

    @Test fun `MOBI 6 metadata, sections, cover and search text`() {
        val o = TestEbooks.open("generated-mobi6.mobi")
        val b = o.book as MobiBook
        assertEquals(EbookKind.MOBI, o.kind)
        assertFalse(b.isKf8)
        assertEquals(EbookMetadata("The Generated Voyage", listOf("Edmund Hale"), "en", "A generated MOBI book.", null, null), b.metadata)
        assertEquals(192, b.sectionCount)
        assertTrue("MARKERWORDMOBI" in text(b, 18)) // title page, contents, chapter 1 ... chapter 17
        assertTrue((0 until b.sectionCount).filter { "MARKERWORDMOBI" in text(b, it) } == listOf(18))
        assertContentEquals(png, b.coverBytes()!!.copyOf(4))
        assertEquals("6131", b.identifier)
    }

    @Test fun `a MOBI 6 with multibyte trailing entries reads like one without`() {
        val b = TestEbooks.open("generated-mobi6-small.mobi").book
        assertEquals(8, b.sectionCount)
        assertTrue("MARKERWORDSMALL" in text(b, 3))
    }

    @Test fun `KF8 metadata, skeleton sections and cover`() {
        val b = TestEbooks.open("generated-kf8.azw3").book as MobiBook
        assertTrue(b.isKf8)
        assertEquals("The Generated Atlas", b.metadata.title)
        assertEquals(listOf("Greta Vale"), b.metadata.authors)
        assertEquals(12, b.sectionCount)
        assertTrue("MARKERWORDKF" in text(b, 2))
        assertTrue(text(b, 0).startsWith("Chapter 1"))
        assertContentEquals(png, b.coverBytes()!!.copyOf(4))
        assertContentEquals(png, b.resource(1).copyOf(4)) // kindle:embed:0002, the plate in chapter 2
    }

    @Test fun `FB2 metadata with series and description, sections, notes, cover`() {
        val o = TestEbooks.open("generated-fb2.fb2")
        val b = o.book
        assertEquals(EbookKind.FB2, o.kind)
        assertEquals("The Generated Chronicle", b.metadata.title)
        assertEquals(listOf("Ada Fernley"), b.metadata.authors)
        assertEquals("en", b.metadata.language)
        assertEquals("Generated Tales", b.metadata.series)
        assertEquals("2", b.metadata.seriesIndex)
        assertTrue(b.metadata.description!!.startsWith("A generated book"))
        assertEquals("fernreader-test-131", b.identifier)
        assertEquals(103, b.sectionCount) // title, epigraph, 100 chapters, notes
        assertEquals(listOf(18), (0 until b.sectionCount).filter { "MARKERWORDFB " in text(b, it) })
        assertTrue(text(b, 102).contains("Note 1:"))
        assertContentEquals(png, b.coverBytes()!!.copyOf(4))
    }

    @Test fun `zipped FB2 (fbz and fb2 zip) and windows-1251`() {
        assertEquals("A Small Zipped Tale", TestEbooks.open("generated-fbz.fbz").book.metadata.title)
        val z = TestEbooks.open("generated-fb2zip.fb2.zip")
        assertEquals("Another Zipped Tale", z.book.metadata.title)
        assertNotNull(z.fb2) // the reader page gets the entry, not the archive
        val ru = TestEbooks.open("generated-cp1251.fb2").book
        assertEquals("Тихая гавань", ru.metadata.title)
        assertEquals(listOf("Анна Петрова"), ru.metadata.authors)
        assertTrue((0 until ru.sectionCount).any { "МАРКЕРСЛОВО" in text(ru, it) })
    }

    @Test fun `DRM, KFX, Topaz and print replica are refused with their reason`() {
        assertEquals(EbookRejection.DRM, TestEbooks.rejection("drm-mobi6.azw"))
        assertEquals(EbookRejection.DRM, TestEbooks.rejection("drm-kf8.azw3"))
        assertEquals(EbookRejection.KFX, TestEbooks.rejection("kfx-drmion.kfx"))
        assertEquals(EbookRejection.KFX, TestEbooks.rejection("kfx-container.azw"))
        assertEquals(EbookRejection.TOPAZ, TestEbooks.rejection("topaz.azw1"))
        assertEquals(EbookRejection.PRINT_REPLICA, TestEbooks.rejection("print-replica.azw4"))
    }

    @Test fun `broken files are damaged`() {
        for (n in listOf("broken-header.mobi", "broken-notmobi.mobi", "broken-not-wellformed.fb2", "broken-no-body.fb2", "broken-entity.fb2", "broken-notzip.fbz")) {
            assertEquals(EbookRejection.DAMAGED, TestEbooks.rejection(n), n)
        }
    }

    @Test fun `sniffing by content`() {
        fun sniff(n: String) = EbookFiles.sniff(ByteArraySource(TestEbooks.bytes(n)))
        assertEquals(EbookSniff.MOBI, sniff("generated-kf8.azw3"))
        assertEquals(EbookSniff.FB2, sniff("generated-fb2.fb2"))
        assertEquals(EbookSniff.FB2, sniff("generated-cp1251.fb2"))
        assertEquals(EbookSniff.ZIP, sniff("generated-fbz.fbz"))
        assertEquals(EbookSniff.KFX, sniff("kfx-drmion.kfx"))
        assertEquals(EbookSniff.TOPAZ, sniff("topaz.azw1"))
        assertEquals(EbookSniff.OTHER, sniff("broken-notmobi.mobi"))
    }

    @Test fun `names the folder scan picks up`() {
        for (n in listOf("a.mobi", "b.AZW3", "c.azw", "d.fb2", "e.FB2.ZIP", "f.fbz", "g.kfx", "h.azw4", "i.tpz")) assertTrue(EbookFiles.isEbookName(n), n)
        for (n in listOf("a.epub", "b.pdf", "c.zip", "d.fb2.txt", "mobi")) assertFalse(EbookFiles.isEbookName(n), n)
        assertTrue(EbookFiles.isFb2Name("x.fb2.zip"))
        assertEquals("tale", ebookTitle(EbookMetadata(null, emptyList(), null, null, null, null), "/b/tale.fb2.zip"))
        assertEquals("voyage", ebookTitle(EbookMetadata(" ", emptyList(), null, null, null, null), "/b/voyage.azw3"))
    }

    @Test fun `identity is stable, differs between books, and survives a converter update`() {
        val a = TestEbooks.open("generated-mobi6.mobi"); val a2 = TestEbooks.open("generated-mobi6.mobi")
        assertEquals(a.identityKey, a2.identityKey)
        assertEquals(a.sessionDigest, a2.sessionDigest)
        assertNotEquals(a.identityKey, TestEbooks.open("generated-mobi6-small.mobi").identityKey)
        assertNotEquals(a.fileDigest, a.sessionDigest) // the session digest also names the converter version
        assertEquals(EbookIdentity.sessionDigest(a.fileDigest), a.sessionDigest)
        assertNull(TestEbooks.open("generated-fb2.fb2").book.identifier?.takeIf { it.isEmpty() })
    }
}
