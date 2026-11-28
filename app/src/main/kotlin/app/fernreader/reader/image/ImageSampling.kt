package app.fernreader.reader.image

import app.fernreader.core.pdf.PdfTile
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * C-120: how much of a book image the viewer decodes. The fitted picture is decoded at the smallest power-of-two
 * subsample that still has at least the screen's pixels; zoomed in, only the part on screen is decoded, at the
 * subsample its zoom needs (a [PdfTile] from the PDF view's geometry), so no bitmap is ever much larger than the view.
 */
object ImageSampling {
    /** Images whose file is larger than this are not opened (the encoded bytes are held while the viewer shows). */
    const val MAX_BYTES = 48 * 1024 * 1024

    /** The largest power of two n with [srcW] / n >= [needW] and [srcH] / n >= [needH] (1 when the source is smaller). */
    fun sampleFor(srcW: Int, srcH: Int, needW: Int, needH: Int): Int {
        if (needW <= 0 || needH <= 0) return 1
        val k = min(srcW.toFloat() / needW, srcH.toFloat() / needH)
        var n = 1
        while (n * 2 <= k) n *= 2
        return n
    }

    /** A part of the image in its own pixels ([left]..[right], [top]..[bottom]), decoded at subsample [sample]. */
    data class Region(val left: Int, val top: Int, val right: Int, val bottom: Int, val sample: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /** The image part a viewport [tile] shows (the image drawn at [PdfTile.drawWidth] x [PdfTile.drawHeight]). */
    fun region(tile: PdfTile, imageW: Int, imageH: Int): Region {
        val sx = imageW.toFloat() / tile.drawWidth
        val sy = imageH.toFloat() / tile.drawHeight
        val l = floor(tile.left * sx).toInt().coerceIn(0, imageW - 1)
        val t = floor(tile.top * sy).toInt().coerceIn(0, imageH - 1)
        val r = ceil((tile.left + tile.width) * sx).toInt().coerceIn(l + 1, imageW)
        val b = ceil((tile.top + tile.height) * sy).toInt().coerceIn(t + 1, imageH)
        return Region(l, t, r, b, sampleFor(r - l, b - t, tile.width, tile.height))
    }

    /**
     * Whether the picture drawn [drawWidth] px wide needs a sharper tile than the fitted bitmap ([baseWidth] px wide,
     * decoded from an image [imageWidth] px wide): only when the bitmap is a subsample and is being stretched.
     */
    fun needsTile(drawWidth: Int, baseWidth: Int, imageWidth: Int): Boolean =
        baseWidth < imageWidth && drawWidth > baseWidth * 1.05f
}

/** C-120: a vertical drag on the fitted picture closes the viewer when it went down far enough or was flicked down. */
object FlickClose {
    /** A drag down by this fraction of the view's height closes, however slow. */
    const val DISTANCE_FRACTION = 0.2f
    /** A flick down at least this fast (dp/s) closes once it moved [FLICK_MIN_DP]. */
    const val FLICK_DP_PER_S = 800f
    const val FLICK_MIN_DP = 24f

    /** [dy] the drag (px, down positive), [vy] the finger's speed as it lifted (px/s), [height] the view's (px). */
    fun closes(dy: Float, vy: Float, height: Int, density: Float): Boolean =
        dy > 0 && (dy >= height * DISTANCE_FRACTION || (vy / density >= FLICK_DP_PER_S && dy / density >= FLICK_MIN_DP))

    /** How dark the background stays while dragged by [dy] (1 at rest, fading towards 0.4 at a third of the height). */
    fun backgroundAlpha(dy: Float, height: Int): Float = 1f - 0.6f * (kotlin.math.abs(dy) / max(1, height / 3)).coerceIn(0f, 1f)
}
