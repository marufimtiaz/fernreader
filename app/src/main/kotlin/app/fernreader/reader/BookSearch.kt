package app.fernreader.reader

import app.fernreader.core.search.PdfBookText
import app.fernreader.core.search.SearchIndexes
import app.fernreader.core.search.SearchQuery
import app.fernreader.core.search.SearchUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * The app's [SearchPort]: the open session's text feeds [SearchIndexes] (F-050). [onUnfinished] is called when a book
 * closes while its index is incomplete, to schedule the idle job that finishes it. C-118 (5): a PDF session's text is
 * a [PdfBookText] ([BookOpener.bookText]), indexed and searched exactly like an EPUB's.
 */
class BookSearch(
    private val indexes: SearchIndexes,
    private val opener: BookOpener,
    private val onUnfinished: () -> Unit,
) : SearchPort {
    override fun ensureIndex(bookId: String, digest: String, sessionId: String) =
        indexes.ensureBuilt(bookId, digest) { opener.bookText(sessionId) }

    override fun search(bookId: String, digest: String, sessionId: String, query: SearchQuery): Flow<SearchUpdate> =
        indexes.search(bookId, digest, query)

    override fun bookClosed(bookId: String) {
        if (!indexes.progress(bookId).value.complete) onUnfinished()
    }

    /**
     * C-118 (5), ADR 0002 part 4: a PDF has no searchable text when its finished index holds none. Before that is known,
     * a quick probe of its first five pages (background priority) decides: text there is enough; none there says "no
     * text" for now, and the index's end decides for good. Nothing for an EPUB.
     */
    override fun textLayer(bookId: String, digest: String, sessionId: String): Flow<Boolean> {
        val book = opener.pdfBook(sessionId) ?: return emptyFlow()
        return flow {
            if (indexes.hasText(bookId, digest) == true) { emit(true); return@flow }
            val progress = indexes.progress(bookId)
            if (!progress.value.complete) {
                val probed = try { PdfBookText(book.document) { !book.closed }.probe() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { return@flow }
                if (probed) { emit(true); return@flow }
                emit(false)
                // The build was started at open (or by the search): wait for it to end; a stopped one leaves "no text so far".
                progress.first { it.complete || (!it.running && (it.sections > 0 || it.failed)) }
            }
            emit(indexes.hasText(bookId, digest) ?: false)
        }.flowOn(Dispatchers.IO)
    }
}
