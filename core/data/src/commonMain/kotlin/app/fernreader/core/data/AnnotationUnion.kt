package app.fernreader.core.data

import app.fernreader.core.epub.cfi.Cfi
import app.fernreader.core.epub.cfi.CfiPath
import app.fernreader.core.pdf.PdfLocator

/**
 * A text range from a `cfi` column, for the C-127 overlap rule: an EPUB range CFI (original document) or a `pdf:` range.
 * Its ends compare in document order without the document: a CFI point by its steps (each step's index, the `!` into
 * the content document as -1, a character offset after its step), as [CfiOrder] does; a PDF point by (page, char).
 * Ranges are half-open, so two that only touch end to start do not overlap.
 */
class TextSpan private constructor(
    private val start: List<Long>,
    private val end: List<Long>,
    private val cfiStart: CfiPath?,
    private val cfiEnd: CfiPath?,
    private val pdf: PdfLocator.Range?,
) {
    /** True when the two share some text (touching end to start is not sharing). */
    fun overlaps(o: TextSpan): Boolean = kind == o.kind && cmp(start, o.end) < 0 && cmp(o.start, end) < 0

    /** True when [o] lies inside this range (equal counts). */
    fun contains(o: TextSpan): Boolean = kind == o.kind && cmp(start, o.start) <= 0 && cmp(o.end, end) <= 0

    /** PDF: the range ends on a later page than it starts. */
    val spansPages: Boolean get() = pdf?.spansPages == true

    /** PDF: the range starts and ends on [page]. */
    fun onPage(page: Int): Boolean = pdf == null || (pdf.page == page && pdf.endPage == page)

    private val kind: Int get() = if (pdf != null) 1 else 0

    internal fun compareStart(o: TextSpan): Int = cmp(start, o.start)

    /** The smallest range holding both, written the way this kind is stored. */
    fun union(o: TextSpan): TextSpan {
        require(kind == o.kind) { "an EPUB and a PDF range" }
        val s = if (cmp(start, o.start) <= 0) this else o
        val e = if (cmp(end, o.end) >= 0) this else o
        return if (pdf != null) {
            val a = s.pdf!!; val b = e.pdf!!
            TextSpan(s.start, e.end, null, null, PdfLocator.Range(a.page, a.start, b.end, b.endPage))
        } else TextSpan(s.start, e.end, s.cfiStart, e.cfiEnd, null)
    }

    /** The locator as stored in the `cfi` column. */
    override fun toString(): String = pdf?.toString() ?: Cfi.range(cfiStart!!, cfiEnd!!).toString()

    companion object {
        /** Null for a locator that is not a well-formed, non-empty range. */
        fun parse(locator: String): TextSpan? {
            if (PdfLocator.isPdf(locator)) {
                val r = PdfLocator.parse(locator) as? PdfLocator.Range ?: return null
                val s = listOf(r.page.toLong(), r.start.toLong())
                val e = listOf(r.endPage.toLong(), r.end.toLong())
                return if (cmp(s, e) < 0) TextSpan(s, e, null, null, r) else null
            }
            val c = Cfi.parse(locator)?.takeIf { it.isRange } ?: return null
            val a = c.startPoint(); val b = c.endPoint()
            val s = key(a) ?: return null
            val e = key(b) ?: return null
            return if (cmp(s, e) < 0) TextSpan(s, e, a, b, null) else null
        }

        private fun key(p: CfiPath): List<Long>? {
            val out = ArrayList<Long>(p.steps.size + 3)
            for (st in p.steps) { out += st.index.toLong(); if (st.indirect) out += -1L }
            val t = p.terminal
            if (t.startsWith(':')) out += t.substring(1).takeWhile { it.isDigit() }.toLongOrNull() ?: return null
            return out
        }

        private fun cmp(a: List<Long>, b: List<Long>): Int {
            for (i in 0 until minOf(a.size, b.size)) { val c = a[i].compareTo(b[i]); if (c != 0) return c }
            return a.size.compareTo(b.size)
        }
    }
}

