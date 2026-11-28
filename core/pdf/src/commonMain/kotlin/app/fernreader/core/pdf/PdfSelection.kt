package app.fernreader.core.pdf

/** Char [index] of [page]'s text (PdfDocument.text), in document order. */
data class PdfCharPos(val page: Int, val index: Int) : Comparable<PdfCharPos> {
    override fun compareTo(other: PdfCharPos): Int = if (page != other.page) page.compareTo(other.page) else index.compareTo(other.index)
}

/**
 * C-118 (6) / ADR 0002 part 5: a text selection in a PDF, from char [first] to char [last], both included ([first] <=
 * [last]). It may span pages only in Scroll mode (the owner's decision: one highlight across a page break); in Pages mode
 * it stays on its page. Pure: the view feeds it the chars under the finger (PdfDocument.charAt).
 */
data class PdfSelection(val first: PdfCharPos, val last: PdfCharPos) {
    init { require(first <= last) { "first after last" } }

    val page: Int get() = first.page
    val spansPages: Boolean get() = first.page != last.page

    /** As a `pdf:` range locator: [first] up to (not including) the char after [last]. */
    val locator: PdfLocator.Range get() = PdfLocator.Range(first.page, first.index, last.index + 1, last.page)

    /** Pages it covers. */
    val pages: IntRange get() = first.page..last.page

    /**
     * The chars it covers on [p] as [start, end), given the page's char count [length]; null when it covers none there.
     * The pages in between a long selection are covered whole.
     */
    fun onPage(p: Int, length: Int): IntRange? = segment(locator, p, length)

    /** The start handle dragged to the char at [to]: never past [last]; in Pages mode ([singlePage]) never off the page. */
    fun moveFirst(to: PdfCharPos, singlePage: Boolean): PdfSelection {
        val t = if (singlePage) clampToPage(to, page, last.index) else to
        return copy(first = minOf(t, last))
    }

    /** The end handle dragged to the char at [to]: never before [first]; in Pages mode never off the page. */
    fun moveLast(to: PdfCharPos, singlePage: Boolean, pageLength: Int = Int.MAX_VALUE): PdfSelection {
        val t = if (singlePage) clampToPage(to, last.page, (pageLength - 1).coerceAtLeast(0)) else to
        return copy(last = maxOf(t, first))
    }

    /** The text the user copies, shares or keeps with a highlight ([PdfText.copy] per page, pages joined by a line break). */
    fun text(pageText: (Int) -> String): String = textOf(locator, pageText)

    companion object {
        /** The word around [at] ([PdfText.wordAt]) as a selection, or null when there is no word there. */
        fun word(text: String, at: PdfCharPos): PdfSelection? =
            PdfText.wordAt(text, at.index)?.let { PdfSelection(PdfCharPos(at.page, it.first), PdfCharPos(at.page, it.last)) }

        /**
         * After a long press on [word], the finger moves on to [to] (whose word is [toWord], when known): the selection
         * grows by whole words from the pressed one, forwards or backwards, and never loses the pressed word.
         */
        fun extend(word: PdfSelection, to: PdfCharPos, toWord: PdfSelection?, singlePage: Boolean): PdfSelection {
            if (singlePage && to.page != word.page) return word
            return when {
                to < word.first -> PdfSelection(toWord?.first ?: to, word.last)
                to > word.last -> PdfSelection(word.first, toWord?.last ?: to)
                else -> word
            }
        }

        /** The chars [range] covers on page [p] (char count [length]) as [start, end), or null. */
        fun segment(range: PdfLocator.Range, p: Int, length: Int): IntRange? {
            if (p < range.page || p > range.endPage) return null
            val s = if (p == range.page) range.start else 0
            val e = if (p == range.endPage) range.end else length
            val start = s.coerceIn(0, length)
            val end = e.coerceIn(start, length)
            return if (end > start) start until end else null
        }

        /** [range]'s text: [PdfText.copy] of each page's part, joined by a line break. */
        fun textOf(range: PdfLocator.Range, pageText: (Int) -> String): String =
            (range.page..range.endPage).mapNotNull { p ->
                val t = pageText(p)
                segment(range, p, t.length)?.let { PdfText.copy(t, it.first, it.last + 1) }
            }.joinToString("\n")

        private fun clampToPage(to: PdfCharPos, page: Int, lastIndexOnPage: Int): PdfCharPos = when {
            to.page < page -> PdfCharPos(page, 0)
            to.page > page -> PdfCharPos(page, lastIndexOnPage)
            else -> to
        }
    }
}
