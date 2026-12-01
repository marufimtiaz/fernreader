package app.fernreader.core.library

import app.fernreader.core.data.AppDatabase
import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.HybridClock
import app.fernreader.core.data.ScanFailureEntity
import app.fernreader.core.data.ScannedBook
import app.fernreader.core.ebook.EbookException
import app.fernreader.core.ebook.EbookFiles
import app.fernreader.core.ebook.EbookRejection
import app.fernreader.core.ebook.ebookTitle
import app.fernreader.core.epub.meta.BookIdentity
import app.fernreader.core.epub.meta.MetadataReader
import app.fernreader.core.epub.openFileSource
import app.fernreader.core.epub.pkg.FailReason
import app.fernreader.core.epub.pkg.LoadResult
import app.fernreader.core.epub.pkg.PackageLoader
import app.fernreader.core.epub.zip.RandomAccessSource
import app.fernreader.core.pdf.PdfIdentity
import app.fernreader.core.pdf.PdfInfo
import app.fernreader.core.pdf.PdfMetadataReader
import app.fernreader.core.pdf.PdfTitles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.TimeSource

/**
 * Library scan (F-010..F-012, F-015, F-016, R-004, R-010). The walker streams candidate files into a channel and
 * [workers] coroutines load them while the walk continues (M0 S3). Unchanged files (same path, size and mtime) cost
 * no zip I/O. Rows of files that were not seen are pruned only after a walk that completed: a cancelled or killed
 * scan never removes anything (Review Focus 3). Reading data is keyed by book id and never touched here. A new file
 * whose content has separate copies (C-096) is recorded after the walk, when it is known what went missing.
 *
 * C-118: a `*.pdf` goes to [pdf] for its metadata (title and author, else the file name) and gets its identity from
 * [PdfIdentity]; a password-protected or damaged PDF is a scan failure with its own reason. Without [pdf] (a build or
 * test with no PDF engine) PDFs are skipped as if they were not there.
 *
 * C-131: a MOBI-family or FB2 name goes to [EbookFiles] (core:ebook): title, author and language from the file's own
 * metadata, else the file name; a DRM-protected, KFX, Topaz or print-replica file, or one that cannot be read, is a scan
 * failure with its own reason and is not added.
 */
