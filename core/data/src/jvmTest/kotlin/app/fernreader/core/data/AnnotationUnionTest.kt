package app.fernreader.core.data

import app.fernreader.core.data.AnnotationUnion.Add
import app.fernreader.core.data.AnnotationUnion.Merge
import app.fernreader.core.data.AnnotationUnion.Recolor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** C-127 (2): the overlap rule for EPUB CFI ranges and PDF ranges, and its one-write merge in the store. */
class AnnotationUnionTest {
    private var created = 0L
    private fun ann(
        id: String, cfi: String, style: String = "highlight", note: String? = null, spine: Int = 1, text: String = id, at: Long = ++created,
    ) = Annotation(id, "b1", cfi, spine, text, "Ch $id", "yellow", style, note, at, at)

    /** A range in the first text node of the 2nd paragraph of spine item 2 (section 1), chars [a, b). */
    private fun epub(a: Int, b: Int) = "epubcfi(/6/4!/4/2,/1:$a,/1:$b)"
    private fun plan(existing: List<Annotation>, cfi: String, style: String = "highlight", crossPages: Boolean = true) =
        AnnotationUnion.plan(existing, cfi, 1, style, crossPages)

    // ---- the ranges ----

    @Test fun epub_ranges_compare_by_their_steps_across_text_nodes_and_elements() {
        val a = TextSpan.parse("epubcfi(/6/4!/4/2,/1:5,/3:2)")!!
        assertTrue(a.overlaps(TextSpan.parse("epubcfi(/6/4!/4/2/3,:0,:1)")!!), "a later text node inside the range")
        assertTrue(a.overlaps(TextSpan.parse("epubcfi(/6/4!/4,/2/2/1:0,/4/1:3)")!!), "an element in between, different parent split")
        assertFalse(a.overlaps(TextSpan.parse("epubcfi(/6/4!/4/4,/1:0,/1:3)")!!), "the next paragraph")
        assertFalse(a.overlaps(TextSpan.parse("epubcfi(/6/6!/4/2,/1:5,/3:2)")!!), "the same steps in another section")
        assertTrue(a.contains(TextSpan.parse("epubcfi(/6/4[ch1]!/4/2,/1:6,/1:9)")!!), "id assertions do not matter")
    }

    @Test fun the_union_is_written_from_the_earliest_start_to_the_latest_end() {
        val u = TextSpan.parse(epub(3, 8))!!.union(TextSpan.parse("epubcfi(/6/4!/4/2,/1:6,/3:4)")!!)
        assertEquals("epubcfi(/6/4!/4/2,/1:3,/3:4)", u.toString())
        val v = TextSpan.parse("epubcfi(/6/4!/4/2,/1:3,/1:8)")!!.union(TextSpan.parse("epubcfi(/6/4!/4/6,/1:0,/1:2)")!!)
        assertEquals("epubcfi(/6/4!/4,/2/1:3,/6/1:2)", v.toString())
        assertEquals("pdf:p=3;c=10-4:20", TextSpan.parse("pdf:p=3;c=10-40")!!.union(TextSpan.parse("pdf:p=3;c=30-4:20")!!).toString())
        assertEquals("pdf:p=3;c=10-50", TextSpan.parse("pdf:p=3;c=30-50")!!.union(TextSpan.parse("pdf:p=3;c=10-40")!!).toString())
    }

    @Test fun empty_and_malformed_ranges_are_not_ranges() {
        assertNull(TextSpan.parse(epub(4, 4)))
        assertNull(TextSpan.parse("epubcfi(/6/4!/4/2/1:4)"))
        assertNull(TextSpan.parse("pdf:p=3;c=5-5"))
        assertNull(TextSpan.parse("pdf:p=3;z=1.0;x=0;y=0"))
        assertNull(TextSpan.parse("garbage"))
    }

    // ---- EPUB ----

    @Test fun epub_no_overlap_adds() {
        assertEquals(Add, plan(listOf(ann("a", epub(0, 5))), epub(10, 15)))
        assertEquals(Add, plan(emptyList(), epub(10, 15)))
    }

    @Test fun epub_touching_end_to_start_is_not_merged() {
        val a = ann("a", epub(0, 5))
        assertEquals(Add, plan(listOf(a), epub(5, 9)))
        assertEquals(Add, plan(listOf(ann("b", epub(9, 12))), epub(5, 9)))
    }

    @Test fun epub_overlap_merges_into_the_union() {
        val a = ann("a", epub(0, 8), text = "It was a")
        val m = assertIs<Merge>(plan(listOf(a), epub(5, 15)))
        assertEquals(a, m.keep)
        assertEquals(emptyList(), m.remove)
        assertEquals(epub(0, 15), m.cfi)
        assertEquals(1, m.spineIndex)
        assertEquals("Ch a", m.chapter, "the union starts with a: its chapter")
        assertNull(m.note)
    }

