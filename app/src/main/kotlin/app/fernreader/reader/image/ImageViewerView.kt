package app.fernreader.reader.image

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import app.fernreader.core.pdf.PdfLayout
import app.fernreader.core.pdf.PdfMode
import app.fernreader.core.pdf.PdfSize
import app.fernreader.core.pdf.PdfTile
import app.fernreader.core.pdf.PdfZoom
import app.fernreader.core.pdf.Viewport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * C-120: the full-screen image viewer. The picture fitted to the view on a dark background; pinch and double-tap zoom
 * (to [PdfZoom.DOUBLE_TAP] at the tapped spot, again back to fit) and a drag pans while zoomed — the PDF view's zoom
 * geometry ([PdfLayout] with one page, [PdfZoom]). A tap while fitted, or a drag down far enough or flicked
 * ([FlickClose]), closes it through [onClose].
 *
 * Decoding (off the main thread): the fitted bitmap at the smallest power-of-two subsample that still fills the screen
 * ([ImageSampling.sampleFor]); zoomed past what it holds, the part on screen is decoded from the file with a
 * [BitmapRegionDecoder] at the zoom's subsample when the gesture ends and drawn over it, so it stays sharp and no
 * bitmap is much larger than the view. Formats the region decoder doesn't take (GIF) are shown from the fitted bitmap.
 *
 * Draws only when something changes: a still viewer costs no frames. [release] lets go of every bitmap and the decoder.
 * Main thread only.
 */