/**
 * C-127 (2), C-129: the overlap rule. Highlights and underlines are separate layers; no two live annotations of one style
 * overlap. A new range that overlaps annotations of its style, or lies inside one, joins them into one annotation over the
 * union of their ranges (and those that overlap that union, so the result overlaps none of its style), in the colour just
 * chosen; the notes are kept, joined in book order with a blank line between; the earliest-created one is kept (its id
 * and created time) and the others go. A new range exactly matching or inside a single annotation only recolours it.
 * Touching end to start is not overlapping; ranges in different sections never meet (their CFIs differ in the spine step).
 *
 * C-129: the same rule for an annotation whose style changes ([restyle]: it joins those of its new style, in its own
 * colour) and, once per opening, for annotations that already overlap ([tidy]: in the most recently updated one's colour).
 */
object AnnotationUnion {
    sealed interface Plan
    /** Nothing of the style overlaps: a new annotation (for [restyle]: only the style changes). */
    data object Add : Plan
    /** The new range is [id]'s range or inside it: only its colour changes. */
    data class Recolor(val id: String) : Plan

    /**
     * [keep] takes [cfi] (the union, starting in [spineIndex]), [note] and the colour ([color], or the one just chosen when
     * null); [remove] are tombstoned. [chapter] is the label of the piece the union starts with (null: the new selection's).
     * [pieces] are the joined ranges with their texts, in book order (a new selection with a null id), for [stitch] when the
     * page cannot give the union's text.
     */
    data class Merge(
        val keep: Annotation, val remove: List<Annotation>, val cfi: String, val spineIndex: Int,
        val chapter: String?, val note: String?, val pieces: List<Piece>, val color: String? = null,
    ) : Plan

    data class Piece(val id: String?, val cfi: String, val text: String)

    private class Joined(val a: Annotation, val span: TextSpan)

    /**
     * [existing]: the book's live annotations; [cfi]/[spineIndex]: the new range; [crossPages]: PDF Scroll mode, where a
     * union may run over a page break (C-118 (6)); in single-page mode only annotations on the selection's page join it.
     */
    fun plan(existing: List<Annotation>, cfi: String, spineIndex: Int, style: String, crossPages: Boolean = true): Plan {
        val new = TextSpan.parse(cfi) ?: return Add
        val same = spans(existing, style)
        val hit = same.filter { it.span.overlaps(new) }
        if (hit.size == 1 && hit[0].span.contains(new)) return Recolor(hit[0].a.id)
        val joined = grow(new, eligible(same, cfi, crossPages))
        if (joined.isEmpty()) return Add
        return merge(joined, NewRange(new, cfi, spineIndex), color = null)
    }

    /**
     * C-129: [a] (one of [existing], or not yet in it) becomes [style]. If it overlaps annotations of that style, or lies
     * inside one, they and it become one by the rule of [plan], in [a]'s colour (inside one: that one's range): a [Merge]
     * whose members include [a]. Otherwise [Add]: only its style changes. [crossPages] as for [plan], from [a]'s page (one
     * that [a] lies inside joins in either mode).
     */
    fun restyle(existing: List<Annotation>, a: Annotation, style: String, crossPages: Boolean = true): Plan {
        val span = TextSpan.parse(a.cfi) ?: return Add
        val others = spans(existing.filter { it.id != a.id }, style)
        // single-page mode: one it lies inside joins too (as a selection inside one recolours it); the union is that one's
        val inside = others.filter { it.span.contains(span) }
        val joined = grow(span, (eligible(others, a.cfi, crossPages) + inside).distinct())
        if (joined.isEmpty()) return Add
        return merge(joined + Joined(a.copy(style = style), span), null, color = a.color)
    }

