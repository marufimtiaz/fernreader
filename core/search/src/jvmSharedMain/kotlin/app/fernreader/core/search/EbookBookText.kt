package app.fernreader.core.search

import app.fernreader.core.ebook.Ebook
import app.fernreader.core.ebook.EbookException
import app.fernreader.core.epub.text.ExtractedText
import app.fernreader.core.epub.text.TextExtractor
import java.io.IOException

/**
 * C-131: [BookText] over a MOBI or FB2 book: one entry per section of foliate's converter (core/ebook mirrors its
 * documents), so hits are `TextPos(section, offset)` in the text the reader's documents have, as for an EPUB's spine.
 * [open] says whether the book is still open (a closed session's build stops and resumes later).
 */
class EbookBookText(private val book: Ebook, private val open: () -> Boolean = { true }) : BookText {
    override val sectionCount: Int get() = try { book.sectionCount } catch (e: EbookException) { throw BookUnavailableException("unreadable", e) }

    override fun section(index: Int): ExtractedText? {
        if (!open()) throw BookUnavailableException("book closed")
        return try {
            book.sectionMarkup(index)?.let { TextExtractor.extract(it) }
        } catch (e: IOException) {
            throw BookUnavailableException("book closed", e) // the file went away under the build
        } catch (e: EbookException) {
            null // a section that cannot be decoded has no hits
        }
    }
}
