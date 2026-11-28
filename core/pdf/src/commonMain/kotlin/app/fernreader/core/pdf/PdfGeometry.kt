package app.fernreader.core.pdf

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * C-118 (2): the geometry of the PDF page view, free of Android so it can be unit-tested: where pages lie, how zoom and
 * pan move the viewport, which tiles to render, and how a viewport becomes a `pdf:` position and back.
 *
 * Coordinates: content px at zoom 1 ("base"), origin at the view's top-left. At zoom z the content is scaled by z about
 * that origin, and the [Viewport] says where the view's top-left lies in the zoomed content.
 */
enum class PdfMode {
    /** One page at a time, the whole page fitted to the view and centred. */
    PAGES,
    /** All pages in one vertical strip, each fitted to the view's width, [PdfLayout.gap] apart. */
    SCROLL,
}

data class PdfBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    fun scaled(z: Float) = PdfBox(left * z, top * z, right * z, bottom * z)
    fun intersect(o: PdfBox): PdfBox? {
        val l = max(left, o.left); val t = max(top, o.top); val r = min(right, o.right); val b = min(bottom, o.bottom)
        return if (r > l && b > t) PdfBox(l, t, r, b) else null
    }
}

/** The view's top-left in zoomed content px, at [zoom] (1 = fitted). */
data class Viewport(val zoom: Float = 1f, val x: Float = 0f, val y: Float = 0f)

/**
 * A viewport tile: [width] x [height] px of [page] drawn at [drawWidth] x [drawHeight] (the whole page at the zoom),
 * from page pixel ([left], [top]). Never larger than the view, so no full-page bitmap is made at a high zoom.
 */
data class PdfTile(val page: Int, val zoom: Float, val drawWidth: Int, val drawHeight: Int, val left: Int, val top: Int, val width: Int, val height: Int)

class PdfLayout(val mode: PdfMode, val sizes: List<PdfSize>, val viewWidth: Int, val viewHeight: Int, val gap: Float = 0f) {
    val pageCount: Int get() = sizes.size
    private val tops = FloatArray(sizes.size)
    private val heights = FloatArray(sizes.size)
    /** The strip's height (SCROLL); the view's (PAGES). */
    val contentHeight: Float

    init {
        var y = 0f
        for (i in sizes.indices) {
            val s = sizes[i]
            val h = if (s.width > 0f) viewWidth * s.height / s.width else viewWidth.toFloat()
            tops[i] = y; heights[i] = h
            y += h + gap
        }
        contentHeight = if (mode == PdfMode.SCROLL) (y - gap).coerceAtLeast(0f) else viewHeight.toFloat()
    }

    /** Page [i] at zoom 1, in content px. */
    fun pageRect(i: Int): PdfBox {
        val s = sizes[i]
        return when (mode) {
            PdfMode.SCROLL -> PdfBox(0f, tops[i], viewWidth.toFloat(), tops[i] + heights[i])
            PdfMode.PAGES -> {
                val k = if (s.width > 0f && s.height > 0f) min(viewWidth / s.width, viewHeight / s.height) else 1f
                val w = s.width * k; val h = s.height * k
                val l = (viewWidth - w) / 2f; val t = (viewHeight - h) / 2f
                PdfBox(l, t, l + w, t + h)
            }
        }
    }

    /** The fitted bitmap size of page [i] (what is drawn at zoom 1). */
    fun bitmapSize(i: Int): Pair<Int, Int> = pageRect(i).let { max(1, it.width.roundToInt()) to max(1, it.height.roundToInt()) }

    /** What the viewport may show: the page ([PdfMode.PAGES], page [page]) or the whole strip. */
    fun content(page: Int): PdfBox = when (mode) {
        PdfMode.PAGES -> pageRect(page)
        PdfMode.SCROLL -> PdfBox(0f, 0f, viewWidth.toFloat(), contentHeight)
    }

