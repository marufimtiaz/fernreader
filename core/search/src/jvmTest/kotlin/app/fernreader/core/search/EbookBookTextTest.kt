package app.fernreader.core.search

import app.fernreader.core.ebook.EbookFiles
import app.fernreader.core.epub.zip.ByteArraySource
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** C-131: MOBI, KF8 and FB2 books are indexed like EPUBs, one entry per converter section. */
class EbookBookTextTest {
    private fun book(name: String) = EbookFiles.open(ByteArraySource(File(System.getProperty("ebooks.dir"), name).readBytes())).book

    private fun hits(name: String, word: String): List<SearchHit> {
        val dir = Files.createTempDirectory("ebook-index").toFile()
        val path = File(dir, "b.db").path
        runBlocking { IndexBuilder.build(path, "d1", EbookBookText(book(name))) }
        val reader = SearchIndex.openReader(path, "d1")!!
        try {
            val m = QueryBuilder.build(SearchQuery(word))!!
            return QueryRunner.page(reader, m, 0, 1000).flatMap { QueryRunner.hitsOf(it) }
        } finally { reader.close(); dir.deleteRecursively() }
    }

    @Test fun `planted words are found in the converter's section`() {
        assertEquals(listOf(18), hits("generated-mobi6.mobi", "MARKERWORDMOBI").map { it.spineIndex })
        assertEquals(listOf(2), hits("generated-kf8.azw3", "MARKERWORDKF").map { it.spineIndex })
        assertEquals(listOf(18), hits("generated-fb2.fb2", "MARKERWORDFB").map { it.spineIndex })
        assertEquals(1, hits("generated-cp1251.fb2", "МАРКЕРСЛОВО").size)
    }

    @Test fun `a hit's offset points at the word in the section's text`() {
        val b = book("generated-fb2.fb2")
        val h = hits("generated-fb2.fb2", "MARKERWORDFB").single()
        val text = EbookBookText(b).section(h.spineIndex)!!.text
        assertEquals("MARKERWORDFB", text.substring(h.offset, h.offset + h.length))
    }

    @Test fun `a closed book stops the build`() {
        val t = EbookBookText(book("generated-fbz.fbz")) { false }
        assertFailsWith<BookUnavailableException> { t.section(0) }
    }
}
