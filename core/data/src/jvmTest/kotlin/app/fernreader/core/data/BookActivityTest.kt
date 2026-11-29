package app.fernreader.core.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/** C-121: the library filters' per-book facts come from one live query (progress, highlights or notes, bookmarks). */
class BookActivityTest {
    private var now = 1000L
    private val db = testDb()
    private val clock = HybridClock { ++now }
    private val repo = LibraryRepository(db, clock)
    private val bookmarks = BookmarkStore(db, clock)
    private val annotations = AnnotationStore(db, clock)

    @Test fun progress_annotations_and_bookmarks_per_book() = runBlocking {
        assertEquals(emptyMap(), repo.bookActivity().first())
        db.positionDao().put("reading", "epubcfi(/6/4!/4)", 0.4, 1, clock.now())
        db.positionDao().put("done", "epubcfi(/6/8!/4)", 1.0, 3, clock.now())
        annotations.add("marked", "epubcfi(/6/4!/4/2,/1:0,/1:5)", 1, "Hello", "Ch", HighlightColors.YELLOW, AnnotationStyle.HIGHLIGHT)
        val noted = annotations.add("noted", "epubcfi(/6/4!/4/2,/1:0,/1:5)", 1, "Hello", "Ch", HighlightColors.BLUE, AnnotationStyle.UNDERLINE)
        annotations.update(noted.id, note = "a note")
        bookmarks.add("marked", "epubcfi(/6/4!/4)", 1, 0.1, "Ch")
        bookmarks.add("marked", "epubcfi(/6/6!/4)", 2, 0.2, "Ch") // two bookmarks: still one row
        assertEquals(
            mapOf(
                "reading" to BookActivity(0.4, annotated = false, bookmarked = false),
                "done" to BookActivity(1.0, annotated = false, bookmarked = false),
                "marked" to BookActivity(0.0, annotated = true, bookmarked = true),
                "noted" to BookActivity(0.0, annotated = true, bookmarked = false),
            ),
            repo.bookActivity().first(),
        )
    }

    @Test fun removed_annotations_and_bookmarks_no_longer_count_and_the_flow_updates() = runBlocking {
        val seen = mutableListOf<Map<String, BookActivity>>()
        val job = launch(Dispatchers.IO) { repo.bookActivity().collect { synchronized(seen) { seen += it } } }
        suspend fun await(cond: (Map<String, BookActivity>) -> Boolean) = withTimeout(5000) {
            while (synchronized(seen) { seen.lastOrNull() }?.let(cond) != true) delay(10)
        }
        val a = annotations.add("b", "epubcfi(/6/4!/4/2,/1:0,/1:5)", 1, "Hello", "Ch", HighlightColors.YELLOW, AnnotationStyle.HIGHLIGHT)
        val m = bookmarks.add("b", "epubcfi(/6/4!/4)", 1, 0.1, "Ch")
        await { it["b"] == BookActivity(0.0, annotated = true, bookmarked = true) }
        annotations.remove(a.id)
        await { it["b"] == BookActivity(0.0, annotated = false, bookmarked = true) }
        bookmarks.remove(m.id)
        await { "b" !in it }
        db.positionDao().put("b", "epubcfi(/6/4!/4)", 0.7, 1, clock.now())
        await { it["b"] == BookActivity(0.7) }
        job.cancel()
    }
}
