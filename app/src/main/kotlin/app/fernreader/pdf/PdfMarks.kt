package app.fernreader.pdf

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import app.fernreader.core.pdf.PdfCharPos
import app.fernreader.core.pdf.PdfDocument
import app.fernreader.core.pdf.PdfLocator
import app.fernreader.core.pdf.PdfRect
import app.fernreader.core.pdf.PdfSelection
import app.fernreader.core.pdf.PdfSize
import androidx.compose.ui.graphics.toArgb
import app.fernreader.core.data.AnnotationStyle
import app.fernreader.core.data.HighlightColors
import app.fernreader.reader.bridge.WebAnnotation
import app.fernreader.reader.display.PdfPageColors
import app.fernreader.reader.selection.CardAnchor
import app.fernreader.reader.selection.HighlightPalette
import app.fernreader.reader.selection.SelectionCardModel
import app.fernreader.reader.selection.WindowRect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** What [PdfMarks] needs of the page view: where pages are drawn now, and the point under a finger. */
internal interface PdfMarksHost {
    val document: PdfDocument?
    /** Pages mode: a selection stays on its page and a turn ends it. */
    val singlePage: Boolean
    /** Page [p] (PDF points, its full size) as drawn now, in view px; false when it is not on screen. */
    fun drawnPage(p: Int, out: RectF): Boolean
    /** The page under view point ([x], [y]) at rest and that point in its PDF points; null when there is none. */
    fun pageAt(x: Float, y: Float): PdfPagePoint?
    /** The pages drawn now, their neighbours and an incoming slide's page: the ones whose marks should be ready. */
    fun nearPages(): Collection<Int>
    /** Page [p]'s size in PDF points. */
    fun pageSize(p: Int): PdfSize?
    /** View px per PDF point of page [p] when fitted (zoom 1). */
    fun fitScale(p: Int): Float
    fun redraw()
}

/** A point of page [page] in PDF points; [above] / [below]: the finger is past the page's top or bottom edge. */
internal data class PdfPagePoint(val page: Int, val x: Double, val y: Double, val above: Boolean = false, val below: Boolean = false)

/**
 * C-118 (6) / ADR 0002 part 5: the text selection and the user's highlights on the PDF page view.
 *
 * - Long press: the word under the finger ([PdfSelection.word], hyphenated words whole); moving on without lifting grows
 *   it by words. Two handles (the platform's text-select drawables) move its ends; a tap elsewhere ends it. In Scroll
 *   mode it may cross page breaks; in Pages mode it stays on its page and a turn ends it.
 * - The selection card (C-124, [card], as for EPUB) shows as soon as the long press selects the word, the finger still
 *   down (C-128); it hides while that finger moves on past the touch slop to grow the selection, while a handle is dragged
 *   or the page pans, zooms or slides, and comes back at the new place when the finger lifts. [Listener.onSelection]
 *   reports the selection (the controller keeps it for the card's actions) as a `pdf:` range and its copy text
 *   ([PdfSelection.text]), when the word is selected and again when a drag ends.
 * - Highlights and underlines ([setAll], [put], [remove]) are drawn from the engine's rects, read once per page when the
 *   page comes near (one call per mark on the page) and kept as paths in PDF points, so zoom, pan and slides only change
 *   the canvas matrix. Colours: [app.fernreader.reader.display.PdfPageColors.mark] (the EPUB look; not the page's colour
 *   matrix). A tap on one is [Listener.onAnnotation].
 *
 * Battery: nothing here animates or polls. A handle drag asks the engine for the char under the finger (0.1 ms), and for
 * the selection's rects only when that char changed, one request at a time (the latest point wins). Main thread.
 */
internal class PdfMarks(private val view: View, private val host: PdfMarksHost) {
    interface Listener {
        /** The selection settled ([range] and its copy [text]) or ended (null). */
        fun onSelection(range: PdfLocator.Range?, text: String)
        fun onAnnotation(id: String)
    }

