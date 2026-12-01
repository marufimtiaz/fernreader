package app.fernreader.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.CoverJob
import app.fernreader.core.data.LibraryRepository
import app.fernreader.core.ebook.EbookFiles
import app.fernreader.core.pdf.PdfEngine
import app.fernreader.core.pdf.PdfOpenResult
import app.fernreader.core.pdf.PdfPriority
import app.fernreader.core.pdf.PdfViewport
import app.fernreader.pdf.BitmapTarget
import app.fernreader.core.epub.openFileSource
import app.fernreader.core.epub.pkg.LoadResult
import app.fernreader.core.epub.pkg.PackageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * F-021: cover thumbnails for the library, written once to `filesDir/thumbs/<bookId>.webp` and loaded from there
 * (P-063 prerequisite). Decoding is downsampled (R-006). Returns null when the book has no usable cover image.
 * C-118: a PDF's cover is its first page, rendered by [pdf] at the thumbnail width.
 */
class CoverExtractor(private val dir: File, private val pdf: PdfEngine? = null) {
    /** Thrown for a failure worth retrying on a later pass (the file could not be read right now). */
    class Retry(cause: Throwable) : Exception(cause)

    /** The thumbnail path, or null when the book has no usable cover. Throws [Retry] on an I/O failure. */
    fun extract(bookId: String, path: String): String? = try {
        val source = try { openFileSource(path) } catch (e: java.io.IOException) { throw Retry(e) } // not readable right now
        val bytes = source.use { src ->
            val (zip, r) = PackageLoader.open(src)
            val cover = (r as? LoadResult.Ok)?.pkg?.coverPath ?: return null
            zip!!.readBytes(zip.entry(cover) ?: return null, 20L shl 20)
        }
        thumbnail(bookId, bytes)
    } catch (e: Retry) {
        throw e
    } catch (e: Exception) { // a damaged book or image never stops the queue
        Log.w("EPR", "cover failed: $path: $e")
        null
    } catch (e: OutOfMemoryError) {
        Log.w("EPR", "cover too large: $path")
        null
    }

    /**
     * C-131: the cover a MOBI or FB2 book names (EXTH cover or thumbnail record; FB2 `coverpage`), as the converter's
     * `getCover()` gives it. Null without one; a refused or damaged file has none.
     */
    fun extractEbook(bookId: String, path: String): String? = try {
        val source = try { openFileSource(path) } catch (e: java.io.IOException) { throw Retry(e) }
        val bytes = source.use { src -> EbookFiles.open(src).book.coverBytes() }
        bytes?.let { thumbnail(bookId, it) }
    } catch (e: Retry) {
        throw e
    } catch (e: Exception) {
        Log.w("EPR", "ebook cover failed: $path: $e")
        null
    } catch (e: OutOfMemoryError) {
        Log.w("EPR", "ebook cover too large: $path")
        null
    } catch (e: StackOverflowError) {
        null
    }

