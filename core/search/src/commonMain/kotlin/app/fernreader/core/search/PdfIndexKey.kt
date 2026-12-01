package app.fernreader.core.search

/**
 * The key a PDF's search index is built and queried under (C-132 (3)): its content digest (PdfIdentity) and the version
 * of the PDF text the index holds. An index stored under another key is rebuilt on the next open or idle build, as for a
 * changed file. EPUB, MOBI and FB2 indexes keep their own keys, so a PDF text change rebuilds only PDF indexes.
 */
object PdfIndexKey {
    /**
     * 1: PDFium's page text as it was (indexes keyed by the bare content digest). 2: a word hyphenated across a line
     * break is indexed whole (C-118 part 5, [PdfBookText]).
     */
    const val TEXT_VERSION = 2

    fun of(contentDigest: String): String = "$contentDigest|pdftext:$TEXT_VERSION"
}
