package app.fernreader.core.ebook

import app.fernreader.core.epub.sha256Hex
import app.fernreader.core.epub.text.TextExtractor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * C-131: the text of each section as core/ebook gives it (markup through TextExtractor, as the search index reads it) is
 * the text foliate-js's converters give the reader's documents (reader-web test/ebook.test.ts records it in
 * bridge/fixtures/ebooks/text.json from mobi.js and fb2.js). Same sections, same lengths, same characters.
 */
class EbookTextAgreementTest {
    @Test fun `section texts equal the converters'`() {
        val golden = Json.parseToJsonElement(File(System.getProperty("ebooks.golden")).readText()).jsonObject
        assertEquals(CONVERTER_VERSION, golden.getValue("converterVersion").jsonPrimitive.int)
        val books = golden.keys - "converterVersion"
        assertEquals(5, books.size)
        for (name in books) {
            val want = golden.getValue(name).jsonArray
            val book = TestEbooks.open(name).book
            assertEquals(want.size, book.sectionCount, "$name: sections")
            for (i in 0 until book.sectionCount) {
                val markup = book.sectionMarkup(i)
                val w = want[i]
                if (w is JsonNull) { assertEquals(null, markup, "$name #$i"); continue }
                val text = TextExtractor.extract(markup!!).text
                w as JsonObject
                assertEquals(w.getValue("length").jsonPrimitive.int, text.length, "$name #$i: length")
                assertEquals(w.getValue("sha256").jsonPrimitive.content, sha256Hex(text.encodeToByteArray()), "$name #$i: text")
            }
        }
    }
}