class ImageViewerView(context: Context, private val onClose: () -> Unit) : View(context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var bytes: ByteArray? = null
    private var imageW = 0
    private var imageH = 0
    private var base: Bitmap? = null
    private var baseSample = 0
    private var baseJob: Job? = null
    private var region: BitmapRegionDecoder? = null
    private var regionFailed = false
    private class Tile(val spec: PdfTile, val bitmap: Bitmap)
    private var tile: Tile? = null
    private var tileJob: Job? = null
    private var layout: PdfLayout? = null
    private var vp = Viewport()
    private var released = false

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    /** Draws since creation (tests: a still viewer draws nothing). */
    var draws = 0
        private set
    /** The view's zoom (1 = fitted), and the decoded pixels per screen pixel of what is drawn now (tests: sharp). */
    val zoom: Float get() = vp.zoom
    val sharpness: Float get() {
        val l = layout ?: return 0f
        val drawW = l.pageRect(0).width * vp.zoom
        val t = tile?.takeIf { it.spec.zoom == vp.zoom }
        val px = if (t != null) t.bitmap.width * t.spec.drawWidth.toFloat() / t.spec.width else base?.width?.toFloat() ?: 0f
        return min(px, imageW.toFloat()) / min(drawW, imageW.toFloat())
    }
    /** The largest bitmap held, in pixels (tests: no oversized bitmap). */
    val largestBitmapPixels: Int get() = max(base?.let { it.width * it.height } ?: 0, tile?.bitmap?.let { it.width * it.height } ?: 0)
    val shown: Boolean get() = base != null

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setBackgroundColor(0) // the background is drawn in onDraw (it fades while dragged down)
    }

    /** The image file's bytes; decoding starts once the view has a size. A file that doesn't decode closes the viewer. */
    fun setSource(data: ByteArray) {
        if (released) return
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) { Log.w("EPR", "image viewer: not a decodable image"); onClose(); return }
        bytes = data; imageW = o.outWidth; imageH = o.outHeight
        relayout()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { relayout() }

    private fun relayout() {
        if (bytes == null || width == 0 || height == 0) return
        val l = PdfLayout(PdfMode.PAGES, listOf(PdfSize(imageW.toFloat(), imageH.toFloat())), width, height)
        layout = l
        vp = PdfZoom.clamp(Viewport(), l.content(0), width, height)
        dropTile()
        val fit = l.pageRect(0)
        val sample = ImageSampling.sampleFor(imageW, imageH, fit.width.roundToInt(), fit.height.roundToInt())
        if (sample != baseSample || base == null) decodeBase(sample)
        invalidate()
    }

    private fun decodeBase(sample: Int) {
        val data = bytes ?: return
        baseJob?.cancel()
        baseJob = scope.launch {
            val b = withContext(Dispatchers.Default) {
                try {
                    BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
                } catch (e: OutOfMemoryError) { null }
            }
            if (released) return@launch
            if (b == null) { Log.w("EPR", "image viewer: decoding failed"); onClose(); return@launch }
            base?.recycle()
            base = b; baseSample = sample
            invalidate()
        }
    }

    // ---- drawing ----

    /** C-120 flick down: how far the fitted picture follows the finger (px). */
    private var dragY = 0f

    override fun onDraw(canvas: Canvas) {
        draws++
        val a = (FlickClose.backgroundAlpha(dragY, height) * 255).roundToInt()
        canvas.drawARGB(a, 0x0A, 0x0A, 0x0A)
        val l = layout ?: return
        val b = base ?: return
        val r = l.pageRect(0)
        val z = vp.zoom
        dst.set(r.left * z - vp.x, r.top * z - vp.y + dragY, r.right * z - vp.x, r.bottom * z - vp.y + dragY)
        canvas.drawBitmap(b, null, dst, paint)
        val t = tile ?: return
        val k = z / t.spec.zoom
        val left = dst.left; val top = dst.top
        dst.set(left + t.spec.left * k, top + t.spec.top * k, left + (t.spec.left + t.spec.width) * k, top + (t.spec.top + t.spec.height) * k)
        canvas.drawBitmap(t.bitmap, null, dst, paint)
    }

    // ---- tiles ----

    /** At rest: zoomed past what the fitted bitmap holds, the part on screen is decoded sharp; fitted, the tile goes. */
    private fun settle() {
        if (scaling || dragging || flinging || zoomAnim != null) return
        val l = layout ?: return
        val b = base ?: return
        if (!PdfZoom.isZoomed(vp)) { dropTile(); return }
        val spec = l.tile(0, vp) ?: return
        if (!ImageSampling.needsTile(spec.drawWidth, b.width, imageW)) { dropTile(); return }
        if (tile?.spec == spec) return
        val decoder = regionDecoder() ?: return
        val want = ImageSampling.region(spec, imageW, imageH)
        tileJob?.cancel()
        tileJob = scope.launch {
            val bm = withContext(Dispatchers.Default) {
                try {
                    decoder.decodeRegion(Rect(want.left, want.top, want.right, want.bottom), BitmapFactory.Options().apply { inSampleSize = want.sample })
                } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
            }
            if (released || bm == null) return@launch
            if (layout?.tile(0, vp) != spec) { bm.recycle(); return@launch } // moved meanwhile: the next settle decodes
            tile?.bitmap?.recycle()
            tile = Tile(spec, bm)
            invalidate()
        }
    }

    private fun regionDecoder(): BitmapRegionDecoder? {
        region?.let { return it }
        if (regionFailed) return null
        val data = bytes ?: return null
        region = try {
            if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(data, 0, data.size)
            else @Suppress("DEPRECATION") BitmapRegionDecoder.newInstance(data, 0, data.size, false)
        } catch (e: Exception) { null }
        if (region == null) regionFailed = true // GIF and the like: the fitted bitmap is drawn scaled
        return region
    }

    private fun dropTile() {
        tileJob?.cancel(); tileJob = null
        tile?.bitmap?.recycle(); tile = null
    }

    /** Lets go of every bitmap and the decoder; the view does nothing more. */
    fun release() {
        if (released) return
        released = true
        scope.cancel()
        zoomAnim?.cancel(); backAnim?.cancel()
        scroller.forceFinished(true)
        dropTile()
        base?.recycle(); base = null
        region?.recycle(); region = null
        bytes = null
    }

    // ---- touch ----

    private val scroller = OverScroller(context)
    private var flinging = false
    private var velocity: VelocityTracker? = null
    private var downX = 0f; private var downY = 0f
    private var lastX = 0f; private var lastY = 0f
    private var dragging = false
    /** A drag on the fitted picture: it follows the finger up and down, and closes when let go far enough down. */
    private var flicking = false
    private var scaling = false
    private var zoomAnim: ValueAnimator? = null
    private var backAnim: ValueAnimator? = null
    private var lastFocusX = 0f; private var lastFocusY = 0f

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (!PdfZoom.isZoomed(vp)) onClose()
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val l = layout ?: return true
            animateZoom(PdfZoom.doubleTap(vp, e.x, e.y, l.content(0), width, height))
            return true
        }
    })

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            if (layout == null) return false
            scaling = true
            zoomAnim?.cancel(); zoomAnim = null
            scroller.forceFinished(true); flinging = false
            if (flicking) { flicking = false; dragY = 0f }
            lastFocusX = d.focusX; lastFocusY = d.focusY
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val l = layout ?: return false
            val c = l.content(0)
            val zoomed = PdfZoom.zoomAt(vp, vp.zoom * d.scaleFactor, d.focusX, d.focusY, c, width, height)
            vp = PdfZoom.pan(zoomed, lastFocusX - d.focusX, lastFocusY - d.focusY, c, width, height)
            lastFocusX = d.focusX; lastFocusY = d.focusY
            invalidate()
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            scaling = false
            dragging = false // the remaining finger starts a new drag from where it is
            settle()
        }
    })

    private fun animateZoom(target: Viewport) {
        zoomAnim?.cancel()
        val from = vp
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

    /** The fitted picture goes back to its place after a drag that didn't close. */
    private fun animateBack() {
        backAnim?.cancel()
        val a = ValueAnimator.ofFloat(dragY, 0f)
        a.duration = ZOOM_MS
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener { dragY = it.animatedValue as Float; invalidate() }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) { if (backAnim === a) backAnim = null }
        })
        backAnim = a
        a.start()
    }

    override fun computeScroll() {
        if (!flinging) return
        val l = layout ?: return
        if (scroller.computeScrollOffset()) {
            vp = PdfZoom.clamp(Viewport(vp.zoom, scroller.currX.toFloat(), scroller.currY.toFloat()), l.content(0), width, height)
            postInvalidateOnAnimation()
        } else {
            flinging = false
            settle()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        onClose() // accessibility: activating the picture closes it, as a tap does
        return true
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (layout == null) {
            if (ev.actionMasked == MotionEvent.ACTION_UP) onClose() // still decoding: a tap closes
            return true
        }
        scaler.onTouchEvent(ev)
        if (!scaling) gestures.onTouchEvent(ev)
        val v = velocity ?: VelocityTracker.obtain().also { velocity = it }
        v.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y; lastX = ev.x; lastY = ev.y
                dragging = false; flicking = false
                if (flinging) { scroller.forceFinished(true); flinging = false }
                backAnim?.let { it.cancel(); backAnim = null }
                zoomAnim?.let { it.cancel(); zoomAnim = null; settle() }
            }
            MotionEvent.ACTION_POINTER_DOWN -> { lastX = ev.getX(0); lastY = ev.getY(0) }
            MotionEvent.ACTION_MOVE -> if (!scaling && ev.pointerCount == 1) move(ev)
            MotionEvent.ACTION_POINTER_UP -> {
                val stay = if (ev.actionIndex == 0) 1 else 0
                lastX = ev.getX(stay); lastY = ev.getY(stay); downX = lastX; downY = lastY
            }
            MotionEvent.ACTION_UP -> { up(v); v.recycle(); velocity = null }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                if (flicking) { flicking = false; animateBack() }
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
            flicking = !PdfZoom.isZoomed(vp)
        }
        if (flicking) { dragY = ev.y - downY; invalidate(); return }
        vp = PdfZoom.pan(vp, -dx, -dy, l.content(0), width, height)
        invalidate()
    }

    private fun up(v: VelocityTracker) {
        val l = layout ?: return
        if (!dragging) { settle(); return }
        dragging = false
        v.computeCurrentVelocity(1000)
        if (flicking) {
            flicking = false
            if (FlickClose.closes(dragY, v.yVelocity, height, density)) onClose() else animateBack()
            return
        }
        val c = l.content(0).scaled(vp.zoom)
        val maxX = max(c.left, c.right - width); val maxY = max(c.top, c.bottom - height)
        if (abs(v.xVelocity) > MIN_FLING || abs(v.yVelocity) > MIN_FLING) {
            scroller.fling(vp.x.toInt(), vp.y.toInt(), -v.xVelocity.toInt(), -v.yVelocity.toInt(),
                min(c.left, maxX).toInt(), maxX.toInt(), min(c.top, maxY).toInt(), maxY.toInt())
            flinging = true
            postInvalidateOnAnimation()
        } else settle()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        release()
    }

    companion object {
        const val ZOOM_MS = 220L
        const val MIN_FLING = 400f
    }
}
