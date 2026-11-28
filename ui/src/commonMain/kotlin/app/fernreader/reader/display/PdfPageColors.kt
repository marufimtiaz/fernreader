package app.fernreader.reader.display

import androidx.compose.ui.graphics.Color
import kotlin.math.roundToInt

/**
 * C-118 (4), C-110 / ADR 0002 part 3: how a PDF page's rendered bitmap is recoloured for the reading theme and Extra dim,
 * as one 4x5 colour matrix applied when the bitmap is drawn (Android's `ColorMatrix` layout: rows R, G, B, A; columns
 * r, g, b, a, offset; offsets in 0..255). A theme or dim change only swaps the matrix: the page is not rendered again.
 *
 * - Light: the page as is (identity; null when not dimmed: no filter at all).
 * - Dark and Black: lightness inverted with the hues kept ([INVERT_KEEP_HUE]: plain inversion, then the hue turned back
 *   by 180°, so a blue figure stays blue and a photo does not look like a negative), then the black..white range mapped
 *   onto the theme's paper..text: white paper becomes the theme's paper (Black: exactly #000, OLED pixels off), black
 *   text the theme's text colour.
 * - Sepia (Warm): black..white mapped onto the theme's text..paper per channel, a tint that keeps light and dark.
 * - Extra dim: every channel times [dim] (offsets too), as the EPUB page's brightness filter: black stays black.
 *
 * All of it composes into one matrix, so the draw-time cost is the same for every theme.
 */
object PdfPageColors {
    /** The matrix for [theme] ("light" | "dark" | "black" | "warm", as the reader sends it) and [dim] (1 = off); null: draw as is. */
    fun matrix(theme: String, dim: Double = 1.0): FloatArray? {
        val f = if (dim.isNaN() || dim >= 1.0) 1f else dim.coerceAtLeast(DIM_MIN).toFloat()
        val base = when (theme) {
            "dark" -> inverted(ReadingTheme.Dark)
            "black" -> inverted(ReadingTheme.Black)
            "warm" -> range(ReadingTheme.Warm.text, ReadingTheme.Warm.background)
            else -> if (f == 1f) return null else IDENTITY.copyOf()
        }
        if (f != 1f) for (row in 0 until 3) for (col in 0 until 5) base[row * 5 + col] *= f
        return base
    }

    /** The colour [m] makes of opaque [argb] (as the GPU does it: each channel clamped to 0..255). Tests. */
    fun apply(m: FloatArray?, argb: Int): Int {
        if (m == null) return argb
        val r = (argb shr 16) and 0xFF; val g = (argb shr 8) and 0xFF; val b = argb and 0xFF; val a = (argb ushr 24) and 0xFF
        fun ch(row: Int): Int {
            val v = m[row * 5] * r + m[row * 5 + 1] * g + m[row * 5 + 2] * b + m[row * 5 + 3] * a + m[row * 5 + 4]
            return v.roundToInt().coerceIn(0, 255)
        }
        return (ch(3) shl 24) or (ch(0) shl 16) or (ch(1) shl 8) or ch(2)
    }

    /**
     * The colour around and between the pages: the theme's paper, dimmed like the page (for Dark, Black and Warm the
     * colour white paper becomes; Light keeps its own paper around the white page, as the strips around the reader).
     */
    fun surround(theme: String, dim: Double = 1.0): Int {
        val t = when (theme) { "dark" -> ReadingTheme.Dark; "black" -> ReadingTheme.Black; "warm" -> ReadingTheme.Warm; else -> ReadingTheme.Light }
        val c = t.background
        val argb = (0xFF shl 24) or ((c.red * 255f).roundToInt() shl 16) or ((c.green * 255f).roundToInt() shl 8) or (c.blue * 255f).roundToInt()
        val f = if (dim.isNaN() || dim >= 1.0) return argb else dim.coerceAtLeast(DIM_MIN).toFloat()
        return apply(floatArrayOf(f, 0f, 0f, 0f, 0f, 0f, f, 0f, 0f, 0f, 0f, 0f, f, 0f, 0f, 0f, 0f, 0f, 1f, 0f), argb)
    }

    /** Lightness inverted, hues kept, then 0..255 onto [t]'s paper..text. */
    private fun inverted(t: ReadingTheme): FloatArray {
        // invert-keep-hue: x' = 255 - H x (H the 180° hue rotation; its rows sum to 1, so grey stays grey)
        val inv = FloatArray(20)
        for (row in 0 until 3) {
            for (col in 0 until 3) inv[row * 5 + col] = -HUE_180[row * 3 + col]
            inv[row * 5 + 4] = 255f
        }
        inv[18] = 1f
        // then black (inverted white paper) onto the paper, white (inverted black text) onto the text
        return concat(range(t.background, t.text), inv)
    }

    /** Per channel, 0 onto [low] and 255 onto [high]. */
    private fun range(low: Color, high: Color): FloatArray {
        val lo = floatArrayOf(low.red, low.green, low.blue).map { it * 255f }
        val hi = floatArrayOf(high.red, high.green, high.blue).map { it * 255f }
        val m = FloatArray(20)
        for (i in 0 until 3) { m[i * 5 + i] = (hi[i] - lo[i]) / 255f; m[i * 5 + 4] = lo[i] }
        m[18] = 1f
        return m
    }

    /**
     * C-118 (6) / F-061: the colour a user highlight or underline is drawn in over the page, as the EPUB reader draws it:
     * the swatch colour [argb] itself (not run through the page's matrix, so yellow stays yellow on Dark and Black), at
     * 0.3 opacity for a highlight (0.4 on the dark themes, reader.ts) and opaque for an underline, dimmed with the page
     * by Extra dim (C-110: the frame's brightness filter covers the EPUB overlayer too).
     */
    fun mark(argb: Int, theme: String, dim: Double = 1.0, underline: Boolean = false): Int {
        val f = if (dim.isNaN() || dim >= 1.0) 1.0 else dim.coerceAtLeast(DIM_MIN)
        val alpha = if (underline) 255 else if (theme == "dark" || theme == "black") 102 else 77 // 0.4, 0.3
        fun ch(shift: Int) = (((argb shr shift) and 0xFF) * f).roundToInt().coerceIn(0, 255)
        return (alpha shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** [a] after [b] (as ColorMatrix.setConcat(a, b)). */
    private fun concat(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(20)
        for (i in 0 until 4) {
            for (j in 0 until 4) {
                var s = 0f
                for (k in 0 until 4) s += a[i * 5 + k] * b[k * 5 + j]
                out[i * 5 + j] = s
            }
            var o = a[i * 5 + 4]
            for (k in 0 until 4) o += a[i * 5 + k] * b[k * 5 + 4]
            out[i * 5 + 4] = o
        }
        return out
    }

    /** C-110's strongest dim. */
    private const val DIM_MIN = 0.15

    private val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)

    /** The 180° hue rotation (the luminance-preserving one of SVG's feColorMatrix hueRotate, cos -1, sin 0). */
    private val HUE_180 = floatArrayOf(
        -0.574f, 1.430f, 0.144f,
        0.426f, 0.430f, 0.144f,
        0.426f, 1.430f, -0.856f,
    )
}
