package app.fernreader.pdf

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import app.fernreader.core.pdf.PdfDest
import app.fernreader.core.pdf.PdfDocument
import app.fernreader.core.pdf.EdgeScroll
import app.fernreader.core.pdf.PdfLayout
import app.fernreader.core.pdf.PdfLink
import app.fernreader.core.pdf.PdfLinkView
import app.fernreader.core.pdf.PdfRect
import app.fernreader.core.pdf.PdfHitView
import app.fernreader.core.pdf.PdfLocator
import app.fernreader.core.pdf.PdfMode
import app.fernreader.core.pdf.PdfPositions
import app.fernreader.core.pdf.PdfPriority
import app.fernreader.core.pdf.PdfSize
import app.fernreader.core.pdf.PdfTile
import app.fernreader.core.pdf.PdfViewport
import app.fernreader.core.pdf.PdfZoom
import app.fernreader.core.pdf.Viewport
import app.fernreader.reader.TAP_EDGE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * C-118 (2): the PDF page view. A plain View that draws bitmaps PDFium rendered and draws only when something changes:
 * a still page costs no frames (the spike measured 0 frames in 10 s).
 *
 * - Pages mode: one page fitted to the view; a tap reported to the controller turns it ([turn]), a horizontal swipe
 *   follows the finger and finishes past a third of the view or as a flick (C-094's rules), else snaps back; with
 *   animation None the swipe turns on release, without a slide. The slide is two bitmaps translated ([SLIDE_MS]).
 * - Scroll mode: one vertical strip of width-fitted pages; drag and fling scroll it; a turn scrolls one view height.
 * - Zoom: pinch, or a double tap (to [PdfZoom.DOUBLE_TAP] at the tapped spot; again: back to fit); a drag pans while
 *   zoomed. The fitted bitmap is drawn scaled at once, then a viewport tile at the zoom ([PdfLayout.tile], never larger
 *   than the view) is rendered when the gesture ends and drawn over it: sharp at every zoom, never a full-page bitmap at
 *   a high zoom. In Scroll mode the zoom applies to the whole strip.
 *
 * Rendering: one request at a time on the engine's thread, the most urgent first: the visible page(s) at
 * [PdfPriority.USER], then their tiles, then the neighbours (±1) at [PdfPriority.BACKGROUND] (C-113 b). Fitted bitmaps
 * live in a small LRU bounded by bytes ([cacheBytes]); evicted bitmaps and old tiles are reused through a pool of three.
 *
 * Taps: a tap on a page edge turns at once when tap zones are on (no double-tap wait: page turns stay instant); any other
 * tap waits for the double-tap timeout, so a double tap anywhere else zooms. Main thread only.
 *
 * Colours (C-118 (4), C-110, ADR 0002 part 3): the reading theme and Extra dim are one colour matrix on the paint the
 * bitmaps are drawn with ([setColors]); a change redraws once and renders nothing. Background (C-113): [setForeground]
 * false stops every render and animation until the return; [trimMemory] also lets go of all but the visible bitmaps and
 * the engine's open pages.
 */
class PdfPageView(context: Context) : View(context) {
    interface Listener {
        /** A tap the controller decides on ([x], [y]: fractions of the view, as the WebView reports them). */
        fun onTap(x: Double, y: Double)
        /** The view came to rest somewhere new (a turn, a scroll, a zoom, a jump): report the position. */
        fun onSettled()
        /** The first frame with the open page drawn. */
        fun onPainted()
        /** C-118: a tap on a link of the page (instead of [onTap]): to a page of the document or an external URI. */
        fun onLink(link: PdfLink) {}
        /** C-118 (6): a tap on the user's highlight or underline [id] (instead of [onTap]). */
        fun onAnnotation(id: String) {}
    }

    var listener: Listener? = null
    /** F-032 tap zones are on (the controller's setting): edge taps turn at once. */
    var tapZones: () -> Boolean = { false }
    /** C-107 Battery Saver applies: only the next page is rendered ahead, not the previous one (ADR 0002 part 3). */
    var saving: () -> Boolean = { false }

    private var doc: PdfDocument? = null
    private var sizes: List<PdfSize> = emptyList()
    private var mode = PdfMode.PAGES
    /** Next is a swipe to the right and comes in from the left (C-032 swipe direction). */
    private var rtl = false
    /** Page turns slide (the setting, Battery Saver off). */
    private var animated = true
    private var layout: PdfLayout? = null
    /** Bumped whenever bitmaps of the old layout must not be used (new document, size or mode). */
    private var generation = 0
    /** Pages mode: the page shown. */
    private var page = 0
    private var vp = Viewport()
    /** Where to go once the view has a size. */
    private var pendingPosition: PdfLocator.Position? = null
    private var painted = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var renderJob: Job? = null
    private val cache = object : LinkedHashMap<Int, Bitmap>(8, 0.75f, true) {}
    private var cacheBytes = 0L
    private class Tile(val spec: PdfTile, val bitmap: Bitmap)
    private val tiles = HashMap<Int, Tile>()
    private val pool = ArrayList<Bitmap>(POOL)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paper = Paint().apply { color = Color.WHITE }
    /** The theme's and dim's matrix (null: as is) and the colour around and between the pages. */
    private var colorMatrix: FloatArray? = null
    private var surround = Color.WHITE
    /** C-113: the app is in the background: nothing renders or moves. */
    private var paused = false
    private val dst = RectF()

    // ---- search hit and links (C-118 part 4) ----
    /** The search hit shown: its page and rects (PDF points), drawn as an outline until the next jump or a clear. */
    private var hitPage = -1
    private var hitRects: List<PdfRect> = emptyList()
    /** As the EPUB reader's hit: an orange outline, 2 dp wide with rounded corners, never coloured by the theme. */
    private val hitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = HIT_COLOR; strokeWidth = 2f * resources.displayMetrics.density }
    private val hitRadius = 3f * resources.displayMetrics.density
    /** Each shown page's links, read once when it first comes to rest on screen. */
    private val links = HashMap<Int, List<PdfLink>>()
    private var linkJob: Job? = null
    /** The down time of a tap that followed a link: its double tap must not zoom. */
    private var linkTapDown = -1L

    // ---- selection and highlights (C-118 part 5) ----
    private val markRect = RectF()
    private val marksHost = object : PdfMarksHost {
        override val document: PdfDocument? get() = doc
        override val singlePage: Boolean get() = mode == PdfMode.PAGES
        override fun drawnPage(p: Int, out: RectF): Boolean {
            val l = layout ?: return false
            val (v, dx) = placement(l, p) ?: return false
            val s = sizes.getOrNull(p) ?: return false
            toView(l, p, PdfRect(0f, 0f, s.width, s.height), v, dx, out)
            return out.right >= 0 && out.left <= width && out.bottom >= 0 && out.top <= height
        }
        override fun pageAt(x: Float, y: Float): PdfPagePoint? = pagePoint(x, y)
        override fun nearPages(): Collection<Int> {
            val shown = visible()
            return shown.toList() + neighbours(shown) + listOfNotNull(slideTo.takeIf { it >= 0 })
        }
        override fun pageSize(p: Int): PdfSize? = sizes.getOrNull(p)
        override fun fitScale(p: Int): Float {
            val l = layout ?: return 1f
            val s = sizes.getOrNull(p) ?: return 1f
            return if (s.width > 0f) l.pageRect(p).width / s.width else 1f
        }
        override fun redraw() = invalidate()
    }
    /** The text selection and the user's highlights (ADR 0002 part 5). */
    internal val marks = PdfMarks(this, marksHost)

    /** The page under view point ([x], [y]) at rest, and the point in its PDF points (null while a page slides). */
    private fun pagePoint(x: Float, y: Float): PdfPagePoint? {
        val l = layout ?: return null
        if (slideDx != 0f || slideTo >= 0) return null
        var best = -1
        var bestDist = Float.MAX_VALUE
        for (p in visible()) {
            val s = sizes.getOrNull(p) ?: continue
            toView(l, p, PdfRect(0f, 0f, s.width, s.height), vp, 0f, markRect)
            val d = if (y < markRect.top) markRect.top - y else if (y > markRect.bottom) y - markRect.bottom else 0f
            if (d < bestDist) { bestDist = d; best = p }
        }
        if (best < 0) return null
        val s = sizes[best]
        toView(l, best, PdfRect(0f, 0f, s.width, s.height), vp, 0f, markRect)
        if (markRect.width() <= 0f || markRect.height() <= 0f) return null
        val px = ((x - markRect.left) / markRect.width() * s.width).coerceIn(0f, s.width)
        val py = ((y - markRect.top) / markRect.height() * s.height).coerceIn(0f, s.height)
        return PdfPagePoint(best, px.toDouble(), py.toDouble(), above = y < markRect.top, below = y > markRect.bottom)
    }

    /** Where page [p] is drawn now: the viewport and the horizontal shift, or null when it is not drawn. */
    private fun placement(l: PdfLayout, p: Int): Pair<Viewport, Float>? {
        if (mode == PdfMode.SCROLL) return if (p in visible()) vp to 0f else null
        val sliding = slideDx != 0f || slideTo >= 0
        return when {
            p == page -> (if (sliding) FIT else vp) to slideDx
            sliding && p == (if (slideTo >= 0) slideTo else neighbourFor(slideDx)) -> FIT to slideDx + slideSide(p - page) * width
            else -> null
        }
    }

    // ---- gesture state ----
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val scroller = OverScroller(context)
    private var flinging = false
    private var velocity: VelocityTracker? = null
    private var downX = 0f; private var downY = 0f; private var downTime = 0L
    private var lastX = 0f; private var lastY = 0f
    private var dragging = false
    private var scaling = false
    /** Pages mode, unzoomed: the horizontal swipe in progress (it follows the finger when [animated]). */
    private var swiping = false
    /** The swipe's or the slide's horizontal offset of the shown page, in px. */
    private var slideDx = 0f
    /** The page that slides in beside the shown one (-1: none). */
    private var slideTo = -1
    private var slideAnim: ValueAnimator? = null
    private var turnStartedAt = 0L
    /** The down time of an edge tap that turned at once: its double tap must not zoom the new page. */
    private var edgeTapDown = -1L
    private var zoomAnim: ValueAnimator? = null

    /**
     * The last turn (command, tap or released swipe) to the first frame that answers it with the new page's bitmap on
     * screen (the slide's first frame, or the swapped page without animation), in ms; bench and tests.
     */
    @Volatile var lastTurnMs = -1L
        private set
    /** The same to the frame where the turn is complete (the slide's end). */
    @Volatile var lastTurnDoneMs = -1L
        private set
    private var turnAnswered = false
    /** Renders done since the open (tests: neighbours only, nothing while still). */
    @Volatile var renders = 0
        private set
    /** The pages rendered since the open (tests: the visible ones and their neighbours only). */
    val renderedPages: MutableSet<Int> = HashSet()
    /** onDraw calls (tests: none on a still page). */
    @Volatile var draws = 0
        private set
    /** Tiles rendered since the open (tests). */
    @Volatile var tileRenders = 0
        private set

    // ---- what the engine calls ----

    /** Shows [document] (page sizes [sizes]) at [position] (null: the first page). */
    fun show(document: PdfDocument, sizes: List<PdfSize>, position: PdfLocator.Position?) {
        close()
        doc = document
        this.sizes = sizes
        pendingPosition = position ?: PdfLocator.Position(0)
        painted = false
        relayout()
    }

    fun close() {
        autoScrolled = false; stopAutoScroll() // nothing to report for a document that goes
        renderJob?.cancel(); renderJob = null
        slideAnim?.cancel(); slideAnim = null
        zoomAnim?.cancel(); zoomAnim = null
        scroller.forceFinished(true); flinging = false
        doc = null; sizes = emptyList(); layout = null; generation++
        swiping = false; slideDx = 0f; slideTo = -1
        for (b in cache.values) b.recycle()
        cache.clear(); cacheBytes = 0
        for (t in tiles.values) t.bitmap.recycle()
        tiles.clear()
        for (b in pool) b.recycle()
        pool.clear()
        page = 0; vp = Viewport(); pendingPosition = null
        renders = 0; tileRenders = 0; renderedPages.clear()
        hitPage = -1; hitRects = emptyList()
        linkJob?.cancel(); linkJob = null; links.clear()
        marks.clear()
        invalidate()
    }

    fun destroy() { close(); marks.destroy(); scope.cancel() }

    /** Pages or Scroll, the swipe direction and the turn animation; a mode change keeps the position. */
    fun applySettings(scroll: Boolean, rtl: Boolean, animated: Boolean) {
        this.rtl = rtl
        this.animated = animated
        val m = if (scroll) PdfMode.SCROLL else PdfMode.PAGES
        if (m == mode) return
        val at = position()
        marks.tapEndsSelection() // a selection made for one mode does not carry over (Pages keeps it on one page)
        mode = m
        if (at != null) pendingPosition = at
        relayout()
    }

    /**
     * The theme and Extra dim as a colour matrix ([app.fernreader.reader.display.PdfPageColors]; null: the page as is) and
     * the colour around the pages. Changes only the paint: one redraw, no render.
     */
    fun setColors(matrix: FloatArray?, surround: Int) {
        if (this.surround == surround && (matrix?.contentEquals(colorMatrix) ?: (colorMatrix == null))) return
        colorMatrix = matrix?.copyOf()
        this.surround = surround
        val filter = matrix?.let { ColorMatrixColorFilter(it) }
        paint.colorFilter = filter
        paper.colorFilter = filter
        invalidate()
    }

    /**
     * C-113: in the background ([foreground] false) the view does no work: the running render is cancelled (the engine
     * finishes the page it is on and goes idle), slides, zooms and flings end where they were going, and nothing new is
     * scheduled. Back in the foreground the view is exactly where it was and renders what is missing (normally nothing).
     */
    fun setForeground(foreground: Boolean) {
        if (paused == !foreground) return
        paused = !foreground
        if (paused) {
            stopAutoScroll()
            renderJob?.cancel(); renderJob = null
            finishSlide()
            zoomAnim?.end()
            if (flinging) { scroller.abortAnimation(); flinging = false; settle() }
        } else schedule()
    }

    /** True while in the background (tests). */
    val isPaused: Boolean get() = paused
    /** Page turns slide (tests: Battery Saver turns them off). */
    val animatesTurns: Boolean get() = animated
    /** The pages whose fitted bitmaps are kept (tests). */
    val cachedPages: Set<Int> get() = cache.keys.toSet()

    /**
     * C-113 / ADR 0002: the system is short of memory while the app is in the background: only the visible pages' bitmaps
     * stay, so the return shows the page at once; the neighbours and tiles go, and the engine closes its open pages.
     */
    fun trimMemory() {
        val shown = visible().toSet()
        val it = cache.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key in shown) continue
            cacheBytes -= e.value.allocationByteCount
            e.value.recycle()
            it.remove()
        }
        for (t in tiles.values) t.bitmap.recycle()
        tiles.clear()
        for (b in pool) b.recycle()
        pool.clear()
        doc?.let { d -> scope.launch { runCatching { d.releasePages() } } }
        if (!paused) { invalidate(); schedule() }
    }

    /** The position shown (null before the layout). */
    fun position(): PdfLocator.Position? = layout?.let { PdfPositions.of(it, vp, page) }

    /** The page the indicator shows (Scroll: the one under the middle of the view). */
    fun currentPage(): Int = layout?.currentPage(vp, page) ?: page

    val pageCount: Int get() = sizes.size

    /** Next ([delta] 1) or previous (-1) page; Scroll mode: one view height. With the slide when [animated]. */
    fun turn(delta: Int) {
        val l = layout ?: return
        if (mode == PdfMode.SCROLL) {
            finishSlide()
            val target = PdfZoom.pan(vp, 0f, delta * height.toFloat(), l.content(0), width, height)
            if (target.sameY(vp)) return
            turnStartedAt = SystemClock.uptimeMillis(); turnAnswered = false
            if (animated) {
                scroller.forceFinished(true)
                scroller.startScroll(vp.x.toInt(), vp.y.toInt(), 0, (target.y - vp.y).toInt(), SLIDE_MS.toInt())
                flinging = true
                postInvalidateOnAnimation()
            } else { vp = target; invalidate(); settle() }
            return
        }
        if (slideAnim != null) finishSlide() // a turn during a slide: the slide ends at once, then this one (queued like EPUB)
        val to = page + delta
        if (to !in 0 until l.pageCount) return
        turnStartedAt = SystemClock.uptimeMillis(); turnAnswered = false
        if (!animated) { goToPage(to); return }
        slideTo = to
        animateSlide(from = slideDx, to = slideTarget(delta))
    }

    /** Jumps to [p] (fitted, its top). */
    fun goToPage(p: Int) {
        val l = layout ?: run { pendingPosition = PdfLocator.Position(p); return }
        finishSlide()
        scroller.forceFinished(true); flinging = false
        val target = p.coerceIn(0, max(0, l.pageCount - 1))
        if (mode == PdfMode.PAGES) page = target
        vp = PdfPositions.pageTop(l, target)
        dropTiles()
        invalidate(); schedule(); settle()
    }

    /** Jumps to a stored position (page, zoom, offset). */
    fun goTo(pos: PdfLocator.Position) {
        val l = layout ?: run { pendingPosition = pos; return }
        finishSlide()
        scroller.forceFinished(true); flinging = false
        val (p, v) = PdfPositions.viewport(l, pos)
        if (mode == PdfMode.PAGES) page = p
        vp = v
        dropTiles()
        invalidate(); schedule(); settle()
    }

    /**
     * C-132 (5): a followed link's destination ([PdfLinkView]): its point near the top of the screen (Pages mode fitted:
     * the whole page), the zoom kept unless the destination names a fit or a rectangle.
     */
    fun goToDest(dest: PdfDest) {
        val l = layout ?: run { pendingPosition = PdfLocator.Position(dest.page); return }
        finishSlide()
        scroller.forceFinished(true); flinging = false
        val (v, p) = PdfLinkView.viewport(l, vp, dest, LINK_MARGIN_DP * density)
        if (mode == PdfMode.PAGES) page = p
        vp = v
        dropTiles()
        invalidate(); schedule(); settle()
    }

    /**
     * C-118 (5): shows the search hit [rects] (PDF points) on [p]: Pages mode turns to the page (fitted, or at the zoom
     * the reader is at), Scroll mode keeps the zoom; when the hit is not fully on screen there, the view moves so that it
     * is centred (clamped to the content). The outline stays until the next hit or [clearHit].
     */
    fun showHit(p: Int, rects: List<PdfRect>) {
        hitPage = p; hitRects = rects
        val l = layout ?: run { pendingPosition = PdfLocator.Position(p); invalidate(); return }
        finishSlide()
        scroller.forceFinished(true); flinging = false
        val target = p.coerceIn(0, max(0, l.pageCount - 1))
        val zoom = vp.zoom
        val (v, onPage) = PdfHitView.viewport(l, vp, page, target, rects)
        if (mode == PdfMode.PAGES) page = onPage
        vp = v
        if (vp.zoom != zoom || PdfZoom.isZoomed(vp)) dropTiles()
        invalidate(); schedule(); settle()
    }

    /** Removes the search hit's outline. */
    fun clearHit() {
        if (hitPage < 0) return
        hitPage = -1; hitRects = emptyList()
        invalidate()
    }

    /** The search hit shown (tests): its page, or -1. */
    val shownHitPage: Int get() = hitPage
    /** The search hit's rects on screen, in view px (tests: it is visible). */
    fun hitOnScreen(): List<RectF> {
        val l = layout ?: return emptyList()
        if (hitPage !in visible()) return emptyList()
        return hitRects.map { r -> RectF().also { toView(l, hitPage, r, vp, 0f, it) } }
    }

    /** Page [p]'s point ([x], [y]) (PDF points, origin top-left) in view px, as drawn now (tests: where to tap). */
    fun pointOnView(p: Int, x: Float, y: Float): android.graphics.PointF? {
        val l = layout ?: return null
        val r = RectF().also { toView(l, p, PdfRect(x, y, x, y), vp, 0f, it) }
        return android.graphics.PointF(r.left, r.top)
    }

    /** [r] (PDF points of page [p]) in view px under viewport [v], shifted by [dx]. */
    private fun toView(l: PdfLayout, p: Int, r: PdfRect, v: Viewport, dx: Float, out: RectF) {
        val box = l.pageRect(p)
        val s = sizes.getOrNull(p) ?: return
        val kx = if (s.width > 0f) box.width / s.width else 0f
        val ky = if (s.height > 0f) box.height / s.height else 0f
        val z = v.zoom
        out.set((box.left + r.left * kx) * z - v.x + dx, (box.top + r.top * ky) * z - v.y, (box.left + r.right * kx) * z - v.x + dx, (box.top + r.bottom * ky) * z - v.y)
    }

    /** The link under view point ([x], [y]) on a page at rest (none while a page slides), or null. */
    fun linkAt(x: Float, y: Float): PdfLink? {
        val l = layout ?: return null
        if (slideDx != 0f || slideTo >= 0) return null
        val slop = LINK_SLOP_DP * density
        val r = RectF()
        for (p in visible()) {
            for (link in links[p].orEmpty()) {
                if (link.page == null && link.uri.isNullOrBlank()) continue
                toView(l, p, link.bounds, vp, 0f, r)
                if (x >= r.left - slop && x <= r.right + slop && y >= r.top - slop && y <= r.bottom + slop) return link
            }
        }
        return null
    }

    /** Reads the links of the pages on screen that have not been read yet (one engine call per page, once). */
    private fun loadLinks() {
        if (paused || linkJob?.isActive == true) return
        val d = doc ?: return
        val want = visible().firstOrNull { it !in links } ?: return
        linkJob = scope.launch {
            val got = try { d.links(want) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
            if (doc !== d) return@launch
            links[want] = got.filter { it.page != null && it.page in 0 until pageCount || !it.uri.isNullOrBlank() }
            linkJob = null
            loadLinks()
        }
    }

    /** The pages whose links have been read (tests). */
    val linkPages: Set<Int> get() = links.keys.toSet()

    /** Page [p]'s links as read (tests). */
    fun linksOn(p: Int): List<PdfLink> = links[p].orEmpty()

    // ---- layout ----

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (layout != null && pendingPosition == null) pendingPosition = position()
        relayout()
    }

    private fun relayout() {
        if (doc == null || sizes.isEmpty() || width <= 0 || height <= 0) return
        val at = pendingPosition ?: position() ?: PdfLocator.Position(0)
        pendingPosition = null
        finishSlide()
        generation++
        for (b in cache.values) release(b)
        cache.clear(); cacheBytes = 0
        dropTiles()
        val l = PdfLayout(mode, sizes, width, height, gap = if (mode == PdfMode.SCROLL) GAP_DP * density else 0f)
        layout = l
        val (p, v) = PdfPositions.viewport(l, at)
        page = p
        vp = v
        invalidate(); schedule(); settle()
    }

    /** Fitted bitmaps kept: the visible pages and their neighbours, a few screens' worth. */
    private val cacheLimit: Long get() = CACHE_SCREENS * width.toLong() * height * 4

    // ---- rendering ----

    private sealed interface Req {
        val page: Int
        class Base(override val page: Int, val priority: PdfPriority) : Req
        class TileReq(override val page: Int, val spec: PdfTile) : Req
    }

    private fun visible(): IntRange {
        val l = layout ?: return IntRange.EMPTY
        if (mode == PdfMode.PAGES) return page..page
        return l.visiblePages(vp, page)
    }

    /** The most urgent render still wanted, or null. */
    private fun nextWanted(): Req? {
        val l = layout ?: return null
        val shown = visible()
        val extra = if (slideTo >= 0) listOf(slideTo) else emptyList()
        for (p in shown + extra) if (p !in cache) return Req.Base(p, PdfPriority.USER)
        if (PdfZoom.isZoomed(vp) && !gestureActive()) {
            for (p in shown) {
                val spec = l.tile(p, vp) ?: continue
                if (tiles[p]?.spec != spec) return Req.TileReq(p, spec)
            }
        }
        if (gestureActive()) return null // neighbours wait until the finger is off and nothing moves
        for (p in neighbours(shown)) if (p !in cache) return Req.Base(p, PdfPriority.BACKGROUND)
        return null
    }

    private fun neighbours(shown: IntRange): List<Int> =
        (if (saving()) listOf(shown.last + 1) else listOf(shown.first - 1, shown.last + 1))
            .filter { it in 0 until (layout?.pageCount ?: 0) && it !in shown }

    private fun gestureActive() = dragging || scaling || flinging || autoScrolling || zoomAnim != null || slideAnim != null && slideTo < 0

    private fun schedule() {
        if (paused || renderJob?.isActive == true) return
        val d = doc ?: return
        val l = layout ?: return
        val req = nextWanted() ?: return
        val gen = generation
        renderJob = scope.launch {
            try {
                when (req) {
                    is Req.Base -> {
                        val (w, h) = l.bitmapSize(req.page)
                        val b = obtain(w, h)
                        try {
                            d.render(req.page, BitmapTarget(b), PdfViewport(w, h), req.priority)
                        } catch (e: Exception) {
                            release(b); throw e
                        }
                        renders++; renderedPages += req.page
                        if (gen != generation) { release(b); return@launch }
                        put(req.page, b)
                        if (req.page in visible() || req.page == slideTo) invalidate()
                    }
                    is Req.TileReq -> {
                        val s = req.spec
                        val b = obtain(s.width, s.height)
                        try {
                            d.render(req.page, BitmapTarget(b), PdfViewport(s.drawWidth, s.drawHeight, s.left, s.top), PdfPriority.USER)
                        } catch (e: Exception) {
                            release(b); throw e
                        }
                        tileRenders++
                        if (gen != generation) { release(b); return@launch }
                        tiles.put(req.page, Tile(s, b))?.let { release(it.bitmap) }
                        invalidate()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The document closed under a queued render (Back), or a damaged page: nothing to draw.
                Log.w("EPR", "pdf render ${req.page} failed: $e")
                return@launch
            } finally {
                if (renderJob === coroutineContext[Job]) renderJob = null
            }
            schedule()
        }
    }

    private fun put(p: Int, b: Bitmap) {
        cache.remove(p)?.let { cacheBytes -= it.allocationByteCount; release(it) }
        cache[p] = b
        cacheBytes += b.allocationByteCount
        val keep = visible().toSet() + neighbours(visible()) + listOfNotNull(slideTo.takeIf { it >= 0 })
        val it = cache.entries.iterator()
        while (cacheBytes > cacheLimit && it.hasNext()) {
            val e = it.next()
            if (e.key in keep) continue
            cacheBytes -= e.value.allocationByteCount
            release(e.value)
            it.remove()
        }
    }

    /** A bitmap of [w] x [h]: a pooled one reconfigured if one is big enough, else a new one. */
    private fun obtain(w: Int, h: Int): Bitmap {
        val need = w.toLong() * h * 4
        val i = pool.indexOfFirst { it.allocationByteCount >= need }
        if (i >= 0) {
            val b = pool.removeAt(i)
            if (b.width != w || b.height != h) b.reconfigure(w, h, Bitmap.Config.ARGB_8888)
            return b
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    private fun release(b: Bitmap) {
        if (b.isRecycled) return
        if (pool.size < POOL) pool += b else b.recycle()
    }

    private fun dropTiles() {
        for (t in tiles.values) release(t.bitmap)
        tiles.clear()
    }

    /** Tiles of pages no longer on screen go back to the pool. */
    private fun trimTiles() {
        val shown = visible()
        val gone = tiles.keys.filter { it !in shown }
        for (p in gone) tiles.remove(p)?.let { release(it.bitmap) }
    }

    // ---- drawing ----

    override fun onDraw(canvas: Canvas) {
        draws++
        canvas.drawColor(surround)
        val l = layout ?: return
        if (mode == PdfMode.PAGES) {
            if (slideDx != 0f || slideTo >= 0) {
                drawPage(canvas, l, page, FIT, slideDx)
                if (slideTo >= 0) drawPage(canvas, l, slideTo, FIT, slideDx + slideSide(slideTo - page) * width)
                else neighbourFor(slideDx)?.let { drawPage(canvas, l, it, FIT, slideDx + slideSide(it - page) * width) }
            } else drawPage(canvas, l, page, vp, 0f)
        } else for (p in visible()) drawPage(canvas, l, p, vp, 0f)
        marks.draw(canvas)
        drawHit(canvas, l)
        val shownPage = if (mode == PdfMode.PAGES) page else currentPage()
        if (!painted && shownPage in cache) { painted = true; post { listener?.onPainted() } }
        if (turnStartedAt != 0L) {
            val t = turnStartedAt
            val now = SystemClock.uptimeMillis()
            val incoming = if (slideTo >= 0) slideTo else page
            if (!turnAnswered && (mode == PdfMode.SCROLL || incoming in cache)) { turnAnswered = true; lastTurnMs = now - t }
            if (slideAnim == null && !flinging && (mode == PdfMode.SCROLL || page in cache)) {
                turnStartedAt = 0
                if (!turnAnswered) lastTurnMs = now - t
                lastTurnDoneMs = now - t
            }
        }
    }

    private fun drawHit(c: Canvas, l: PdfLayout) {
        if (hitPage < 0 || hitRects.isEmpty()) return
        val (v, dx) = placement(l, hitPage) ?: return
        val pad = hitPaint.strokeWidth
        for (r in hitRects) {
            toView(l, hitPage, r, v, dx, dst)
            dst.inset(-pad, -pad)
            c.drawRoundRect(dst, hitRadius, hitRadius, hitPaint)
        }
    }

    private fun drawPage(c: Canvas, l: PdfLayout, p: Int, v: Viewport, dx: Float) {
        val r = l.pageRect(p)
        val z = v.zoom
        dst.set(r.left * z - v.x + dx, r.top * z - v.y, r.right * z - v.x + dx, r.bottom * z - v.y)
        if (dst.right < 0 || dst.left > width || dst.bottom < 0 || dst.top > height) return
        val base = cache[p]
        if (base != null) c.drawBitmap(base, null, dst, paint) else c.drawRect(dst, paper)
        val t = tiles[p] ?: return
        if (v !== vp) return // a sliding page is drawn unzoomed: its tile belongs to the zoomed view
        val k = z / t.spec.zoom
        val left = dst.left; val top = dst.top
        dst.set(left + t.spec.left * k, top + t.spec.top * k, left + (t.spec.left + t.spec.width) * k, top + (t.spec.top + t.spec.height) * k)
        c.drawBitmap(t.bitmap, null, dst, paint)
    }

    /** Which side a page [delta] pages on lies: next comes from the right (left-to-right) or the left (rtl). */
    private fun slideSide(delta: Int): Int = if ((delta > 0) != rtl) 1 else -1

    /** The page a drag by [dx] uncovers. */
    private fun neighbourFor(dx: Float): Int? {
        if (dx == 0f) return null
        val delta = if ((dx < 0) != rtl) 1 else -1
        return (page + delta).takeIf { it in 0 until (layout?.pageCount ?: 0) }
    }

    /** The slide's end offset for a turn by [delta]: the shown page leaves on the side opposite the incoming one. */
    private fun slideTarget(delta: Int): Float = -slideSide(delta) * width.toFloat()

    private fun animateSlide(from: Float, to: Float) {
        slideAnim?.cancel()
        val a = ValueAnimator.ofFloat(from, to)
        a.duration = (SLIDE_MS * (abs(to - from) / max(1, width)).coerceIn(0.3f, 1f)).toLong()
        a.interpolator = DecelerateInterpolator() // ease-out, as the EPUB slide
        a.addUpdateListener { slideDx = it.animatedValue as Float; invalidate() }
        a.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) { cancelled = true }
            override fun onAnimationEnd(animation: Animator) {
                if (slideAnim !== a) return
                slideAnim = null
                if (!cancelled) endSlide()
            }
        })
        slideAnim = a
        a.start()
        schedule() // the incoming page, if it was not prefetched
    }

    /** The slide reached its end: the incoming page is the page (or, snapped back, nothing changed). */
    private fun endSlide() {
        val to = slideTo
        slideDx = 0f; slideTo = -1
        if (to >= 0) {
            page = to
            layout?.let { vp = PdfPositions.pageTop(it, to) }
            dropTiles()
            settle()
        }
        invalidate(); schedule()
    }

    /** A running slide ends now, where it was going. */
    private fun finishSlide() {
        val a = slideAnim ?: run { if (slideTo >= 0 || slideDx != 0f) endSlide(); return }
        slideAnim = null
        a.cancel()
        endSlide()
    }

    override fun computeScroll() {
        if (!flinging) return
        val l = layout ?: return
        if (scroller.computeScrollOffset()) {
            val before = visible()
            vp = PdfZoom.clamp(Viewport(vp.zoom, scroller.currX.toFloat(), scroller.currY.toFloat()), l.content(page), width, height)
            if (visible() != before) { trimTiles(); schedule() }
            postInvalidateOnAnimation()
        } else {
            flinging = false
            settle()
        }
    }

    /** At rest: tiles and neighbours render, the position is reported. */
    private fun settle() {
        if (mode == PdfMode.PAGES && slideTo < 0) marks.pageShown(page)
        if (gestureActive()) return
        if (!PdfZoom.isZoomed(vp)) dropTiles() else trimTiles()
        schedule()
        loadLinks()
        marks.settled()
        listener?.onSettled()
    }

    // ---- C-132 (6): edge auto-scroll while a selection is dragged (Scroll mode) ----

    /** The strip scrolls by itself under a still finger near its top or bottom edge. */
    private var autoScrolling = false
    /** It moved the strip since it started (the view then settles when it stops). */
    private var autoScrolled = false
    private var autoFrameAt = 0L
    private val autoScrollFrame = Runnable { autoScrollStep() }

    /** Scroll mode, a handle or the selecting finger dragged: starts the auto-scroll when the finger is in an edge zone. */
    private fun edgeScroll() {
        if (autoScrolling || mode != PdfMode.SCROLL || paused) return
        val y = marks.extendingAt ?: return
        if (edgeSpeed(y) == 0f) return
        autoScrolling = true; autoScrolled = false
        autoFrameAt = SystemClock.uptimeMillis()
        postOnAnimation(autoScrollFrame)
    }

    private fun edgeSpeed(y: Float): Float =
        EdgeScroll.speed(y, 0f, height.toFloat(), EdgeScroll.ZONE_DP * density, EdgeScroll.MAX_DP_PER_S * density)

    /**
     * One frame: the strip moves at [EdgeScroll.speed] for the time since the last frame, and the selection follows to the
     * text under the finger. Stops (no more frames) when the finger leaves the zone, the drag ends or the strip's end is
     * reached; the next move of the finger starts it again.
     */
    private fun autoScrollStep() {
        if (!autoScrolling) return
        val l = layout
        val y = marks.extendingAt
        val now = SystemClock.uptimeMillis()
        val dt = (now - autoFrameAt).coerceIn(1L, 50L) / 1000f
        autoFrameAt = now
        val speed = y?.let(::edgeSpeed) ?: 0f
        if (l == null || speed == 0f || mode != PdfMode.SCROLL || paused) { stopAutoScroll(); return }
        val before = visible()
        val next = PdfZoom.pan(vp, 0f, speed * dt, l.content(page), width, height)
        if (next.sameY(vp)) { stopAutoScroll(); return }
        vp = next
        autoScrolled = true
        if (visible() != before) { trimTiles(); schedule() }
        marks.autoScrolled()
        invalidate()
        postOnAnimation(autoScrollFrame)
    }

    private fun stopAutoScroll() {
        if (!autoScrolling) return
        autoScrolling = false
        removeCallbacks(autoScrollFrame)
        if (autoScrolled) { autoScrolled = false; settle() }
    }

    /** Tests: the edge auto-scroll is running. */
    val isAutoScrolling: Boolean get() = autoScrolling

    // ---- touch ----

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            // C-118 (6): with text selected, a tap only ends the selection (as in the EPUB reader).
            if (marks.tapEndsSelection()) { linkTapDown = e.downTime; return true }
            // C-118: a link follows at once (as an EPUB link does); a tap anywhere else is a tap, links never widen.
            linkAt(e.x, e.y)?.let { link -> linkTapDown = e.downTime; listener?.onLink(link); return true }
            // F-061: a tap on a highlight opens it; it neither turns the page nor shows the controls.
            marks.annotationAt(e.x, e.y)?.let { id -> linkTapDown = e.downTime; listener?.onAnnotation(id); return true }
            val x = e.x / max(1, width)
            if (tapZones() && !PdfZoom.isZoomed(vp) && (x < TAP_EDGE || x > 1 - TAP_EDGE)) {
                edgeTapDown = e.downTime
                tap(e) // an edge turn never waits for a double tap
            }
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (e.downTime != edgeTapDown && e.downTime != linkTapDown) tap(e)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            // C-118 (6): the word under the finger (nothing while the page moves or zooms)
            if (scaling || dragging || slideAnim != null || flinging || zoomAnim != null) return
            marks.longPress(e.x, e.y)
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (e.downTime == edgeTapDown || e.downTime == linkTapDown) return true // its first tap turned the page or followed a link (e: the first tap's down)
            doubleTap(e.x, e.y)
            return true
        }
    })

    private fun tap(e: MotionEvent) {
        listener?.onTap((e.x / max(1, width)).toDouble(), (e.y / max(1, height)).toDouble())
    }

    private fun doubleTap(fx: Float, fy: Float) {
        val l = layout ?: return
        finishSlide()
        val target = PdfZoom.doubleTap(vp, fx, fy, l.content(page), width, height)
        animateZoom(target)
    }

    private fun animateZoom(target: Viewport) {
        zoomAnim?.cancel()
        val from = vp
        if (!animated) { vp = target; zoomAnim = null; invalidate(); settle(); return }
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = ZOOM_MS
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener {
            val t = it.animatedValue as Float
            vp = Viewport(from.zoom + (target.zoom - from.zoom) * t, from.x + (target.x - from.x) * t, from.y + (target.y - from.y) * t)
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (zoomAnim !== a) return
                zoomAnim = null
                vp = target
                invalidate(); settle()
            }
        })
        zoomAnim = a
        a.start()
    }

    private var lastFocusX = 0f; private var lastFocusY = 0f

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            if (layout == null) return false
            scaling = true
            zoomAnim?.cancel(); zoomAnim = null
            if (swiping) { swiping = false; if (slideDx != 0f) animateSlide(slideDx, 0f) }
            finishSlide()
            scroller.forceFinished(true); flinging = false
            lastFocusX = d.focusX; lastFocusY = d.focusY
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val l = layout ?: return false
            val c = l.content(page)
            val zoomed = PdfZoom.zoomAt(vp, vp.zoom * d.scaleFactor, d.focusX, d.focusY, c, width, height)
            vp = PdfZoom.pan(zoomed, lastFocusX - d.focusX, lastFocusY - d.focusY, c, width, height)
            lastFocusX = d.focusX; lastFocusY = d.focusY
            marks.moving()
            invalidate()
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            scaling = false
            dragging = false // the remaining finger starts a new drag from where it is
            settle()
        }
    })

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (layout == null) return false
        // C-118 (6): a handle drag, or the finger still down after a long press, belongs to the selection
        if (marks.onTouch(ev)) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                gestures.onTouchEvent(cancel); cancel.recycle()
                velocity?.recycle(); velocity = null
                dragging = false; swiping = false
                stopAutoScroll()
            } else edgeScroll()
            return true
        }
        scaler.onTouchEvent(ev)
        if (!scaling) gestures.onTouchEvent(ev)
        val v = velocity ?: VelocityTracker.obtain().also { velocity = it }
        v.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y; downTime = ev.eventTime
                lastX = ev.x; lastY = ev.y
                dragging = false; swiping = false
                if (flinging) { scroller.forceFinished(true); flinging = false }
                zoomAnim?.let { it.cancel(); zoomAnim = null; settle() }
            }
            MotionEvent.ACTION_POINTER_DOWN -> { lastX = ev.getX(0); lastY = ev.getY(0) }
            MotionEvent.ACTION_MOVE -> if (!scaling && ev.pointerCount == 1) move(ev)
            MotionEvent.ACTION_POINTER_UP -> {
                // the finger that stays: continue from its place, no jump
                val stay = if (ev.actionIndex == 0) 1 else 0
                lastX = ev.getX(stay); lastY = ev.getY(stay)
                downX = lastX; downY = lastY; downTime = ev.eventTime
            }
            MotionEvent.ACTION_UP -> { up(ev, v); v.recycle(); velocity = null }
            MotionEvent.ACTION_CANCEL -> {
                if (swiping && slideDx != 0f) { slideTo = -1; animateSlide(slideDx, 0f) }
                swiping = false; dragging = false
                v.recycle(); velocity = null
                settle()
            }
        }
        return true
    }

    private fun move(ev: MotionEvent) {
        val l = layout ?: return
        val dx = ev.x - lastX; val dy = ev.y - lastY
        lastX = ev.x; lastY = ev.y
        if (!dragging) {
            if (abs(ev.x - downX) < touchSlop && abs(ev.y - downY) < touchSlop) return
            dragging = true
            marks.moving()
            if (slideAnim != null) finishSlide()
            swiping = mode == PdfMode.PAGES && !PdfZoom.isZoomed(vp)
        }
        if (swiping) {
            if (!animated) return // turns on release
            var t = ev.x - downX
            val next = neighbourFor(t)
            if (next == null) t *= EDGE_RESISTANCE // the book's first or last page: it gives a little, then comes back
            slideDx = t.coerceIn(-width.toFloat(), width.toFloat())
            invalidate()
            if (next != null && next !in cache) schedule()
            return
        }
        val before = visible()
        vp = PdfZoom.pan(vp, -dx, -dy, l.content(page), width, height)
        if (visible() != before) { trimTiles(); schedule() }
        invalidate()
    }

    private fun up(ev: MotionEvent, v: VelocityTracker) {
        val l = layout ?: return
        if (!dragging) { settle(); return }
        dragging = false
        v.computeCurrentVelocity(1000)
        if (swiping) {
            swiping = false
            val main = ev.x - downX; val cross = ev.y - downY
            val dt = (ev.eventTime - downTime).coerceAtLeast(1)
            val dpPerMs = v.xVelocity / 1000f / density // the finger's speed as it lifted
            val forward = if (rtl) 1 else -1 // the finger's direction for "next"
            if (!animated) {
                // F-032: a swipe is a turn on release: far enough, or a flick
                val dist = abs(main) / density
                val isSwipe = abs(main) >= DOMINANCE * abs(cross) && (dist >= MIN_DISTANCE_DP || (dist >= FLICK_DISTANCE_DP && dist / dt >= FLICK_SPEED))
                if (isSwipe) turnFromSwipe(if (main * forward > 0) 1 else -1)
                else settle()
                return
            }
            val delta = if (main * forward > 0) 1 else -1
            val toward = abs(main) / density
            val speedToward = dpPerMs * (if (main >= 0) 1 else -1)
            val finishes = (page + delta) in 0 until l.pageCount && abs(main) >= DOMINANCE * abs(cross) && speedToward > -FLICK_SPEED &&
                ((toward >= FLICK_DISTANCE_DP && speedToward >= FLICK_SPEED) || abs(main) >= width / 3f)
            if (finishes) {
                turnStartedAt = SystemClock.uptimeMillis(); turnAnswered = false
                slideTo = page + delta
                animateSlide(slideDx, slideTarget(delta))
            } else {
                slideTo = -1
                if (slideDx != 0f) animateSlide(slideDx, 0f) else settle()
            }
            return
        }
        // a pan: fling on, within the content
        val c = l.content(page).scaled(vp.zoom)
        val maxX = max(c.left, c.right - width); val maxY = max(c.top, c.bottom - height)
        if (abs(v.xVelocity) > MIN_FLING || abs(v.yVelocity) > MIN_FLING) {
            scroller.fling(vp.x.toInt(), vp.y.toInt(), -v.xVelocity.toInt(), -v.yVelocity.toInt(),
                min(c.left, maxX).toInt(), maxX.toInt(), min(c.top, maxY).toInt(), maxY.toInt())
            flinging = true
            postInvalidateOnAnimation()
        } else settle()
    }

    private fun turnFromSwipe(delta: Int) {
        turnStartedAt = SystemClock.uptimeMillis(); turnAnswered = false
        val to = page + delta
        if (to in 0 until (layout?.pageCount ?: 0)) goToPage(to) else settle()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        slideAnim?.let { finishSlide() }
        zoomAnim?.let { it.end() }
        scroller.forceFinished(true); flinging = false
    }

    private fun Viewport.sameY(o: Viewport) = abs(y - o.y) < 0.5f

    companion object {
        /** The EPUB slide's duration (foliate SLIDE_MS). */
        const val SLIDE_MS = 300L
        const val ZOOM_MS = 220L
        /** Space between pages in Scroll mode. */
        const val GAP_DP = 6f
        const val CACHE_SCREENS = 5
        const val POOL = 3
        // F-032 / C-094 swipe numbers (reader-web swipe.ts), in dp and dp/ms
        const val MIN_DISTANCE_DP = 48f
        const val FLICK_DISTANCE_DP = 24f
        const val FLICK_SPEED = 0.3f
        const val DOMINANCE = 1.5f
        const val EDGE_RESISTANCE = 0.25f
        const val MIN_FLING = 400f
        /** The search hit's outline colour: the EPUB reader's (reader.ts SEARCH_COLOR). */
        const val HIT_COLOR = 0xFFFF9800.toInt()
        /** A link takes taps this close to its box, no further (page-turn taps beside it stay taps). */
        const val LINK_SLOP_DP = 2f
        /** C-132 (5): a link's destination lands this far below the screen's top (and right of its left edge, zoomed). */
        const val LINK_MARGIN_DP = 16f
        /** A sliding page is drawn fitted (a turn resets the zoom); never the view's own [vp] object. */
        private val FIT = Viewport()
    }
}