    @Test fun epub_a_selection_inside_or_equal_to_one_only_recolours_it() {
        val a = ann("a", epub(0, 20))
        assertEquals(Recolor("a"), plan(listOf(a), epub(5, 9)))
        assertEquals(Recolor("a"), plan(listOf(a), epub(0, 20)))
    }

    @Test fun epub_a_selection_covering_one_takes_its_place() {
        val a = ann("a", epub(5, 9))
        val m = assertIs<Merge>(plan(listOf(a), epub(0, 20)))
        assertEquals("a", m.keep.id)
        assertEquals(epub(0, 20), m.cfi)
        assertNull(m.chapter, "the union starts with the new selection: its chapter")
    }

    @Test fun epub_covering_two_joins_them_keeping_the_earliest_created_and_its_notes_in_book_order() {
        val later = ann("later", epub(20, 30), note = "second", at = 50)
        val earlier = ann("earlier", epub(0, 10), note = "  first  ", at = 90)
        val oldest = ann("oldest", epub(40, 50), note = null, at = 10)
        val m = assertIs<Merge>(plan(listOf(later, earlier, oldest), epub(5, 45)))
        assertEquals("oldest", m.keep.id, "the earliest created keeps its id")
        assertEquals(listOf("earlier", "later"), m.remove.map { it.id }.sorted())
        assertEquals(epub(0, 50), m.cfi)
        assertEquals("first\n\nsecond", m.note, "notes in book order, a blank line between")
        assertEquals(listOf("earlier", null, "later", "oldest"), m.pieces.map { it.id }, "pieces in book order")
    }

    @Test fun epub_a_union_also_takes_annotations_overlapping_what_it_joined() {
        // existing data that already overlaps (a and b), touched by the new one through a only
        val a = ann("a", epub(10, 20)); val b = ann("b", epub(18, 30)); val c = ann("c", epub(40, 50))
        val m = assertIs<Merge>(plan(listOf(a, b, c), epub(0, 12)))
        assertEquals(epub(0, 30), m.cfi)
        assertEquals(setOf("a", "b"), (m.remove + m.keep).map { it.id }.toSet())
    }

    @Test fun highlights_and_underlines_are_separate_layers() {
        val h = ann("h", epub(0, 10), style = "highlight")
        assertEquals(Add, plan(listOf(h), epub(5, 15), style = "underline"))
        assertEquals(Add, plan(listOf(h), epub(2, 4), style = "underline"))
        val u = ann("u", epub(0, 10), style = "underline")
        val m = assertIs<Merge>(plan(listOf(h, u), epub(5, 15), style = "underline"))
        assertEquals("u", m.keep.id)
        assertEquals(emptyList(), m.remove, "the highlight stays")
    }

    @Test fun epub_never_merges_across_sections() {
        val other = ann("x", "epubcfi(/6/6!/4/2,/1:0,/1:20)", spine = 2)
        assertEquals(Add, plan(listOf(other), epub(5, 9)))
    }

    @Test fun stitching_joins_texts_at_their_overlap_as_a_fallback() {
        val pieces = listOf(
            AnnotationUnion.Piece("a", epub(0, 9), "It was a "),
            AnnotationUnion.Piece(null, epub(4, 17), "was a bright"),
            AnnotationUnion.Piece("b", epub(6, 8), "a "),
        )
        assertEquals("It was a bright", AnnotationUnion.stitch(pieces, "was a bright"))
    }

    // ---- PDF ----

    private fun pdf(id: String, cfi: String, note: String? = null, at: Long = ++created, style: String = "highlight") =
        ann(id, cfi, style = style, note = note, at = at).copy(spineIndex = pageOf(cfi))
    private fun pageOf(cfi: String) = (app.fernreader.core.pdf.PdfLocator.parse(cfi) as app.fernreader.core.pdf.PdfLocator.Range).page

    @Test fun pdf_overlap_inside_covering_and_touching() {
        val a = pdf("a", "pdf:p=12;c=100-240")
        assertEquals("pdf:p=12;c=50-240", assertIs<Merge>(AnnotationUnion.plan(listOf(a), "pdf:p=12;c=50-120", 12, "highlight")).cfi)
        assertEquals(Recolor("a"), AnnotationUnion.plan(listOf(a), "pdf:p=12;c=150-200", 12, "highlight"))
        assertEquals(Recolor("a"), AnnotationUnion.plan(listOf(a), "pdf:p=12;c=100-240", 12, "highlight"))
        assertEquals(Add, AnnotationUnion.plan(listOf(a), "pdf:p=12;c=240-260", 12, "highlight"), "touching")
        assertEquals(Add, AnnotationUnion.plan(listOf(a), "pdf:p=12;c=40-100", 12, "highlight"), "touching")
        assertEquals(Add, AnnotationUnion.plan(listOf(a), "pdf:p=13;c=100-240", 13, "highlight"), "another page")
        assertEquals(Add, AnnotationUnion.plan(listOf(a), "pdf:p=12;c=120-130", 12, "underline"), "another layer")
    }

