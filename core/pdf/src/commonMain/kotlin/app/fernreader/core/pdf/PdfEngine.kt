package app.fernreader.core.pdf

/**
 * C-118 / ADR 0002: everything the app asks of a PDF library, so the library behind it (PDFium through pdfiumandroid
 * today, `PdfiumEngine` in :app) can be replaced in one place. Implementations run every call on one thread of their
 * own (PDFium is not thread-safe); callers may call from any coroutine.
 *
 * Coordinates: page sizes, rects and points are in PDF points (1/72 inch) of the unrotated page, with the origin at the
 * page's top-left and y growing down (as on screen). Pages are 0-based.
 */
interface PdfEngine {
    /**
     * Opens the PDF at [path]. Never throws for a bad file: a damaged file is [PdfOpenResult.Damaged], a file that needs
     * a password is [PdfOpenResult.PasswordRequired]. Every call on the returned document runs at [priority].
     */
    suspend fun open(path: String, password: String? = null, priority: PdfPriority = PdfPriority.USER): PdfOpenResult
}

/** How urgent a document's calls are. [BACKGROUND]: work the user is not waiting on (scan, covers; C-113 b). */
enum class PdfPriority { USER, BACKGROUND }

sealed interface PdfOpenResult {
    class Ok(val document: PdfDocument) : PdfOpenResult
    /** The file is encrypted and the password (none, or the one given) does not open it. */
    data object PasswordRequired : PdfOpenResult
    /** Not a PDF, or too damaged to open. */
    data class Damaged(val message: String) : PdfOpenResult
    /** The file could not be read right now (gone, no permission, I/O error): worth trying again later. */
    data class Unreadable(val message: String) : PdfOpenResult
}

/** An open PDF. [close] it when done; calls after [close] fail. */
interface PdfDocument {
    val pageCount: Int
    /** The document information dictionary (title, author), read at open. */
    val metadata: PdfMetadata

    suspend fun pageSize(page: Int): PdfSize
    /** Every page's size, without parsing the pages (cheap: the reader lays out the whole document from it). */
    suspend fun pageSizes(): List<PdfSize>
    /** The outline (bookmarks), as a tree; empty when the PDF has none. */
    suspend fun outline(): List<PdfOutlineItem>

    /**
     * Draws [page] scaled to [PdfViewport.drawWidth] x [PdfViewport.drawHeight] px into [target], shifted so that page
     * pixel ([PdfViewport.left], [PdfViewport.top]) lands at the target's (0, 0): the whole page when the target is the
     * draw size, a viewport tile at a zoom when it is smaller. Paper is painted white first. The page's own annotations
     * (comments, highlights made in other apps) are drawn too. [priority] overrides the document's for this call: the
     * reader renders the visible page at [PdfPriority.USER] and its neighbours at [PdfPriority.BACKGROUND] (C-113 b).
     */
    suspend fun render(page: Int, target: PdfRenderTarget, viewport: PdfViewport, priority: PdfPriority? = null)

    /**
     * The page's text; char indices into it are what [rects], [charAt] and the `pdf:` range locator use (one UTF-16 unit
     * per char index, line breaks PDFium generates included). [priority] overrides the document's for this call (the
     * search index reads every page at [PdfPriority.BACKGROUND], C-113 b), and a page the reader does not have open is
     * opened for this call only, so reading the whole document never pushes the reader's pages out.
     */
    suspend fun text(page: Int, priority: PdfPriority? = null): String
    /** Rects covering chars [start, end) of [page], in text order; an [end] past the page's text stops at its end. */
    suspend fun rects(page: Int, start: Int, end: Int): List<PdfRect>
    /** The char index at ([x], [y]) on [page], within [tolerance] points; -1 when there is none. */
    suspend fun charAt(page: Int, x: Double, y: Double, tolerance: Double = 5.0): Int
    suspend fun links(page: Int): List<PdfLink>

    /** C-113: closes the pages kept open for speed (memory is short in the background); the next call reopens them. */
    suspend fun releasePages() {}

    suspend fun close()
}

data class PdfMetadata(val title: String? = null, val author: String? = null)

data class PdfSize(val width: Float, val height: Float)

data class PdfRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** [page] is -1 when the entry has no destination in this document. */
data class PdfOutlineItem(val title: String, val page: Int, val children: List<PdfOutlineItem> = emptyList())

/**
 * A link on a page: to [page] inside the document, or to [uri] outside it (one of them is set). C-132 (5): [dest] is where
 * on [page] it points, when the engine can read it (null: the page's top).
 */
data class PdfLink(val bounds: PdfRect, val page: Int?, val uri: String?, val dest: PdfDest? = null)

/** Where [PdfDocument.render] draws: a platform bitmap behind this (BitmapTarget on Android). */
interface PdfRenderTarget {
    val width: Int
    val height: Int
}

data class PdfViewport(val drawWidth: Int, val drawHeight: Int, val left: Int = 0, val top: Int = 0)
