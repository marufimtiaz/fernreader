package app.fernreader.reader

import android.util.Log
import androidx.annotation.VisibleForTesting
import app.fernreader.core.data.SourceRef
import app.fernreader.core.data.newId
import app.fernreader.core.epub.chunk.ChunkPolicy
import app.fernreader.core.epub.chunk.ChunkStore
import app.fernreader.core.epub.chunk.Chunker
import app.fernreader.core.epub.pkg.LoadResult
import app.fernreader.core.epub.pkg.PackageLoader
import app.fernreader.core.epub.zip.ZipError
import app.fernreader.core.epub.zip.ZipFormatException
import app.fernreader.core.epub.zip.ZipReader
import app.fernreader.core.search.BookText
import app.fernreader.core.search.PdfBookText
import app.fernreader.core.search.ZipBookText
import app.fernreader.core.data.BookFormat
import app.fernreader.core.ebook.EbookException
import app.fernreader.core.ebook.EbookFiles
import app.fernreader.core.ebook.EbookKind
import app.fernreader.core.ebook.EbookRejection
import app.fernreader.core.ebook.EbookSniff
import app.fernreader.core.ebook.OpenedEbook
import app.fernreader.core.epub.pages.BookPagesBuilder
import app.fernreader.core.search.EbookBookText
import app.fernreader.core.pdf.PdfDocument
import app.fernreader.core.pdf.PdfIdentity
import app.fernreader.core.pdf.PdfOpenResult
import app.fernreader.core.pdf.PdfTitles
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Opens books for the reader on the I/O dispatcher (R-005). Keeps the most recently closed session open and
 * registered ("warm"): reopening the same, unchanged file reuses it, and the JS host reuses its parsed book for
 * the same session id (P-016, C-014). Opening any other EPUB closes the warm session; a PDF (its own view) leaves it
 * warm (C-122: switching tabs between an EPUB and a PDF).
 *
 * M8 (P-014, P-023, P-061, R-006): a book with a spine document over [policy]'s threshold is split by the [Chunker]
 * into the cache [chunkStore] gives for its file (built once, loaded on later opens), and the session serves the
 * virtual book; [OpenResult.Ok.map] carries its ChunkMap to the reader. A book with no entry over the threshold pays
 * nothing (no package parse, P-010/P-011). Any failure while chunking serves the book unsplit (identity map): stored
 * positions are original ones either way.
 *
 * C-118 (2): a file that starts like a PDF (`%PDF-` in its first KiB, whatever its name or type) is opened by [pdf] for
 * the PDF page view instead ([PdfBook], [pdfBook]): its identity halves are read from the bytes as the scanner reads
 * them, so the book is the library's. A PDF session is not kept warm: reopening one costs a PDFium open (~16 ms).
 *
 * C-131: a MOBI-family or FB2 file (by its first bytes; an archive by its `.fb2` entry and no EPUB package) opens as an
 * [EbookSession]: core:ebook checks it (DRM, KFX, Topaz, print replica and broken files fail with their reason before
 * the reader sees them) and gives the library identity and the session digest; the WebView converts it itself. Not kept
 * warm either: a reopen converts again (the converters are fast and the result is the same).
 */