    @Test fun pdf_covering_two_joins_notes_ids_in_order() {
        val a = pdf("a", "pdf:p=12;c=100-140", note = "one", at = 5)
        val b = pdf("b", "pdf:p=12;c=200-260", note = "two", at = 2)
        val m = assertIs<Merge>(AnnotationUnion.plan(listOf(a, b), "pdf:p=12;c=120-210", 12, "highlight"))
        assertEquals("b", m.keep.id)
        assertEquals(listOf("a"), m.remove.map { it.id })
        assertEquals("pdf:p=12;c=100-260", m.cfi)
        assertEquals("one\n\ntwo", m.note)
        assertEquals(12, m.spineIndex)
    }

    @Test fun pdf_scroll_mode_unions_across_a_page_break() {
        val a = pdf("a", "pdf:p=12;c=900-13:40")
        val m = assertIs<Merge>(AnnotationUnion.plan(listOf(a), "pdf:p=13;c=20-80", 13, "highlight", crossPages = true))
        assertEquals("pdf:p=12;c=900-13:80", m.cfi)
        assertEquals(12, m.spineIndex, "it starts on page 12")
        val b = pdf("b", "pdf:p=13;c=60-90")
        val m2 = assertIs<Merge>(AnnotationUnion.plan(listOf(b), "pdf:p=12;c=950-13:70", 12, "highlight"))
        assertEquals("pdf:p=12;c=950-13:90", m2.cfi)
    }

    @Test fun pdf_single_page_mode_keeps_the_union_on_the_page() {
        val cross = pdf("cross", "pdf:p=12;c=900-13:40")
        val same = pdf("same", "pdf:p=13;c=50-70")
        // overlapping the cross-page one in single-page mode: it is not joined, the page's own one is
        val m = assertIs<Merge>(AnnotationUnion.plan(listOf(cross, same), "pdf:p=13;c=20-60", 13, "highlight", crossPages = false))
        assertEquals("pdf:p=13;c=20-70", m.cfi)
        assertEquals(listOf("same"), (m.remove + m.keep).map { it.id })
        assertEquals(Add, AnnotationUnion.plan(listOf(cross), "pdf:p=13;c=20-60", 13, "highlight", crossPages = false))
        // inside it: recoloured, as in Scroll mode
        assertEquals(Recolor("cross"), AnnotationUnion.plan(listOf(cross), "pdf:p=13;c=10-30", 13, "highlight", crossPages = false))
    }

    // ---- the store: one write, ids and tombstones ----

    private var now = 1000L
    private val db = testDb()
    private val store = AnnotationStore(db, HybridClock { ++now })

    @Test fun merge_keeps_the_id_and_created_time_and_tombstones_the_others_in_one_write() = runTest {
        val a = store.add("b1", epub(0, 10), 1, "It was the", "Ch", "yellow", "highlight")
        val b = store.add("b1", epub(20, 30), 1, "worst of t", "Ch", "green", "highlight")
        store.update(a.id, note = "n1")
        val m = store.merge(a.id, listOf(b.id), epub(0, 30), 1, "It was the best of times, worst of t", "Ch", "blue", "n1\n\nn2")!!
        assertEquals(a.id, m.id)
        assertEquals(a.createdAt, m.createdAt)
        assertTrue(m.updatedAt > b.updatedAt, "updated now")
        assertEquals(epub(0, 30), m.cfi)
        assertEquals("blue", m.color)
        assertEquals("n1\n\nn2", m.note)
        assertEquals(listOf(m), store.annotations("b1").first(), "one entry")
        val gone = db.annotationDao().anyRow(b.id)!!
        assertTrue(gone.deleted, "tombstoned for sync and backup")
        assertEquals(m.updatedAt, gone.updatedAt)
    }

    @Test fun merge_writes_nothing_when_one_of_them_is_no_longer_live() = runTest {
        val a = store.add("b1", epub(0, 10), 1, "a", "Ch", "yellow", "highlight")
        val b = store.add("b1", epub(20, 30), 1, "b", "Ch", "yellow", "highlight")
        store.remove(b.id)
        assertNull(store.merge(a.id, listOf(b.id), epub(0, 30), 1, "ab", "Ch", "blue", null))
        assertNull(store.merge("nope", emptyList(), epub(0, 30), 1, "ab", "Ch", "blue", null))
        assertEquals(listOf(a), store.annotations("b1").first())
    }
}
