package spike.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/**
 * SPIKE viewer: one page fitted to the width, neighbours pre-rendered, tap left/right to turn, double-tap or pinch to
 * zoom (the screen-fit bitmap is scaled at once, then a viewport tile at the zoom is rendered and drawn over it), drag to
 * pan, long-press to select ~40 chars (rects from the engine). Draws only on invalidate: nothing while a page is still.
 * Volume keys are not handled; "theme" cycles with a three-finger tap: light, inverted (Dark), sepia.
 */
class PageView(ctx: Context) : View(ctx) {
    private var engine: Engine? = null
    private lateinit var bg: Handler
    private var log: (String) -> Unit = {}
    private var index = 0
    private val cache = HashMap<Int, Bitmap>()
    private var static: Bitmap? = null
    private var drawW = 0; private var drawH = 0
    private var zoom = 1f; private var panX = 0f; private var panY = 0f
    private var tile: Bitmap? = null; private var tileKey: String? = null
    private var tileRect = RectF()
    private var selection: List<RectF> = emptyList()
    private var turnAt = 0L
    private var theme = 0
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val selPaint = Paint().apply { color = 0x553399FF }

    fun showStatic(b: Bitmap) { static = b; invalidate() }

    fun attach(e: Engine, handler: Handler, out: (String) -> Unit) {
        engine = e; bg = handler; log = out
        val (pw, ph) = e.pageSize(0)
        drawW = width; drawH = (width.toLong() * ph / pw).toInt()
        ensure(0) { invalidate(); prefetch() }
    }

    private fun ensure(i: Int, then: () -> Unit) {
        val e = engine ?: return
        if (i < 0 || i >= e.pageCount) return
        if (cache.containsKey(i)) { then(); return }
        bg.post {
            val b = Bitmap.createBitmap(drawW, drawH, Bitmap.Config.ARGB_8888)
            val t = SystemClock.uptimeMillis(); e.render(i, b, 0, 0, drawW, drawH)
            val ms = SystemClock.uptimeMillis() - t
            post { cache[i] = b; log("render p$i ${ms}ms"); then() }
        }
    }

    /** Keep only the visible page and its neighbours. */
    private fun prefetch() {
        cache.keys.filter { it !in index - 1..index + 1 }.forEach { cache.remove(it)?.recycle() }
        ensure(index + 1) {}; ensure(index - 1) {}
    }

    private fun turn(d: Int) {
        val e = engine ?: return
        val to = (index + d).coerceIn(0, e.pageCount - 1)
        if (to == index) return
        index = to; zoom = 1f; panX = 0f; panY = 0f; tile = null; tileKey = null; selection = emptyList()
        turnAt = SystemClock.uptimeMillis()
        ensure(index) { invalidate(); prefetch() }
    }

    private val top get() = ((height - drawH) / 2).coerceAtLeast(0).toFloat()

    override fun onDraw(c: Canvas) {
        c.drawColor(if (theme == 1) Color.BLACK else Color.WHITE)
        static?.let { c.drawBitmap(it, 0f, top, paint); return }
        val b = cache[index] ?: return
        paint.colorFilter = filter()
        c.save()
        c.translate(-panX, -panY + top * zoom)
        c.scale(zoom, zoom)
        c.drawBitmap(b, 0f, 0f, paint)
        c.restore()
        tile?.let { c.drawBitmap(it, tileRect.left - panX, tileRect.top - panY + top * zoom, paint) }
        if (selection.isNotEmpty()) {
            c.save(); c.translate(-panX, -panY + top * zoom); c.scale(zoom, zoom)
            selection.forEach { c.drawRect(it, selPaint) }; c.restore()
        }
        if (turnAt != 0L) { val t = turnAt; turnAt = 0; post { log("turn tap->draw ${SystemClock.uptimeMillis() - t}ms") } }
    }