class BookOpener(
    private val sources: Sources,
    private val server: BookContentServer,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val warn: (String) -> Unit = { Log.w("EPR", it) },
    /** The chunk cache of a book file under a policy (app: [ChunkDirs.store]); null = books are never split. */
    private val chunkStore: ((SourceRef, ChunkPolicy) -> ChunkStore)? = null,
    /** C-118: opens a PDF for reading (app: PDFium over the file's descriptor); null = PDFs are not books here. */
    private val pdf: PdfOpener? = null,
) : BookOpenerPort, PdfBooks {
    /**
     * Chunk policy of the opens from now on. A test hook too: an instrumented test opens the same book unsplit (a
     * threshold over the file's size) as a control. A warm session is reused only under the policy it was opened with.
     */
    @VisibleForTesting
    @Volatile internal var policy: ChunkPolicy = ChunkPolicy()
    private val lock = Mutex()
    @Volatile private var current: BookSession? = null
    private var warm: BookSession? = null
    @Volatile private var currentPdf: PdfBook? = null
    @Volatile private var currentEbook: EbookSession? = null

    override fun pdfBook(sessionId: String): PdfBook? = currentPdf?.takeIf { it.id == sessionId }

    override suspend fun open(ref: SourceRef): OpenResult = withContext(io) {
        lock.withLock {
            val policy = policy
            current?.let { retire(it) }
            current = null
            currentPdf?.let { closePdf(it) }
            currentEbook?.let { closeEbook(it) }
            warm?.let { w ->
                if (!w.forgotten && w.ref == ref && w.policy == policy && w.stamp == runCatching { sources.stamp(ref) }.getOrNull()) {
                    warm = null
                    current = w
                    return@withContext OpenResult.Ok(w.id, w.cdDigest, w.size, w.map)
                }
            }
            // Any failure becomes a reason (R-002): providers may throw IllegalArgumentException,
            // IllegalStateException, UnsupportedOperationException or their own RuntimeExceptions.
            val opened = try {
                sources.open(ref)
            } catch (e: Exception) {
                logFailure(ref, e, warn)
                dropWarm()
                return@withContext OpenResult.Failed(OpenFailure.NO_ACCESS)
            }
            // C-122: a PDF shows in its own view, so the warm EPUB (the last book the WebView showed) stays warm: switching
            // back to it from the PDF's tab reuses it. It holds its file and parsed index only, and does no work.
            // C-131: MOBI-family and FB2 files first: a print replica (AZW4) holds a PDF, often within its first KiB
            val sniff = try { EbookFiles.sniff(opened.source) } catch (e: Exception) { EbookSniff.OTHER }
            val ebookName = sniff == EbookSniff.OTHER && EbookFiles.isEbookName(runCatching { sources.displayName(ref) }.getOrNull() ?: ref.key)
            if (sniff in EBOOK_SNIFFS || ebookName) {
                dropWarm() // the WebView shows it
                return@withContext openEbook(ref, opened, keepSource = true) { EbookFiles.open(opened.source) }
            }
            if (pdf != null && looksLikePdf(opened.source)) return@withContext openPdf(ref, opened, pdf)
            dropWarm()
            val (zip, stamp) = try {
                ZipReader.open(opened.source) to sources.stamp(ref)
            } catch (e: Exception) {
                runCatching { opened.source.close() }
                if (e !is ZipFormatException) logFailure(ref, e, warn)
                return@withContext OpenResult.Failed(
                    when {
                        e is ZipFormatException && e.error == ZipError.NOT_A_ZIP -> OpenFailure.NOT_A_ZIP
                        e is ZipFormatException -> OpenFailure.DAMAGED
                        e is IOException -> OpenFailure.NO_ACCESS // the file went away or a read failed
                        else -> OpenFailure.DAMAGED // anything unexpected from the zip reader
                    },
                )
            }
            // C-131: a zipped FB2 (.fbz, .fb2.zip); its document is read whole, so the archive is closed after
            if (EbookFiles.isFb2Archive(zip)) return@withContext openEbook(ref, opened, keepSource = false) { EbookFiles.openFb2Archive(zip) }
            val s = session(ref, zip, opened.size, stamp, policy)
            server.register(s)
            current = s
            OpenResult.Ok(s.id, s.cdDigest, s.size, s.map)
        }
    }

    /** The session, split if it has to be; never throws (a chunking failure is logged and the book served unsplit). */
    private fun session(ref: SourceRef, zip: ZipReader, size: Long, stamp: String, policy: ChunkPolicy): BookSession {
        val id = newId()
        val stores = chunkStore
        if (stores == null || !mayNeedSplit(zip, policy)) return BookSession(id, ref, zip, size, stamp, policy = policy)
        val pkg = try { (PackageLoader.load(zip) as? LoadResult.Ok)?.pkg } catch (e: Exception) { null }
            ?: return BookSession(id, ref, zip, size, stamp, policy = policy)
        val chunker = Chunker(policy)
        // Nothing the chunker would split (a large image, CSS or non-spine document): no store, no directory.
        if (!chunker.hasCandidates(zip, pkg)) return BookSession(id, ref, zip, size, stamp, pkg, policy = policy)
        return try {
            val book = chunker.chunk(zip, pkg, stores(ref, policy))
            // A rebuild asks for the store again: the directory may have been trimmed away, protection with it.
            BookSession(id, ref, zip, size, stamp, pkg, book.takeUnless { it.map.isIdentity }, policy) { chunker.chunk(zip, pkg, stores(ref, policy)) }
        } catch (e: Exception) {
            warn("chunking failed, serving unsplit: ${ref.key}: $e")
            BookSession(id, ref, zip, size, stamp, pkg, policy = policy)
        } catch (e: OutOfMemoryError) {
            warn("chunking ran out of memory, serving unsplit: ${ref.key}")
            BookSession(id, ref, zip, size, stamp, pkg, policy = policy)
        }
    }

    /**
     * The chunk caches of these sources are being deleted (M7 delete path, F-025): a warm session of one of them is
     * closed for good, and an open one is marked so it never rebuilds (recreates) the deleted cache.
     */
    suspend fun forget(sourceKeys: Collection<String>) = withContext(io) {
        lock.withLock {
            current?.takeIf { it.ref.key in sourceKeys }?.forget()
            warm?.takeIf { it.ref.key in sourceKeys }?.let { w ->
                warm = null
                w.forget()
                server.unregister(w.id); w.close()
            }
        }
    }

    /** Under [lock]: identity from the bytes, then the document; every failure is a reason, the source always closed. */
    private suspend fun openPdf(ref: SourceRef, opened: OpenedSource, pdf: PdfOpener): OpenResult {
        val (identifier, digest) = try {
            PdfIdentity.parts(opened.source)
        } catch (e: Exception) {
            logFailure(ref, e, warn)
            return OpenResult.Failed(OpenFailure.NO_ACCESS)
        } finally {
            runCatching { opened.source.close() }
        }
        val r = try { pdf.open(ref) } catch (e: Exception) { logFailure(ref, e, warn); return OpenResult.Failed(OpenFailure.NO_ACCESS) }
        return when (r) {
            is PdfOpenResult.Ok -> {
                val name = runCatching { sources.displayName(ref) }.getOrNull() ?: ref.key.substringAfterLast('/')
                val meta = r.document.metadata
                val b = PdfBook(newId(), ref, r.document, identifier, PdfTitles.title(meta, name), PdfTitles.authors(meta))
                currentPdf = b
                OpenResult.Ok(b.id, digest, opened.size, format = BookFormat.PDF)
            }
            PdfOpenResult.PasswordRequired -> OpenResult.Failed(OpenFailure.PDF_PASSWORD)
            is PdfOpenResult.Damaged -> OpenResult.Failed(OpenFailure.DAMAGED)
            is PdfOpenResult.Unreadable -> OpenResult.Failed(OpenFailure.NO_ACCESS)
        }
    }

    /**
     * Under [lock] (C-131): [read] opens the MOBI or FB2 book; a refused or broken file fails with its reason. A MOBI's
     * [OpenedSource] stays open with the session (the WebView and the index read it); otherwise it is closed here.
     */
    private fun openEbook(ref: SourceRef, opened: OpenedSource, keepSource: Boolean, read: () -> OpenedEbook): OpenResult {
        fun fail(f: OpenFailure): OpenResult { runCatching { opened.source.close() }; return OpenResult.Failed(f) }
        val e = try {
            read()
        } catch (x: EbookException) {
            return fail(x.rejection.openFailure())
        } catch (x: IOException) {
            logFailure(ref, x, warn); return fail(OpenFailure.NO_ACCESS)
        } catch (x: Exception) { // anything unexpected from a malformed file is a damaged book, never a crash
            warn("ebook open failed: ${ref.key}: $x"); return fail(OpenFailure.DAMAGED)
        } catch (x: OutOfMemoryError) {
            return fail(OpenFailure.DAMAGED)
        } catch (x: StackOverflowError) {
            return fail(OpenFailure.DAMAGED)
        }
        val keep = keepSource && e.kind == EbookKind.MOBI
        if (!keep) runCatching { opened.source.close() }
        val s = EbookSession(newId(), ref, e, opened.size, if (keep) opened.source else null)
        server.register(s)
        currentEbook = s
        return OpenResult.Ok(s.id, e.sessionDigest, opened.size, format = BookFormat.of(e.kind), identityKey = e.identityKey)
    }

    /** Under [lock]: an index build still reading it stops and resumes later. */
    private fun closeEbook(s: EbookSession) {
        currentEbook = null
        server.unregisterEbook(s.id)
        try { s.close() } catch (e: Exception) { warn("closing ${s.ref.key} failed: $e") }
    }

    /** Under [lock]. Renders still queued behind it on the engine thread fail quietly (the view ignores them). */
    private suspend fun closePdf(b: PdfBook) {
        currentPdf = null
        b.closed = true // an index build still reading it stops (BookUnavailableException) and resumes later
        try { b.document.close() } catch (e: Exception) { warn("closing ${b.ref.key} failed: $e") }
    }

    override suspend fun close(sessionId: String) {
        withContext(io) {
            lock.withLock {
                current?.takeIf { it.id == sessionId }?.let { retire(it); current = null }
                currentPdf?.takeIf { it.id == sessionId }?.let { closePdf(it) }
                currentEbook?.takeIf { it.id == sessionId }?.let { closeEbook(it) }
            }
        }
    }

    override suspend fun sectionStats(sessionId: String): List<SectionStat>? = withContext(io) {
        currentEbook?.takeIf { it.id == sessionId }?.let { e -> return@withContext try { ebookStats(e) } catch (x: Exception) { null } catch (x: OutOfMemoryError) { null } }
        val s = lock.withLock { current?.takeIf { it.id == sessionId } } ?: return@withContext null
        try { sectionStats(s) } catch (e: Exception) { null } // closed under us (Back), unreadable, or a lost chunk cache
    }

    override suspend fun bookPages(sessionId: String, withStats: Boolean, fixedLayout: Boolean): BookPagesResult? = withContext(io) {
        // C-118: a PDF's book pages are its pages (C-087's fixed layout); no text pass.
        pdfBook(sessionId)?.let { return@withContext BookPagesResult(app.fernreader.core.epub.pages.BookPages.fixedLayout(it.document.pageCount)) }
        currentEbook?.takeIf { it.id == sessionId }?.let { e ->
            return@withContext try { ebookPages(e, withStats) } catch (x: Exception) { null } catch (x: OutOfMemoryError) { warn("book pages ran out of memory: ${e.ref.key}"); null }
        }
        val s = lock.withLock { current?.takeIf { it.id == sessionId } } ?: return@withContext null
        try {
            bookPages(s, withStats, fixedLayout)
        } catch (e: Exception) {
            null // closed under us (Back), or unreadable
        } catch (e: OutOfMemoryError) {
            warn("book pages ran out of memory: ${s.ref.key}"); null
        }
    }

    /**
     * Text of the current session's book for the search index builder (F-050); null if [sessionId] is not the current
     * session. Reads the package, so call it on an I/O thread. Later reads fail with BookUnavailableException when the
     * session is closed under the build (the index keeps what it has and resumes).
     */
    fun bookText(sessionId: String): BookText? =
        pdfBook(sessionId)?.let { b -> PdfBookText(b.document) { !b.closed } } // C-118 (5): page = section, at background priority
            ?: currentEbook?.takeIf { it.id == sessionId }?.let { e -> EbookBookText(e.opened.book) { !e.closed } } // C-131
            ?: current?.takeIf { it.id == sessionId }?.let { ZipBookText(it.zip) }

    /** Under [lock]: the warm session is closed for good (another EPUB opens: one warm book, P-060). */
    private fun dropWarm() {
        warm?.let { w -> warm = null; server.unregister(w.id); w.closeQuietly() }
    }

    /** Current session becomes the warm one; the previous warm session is closed for good. */
    private fun retire(s: BookSession) {
        warm?.let { server.unregister(it.id); it.closeQuietly() }
        warm = s
    }

    /**
     * Closing a finished session never fails what comes next (C-049): a file on shared storage that was deleted
     * meanwhile can throw `IOException: close failed: EIO` from the FUSE layer, and that used to fail the next open.
     */
    private fun BookSession.closeQuietly() {
        try { close() } catch (e: Exception) { warn("closing ${ref.key} failed: $e") }
    }
}

