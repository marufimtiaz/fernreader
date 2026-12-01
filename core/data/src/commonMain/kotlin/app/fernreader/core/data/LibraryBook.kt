package app.fernreader.core.data

/**
 * One library entry (F-020): a book that is neither deleted nor hidden, with every file it is known under.
 * [path] is the preferred file to open: a scanned file if there is one, else the one it was opened from.
 */
data class LibraryBook(
    val id: String,
    val title: String,
    val authors: List<String>,
    val titleDirection: String,
    val coverThumb: String?,
    val addedAt: Long,
    val lastOpenedAt: Long?,
    val sortTitle: String,
    val sortAuthor: String,
    val path: String,
    val paths: List<String>,
    /** Live collections the book is in (F-026). */
    val collectionIds: List<String> = emptyList(),
    /** C-096: a separate copy, or the entry one was split from: they look the same, so the library shows their folder. */
    val split: Boolean = false,
    /** [BookFormat.EPUB], [BookFormat.PDF] (C-118), [BookFormat.MOBI] or [BookFormat.FB2] (C-131). */
    val format: String = BookFormat.EPUB,
) {
    /** The folder of the file [path] opens, for a [split] entry; null for other books and for a file with no folder path. */
    val splitFolder: String? get() = if (split && path.startsWith("/")) path.substringBeforeLast('/').ifEmpty { "/" } else null
    /** Folders that directly contain a local file of this book (F-017). */
    val folders: List<String> get() = paths.filter { it.startsWith("/") }.map { it.substringBeforeLast('/').ifEmpty { "/" } }.distinct()
}

/**
 * C-121: what the library's filters know about a book besides its row: its stored reading progress (0..1; 1 once the
 * reader reached the end), and whether it has live highlights or notes, and bookmarks.
 */
data class BookActivity(val fraction: Double = 0.0, val annotated: Boolean = false, val bookmarked: Boolean = false)

/** What the scanner learned about one file; recorded by [LibraryDao.recordScanned]. */
data class ScannedBook(
    val identityKey: String,
    val title: String,
    val sortTitle: String,
    val authors: String,
    val sortAuthor: String,
    val language: String?,
    val titleDirection: String,
    val path: String,
    val folder: String,
    val size: Long,
    val mtimeMs: Long,
    val format: String = BookFormat.EPUB,
)

/** C-118: the kinds of book file the library holds; the value is what `book.format` stores. */
object BookFormat {
    const val EPUB = "epub"
    const val PDF = "pdf"
    /** C-131: MOBI 6 and KF8 (.mobi, .azw, .azw3), read by foliate-js's MOBI converter. */
    const val MOBI = "mobi"
    /** C-131: FB2, plain or zipped (.fb2, .fb2.zip, .fbz), read by foliate-js's FB2 converter. */
    const val FB2 = "fb2"

    /**
     * A file the walker picks up: *.epub or *.pdf, and since C-131 the MOBI family (also the Kindle formats it reports as
     * unsupported: .kfx, .azw4, Topaz) and FB2, in any case.
     */
    fun isBookName(name: String): Boolean = name.endsWith(".epub", ignoreCase = true) || isPdfName(name) || isEbookName(name)
    fun isPdfName(name: String): Boolean = name.endsWith(".pdf", ignoreCase = true)
    /** C-131: a MOBI-family or FB2 name ([app.fernreader.core.ebook.EbookFiles]). */
    fun isEbookName(name: String): Boolean = app.fernreader.core.ebook.EbookFiles.isEbookName(name)

    /** C-131: the stored format of an opened MOBI or FB2 book. */
    fun of(kind: app.fernreader.core.ebook.EbookKind): String = if (kind == app.fernreader.core.ebook.EbookKind.MOBI) MOBI else FB2
}