    /** A downsampled thumbnail of image [bytes] saved for [bookId]; null when they are not a usable bitmap. */
    private fun thumbnail(bookId: String, bytes: ByteArray): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null // not a bitmap (e.g. an SVG cover)
        // R-006: bounded by both sides, so a very tall image never decodes at full size.
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_WIDTH || bounds.outHeight / (sample * 2) >= MAX_HEIGHT) sample *= 2
        if (bounds.outWidth.toLong() / sample * (bounds.outHeight.toLong() / sample) > MAX_PIXELS) return null
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val thumb = if (decoded.width > MAX_WIDTH) {
            Bitmap.createScaledBitmap(decoded, MAX_WIDTH, (decoded.height.toLong() * MAX_WIDTH / decoded.width).toInt().coerceAtLeast(1), true)
        } else decoded
        return save(bookId, thumb)
    }

    /** The thumbnail for a [CoverQueue] job: EPUB or PDF by the book's format. Throws [Retry] like [extract]. */
    suspend fun extract(job: CoverJob): String? =
        when (job.format) {
            BookFormat.PDF -> extractPdf(job.bookId, job.path)
            BookFormat.MOBI, BookFormat.FB2 -> extractEbook(job.bookId, job.path) // C-131
            else -> extract(job.bookId, job.path)
        }

    /**
     * C-118 (1): the first page of the PDF at [path], [MAX_WIDTH] px wide (narrower for a page taller than
     * [MAX_HEIGHT] at that width). Null for a PDF that has no usable first page (damaged, password, empty page size).
     */
    suspend fun extractPdf(bookId: String, path: String): String? {
        val engine = pdf ?: return null
        return try {
            when (val r = engine.open(path, priority = PdfPriority.BACKGROUND)) {
                is PdfOpenResult.Unreadable -> throw Retry(java.io.IOException(r.message))
                PdfOpenResult.PasswordRequired, is PdfOpenResult.Damaged -> null
                is PdfOpenResult.Ok -> {
                    val doc = r.document
                    try {
                        if (doc.pageCount < 1) return null
                        val size = doc.pageSize(0)
                        if (size.width <= 0f || size.height <= 0f) return null
                        var w = MAX_WIDTH; var h = Math.round(w * size.height / size.width).coerceAtLeast(1)
                        if (h > MAX_HEIGHT) { w = Math.round(w * MAX_HEIGHT.toFloat() / h).coerceAtLeast(1); h = MAX_HEIGHT }
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        doc.render(0, BitmapTarget(bmp), PdfViewport(w, h))
                        save(bookId, bmp).also { bmp.recycle() }
                    } finally { doc.close() }
                }
            }
        } catch (e: Retry) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) { // a damaged PDF never stops the queue
            Log.w("EPR", "pdf cover failed: $path: $e")
            null
        } catch (e: OutOfMemoryError) {
            Log.w("EPR", "pdf cover too large: $path")
            null
        }
    }

    private fun save(bookId: String, thumb: Bitmap): String? {
        dir.mkdirs()
        val out = File(dir, ThumbFiles.name(bookId, System.currentTimeMillis())); val tmp = File(dir, "$bookId.tmp")
        @Suppress("DEPRECATION")
        val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        tmp.outputStream().use { thumb.compress(format, 80, it) }
        if (!tmp.renameTo(out)) { tmp.delete(); return null }
        return out.path
    }

    /** Deletes thumbnails no book points to (replaced versions, books gone). */
    fun sweep(referenced: Set<String>) {
        val files = dir.listFiles()?.map { it.path } ?: return
        ThumbFiles.orphans(files, referenced).forEach { File(it).delete() }
    }

    companion object {
        const val MAX_WIDTH = 360
        const val MAX_HEIGHT = 1080
        const val MAX_PIXELS = 4_000_000L
    }
}

/** Thumbnail file names: one per extraction, so an image cache never shows a replaced cover (M3 deferred). */
object ThumbFiles {
    fun name(bookId: String, stamp: Long) = "$bookId-$stamp.webp"
    /** Files in the thumbnail folder that no book references (older versions, deleted books, leftovers). */
    fun orphans(files: List<String>, referenced: Set<String>): List<String> = files.filter { it !in referenced }
}

/**
 * Fills in missing covers after each scan, off the scan path (M0 S3), two at a time on [work] (C-113 b: the app's
 * background-priority threads; the user is not waiting on a cover). Requests while it runs
 * collapse into one more pass. A book with no usable cover is marked "" so it is not tried again.
 */
class CoverQueue(private val repo: LibraryRepository, private val extractor: CoverExtractor, scope: CoroutineScope, private val work: CoroutineDispatcher) {
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val paused = MutableStateFlow(false)

    /** While a book is open the queue waits: decoding covers must not compete with the reader (P-060, R-005). */
    fun setPaused(p: Boolean) { paused.value = p }

    init {
        scope.launch {
            for (r in requests) runCatching {
                kotlinx.coroutines.coroutineScope {
                    for (job in repo.coverJobs()) launch(work) {
                        paused.first { !it }
                        // One book at a time: a failure skips that book only. I/O failures are retried after the next scan.
                        try { repo.setCover(job.bookId, extractor.extract(job) ?: "") } catch (e: CoverExtractor.Retry) { Log.w("EPR", "cover later: ${job.path}") }
                    }
                }
                withContext(work) { extractor.sweep(repo.coverPaths()) }
            }.onFailure { Log.w("EPR", "cover queue: $it") }
        }
    }

    fun fillMissing() { requests.trySend(Unit) }

}