    /** SCROLL: the page at content y [y] (zoom 1); a gap belongs to the page above it. */
    fun pageAt(y: Float): Int {
        if (pageCount == 0) return 0
        var lo = 0; var hi = pageCount - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (tops[mid] <= y) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** SCROLL: the pages the viewport shows (at its zoom). PAGES: just [page]. */
    fun visiblePages(v: Viewport, page: Int): IntRange {
        if (mode == PdfMode.PAGES || pageCount == 0) return page..page
        val top = v.y / v.zoom
        val bottom = (v.y + viewHeight) / v.zoom
        val first = pageAt(top)
        var last = pageAt(bottom)
        if (last > first && tops[last] >= bottom) last-- // exactly at the boundary: not visible
        return first..last
    }

    /**
     * The page a position names: PAGES the page shown; SCROLL the page under the middle of the view, which the
     * indicator shows ("page n of N").
     */
    fun currentPage(v: Viewport, page: Int): Int =
        if (mode == PdfMode.PAGES) page else pageAt((v.y + viewHeight / 2f) / v.zoom).coerceIn(0, max(0, pageCount - 1))

    /** The tile of [page] the viewport shows at its zoom, or null when the page is not on screen. */
    fun tile(page: Int, v: Viewport): PdfTile? {
        val r = pageRect(page).scaled(v.zoom)
        val view = PdfBox(v.x, v.y, v.x + viewWidth, v.y + viewHeight)
        val i = r.intersect(view) ?: return null
        val left = floor(i.left - r.left).toInt().coerceAtLeast(0)
        val top = floor(i.top - r.top).toInt().coerceAtLeast(0)
        val drawW = max(1, r.width.roundToInt()); val drawH = max(1, r.height.roundToInt())
        val w = min(ceil(i.right - r.left).toInt(), drawW) - left
        val h = min(ceil(i.bottom - r.top).toInt(), drawH) - top
        if (w <= 0 || h <= 0) return null
        return PdfTile(page, v.zoom, drawW, drawH, left, top, min(w, viewWidth), min(h, viewHeight))
    }
}

object PdfZoom {
    const val MIN = 1f
    const val MAX = 5f
    /** Where a double tap on a fitted page zooms to. */
    const val DOUBLE_TAP = 2.5f
    /** Above this the view counts as zoomed (tiles, double tap back to fit). */
    const val ZOOMED = 1.01f

    /**
     * Keeps the viewport on the content: on each axis a content smaller than the view is centred, a larger one is
     * panned within its edges. The zoom is clamped to [MIN]..[MAX].
     */
    fun clamp(v: Viewport, content: PdfBox, viewW: Int, viewH: Int): Viewport {
        val z = v.zoom.coerceIn(MIN, MAX)
        val c = content.scaled(z)
        fun axis(p: Float, start: Float, end: Float, view: Int): Float =
            if (end - start <= view) (start + end) / 2f - view / 2f else p.coerceIn(start, end - view)
        return Viewport(z, axis(v.x, c.left, c.right, viewW), axis(v.y, c.top, c.bottom, viewH))
    }

    /** Zooms to [zoom] keeping the content point under view point ([fx], [fy]) where it is, then clamps. */
    fun zoomAt(v: Viewport, zoom: Float, fx: Float, fy: Float, content: PdfBox, viewW: Int, viewH: Int): Viewport {
        val z = zoom.coerceIn(MIN, MAX)
        val cx = (v.x + fx) / v.zoom; val cy = (v.y + fy) / v.zoom
        return clamp(Viewport(z, cx * z - fx, cy * z - fy), content, viewW, viewH)
    }

    fun pan(v: Viewport, dx: Float, dy: Float, content: PdfBox, viewW: Int, viewH: Int): Viewport =
        clamp(v.copy(x = v.x + dx, y = v.y + dy), content, viewW, viewH)

    /** Double tap: a zoomed view goes back to fit; a fitted one zooms to [DOUBLE_TAP] at the tapped spot. */
    fun doubleTap(v: Viewport, fx: Float, fy: Float, content: PdfBox, viewW: Int, viewH: Int): Viewport =
        if (v.zoom > ZOOMED) zoomAt(v, MIN, fx, fy, content, viewW, viewH) else zoomAt(v, DOUBLE_TAP, fx, fy, content, viewW, viewH)

    fun isZoomed(v: Viewport) = v.zoom > ZOOMED
}

/** C-118 (2): a viewport as a stored position and back (the `pdf:` locator's zoom and x, y fractions). */
object PdfPositions {
    /**
     * The position of [v]: the page ([PdfLayout.currentPage]), the zoom, and the view's top-left as fractions of that
     * page's width and height (negative or past 1 when the view starts outside the page: a centred page, a strip).
     * Rounded so the string stays short (1e-5 of a page is under a pixel at the largest zoom).
     */
    fun of(layout: PdfLayout, v: Viewport, page: Int): PdfLocator.Position {
        val p = layout.currentPage(v, page)
        if (layout.pageCount == 0) return PdfLocator.Position(0)
        val r = layout.pageRect(p)
        val x = if (r.width > 0f) (v.x / v.zoom - r.left) / r.width else 0f
        val y = if (r.height > 0f) (v.y / v.zoom - r.top) / r.height else 0f
        return PdfLocator.Position(p, round(v.zoom.toDouble(), 1e3), round(x.toDouble(), 1e5), round(y.toDouble(), 1e5))
    }

    /** The viewport for [pos] (clamped to the content): its page and the viewport, the page clamped to the document. */
    fun viewport(layout: PdfLayout, pos: PdfLocator.Position): Pair<Int, Viewport> {
        if (layout.pageCount == 0) return 0 to Viewport()
        val page = pos.page.coerceIn(0, layout.pageCount - 1)
        val z = pos.zoom.toFloat().coerceIn(PdfZoom.MIN, PdfZoom.MAX)
        val r = layout.pageRect(page)
        val v = Viewport(z, ((r.left + pos.x.toFloat() * r.width) * z), ((r.top + pos.y.toFloat() * r.height) * z))
        return page to PdfZoom.clamp(v, layout.content(page), layout.viewWidth, layout.viewHeight)
    }