@OptIn(ExperimentalAtomicApi::class)
class Scanner(
    private val db: AppDatabase,
    private val clock: HybridClock,
    private val walker: StorageWalker,
    private val open: (String) -> RandomAccessSource = ::openFileSource,
    private val workers: Int = 4,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pdf: PdfMetadataReader? = null,
) {
    private val lock = Mutex()

    /** [onEvent] is called from worker coroutines (several threads): it must be thread-safe. */
    suspend fun scan(scope: ScanScope, onEvent: (ScanEvent) -> Unit = {}): ScanEvent.Complete = lock.withLock {
        withContext(io) {
            val start = TimeSource.Monotonic.markNow()
            val dao = db.libraryDao()
            val scanId = clock.now()
            val known = dao.scanFiles().associateBy { it.path }
            val knownFailures = dao.failureRows().associateBy { it.path }
            onEvent(ScanEvent.Started(full = known.isEmpty()))
            val unchanged = ArrayList<String>()
            val unchangedFailures = ArrayList<String>()
            val seenLock = Mutex()
            val copies = ArrayList<ScannedBook>() // C-096: new files whose content has separate copies, for after the walk
            val files = AtomicInt(0); val added = AtomicInt(0); val failed = AtomicInt(0)

            suspend fun process(f: FoundFile) {
                val isPdf = BookFormat.isPdfName(f.path)
                if (isPdf && pdf == null) return
                files.incrementAndFetch()
                val row = known[f.path]
                if (row != null && row.size == f.size && row.mtimeMs == f.mtimeMs) { seenLock.withLock { unchanged += f.path }; return }
                val fail = knownFailures[f.path]
                if (fail != null && fail.size == f.size && fail.mtimeMs == f.mtimeMs) {
                    failed.incrementAndFetch(); seenLock.withLock { unchangedFailures += f.path }; return
                }
                when (val r = if (isPdf) loadPdf(f, pdf!!) else if (BookFormat.isEbookName(f.path)) loadEbook(f) else load(f)) {
                    is Loaded.Book -> if (dao.needsCopyMatch(r.book)) seenLock.withLock { copies += r.book } else {
                        val id = dao.recordScanned(r.book, scanId, clock.now())
                        added.incrementAndFetch()
                        onEvent(ScanEvent.BookAdded(id, f.path))
                    }
                    is Loaded.Failure -> {
                        dao.upsertFailure(ScanFailureEntity(f.path, f.folder, f.path.substringAfterLast('/'), r.reason.name, f.size, f.mtimeMs, scanId))
                        failed.incrementAndFetch()
                        onEvent(ScanEvent.Failed(f.path, r.reason))
                    }
                    // Not readable right now (still being written, busy): keep what we knew until a scan can read it (M2).
                    Loaded.Unreadable -> if (row != null) seenLock.withLock { unchanged += f.path }
                }
            }

            coroutineScope {
                val ch = Channel<FoundFile>(256)
                launch { try { walker.walk(scope) { ch.send(it) } } finally { ch.close() } }
                repeat(workers) { launch { for (f in ch) process(f) } }
            }
            // The walk completed (a cancellation throws out of coroutineScope above): now prune what was not seen.
            dao.markSeen(unchanged, unchangedFailures, scanId)
            if (pdf != null) fixPlaceholderTitles()
            val prefix = when (scope) { ScanScope.Everywhere -> walker.root; is ScanScope.Folder -> scope.path }.trimEnd('/') + "/"
            // Before pruning: the files that went missing are what tells a moved separate copy from a new identical file.
            for ((key, group) in copies.groupBy { it.identityKey }) {
                for ((book, id) in dao.recordScannedCopies(key, group, scanId, prefix, clock.now())) {
                    added.incrementAndFetch()
                    onEvent(ScanEvent.BookAdded(id, book.path))
                }
            }
            val removed = dao.pruneScan(scanId, prefix)
            dao.pruneFailures(scanId, prefix)
            dao.tombstoneOrphans(clock.now())
            ScanEvent.Complete(added.load(), removed, failed.load(), files.load(), start.elapsedNow().inWholeMilliseconds)
                .also(onEvent)
        }
    }

    private sealed interface Loaded {
        class Book(val book: ScannedBook) : Loaded
        class Failure(val reason: FailReason) : Loaded
        data object Unreadable : Loaded
    }

    /**
     * C-123 (3): PDFs listed before the placeholder rule keep the title their metadata gave until the file changes; their
     * stored title is checked here instead (no file is read) and a placeholder is replaced by the file name.
     */
    private suspend fun fixPlaceholderTitles() {
        val dao = db.libraryDao()
        for ((id, rows) in dao.pdfTitles().groupBy { it.bookId }) {
            val row = rows.firstOrNull { PdfTitles.isPlaceholder(it.title, it.path) } ?: continue
            val title = PdfTitles.fileName(row.path)
            dao.setTitle(id, title, MetadataReader.sortKey(title), if (MetadataReader.isRtl(title)) "rtl" else "auto", clock.now())
        }
    }

    private suspend fun loadPdf(f: FoundFile, reader: PdfMetadataReader): Loaded {
        val identity = try { open(f.path).use { PdfIdentity.of(it) } } catch (e: Exception) { return Loaded.Unreadable }
        val info = try { reader.read(f.path) } catch (e: CancellationException) { throw e } catch (e: Exception) { PdfInfo.Unreadable }
        return when (info) {
            is PdfInfo.Ok -> {
                val title = PdfTitles.title(info.metadata, f.path)
                val authors = PdfTitles.authors(info.metadata)
                Loaded.Book(
                    ScannedBook(
                        identityKey = identity, title = title, sortTitle = MetadataReader.sortKey(title), authors = authors.joinToString("\n"),
                        sortAuthor = authors.firstOrNull()?.lowercase() ?: "", language = null,
                        titleDirection = if (MetadataReader.isRtl(title)) "rtl" else "auto",
                        path = f.path, folder = f.folder, size = f.size, mtimeMs = f.mtimeMs, format = BookFormat.PDF,
                    ),
                )
            }
            PdfInfo.PasswordProtected -> Loaded.Failure(FailReason.PDF_PASSWORD)
            PdfInfo.Damaged -> Loaded.Failure(FailReason.PDF_DAMAGED)
            PdfInfo.Unreadable -> Loaded.Unreadable
        }
    }

    /** C-131: a MOBI or FB2 file, through the converter mirror in core:ebook. */
    private fun loadEbook(f: FoundFile): Loaded {
        val src = try { open(f.path) } catch (e: Exception) { return Loaded.Unreadable }
        return try {
            src.use {
                val o = EbookFiles.open(it)
                val m = o.book.metadata
                val title = ebookTitle(m, f.path)
                Loaded.Book(
                    ScannedBook(
                        identityKey = o.identityKey, title = title, sortTitle = MetadataReader.sortKey(title), authors = m.authors.joinToString("\n"),
                        sortAuthor = m.authors.firstOrNull()?.lowercase() ?: "", language = m.language,
                        titleDirection = if (MetadataReader.isRtl(title)) "rtl" else "auto",
                        path = f.path, folder = f.folder, size = f.size, mtimeMs = f.mtimeMs, format = BookFormat.of(o.kind),
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EbookException) {
            Loaded.Failure(e.rejection.failReason())
        } catch (e: Exception) { // an I/O failure while reading: retry next scan
            Loaded.Unreadable
        } catch (e: OutOfMemoryError) {
            Loaded.Failure(FailReason.EBOOK_DAMAGED)
        } catch (e: StackOverflowError) {
            Loaded.Failure(FailReason.EBOOK_DAMAGED)
        }
    }

    private fun load(f: FoundFile): Loaded {
        val src = try { open(f.path) } catch (e: Exception) { return Loaded.Unreadable }
        return try {
            src.use {
                val (zip, r) = PackageLoader.open(it)
                when (r) {
                    is LoadResult.Failed -> Loaded.Failure(r.reason)
                    is LoadResult.Ok -> {
                        val m = r.pkg.metadata
                        val title = m.title ?: f.path.substringAfterLast('/').substringBeforeLast('.') // Review Focus 5
                        val authors = m.authors.joinToString("\n")
                        Loaded.Book(
                            ScannedBook(
                                identityKey = BookIdentity.of(r.pkg.uniqueId, zip!!.centralDirectoryDigest),
                                title = title, sortTitle = MetadataReader.sortKey(title), authors = authors,
                                sortAuthor = m.authors.firstOrNull()?.lowercase() ?: "", language = m.language,
                                titleDirection = if (MetadataReader.isRtl(title)) "rtl" else "auto",
                                path = f.path, folder = f.folder, size = f.size, mtimeMs = f.mtimeMs,
                            ),
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { // an I/O failure while reading (file shrank, removed mid-read): retry next scan
            Loaded.Unreadable
        } catch (e: OutOfMemoryError) { // hostile content beyond the parser's bounds: report it, never retry or crash
            Loaded.Failure(FailReason.BROKEN_PACKAGE)
        } catch (e: StackOverflowError) {
            Loaded.Failure(FailReason.BROKEN_PACKAGE)
        }
    }
}

/** C-131: the scan failure a refused MOBI or FB2 file is listed with. */
fun EbookRejection.failReason(): FailReason = when (this) {
    EbookRejection.DRM -> FailReason.DRM_PROTECTED
    EbookRejection.KFX -> FailReason.KFX
    EbookRejection.TOPAZ -> FailReason.TOPAZ
    EbookRejection.PRINT_REPLICA -> FailReason.PRINT_REPLICA
    EbookRejection.DAMAGED -> FailReason.EBOOK_DAMAGED
}
