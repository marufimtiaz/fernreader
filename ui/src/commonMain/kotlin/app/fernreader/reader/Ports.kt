package app.fernreader.reader

import app.fernreader.core.data.SourceRef
import app.fernreader.core.epub.PositionMap
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.reader.bridge.ToWeb
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** The reader WebView as seen by the UI layer (implemented by app's ReaderEngine). */
interface ReaderPort {
    val events: Flow<FromWeb>
    val isReady: StateFlow<Boolean>
    fun send(m: ToWeb)
}

/**
 * [PDF_PASSWORD]: C-118, a password-protected PDF (out of scope for now: said clearly). [DRM], [KFX], [TOPAZ] and
 * [PRINT_REPLICA]: C-131 (3), Kindle files the app refuses with their own message; a broken MOBI or FB2 is [DAMAGED].
 */
enum class OpenFailure { NO_ACCESS, NOT_A_ZIP, DAMAGED, PDF_PASSWORD, DRM, KFX, TOPAZ, PRINT_REPLICA }

sealed interface OpenResult {
    /**
     * [map]: the opened book's virtual/original position map (M8: its ChunkMap when a huge document was split, else
     * the identity). Every position between the reader and storage goes through it (plan: Global Constraints).
     * [format]: C-118, [BookFormat.EPUB] (the WebView reader) or [BookFormat.PDF] (the PDF page view); for a PDF,
     * [cdDigest] is its content digest (PdfIdentity), which with `opened`'s identifier gives the scanner's identity.
     * C-131: [BookFormat.MOBI] and [BookFormat.FB2] show in the WebView reader through foliate's converters; their
     * [identityKey] is the library identity as the scanner computes it (core:ebook), and [cdDigest] is the session
     * digest that keys the search index and page caches (it changes with the converter version).
     */
    data class Ok(
        val sessionId: String, val cdDigest: String, val size: Long, val map: PositionMap = PositionMap.Identity,
        val format: String = app.fernreader.core.data.BookFormat.EPUB,
        val identityKey: String? = null,
    ) : OpenResult
    data class Failed(val reason: OpenFailure) : OpenResult
}

/** Opens a book's bytes for the reader (implemented by app's BookOpener). Never called on the main thread's time. */
interface BookOpenerPort {
    suspend fun open(ref: SourceRef): OpenResult
    suspend fun close(sessionId: String)
    /**
     * Text size of every section the reader shows, in reading order (page estimates, F-034): the spine items, or for a
     * chunked book (M8) its virtual sections, parts included. Null if the package can't be read.
     */
    suspend fun sectionStats(sessionId: String): List<SectionStat>? = null
    /**
     * C-083: the book's pages, computed from the book file (one pass over the original spine). With [withStats], an
     * unchunked book's section stats from the same pass come along (null for a chunked one). [fixedLayout]: the reader
     * shows the book as fixed-layout (`opened`), so it gets its own pages (C-087). Null if unreadable.
     */
    suspend fun bookPages(sessionId: String, withStats: Boolean = false, fixedLayout: Boolean = false): BookPagesResult? = null
}

/** C-083: [pages] of a book, and its section stats when they came from the same pass. */
data class BookPagesResult(val pages: app.fernreader.core.epub.pages.BookPages, val stats: List<SectionStat>? = null)

/** In-book search as the UI sees it (implemented in app over core/search's SearchIndexes). */
interface SearchPort {
    /** Starts (or resumes) building this book's index in the background; idempotent. Must not block. */
    fun ensureIndex(bookId: String, digest: String, sessionId: String)
    /** The book was closed: if its index is unfinished, arrange for it to be finished later. Must not block. */
    fun bookClosed(bookId: String) {}
    /** Hits in book order, in batches; the last update has `done = true`. Cancelling the collector stops the search. */
    fun search(bookId: String, digest: String, sessionId: String, query: app.fernreader.core.search.SearchQuery): Flow<app.fernreader.core.search.SearchUpdate>
    /**
     * C-118 (5): whether the open book has text to search. Emits false while it looks like it has none (a PDF whose
     * first pages have no text layer, or whose finished index holds no text: a scanned PDF) and true once some text is
     * known; nothing for a book that always has text (EPUB). Must not block; runs its work in the background.
     */
    fun textLayer(bookId: String, digest: String, sessionId: String): Flow<Boolean> = kotlinx.coroutines.flow.emptyFlow()
}

/**
 * Hands an external link to another app (implemented in app with an ACTION_VIEW intent). Returns false when no app
 * can open it. Main thread; must not block.
 */
fun interface ExternalLinkOpener {
    fun open(url: String): Boolean
}

/**
 * R-008 / C-108 (b): checks the open book's file now (implemented in app by the file watch, off the main thread). False
 * when it was deleted, moved away or rewritten since the open; the app then closes the book with its notice by itself.
 */
fun interface BookFileCheck {
    suspend fun unchanged(): Boolean
}

/**
 * F-060 selection menu: Copy and Share (implemented in app: the clipboard as plain text, an ACTION_SEND chooser).
 * Main thread; must not block.
 */
interface TextActions {
    fun copy(text: String)
    fun share(text: String)
    /** C-124 (3): the system text action [app] (a PROCESS_TEXT activity, as the card's More list names it) gets [text]. */
    fun processText(app: String, text: String) {}
}

/** [chars]: canonical text length with whitespace runs as one; [images]: img/image/svg elements. */
@kotlinx.serialization.Serializable
data class SectionStat(val chars: Int, val images: Int)

/** Benchmark events (app's Probe); a no-op in normal builds. */
fun interface EventProbe {
    fun ev(name: String, extra: String)

    companion object { val None = EventProbe { _, _ -> } }
}
