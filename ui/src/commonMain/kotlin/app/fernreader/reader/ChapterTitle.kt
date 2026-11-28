package app.fernreader.reader

import app.fernreader.reader.bridge.TocItem

/** Label of the contents entry for [currentHref]; null when there is none or it is blank. */
fun chapterLabel(toc: List<TocItem>, currentHref: String?): String? =
    currentHref?.let { h -> toc.firstOrNull { it.href == h }?.label?.trim()?.takeIf { it.isNotEmpty() } }

/** A bookmark's or highlight's chapter: label of the contents entry for [currentHref], else the book title. */
fun chapterTitle(toc: List<TocItem>, currentHref: String?, bookTitle: String): String = chapterLabel(toc, currentHref) ?: bookTitle

/**
 * C-118 (6): the contents entry a PDF page belongs to (the last outline entry, in reading order, starting on or before
 * [page]; as PdfReaderEngine's `tocHref`), so a highlight is labelled by its own page, not the one under the indicator.
 */
fun pdfChapterHref(toc: List<TocItem>, page: Int): String? {
    var best: TocItem? = null
    for (t in toc) if (!t.missing && t.index in 0..page && (best == null || t.index >= best.index)) best = t
    return best?.href
}