    /**
     * C-129: the merges that leave no two of [existing] of one style overlapping, each in the colour of its most recently
     * updated member; empty (the usual case) when none overlap. One sort per style and a sweep: cheap for any book.
     */
    fun tidy(existing: List<Annotation>): List<Merge> {
        val out = ArrayList<Merge>()
        for ((style, list) in existing.groupBy { it.style }) {
            if (list.size < 2) continue
            val sorted = spans(list, style).sortedWith { x, y -> x.span.compareStart(y.span) }
            var group = ArrayList<Joined>()
            var union: TextSpan? = null
            fun flush() {
                if (group.size > 1) out += merge(group, null, color = group.maxWith(compareBy<Joined> { it.a.updatedAt }.thenBy { it.a.createdAt }).a.color)
            }
            for (j in sorted) {
                val u = union
                if (u != null && j.span.overlaps(u)) { group += j; union = u.union(j.span) }
                else { flush(); group = arrayListOf(j); union = j.span }
            }
            flush()
        }
        return out
    }

    private class NewRange(val span: TextSpan, val cfi: String, val spineIndex: Int)

    private fun spans(list: List<Annotation>, style: String) =
        list.filter { it.style == style }.mapNotNull { a -> TextSpan.parse(a.cfi)?.let { Joined(a, it) } }

    private fun eligible(same: List<Joined>, cfi: String, crossPages: Boolean): List<Joined> {
        val page = PdfLocator.parse(cfi)?.page
        return if (crossPages || page == null) same else same.filter { it.span.onPage(page) }
    }

    /** The members of [same] that overlap [seed], and those overlapping the growing union, until it stops growing. */
    private fun grow(seed: TextSpan, same: List<Joined>): List<Joined> {
        val joined = ArrayList<Joined>()
        var union = seed
        while (true) {
            val more = same.filter { it !in joined && it.span.overlaps(union) }
            if (more.isEmpty()) return joined
            joined += more
            for (j in more) union = union.union(j.span)
        }
    }

    /** One annotation from [joined] (and the new range [new], if any): the rule's union, note, kept id and pieces. */
    private fun merge(joined: List<Joined>, new: NewRange?, color: String?): Merge {
        val byStart = Comparator<Joined> { x, y -> x.span.compareStart(y.span).takeIf { it != 0 } ?: x.a.createdAt.compareTo(y.a.createdAt) }
        val ordered = joined.sortedWith(byStart)
        var union = new?.span ?: ordered.first().span
        for (j in ordered) union = union.union(j.span)
        val keep = joined.minWith(compareBy<Joined> { it.a.createdAt }.thenComparator { x, y -> x.span.compareStart(y.span) }.thenBy { it.a.id }).a
        val note = ordered.mapNotNull { it.a.note?.trim()?.takeIf(String::isNotEmpty) }.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
        val first = ordered.first()
        val newFirst = new != null && new.span.compareStart(first.span) < 0
        val pieces = ordered.map { Piece(it.a.id, it.a.cfi, it.a.text) } + listOfNotNull(new?.let { Piece(null, it.cfi, "") })
        return Merge(
            keep = keep,
            remove = ordered.map { it.a }.filter { it.id != keep.id },
            cfi = union.toString(),
            spineIndex = if (newFirst) new!!.spineIndex else first.a.spineIndex,
            chapter = if (newFirst) null else first.a.chapter,
            note = note,
            pieces = pieces.sortedWith { x, y -> TextSpan.parse(x.cfi)!!.compareStart(TextSpan.parse(y.cfi)!!) },
            color = color,
        )
    }
    /**
     * The union's text from its pieces' texts ([newText] for the new range), when the page cannot read it: each piece in
     * book order adds what it has past the text so far, found by the longest overlap of its start with the text's end. A
     * fallback only: repeated words at the seam can make it inexact.
     */
    fun stitch(pieces: List<Piece>, newText: String): String {
        var acc = ""
        var end: TextSpan? = null
        for (p in pieces) {
            val t = if (p.id == null) newText else p.text
            val sp = TextSpan.parse(p.cfi) ?: continue
            val e = end
            if (e == null) { acc = t; end = sp; continue }
            if (e.contains(sp)) continue // inside what we have
            var k = minOf(acc.length, t.length)
            while (k > 0 && !acc.endsWith(t.substring(0, k))) k--
            acc += if (k == 0 && acc.isNotEmpty() && !acc.last().isWhitespace() && t.isNotEmpty() && !t.first().isWhitespace()) " " + t else t.substring(k)
            end = e.union(sp)
        }
        return acc
    }
}