    /** The viewport showing the top of [page] fitted (a turn, a jump from the contents). */
    fun pageTop(layout: PdfLayout, page: Int, zoom: Float = 1f): Viewport {
        if (layout.pageCount == 0) return Viewport()
        val p = page.coerceIn(0, layout.pageCount - 1)
        val r = layout.pageRect(p)
        return PdfZoom.clamp(Viewport(zoom, r.left * zoom, r.top * zoom), layout.content(p), layout.viewWidth, layout.viewHeight)
    }

    private fun round(d: Double, k: Double) = kotlin.math.round(d * k) / k
}

/** C-118 (5): where the view goes to show a search hit. */
object PdfHitView {
    /** [rects] (PDF points of [page]) as one box in content px at zoom 1; null when there are none. */
    fun box(layout: PdfLayout, page: Int, rects: List<PdfRect>): PdfBox? {
        if (rects.isEmpty() || page !in 0 until layout.pageCount) return null
        val r = layout.pageRect(page)
        val s = layout.sizes[page]
        val kx = if (s.width > 0f) r.width / s.width else 0f
        val ky = if (s.height > 0f) r.height / s.height else 0f
        return PdfBox(
            r.left + rects.minOf { it.left } * kx, r.top + rects.minOf { it.top } * ky,
            r.left + rects.maxOf { it.right } * kx, r.top + rects.maxOf { it.bottom } * ky,
        )
    }

    /**
     * The viewport (and the page, for Pages mode) that shows the hit on [target]. Pages mode: the target page, fitted
     * unless the reader is zoomed (then at the same zoom, where it was on the same page or at the new page's top); Scroll
     * mode: where the view is, at its zoom. Then, when the hit is not wholly inside that view, the view is centred on it
     * (clamped to the content), so a hit is never off screen after the jump.
     */
    fun viewport(layout: PdfLayout, current: Viewport, currentPage: Int, target: Int, rects: List<PdfRect>): Pair<Viewport, Int> {
        if (layout.pageCount == 0) return current to 0
        val p = target.coerceIn(0, layout.pageCount - 1)
        val z = current.zoom
        val base = when {
            layout.mode == PdfMode.SCROLL -> current
            !PdfZoom.isZoomed(current) -> PdfPositions.pageTop(layout, p)
            p == currentPage -> current
            else -> PdfPositions.pageTop(layout, p, z)
        }
        val b = box(layout, p, rects)?.scaled(base.zoom) ?: return (if (layout.mode == PdfMode.SCROLL) PdfPositions.pageTop(layout, p, z) else base) to p
        val w = layout.viewWidth; val h = layout.viewHeight
        val inside = b.left >= base.x && b.right <= base.x + w && b.top >= base.y && b.bottom <= base.y + h
        if (inside) return base to p
        val cx = (b.left + b.right) / 2f; val cy = (b.top + b.bottom) / 2f
        return PdfZoom.clamp(Viewport(base.zoom, cx - w / 2f, cy - h / 2f), layout.content(p), w, h) to p
    }
}

/**
 * C-118 (2): the slider and progress of a PDF. Page n (0-based) of N is at fraction n / (N - 1), so the last page reads
 * 100 %. [sectionSizes] are the section weights `opened` reports, chosen so that the controller's fraction-to-section
 * mapping (cumulative sizes) agrees with [pageAt]: the first and the last page weigh half as much as the others.
 */
object PdfProgress {
    fun fraction(page: Int, pages: Int): Double = if (pages <= 1) 0.0 else page.coerceIn(0, pages - 1).toDouble() / (pages - 1)
    fun pageAt(fraction: Double, pages: Int): Int =
        if (pages <= 1) 0 else (fraction.coerceIn(0.0, 1.0) * (pages - 1)).roundToInt().coerceIn(0, pages - 1)
    fun sectionSizes(pages: Int): List<Long> = when {
        pages <= 0 -> emptyList()
        pages == 1 -> listOf(1L)
        else -> List(pages) { if (it == 0 || it == pages - 1) 1L else 2L }
    }
}

/** C-118 (3): the outline flattened in reading order, with each entry's depth, as the Contents panel lists it. */
data class PdfOutlineEntry(val title: String, val page: Int, val depth: Int)

fun List<PdfOutlineItem>.flatten(): List<PdfOutlineEntry> {
    val out = ArrayList<PdfOutlineEntry>()
    fun walk(items: List<PdfOutlineItem>, depth: Int) {
        for (i in items) { out += PdfOutlineEntry(i.title.trim(), i.page, depth); walk(i.children, depth + 1) }
    }
    walk(this, 0)
    return out
}

/** Whether two viewports are the same to the pixel (no relocate for a sub-pixel change). */
fun Viewport.sameAs(o: Viewport): Boolean = abs(zoom - o.zoom) < 1e-4f && abs(x - o.x) < 0.5f && abs(y - o.y) < 0.5f