    var listener: Listener? = null
    /** C-124: the card the settled selection shows (MainActivity: the controller's). */
    var card: SelectionCardModel? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val density = view.resources.displayMetrics.density

    // ---- page texts (word bounds, page lengths, copy text) ----
    private val texts = object : LinkedHashMap<Int, String>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, String>?) = size > TEXTS
    }

    private suspend fun text(d: PdfDocument, p: Int): String = texts[p] ?: d.text(p).also { if (host.document === d) texts[p] = it }

    // ---- highlights ----
    private class Mark(val id: String, val range: PdfLocator.Range, val color: String, val style: String)
    /** A mark's shape on one page: a filled path in PDF points and its rects (for taps). */
    private class Shape(val id: String, val path: Path, val rects: List<PdfRect>, val paint: Paint)
    private val marks = LinkedHashMap<String, Mark>()
    private val shapes = HashMap<Int, List<Shape>>()
    private var shapeJob: Job? = null
    private var theme = "light"
    private var dim = 1.0

    // ---- selection ----
    var selection: PdfSelection? = null
        private set
    /** The selection's shape per page (PDF points) and the rects its handles sit on. */
    private val selPaths = HashMap<Int, Path>()
    private var firstRect: Pair<Int, PdfRect>? = null
    private var lastRect: Pair<Int, PdfRect>? = null
    private var selGen = 0
    private var rectJob: Job? = null
    private var pressJob: Job? = null
    private enum class Drag { NONE, WORD, FIRST, LAST }
    private var drag = Drag.NONE
    private var fingerDown = false
    /** Where the long press went down (view px) and whether its finger has since moved past the touch slop (C-128). */
    private var pressX = 0f; private var pressY = 0f
    private var growing = false
    private val touchSlop = android.view.ViewConfiguration.get(view.context).scaledTouchSlop
    /** The selection last reported to the listener (a settle that changed nothing is not reported again). */
    private var reported: PdfSelection? = null
    /** The word a long press selected (the selection grows from it while the finger stays down). */
    private var pressed: PdfSelection? = null
    /** From the finger to the point on the text line it moves (a handle hangs below its line). */
    private var grabDx = 0f; private var grabDy = 0f
    private var dragJob: Job? = null
    private var dragAt: Pair<Float, Float>? = null
    /** The dragging finger's last place (view px), for the edge auto-scroll (C-132 (6)). */
    private var fingerX = 0f; private var fingerY = 0f
    /** The card is wanted (a settled selection); it is hidden meanwhile while the finger or the page moves. */
    private var cardOpen = false

    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = themeColor(view.context, android.R.attr.textColorHighlight, 0x6633B5E5) }
    private val leftHandle: Drawable? = themeDrawable(view.context, android.R.attr.textSelectHandleLeft)
    private val rightHandle: Drawable? = themeDrawable(view.context, android.R.attr.textSelectHandleRight)
    private val m = Matrix()
    private val box = RectF()
    private val src = RectF()
    private val tmp = RectF()

    // ---- what the view calls ----

    /** The reading theme and Extra dim, for the marks' colours (a change redraws, nothing is read again). */
    fun setLook(theme: String, dim: Double) {
        if (this.theme == theme && this.dim == dim) return
        this.theme = theme; this.dim = dim
        for (list in shapes.values) for (s in list) marks[s.id]?.let { s.paint.color = colorOf(it) }
        host.redraw()
    }

    /** The book's marks, replacing any (F-061 `setAnnotations`). Malformed or non-PDF locators are skipped. */
    fun setAll(items: List<WebAnnotation>) {
        marks.clear(); shapes.clear(); shapeJob?.cancel(); shapeJob = null
        for (w in items) parse(w.id, w.cfi, w.color, w.style)?.let { marks[w.id] = it }
        host.redraw(); load()
    }

    /** One mark added or changed (`addAnnotation`): its pages are read again. */
    fun put(id: String, cfi: String, color: String, style: String) {
        val mk = parse(id, cfi, color, style) ?: return
        val old = marks.put(id, mk)
        if (old != null && old.range == mk.range && old.style == mk.style) {
            // only the colour changed: no engine call
            for (list in shapes.values) for (s in list) if (s.id == id) s.paint.color = colorOf(mk)
            host.redraw(); return
        }
        dropShapes(mk.range); old?.let { dropShapes(it.range) }
        load()
    }

    fun remove(id: String) {
        marks.remove(id) ?: return
        for ((p, list) in shapes) if (list.any { it.id == id }) shapes[p] = list.filter { it.id != id }
        host.redraw()
    }

    /** The document closed: everything goes. */
    fun clear() {
        endSelection(notify = false)
        marks.clear(); shapes.clear(); texts.clear()
        shapeJob?.cancel(); shapeJob = null
    }

    fun destroy() { clear(); scope.cancel() }

    /** The marks' ids drawn on [p] (tests). */
    fun marksOn(p: Int): List<String> = shapes[p].orEmpty().map { it.id }

    /** The view came to rest somewhere: marks for the pages near it are read, the card comes back at the selection. */
    fun settled() {
        load()
        showCard()
    }

    /** The view is moving (pan, zoom, slide): the card steps aside until it settles. */
    fun moving() { if (cardOpen) card?.hide() }

    /** Pages mode turned to [page]: a selection on another page ends. */
    fun pageShown(page: Int) {
        val s = selection ?: return
        if (host.singlePage && s.page != page) endSelection(notify = true)
    }

    /** The mark under view point ([x], [y]), the one drawn last when they overlap; null when none. */
    fun annotationAt(x: Float, y: Float): String? {
        val pt = host.pageAt(x, y) ?: return null
        if (pt.above || pt.below) return null
        val slop = TAP_SLOP_DP * density / host.fitScale(pt.page).coerceAtLeast(0.01f)
        for (s in shapes[pt.page].orEmpty().asReversed()) {
            if (s.rects.any { pt.x >= it.left - slop && pt.x <= it.right + slop && pt.y >= it.top - slop && pt.y <= it.bottom + slop }) return s.id
        }
        return null
    }

    // ---- reading the marks' rects ----

    private fun parse(id: String, cfi: String, color: String, style: String): Mark? =
        (PdfLocator.parse(cfi) as? PdfLocator.Range)?.let { Mark(id, it, color, style) }

    private fun dropShapes(r: PdfLocator.Range) { for (p in r.page..r.endPage) shapes.remove(p) }

    private fun load() {
        if (shapeJob?.isActive == true) return
        val d = host.document ?: return
        val want = host.nearPages().firstOrNull { p -> p !in shapes && marks.values.any { p in it.range.page..it.range.endPage } } ?: return
        shapeJob = scope.launch {
            val list = ArrayList<Shape>()
            for (mk in marks.values.toList()) {
                val r = mk.range
                if (want !in r.page..r.endPage) continue
                // the page's char count is not needed: the engine clamps an end past the text
                val seg = PdfSelection.segment(r, want, Int.MAX_VALUE) ?: continue
                val rects = try { d.rects(want, seg.first, seg.last + 1) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    Log.w("EPR", "pdf: mark rects failed: $e"); emptyList()
                }
                if (rects.isEmpty()) continue
                val underline = mk.style == AnnotationStyle.UNDERLINE
                list += Shape(mk.id, if (underline) underlines(want, rects) else union(rects), rects, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colorOf(mk) })
            }
            if (host.document !== d) return@launch
            // marks changed meanwhile: keep only the ones still there (a changed one was dropped and is read again)
            shapes[want] = list.filter { marks.containsKey(it.id) }
            shapeJob = null
            host.redraw()
            load()
        }
    }

    private fun colorOf(mk: Mark): Int {
        val swatch = HighlightPalette.colors[mk.color] ?: HighlightPalette.colors.getValue(HighlightColors.YELLOW)
        return PdfPageColors.mark(swatch.toArgb(), theme, dim, underline = mk.style == AnnotationStyle.UNDERLINE)
    }

    /** The rects as one area (overlapping line boxes are not drawn twice, as the EPUB overlayer's group opacity). */
    private fun union(rects: List<PdfRect>): Path {
        val out = Path()
        val one = Path()
        for (r in rects) {
            one.reset(); one.addRect(r.left, r.top, r.right, r.bottom, Path.Direction.CW)
            out.op(one, Path.Op.UNION)
        }
        return out
    }

    /** A bar along each rect's bottom, 2 dp thick when fitted (it zooms with the page, as the EPUB underline does). */
    private fun underlines(p: Int, rects: List<PdfRect>): Path {
        val t = UNDERLINE_DP * density / host.fitScale(p).coerceAtLeast(0.01f)
        return union(rects.map { PdfRect(it.left, it.bottom - t, it.right, it.bottom) })
    }

    // ---- drawing ----

    fun draw(c: Canvas) {
        if (shapes.isEmpty() && selPaths.isEmpty()) return
        for ((p, list) in shapes) {
            if (list.isEmpty() || !pageMatrix(p)) continue
            c.save(); c.concat(m)
            for (s in list) c.drawPath(s.path, s.paint)
            c.restore()
        }
        for ((p, path) in selPaths) {
            if (!pageMatrix(p)) continue
            c.save(); c.concat(m); c.drawPath(path, selPaint); c.restore()
        }
        if (selection != null) {
            handleBounds(true)?.let { b -> leftHandle?.let { it.bounds = b; it.draw(c) } }
            handleBounds(false)?.let { b -> rightHandle?.let { it.bounds = b; it.draw(c) } }
        }
    }

    /** [m] = page [p]'s PDF points to view px as drawn now; false when the page is not on screen. */
    private fun pageMatrix(p: Int): Boolean {
        if (!host.drawnPage(p, box)) return false
        val size = host.pageSize(p) ?: return false
        src.set(0f, 0f, size.width, size.height)
        m.setRectToRect(src, box, Matrix.ScaleToFit.FILL)
        return true
    }

    /** The rect [r] of page [p] in view px now, or false. */
    private fun mapped(p: Int, r: PdfRect, out: RectF): Boolean {
        if (!pageMatrix(p)) return false
        out.set(r.left, r.top, r.right, r.bottom)
        m.mapRect(out)
        return true
    }

    private fun handleBounds(start: Boolean): Rect? {
        val (p, r) = (if (start) firstRect else lastRect) ?: return null
        val d = (if (start) leftHandle else rightHandle) ?: return null
        if (!mapped(p, r, tmp)) return null
        val w = d.intrinsicWidth; val h = d.intrinsicHeight
        // the platform's hotspots: the left handle points at its top-right quarter, the right one at its top-left quarter
        val x = if (start) tmp.left else tmp.right
        val left = (if (start) x - w * 3f / 4f else x - w / 4f).toInt()
        return Rect(left, tmp.bottom.toInt(), left + w, tmp.bottom.toInt() + h)
    }

    // ---- selection ----

    /** A long press at view point ([x], [y]): the word there, if any; the finger may then grow it. */
    fun longPress(x: Float, y: Float): Boolean {
        val pt = host.pageAt(x, y)?.takeIf { !it.above && !it.below } ?: return false
        val d = host.document ?: return false
        drag = Drag.WORD
        grabDx = 0f; grabDy = 0f
        pressX = x; pressY = y; growing = false
        pressJob?.cancel()
        pressJob = scope.launch {
            val c = try { d.charAt(pt.page, pt.x, pt.y, PRESS_TOLERANCE) } catch (e: CancellationException) { throw e } catch (e: Exception) { -1 }
            val word = if (c >= 0) PdfSelection.word(text(d, pt.page), PdfCharPos(pt.page, c)) else null
            if (host.document !== d) return@launch
            if (word == null) { if (drag == Drag.WORD) drag = Drag.NONE; return@launch }
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            pressed = word
            show(word)
            // C-128: the card shows now, the finger still down (it steps aside if the finger then grows the selection)
            if (!fingerDown) drag = Drag.NONE
            settleSelection()
        }
        return true
    }

    /**
     * Touches while a selection is being made or adjusted: a down on a handle starts dragging it; after a long press the
     * moves grow the selection. Returns true when the event is ours (the view then neither pans nor taps).
     */
    fun onTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fingerDown = true
                drag = Drag.NONE
                growing = false
                if (selection == null) return false
                val h = handleAt(ev.x, ev.y) ?: return false
                drag = h
                fingerX = ev.x; fingerY = ev.y
                val (p, r) = (if (h == Drag.FIRST) firstRect else lastRect)!!
                if (mapped(p, r, tmp)) {
                    grabDx = ev.x - (if (h == Drag.FIRST) tmp.left + 1f else tmp.right - 1f)
                    grabDy = ev.y - tmp.centerY()
                }
                if (cardOpen) card?.hide()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (drag == Drag.NONE) return false
                fingerX = ev.x; fingerY = ev.y
                if (drag == Drag.WORD && !growing && kotlin.math.hypot(ev.x - pressX, ev.y - pressY) > touchSlop) {
                    growing = true // the long press's finger moves on: it grows the selection, the card steps aside
                    if (cardOpen) card?.hide()
                }
                if (selection != null) dragTo(ev.x - grabDx, ev.y - grabDy)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                fingerDown = false
                if (drag == Drag.NONE) return false
                val was = drag
                drag = Drag.NONE
                growing = false
                // a long press still waiting for its word settles when the word comes
                if (was != Drag.WORD || selection != null) finishDrag()
                return true
            }
            else -> return drag != Drag.NONE
        }
    }

    /** True while a handle or a long press owns the finger. */
    val dragging: Boolean get() = drag != Drag.NONE

    /**
     * C-132 (6): a handle is dragged, or the long press's finger grows the selection (moved past the slop): the finger's
     * view y, which the page view's edge auto-scroll follows; null otherwise (a still long press does not scroll).
     */
    val extendingAt: Float? get() = when {
        selection == null -> null
        drag == Drag.FIRST || drag == Drag.LAST || (drag == Drag.WORD && growing) -> fingerY
        else -> null
    }

    /** C-132 (6): the page moved under the still finger (auto-scroll): the selection follows to the text now under it. */
    fun autoScrolled() {
        if (extendingAt == null) return
        dragTo(fingerX - grabDx, fingerY - grabDy)
        if (cardOpen) card?.hide()
    }

    /** A tap with a selection on screen ends it (the tap does nothing else). Returns whether there was one. */
    fun tapEndsSelection(): Boolean {
        if (selection == null) return false
        endSelection(notify = true)
        return true
    }

    /** The controller took the selection (a card action) or Back: it goes without a report. */
    fun clearSelection() = endSelection(notify = false)

    private fun handleAt(x: Float, y: Float): Drag? {
        val slop = (HANDLE_SLOP_DP * density).toInt()
        val l = handleBounds(true); val r = handleBounds(false)
        val inL = l != null && Rect(l).apply { inset(-slop, -slop) }.contains(x.toInt(), y.toInt())
        val inR = r != null && Rect(r).apply { inset(-slop, -slop) }.contains(x.toInt(), y.toInt())
        return when {
            inL && inR -> if (kotlin.math.abs(x - l!!.exactCenterX()) <= kotlin.math.abs(x - r!!.exactCenterX())) Drag.FIRST else Drag.LAST
            inL -> Drag.FIRST
            inR -> Drag.LAST
            else -> null
        }
    }

    /** The finger's text point moved to ([x], [y]): one engine request at a time, the newest point wins. */
    private fun dragTo(x: Float, y: Float) {
        dragAt = x to y
        if (dragJob?.isActive == true) return
        val d = host.document ?: return
        dragJob = scope.launch {
            while (true) {
                val (px, py) = dragAt ?: break
                dragAt = null
                val next = nextSelection(d, px, py) ?: continue
                if (host.document !== d || selection == null) break
                if (next != selection) show(next)
            }
        }
    }

    private suspend fun nextSelection(d: PdfDocument, x: Float, y: Float): PdfSelection? {
        val sel = selection ?: return null
        val single = host.singlePage
        val pt = host.pageAt(x, y) ?: return null
        val at: PdfCharPos = when {
            pt.above -> PdfCharPos(pt.page, 0)
            pt.below -> PdfCharPos(pt.page, (text(d, pt.page).length - 1).coerceAtLeast(0))
            else -> {
                var c = d.charAt(pt.page, pt.x, pt.y, DRAG_TOLERANCE)
                if (c < 0) c = d.charAt(pt.page, pt.x, pt.y, DRAG_TOLERANCE_WIDE)
                if (c < 0) return null
                PdfCharPos(pt.page, c)
            }
        }
        if (text(d, at.page).isEmpty()) return null
        return when (drag) {
            Drag.WORD -> {
                val word = pressed ?: return null
                PdfSelection.extend(word, at, PdfSelection.word(text(d, at.page), at), single)
            }
            Drag.FIRST -> sel.moveFirst(at, single)
            Drag.LAST -> sel.moveLast(at, single, text(d, sel.last.page).length)
            Drag.NONE -> null
        }
    }

    /**
     * The finger lifted from a drag: the card shows at once where the selection is drawn now (C-126); the last point is
     * waited for, then the selection is reported and the card follows it if it moved.
     */
    private fun finishDrag() {
        showCard()
        val j = dragJob
        if (j == null || !j.isActive) { settleSelection(); return }
        scope.launch { j.join(); settleSelection() }
    }

    /** Shows [s]: its rects are read (one request per page it covers), then drawn. */
    private fun show(s: PdfSelection) {
        selection = s
        val gen = ++selGen
        val d = host.document ?: return
        rectJob?.cancel()
        rectJob = scope.launch {
            val paths = HashMap<Int, Path>()
            var first: Pair<Int, PdfRect>? = null
            var last: Pair<Int, PdfRect>? = null
            for (p in s.pages) {
                val seg = s.onPage(p, text(d, p).length) ?: continue
                val rects = try { d.rects(p, seg.first, seg.last + 1) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
                if (rects.isEmpty()) continue
                if (first == null) first = p to rects.first()
                last = p to rects.last()
                paths[p] = union(rects)
            }
            if (gen != selGen || host.document !== d) return@launch
            if (selPaths.isEmpty() && paths.isNotEmpty()) selectionDrawnAt = android.os.SystemClock.uptimeMillis()
            selPaths.clear(); selPaths.putAll(paths)
            firstRect = first; lastRect = last
            host.redraw()
            showCard()
        }
    }

    /**
     * The selection is final for now (the long press selected its word, or a drag ended): the card opens at once (C-126,
     * C-128), and the selection is reported once its text is read, unless it was reported already.
     */
    private fun settleSelection() {
        val s = selection ?: return
        val d = host.document ?: return
        cardOpen = true
        showCard()
        if (s == reported) return
        scope.launch {
            val pageTexts = HashMap<Int, String>()
            for (p in s.pages) pageTexts[p] = text(d, p)
            if (selection != s || s == reported) return@launch
            reported = s
            val t = s.text { pageTexts[it].orEmpty() }
            listener?.onSelection(s.locator, t)
        }
    }

    private fun endSelection(notify: Boolean) {
        val had = selection != null || drag != Drag.NONE
        pressJob?.cancel(); rectJob?.cancel(); dragJob?.cancel()
        dragJob = null; dragAt = null
        selection = null; pressed = null; reported = null; growing = false; selGen++
        if (drag == Drag.FIRST || drag == Drag.LAST || drag == Drag.WORD) drag = Drag.NONE
        selPaths.clear(); firstRect = null; lastRect = null
        if (cardOpen) { cardOpen = false; card?.close() }
        if (had) {
            host.redraw()
            if (notify) listener?.onSelection(null, "")
        }
    }

    // ---- the selection card ----

    /**
     * The card at the selection's place now, when wanted and some of it is on screen, unless a finger moves it: a handle
     * drag, the long press's finger growing the selection (past the slop), or a finger down on the page (a pan, until it
     * settles). The long press's finger held still keeps it shown (C-128).
     */
    private fun showCard() {
        val c = card ?: return
        val moving = when (drag) {
            Drag.NONE -> fingerDown
            Drag.WORD -> growing
            Drag.FIRST, Drag.LAST -> true
        }
        if (!cardOpen || moving) return
        val r = textRect()
        if (r == null) { c.hide(); return }
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val gap = maxOf(leftHandle?.intrinsicHeight ?: 0, rightHandle?.intrinsicHeight ?: 0)
        c.show(CardAnchor(WindowRect(loc[0] + r.left, loc[1] + r.top, loc[0] + r.right, loc[1] + r.bottom), belowGap = gap))
    }

    /** The selection's text on screen (view px), or null when none of it is. */
    private fun textRect(): Rect? {
        val u = RectF()
        var any = false
        for ((p, path) in selPaths) {
            if (!pageMatrix(p)) continue
            path.computeBounds(tmp, true)
            m.mapRect(tmp)
            if (!any) { u.set(tmp); any = true } else u.union(tmp)
        }
        if (!any || !u.intersect(0f, 0f, view.width.toFloat(), view.height.toFloat())) return null
        return Rect(u.left.toInt(), u.top.toInt(), u.right.toInt(), u.bottom.toInt())
    }

    /** Tests (C-128): uptime when a new selection was first drawn (its rects read; it shows in the next frame). */
    @Volatile var selectionDrawnAt = 0L
        private set

    /** Tests: the card is wanted for the settled selection (shown unless the finger or the page is moving). */
    val cardWanted: Boolean get() = cardOpen

    /** Tests: where the start and end handles are drawn (view px), or null. */
    fun handleRects(): Pair<Rect, Rect>? {
        val a = handleBounds(true) ?: return null
        val b = handleBounds(false) ?: return null
        return a to b
    }

    /** Tests: the selection's pages that have a drawn shape. */
    val selectionPagesDrawn: Set<Int> get() = selPaths.keys.toSet()

    companion object {
        private const val TEXTS = 8
        /** Points around a long press where a char counts (PDFium's tolerance). */
        const val PRESS_TOLERANCE = 6.0
        const val DRAG_TOLERANCE = 6.0
        /** Between lines while dragging: the nearest char within about a line. */
        const val DRAG_TOLERANCE_WIDE = 18.0
        const val TAP_SLOP_DP = 2f
        const val HANDLE_SLOP_DP = 12f
        const val UNDERLINE_DP = 2f

        private fun themeColor(ctx: Context, attr: Int, fallback: Int): Int {
            val a = ctx.obtainStyledAttributes(intArrayOf(attr))
            return try { a.getColor(0, fallback) } finally { a.recycle() }
        }

        private fun themeDrawable(ctx: Context, attr: Int): Drawable? {
            val a = ctx.obtainStyledAttributes(intArrayOf(attr))
            return try { a.getDrawable(0) } catch (e: Exception) { null } finally { a.recycle() }
        }
    }
}