/**
 * Whether [zip] has an entry the chunker could split under [policy]: an XHTML/HTML document by its extension, over
 * the threshold. False for almost every book, which then opens without a package parse (P-010/P-011). A large SVG,
 * CSS, NCX, font or image never costs a parse. (An XHTML spine item with another extension is served unsplit.)
 */
internal fun mayNeedSplit(zip: ZipReader, policy: ChunkPolicy): Boolean = zip.entries.any { e ->
    !e.isDirectory && e.size > policy.thresholdBytes && e.name.substringAfterLast('/').substringAfterLast('.', "").lowercase() in DOCUMENTS
}

private val DOCUMENTS = setOf("xhtml", "xht", "html", "htm")

/** C-131: first bytes the ebook path takes (readable or refused with its reason); a zip is decided by its entries. */
private val EBOOK_SNIFFS = setOf(EbookSniff.MOBI, EbookSniff.FB2, EbookSniff.KFX, EbookSniff.TOPAZ, EbookSniff.PALMDOC)

/** C-131 (3): the reader's message for a refused MOBI-family or FB2 file. */
internal fun EbookRejection.openFailure(): OpenFailure = when (this) {
    EbookRejection.DRM -> OpenFailure.DRM
    EbookRejection.KFX -> OpenFailure.KFX
    EbookRejection.TOPAZ -> OpenFailure.TOPAZ
    EbookRejection.PRINT_REPLICA -> OpenFailure.PRINT_REPLICA
    EbookRejection.DAMAGED -> OpenFailure.DAMAGED
}

