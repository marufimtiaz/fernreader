package app.fernreader.core.pdf

import kotlin.math.min

/**
 * C-132 (5): where an internal link points: its [page] and the destination's view (PDF 32000 12.3.2.2), in PDF points of
 * that page with the origin at its top-left and y down (as [PdfRect]). A coordinate the destination leaves out (null in
 * the file: "keep the current one") is null here.
 *
 * - [Kind.XYZ]: the point ([left], [top]) at the window's top-left, at [zoom] (null or 0: unchanged).
 * - [Kind.FIT] / [Kind.FIT_B]: the whole page (its bounding box).
 * - [Kind.FIT_H] / [Kind.FIT_BH]: the page's width, [top] at the window's top.
 * - [Kind.FIT_V] / [Kind.FIT_BV]: the page's height, [left] at the window's left.
 * - [Kind.FIT_R]: the rectangle [left], [top], [right], [bottom] fitted into the window.
 */
data class PdfDest(
    val page: Int,
    val kind: Kind,
    val left: Float? = null,
    val top: Float? = null,
    val right: Float? = null,
    val bottom: Float? = null,
    val zoom: Float? = null,
) {
    enum class Kind { UNKNOWN, XYZ, FIT, FIT_H, FIT_V, FIT_R, FIT_B, FIT_BH, FIT_BV }

    companion object {
        /**
         * The destination as PDFium reports it: `FPDFDest_GetView`'s [view] (PDFDEST_VIEW_*, 0..8) and [params] (up to
         * four), and for XYZ `FPDFDest_GetLocationInPage`'s values, all in PDF user space (origin bottom-left, y up) of a
         * page [pageHeight] points high. PDFium writes 0 for a parameter the file leaves null; a 0 top for FitH/FitBH
         * (the page's bottom edge) is taken as "not given", the only reading that makes a sensible link target.
         */
        fun fromPdfium(
            page: Int, view: Int, params: FloatArray, pageHeight: Float,
            hasX: Boolean = false, hasY: Boolean = false, hasZoom: Boolean = false, x: Float = 0f, y: Float = 0f, zoom: Float = 0f,
        ): PdfDest {
            fun p(i: Int): Float? = params.getOrNull(i)
            fun flip(v: Float?) = v?.let { pageHeight - it }
            return when (view) {
                1 -> PdfDest(page, Kind.XYZ, left = x.takeIf { hasX }, top = flip(y.takeIf { hasY }), zoom = zoom.takeIf { hasZoom && it > 0f })
                2 -> PdfDest(page, Kind.FIT)
                3 -> PdfDest(page, Kind.FIT_H, top = flip(p(0)?.takeIf { it > 0f }))
                4 -> PdfDest(page, Kind.FIT_V, left = p(0))
                5 -> {
                    val l = p(0); val b = p(1); val r = p(2); val t = p(3)
                    if (l == null || b == null || r == null || t == null || r == l || t == b) PdfDest(page, Kind.FIT)
                    else PdfDest(page, Kind.FIT_R, left = min(l, r), top = pageHeight - maxOf(t, b), right = maxOf(l, r), bottom = pageHeight - min(t, b))
                }
                6 -> PdfDest(page, Kind.FIT_B)
                7 -> PdfDest(page, Kind.FIT_BH, top = flip(p(0)?.takeIf { it > 0f }))
                8 -> PdfDest(page, Kind.FIT_BV, left = p(0))
                else -> PdfDest(page, Kind.UNKNOWN)
            }
        }
    }
}

