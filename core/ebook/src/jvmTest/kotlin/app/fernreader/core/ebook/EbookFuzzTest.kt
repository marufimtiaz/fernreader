package app.fernreader.core.ebook

import app.fernreader.core.epub.text.TextExtractor
import app.fernreader.core.epub.zip.ByteArraySource
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * C-131 (3): a malformed file never crashes. Truncated and byte-corrupted copies of every generated book either open
 * or are refused with an [EbookException]; whatever opens gives its sections, text and cover, or an [EbookException].
 * No other exception, no hang (each case is bounded by the test's own time).
 */
class EbookFuzzTest {
    private val books = listOf("generated-mobi6-small.mobi", "generated-kf8.azw3", "generated-fbz.fbz", "generated-cp1251.fb2", "print-replica.azw4")

    private fun survive(bytes: ByteArray, label: String) {
        try {
            val o = EbookFiles.open(ByteArraySource(bytes))
            o.book.metadata; o.identityKey; o.book.coverBytes()
            for (i in 0 until o.book.sectionCount) o.book.sectionMarkup(i)?.let { TextExtractor.extract(it) }
        } catch (e: EbookException) {
            // refused with a reason: fine
        } catch (e: Throwable) {
            throw AssertionError("$label: ${e::class.simpleName}: ${e.message}", e)
        }
    }

    @Test fun `truncated files`() {
        for (name in books) {
            val b = TestEbooks.bytes(name)
            for (k in 0..60) { val n = (b.size.toLong() * k / 60).toInt(); survive(b.copyOf(n), "$name cut at $n") }
            for (n in 0..200) survive(b.copyOf(minOf(n, b.size)), "$name cut at $n")
        }
    }

    @Test fun `corrupted bytes`() {
        val rng = Random(131)
        for (name in books) {
            val b = TestEbooks.bytes(name)
            repeat(150) { round ->
                val c = b.copyOf()
                // headers and record tables are the interesting part: most flips land in the first KiB
                repeat(1 + rng.nextInt(12)) {
                    val at = if (rng.nextBoolean()) rng.nextInt(minOf(1024, c.size)) else rng.nextInt(c.size)
                    c[at] = rng.nextInt(256).toByte()
                }
                survive(c, "$name round $round")
            }
        }
    }

    @Test fun `the generated broken files`() {
        for (n in listOf("broken-truncated.mobi", "broken-corrupt.mobi", "broken-header.mobi", "broken-notmobi.mobi", "broken-not-wellformed.fb2", "broken-no-body.fb2", "broken-entity.fb2", "broken-notzip.fbz")) {
            survive(TestEbooks.bytes(n), n)
        }
        assertTrue(true)
    }
}
