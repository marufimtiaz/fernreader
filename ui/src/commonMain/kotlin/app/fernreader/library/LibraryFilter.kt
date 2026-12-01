package app.fernreader.library

import app.fernreader.core.data.BookActivity
import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.LibraryBook

/** C-121 "Format" choices; C-131 adds MOBI/AZW3 (MOBI 6 and KF8) and FB2 (plain or zipped). */
enum class FormatFilter(val format: String) { EPUB(BookFormat.EPUB), PDF(BookFormat.PDF), MOBI(BookFormat.MOBI), FB2(BookFormat.FB2) }

/** C-121 "Reading progress" choices, and a book's reading state. */
enum class ProgressFilter {
    NOT_STARTED, READING, FINISHED;

    companion object {
        /**
         * Never opened or at 0 is not started; 100 % is finished (the reader stores 1 once it shows the book's last page,
         * see ReaderController); anything between is being read.
         */
        fun of(fraction: Double): ProgressFilter = when {
            fraction >= 1.0 - 1e-9 -> FINISHED
            fraction > 0.0 -> READING
            else -> NOT_STARTED
        }
    }
}

/** The facts a filter needs about one book besides its row: [BookActivity] reduced to what can change a match. */
data class BookFacts(val progress: ProgressFilter = ProgressFilter.NOT_STARTED, val annotated: Boolean = false, val bookmarked: Boolean = false) {
    companion object {
        val NONE = BookFacts()
        fun of(a: BookActivity) = BookFacts(ProgressFilter.of(a.fraction), a.annotated, a.bookmarked)
    }
}

/**
 * C-121 library filters. Choices within a group are alternatives, groups combine, an empty group filters nothing.
 * Has highlights and Bookmarked are groups of one choice.
 */
data class LibraryFilter(
    val formats: Set<FormatFilter> = emptySet(),
    val progress: Set<ProgressFilter> = emptySet(),
    val highlights: Boolean = false,
    val bookmarked: Boolean = false,
) {
    /** The number of choices made (the button's badge). */
    val count: Int get() = formats.size + progress.size + (if (highlights) 1 else 0) + (if (bookmarked) 1 else 0)
    val active: Boolean get() = count > 0
    /** Whether a match depends on [BookFacts] (progress, annotations, bookmarks), not only on the book's row. */
    val needsFacts: Boolean get() = progress.isNotEmpty() || highlights || bookmarked

    fun matches(b: LibraryBook, facts: BookFacts?): Boolean {
        if (formats.isNotEmpty() && formats.none { it.format == b.format }) return false
        if (!needsFacts) return true
        val f = facts ?: BookFacts.NONE
        if (progress.isNotEmpty() && f.progress !in progress) return false
        if (highlights && !f.annotated) return false
        if (bookmarked && !f.bookmarked) return false
        return true
    }

    fun toggle(f: FormatFilter) = copy(formats = if (f in formats) formats - f else formats + f)
    fun toggle(p: ProgressFilter) = copy(progress = if (p in progress) progress - p else progress + p)

    /** The saved form: space-separated choice names ("EPUB READING HIGHLIGHTS"); "" for no filter. */
    fun encode(): String = (formats.sorted().map { it.name } + progress.sorted().map { it.name } +
        listOfNotNull(if (highlights) HIGHLIGHTS else null, if (bookmarked) BOOKMARKED else null)).joinToString(" ")

    companion object {
        private const val HIGHLIGHTS = "HIGHLIGHTS"
        private const val BOOKMARKED = "BOOKMARKED"

        /** Reads [encode]'s form; names it doesn't know are skipped. */
        fun decode(s: String): LibraryFilter {
            val t = s.split(' ').filter(String::isNotEmpty).toSet()
            return LibraryFilter(
                formats = FormatFilter.entries.filterTo(LinkedHashSet()) { it.name in t },
                progress = ProgressFilter.entries.filterTo(LinkedHashSet()) { it.name in t },
                highlights = HIGHLIGHTS in t, bookmarked = BOOKMARKED in t,
            )
        }
    }
}