/**
 * C-132 (5): where the view goes for a followed link: the destination's point near the top of the screen, not the page's
 * top. Zoom (the owner asked for it "kept sensible"):
 *
 * - XYZ (by far the most common, and what "unknown" views get): the reader's zoom is kept. The destination's own zoom is
 *   not used: it is relative to the page's real size (100 % = 72 dpi), which has no fixed relation to this reader's zoom
 *   (1 = the page fitted), so honouring it would zoom in or out by an amount that depends on the phone; most files leave
 *   it null ("keep") anyway.
 * - Fit, FitB, FitH, FitBH, FitV, FitBV: the page fitted (zoom 1): these views name the page's (or its width's) fit,
 *   which zoom 1 is on a phone (Pages: the page fitted; Scroll: the width fitted).
 * - FitR: zoomed so that the rectangle fills the screen (clamped to [PdfZoom.MIN]..[PdfZoom.MAX]), centred on it.
 *
 * Pages mode at zoom 1 shows the whole page, so the destination is on screen wherever it is on the page; zoomed (and in
 * Scroll mode) the view moves so that the destination's top is [margin] px below the screen's top and, when the zoom
 * leaves room to pan sideways, its left [margin] px from the left edge. Everything is clamped to the content, so a point
 * near the end of the document lands as close to the top as the content allows.
 */
object PdfLinkView {
    /** The viewport and the page (for Pages mode) that show [dest], from viewport [current]. */
    fun viewport(layout: PdfLayout, current: Viewport, dest: PdfDest, margin: Float): Pair<Viewport, Int> {
        if (layout.pageCount == 0) return current to 0
        val p = dest.page.coerceIn(0, layout.pageCount - 1)
        val r = layout.pageRect(p)
        val s = layout.sizes[p]
        val kx = if (s.width > 0f) r.width / s.width else 0f
        val ky = if (s.height > 0f) r.height / s.height else 0f
        val w = layout.viewWidth; val h = layout.viewHeight
        val content = layout.content(p)
        if (dest.kind == PdfDest.Kind.FIT_R && dest.left != null && dest.top != null && dest.right != null && dest.bottom != null) {
            val bw = (dest.right - dest.left) * kx; val bh = (dest.bottom - dest.top) * ky
            val z = if (bw > 0f && bh > 0f) min(w / bw, h / bh).coerceIn(PdfZoom.MIN, PdfZoom.MAX) else current.zoom
            val cx = r.left + (dest.left + dest.right) / 2f * kx; val cy = r.top + (dest.top + dest.bottom) / 2f * ky
            return PdfZoom.clamp(Viewport(z, cx * z - w / 2f, cy * z - h / 2f), content, w, h) to p
        }
        val z = when (dest.kind) {
            PdfDest.Kind.XYZ, PdfDest.Kind.UNKNOWN -> current.zoom
            else -> PdfZoom.MIN
        }.coerceIn(PdfZoom.MIN, PdfZoom.MAX)
        val y = dest.top?.let { (r.top + it * ky) * z - margin } ?: (r.top * z)
        val x = dest.left?.let { (r.left + it * kx) * z - margin } ?: current.x / current.zoom * z
        return PdfZoom.clamp(Viewport(z, x, y), content, w, h) to p
    }
}

/**
 * C-132 (6): the speed of the edge auto-scroll while a selection is dragged in Scroll mode: zero outside the edge zones,
 * proportional to how far the finger (or the selection's moving end) is into a zone of [zone] px at the top or bottom of
 * the scrolled area [top]..[bottom], up to [maxSpeed] (px per second) at the edge and beyond it. Negative: up (towards
 * the start), positive: down. The web reader has the same rule in TypeScript (reader-web autoscroll.ts).
 */
object EdgeScroll {
    /** The zone's depth, in dp (density-independent px). */
    const val ZONE_DP = 48f
    /** The speed at the very edge (and past it), in dp per second: about a phone screen's height in half a second. */
    const val MAX_DP_PER_S = 1500f

    fun speed(y: Float, top: Float, bottom: Float, zone: Float, maxSpeed: Float): Float {
        if (zone <= 0f || bottom - top <= 2 * zone) return 0f
        return when {
            y < top + zone -> -maxSpeed * ((top + zone - y) / zone).coerceAtMost(1f)
            y > bottom - zone -> maxSpeed * ((y - (bottom - zone)) / zone).coerceAtMost(1f)
            else -> 0f
        }
    }
}