/** C-131: section stats of a MOBI or FB2 book, one per converter section (a section without a document counts as empty). */
internal fun ebookStats(e: EbookSession): List<SectionStat> {
    val b = e.opened.book
    return (0 until b.sectionCount).map { i ->
        val m = try { b.sectionMarkup(i) } catch (x: IOException) { throw x } catch (x: Exception) { null }
        m?.let { runCatching { app.fernreader.core.epub.text.TextExtractor.extract(it) }.getOrNull() }?.let { SectionStat(it.compactLength, it.imageCount) } ?: SectionStat(0, 0)
    }
}

/** C-131 / C-083: book pages of a MOBI or FB2 book (pagebreak markers, else virtual pages), with stats from the same pass. */
internal fun ebookPages(e: EbookSession, withStats: Boolean): BookPagesResult {
    val b = e.opened.book
    val stats = if (withStats) arrayOfNulls<SectionStat>(b.sectionCount) else null
    val pages = BookPagesBuilder.buildSections(b.sectionCount, { if (e.closed) throw IOException("closed") else b.sectionMarkup(it) }) { i, ex ->
        stats?.set(i, ex?.let { SectionStat(it.compactLength, it.imageCount) } ?: SectionStat(0, 0))
    }
    return BookPagesResult(pages, stats?.map { it ?: SectionStat(0, 0) })
}

