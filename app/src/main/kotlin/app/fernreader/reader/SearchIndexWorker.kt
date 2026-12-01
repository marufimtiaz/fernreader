package app.fernreader.reader

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.fernreader.EpubReaderApp
import app.fernreader.core.epub.openFileSource
import app.fernreader.core.epub.zip.ZipReader
import app.fernreader.core.search.PdfIndexKey
import app.fernreader.core.search.SearchIndexes
import app.fernreader.core.search.ZipBookText
import app.fernreader.core.search.PdfBookText
import app.fernreader.core.pdf.PdfEngine
import app.fernreader.core.pdf.PdfIdentity
import app.fernreader.core.pdf.PdfOpenResult
import app.fernreader.core.pdf.PdfPriority
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Finishes the search indexes that were left unfinished (a book closed mid-build, the process was killed) while the
 * device is idle and charging (5.1). Enqueued unique/KEEP when a book closes with an incomplete index.
 */
class SearchIndexWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = (applicationContext as EpubReaderApp).graph
        IndexFinisher(
            incomplete = graph.search::incomplete,
            filePath = graph.library::filePath,
            exists = { File(it).isFile },
            finish = { id, path -> finishIndex(graph.search, graph.pdf, id, path) },
        ).run()
        return Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "search-index"

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<SearchIndexWorker>()
                .setConstraints(Constraints.Builder().setRequiresDeviceIdle(true).setRequiresCharging(true).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}

/**
 * Opens the book file, builds (or resumes, or after a changed file rebuilds: [SearchIndexes.ensureBuilt] compares the
 * central-directory digest, or for a PDF its content digest) its index and waits until the build ends. C-118 (5): a PDF
 * is opened with the engine at background priority and indexed page by page ([PdfBookText]).
 */
private suspend fun finishIndex(indexes: SearchIndexes, pdf: PdfEngine, bookId: String, path: String) = withContext(kotlinx.coroutines.Dispatchers.IO) {
    val src = openFileSource(path)
    if (looksLikePdf(src)) {
        val digest = try { PdfIndexKey.of(PdfIdentity.parts(src).second) } finally { src.close() } // C-132 (3)
        val doc = when (val r = pdf.open(path, priority = PdfPriority.BACKGROUND)) {
            is PdfOpenResult.Ok -> r.document
            else -> throw IOException("pdf did not open: $r")
        }
        try {
            indexes.ensureBuilt(bookId, digest) { PdfBookText(doc) }
            awaitBuild(indexes, bookId)
        } finally {
            doc.close()
        }
        return@withContext
    }
    val zip = try { ZipReader.open(src) } catch (e: Exception) { src.close(); throw e }
    try {
        indexes.ensureBuilt(bookId, zip.centralDirectoryDigest) { ZipBookText(zip) }
        awaitBuild(indexes, bookId)
    } finally {
        zip.close()
    }
}

private suspend fun awaitBuild(indexes: SearchIndexes, bookId: String) {
    indexes.progress(bookId).first { it.complete || !it.running }
}

/**
 * The selection logic of [SearchIndexWorker]: every incomplete index whose book still has a readable file is finished;
 * a book without a file, or one that fails, is skipped and the others still run.
 */
class IndexFinisher(
    private val incomplete: () -> List<String>,
    private val filePath: suspend (bookId: String) -> String?,
    private val exists: (path: String) -> Boolean,
    private val finish: suspend (bookId: String, path: String) -> Unit,
    private val warn: (String) -> Unit = { android.util.Log.w("EPR", it) },
) {
    /** Returns the ids of the books that were finished without an error. */
    suspend fun run(): List<String> {
        val done = ArrayList<String>()
        for (id in incomplete()) {
            val path = try { filePath(id) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            if (path == null || !exists(path)) continue
            try {
                finish(id, path)
                done += id
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warn("search index job: $id failed: $e")
            }
        }
        return done
    }
}