    /** Dark = inverted colours, Sepia = a tint, both as a paint colour filter on the page bitmap (no re-render). */
    private fun filter(): ColorMatrixColorFilter? = when (theme) {
        1 -> ColorMatrixColorFilter(ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f)))
        2 -> ColorMatrixColorFilter(ColorMatrix(floatArrayOf(0.98f, 0f, 0f, 0f, 0f, 0f, 0.92f, 0f, 0f, 0f, 0f, 0f, 0.78f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)))
        else -> null
    }

    /** Render what the screen shows of the zoomed page as one screen-sized tile (no full-page bitmap at the zoom). */
    private fun renderTile() {
        val e = engine ?: return
        if (zoom <= 1.01f) { tile = null; invalidate(); return }
        val zw = (drawW * zoom).toInt(); val zh = (drawH * zoom).toInt()
        val left = panX.toInt().coerceIn(0, (zw - width).coerceAtLeast(0))
        val topPx = (panY - top * zoom).toInt().coerceIn(0, (zh - height).coerceAtLeast(0))
        val key = "$index/$zoom/$left/$topPx"; tileKey = key
        val i = index
        bg.post {
            if (tileKey != key) return@post
            val b = Bitmap.createBitmap(width.coerceAtMost(zw), height.coerceAtMost(zh), Bitmap.Config.ARGB_8888)
            val t = SystemClock.uptimeMillis(); e.render(i, b, left, topPx, zw, zh)
            val ms = SystemClock.uptimeMillis() - t
            post {
                if (tileKey != key) { b.recycle(); return@post }
                tile = b; tileRect = RectF(left.toFloat(), topPx.toFloat(), (left + b.width).toFloat(), (topPx + b.height).toFloat())
                log("tile zoom=%.2f %dms".format(zoom, ms)); invalidate()
            }
        }
    }

    private fun clampPan() {
        panX = panX.coerceIn(0f, (drawW * zoom - width).coerceAtLeast(0f))
        panY = panY.coerceIn(0f, (drawH * zoom + top * zoom * 2 - height).coerceAtLeast(0f))
    }

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(ev: MotionEvent): Boolean {
            if (zoom > 1.01f) return true
            when { ev.x < width / 3f -> turn(-1); ev.x > width * 2 / 3f -> turn(1) }
            return true
        }
        override fun onDoubleTap(ev: MotionEvent): Boolean {
            if (zoom > 1.01f) { zoom = 1f; panX = 0f; panY = 0f } else { zoom = 2.5f; panX = ev.x * 1.5f; panY = ev.y * 1.5f; clampPan() }
            tile = null; invalidate(); renderTile(); return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (zoom <= 1.01f) return false
            panX += dx; panY += dy; clampPan(); tile = null; invalidate(); return true
        }
        override fun onLongPress(ev: MotionEvent) {
            val e = engine ?: return
            val x = ((ev.x + panX) / zoom).toInt(); val y = ((ev.y + panY) / zoom - top).toInt()
            val i = index
            bg.post {
                val t = SystemClock.uptimeMillis()
                val c = e.charAtDevice(i, x, y, drawW, drawH)
                val rects = if (c >= 0) e.selectionRects(i, c, 40, drawW, drawH) ?: emptyList() else emptyList()
                val ms = SystemClock.uptimeMillis() - t
                post { selection = rects; log("select char=$c rects=${rects.size} ${ms}ms"); invalidate() }
            }
        }
    })
    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val nz = (zoom * d.scaleFactor).coerceIn(1f, 5f)
            panX = (panX + d.focusX) * nz / zoom - d.focusX; panY = (panY + d.focusY) * nz / zoom - d.focusY
            zoom = nz; clampPan(); tile = null; invalidate(); return true
        }
        override fun onScaleEnd(d: ScaleGestureDetector) = renderTile()
    })

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN && ev.pointerCount == 3) { theme = (theme + 1) % 3; invalidate(); return true }
        scaler.onTouchEvent(ev)
        if (!scaler.isInProgress) gestures.onTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP && zoom > 1.01f && tile == null) renderTile()
        return true
    }
}