/** A PDF's header (`%PDF-`) lies in its first 1024 bytes (readers accept junk before it). False when unreadable. */
internal fun looksLikePdf(src: app.fernreader.core.epub.zip.RandomAccessSource): Boolean = try {
    val n = minOf(src.size, 1024L).toInt()
    val head = ByteArray(n)
    var got = 0
    while (got < n) { val r = src.read(got.toLong(), head, got, n - got); if (r <= 0) break; got += r }
    val marker = "%PDF-".encodeToByteArray()
    (0..got - marker.size).any { i -> marker.indices.all { head[i + it] == marker[it] } }
} catch (e: Exception) { false }

/** C-118: opens a PDF from its source for reading (app: [app.fernreader.pdf.PdfiumEngine] over the file's descriptor). */
fun interface PdfOpener {
    suspend fun open(ref: SourceRef): PdfOpenResult
}

/**
 * C-118 (2): an open PDF as the page view gets it from the opener: the document, and what `opened` reports
 * ([identifier]: `pdf:` + the first `/ID` element, null without one; [title] and [authors] from the metadata, else the
 * file name).
 */
class PdfBook(val id: String, val ref: SourceRef, val document: PdfDocument, val identifier: String?, val title: String, val authors: List<String>) {
    /** Set when the opener closes [document]. */
    @Volatile var closed = false
}

/** Where the PDF page view finds the open PDF of a session (the opener). */
fun interface PdfBooks {
    fun pdfBook(sessionId: String): PdfBook?
}

private fun logFailure(ref: SourceRef, e: Exception, warn: (String) -> Unit) {
    if (e !is FileNotFoundException && e !is SecurityException) warn("open failed: ${ref.key}: $e")
}
