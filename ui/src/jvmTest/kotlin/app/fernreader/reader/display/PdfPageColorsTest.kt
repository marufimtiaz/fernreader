package app.fernreader.reader.display

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** C-118 (4), C-110: the PDF page's colour matrices. */
class PdfPageColorsTest {
    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()
    private fun hex(c: Int) = "#%06X".format(c and 0xFFFFFF)
    private fun r(c: Int) = (c shr 16) and 0xFF
    private fun g(c: Int) = (c shr 8) and 0xFF
    private fun b(c: Int) = c and 0xFF
    private fun of(theme: String, c: Int, dim: Double = 1.0) = hex(PdfPageColors.apply(PdfPageColors.matrix(theme, dim), c))

    @Test fun light_is_the_page_as_is() {
        assertNull(PdfPageColors.matrix("light"))
        assertNull(PdfPageColors.matrix("light", 1.0))
        for (c in listOf(white, black, 0xFF1A4D33.toInt(), 0xFFFF0000.toInt())) assertEquals(hex(c), of("light", c))
    }

    @Test fun black_maps_white_paper_to_true_black_and_black_text_to_the_light_text_colour() {
        assertEquals("#000000", of("black", white))
        assertEquals(hex(0xFFC4C0B8.toInt()), of("black", black))
        assertEquals("#000000", hex(PdfPageColors.surround("black")))
        assertEquals(0xFF, (PdfPageColors.apply(PdfPageColors.matrix("black"), white) ushr 24), "opaque")
    }

    @Test fun dark_maps_paper_and_text_onto_the_dark_theme() {
        assertEquals("#212427", of("dark", white))
        assertEquals("#DAD6CE", of("dark", black))
    }

    @Test fun dark_themes_invert_lightness_but_keep_hues() {
        for (t in listOf("dark", "black")) {
            val m = PdfPageColors.matrix(t)
            val blue = PdfPageColors.apply(m, 0xFF2040C0.toInt())
            assertTrue(b(blue) > r(blue) && b(blue) > g(blue), "$t: a blue stays blue: ${hex(blue)}")
            val red = PdfPageColors.apply(m, 0xFFC02020.toInt())
            assertTrue(r(red) > g(red) && r(red) > b(red), "$t: a red stays red: ${hex(red)}")
            // a dark colour comes out light, a light one dark
            val darkGreen = PdfPageColors.apply(m, 0xFF1A4D33.toInt())
            val lightGreen = PdfPageColors.apply(m, 0xFFC8F0D8.toInt())
            assertTrue(g(darkGreen) > g(lightGreen), "$t: lightness inverted: ${hex(darkGreen)} vs ${hex(lightGreen)}")
            assertTrue(g(darkGreen) >= r(darkGreen) && g(darkGreen) >= b(darkGreen), "$t: the green stays green: ${hex(darkGreen)}")
            // greys stay grey (no colour cast beyond the theme's own)
            val grey = PdfPageColors.apply(m, 0xFF808080.toInt())
            assertTrue(maxOf(r(grey), g(grey), b(grey)) - minOf(r(grey), g(grey), b(grey)) <= 12, "$t grey ${hex(grey)}")
        }
    }

    @Test fun sepia_tints_paper_and_text() {
        assertEquals("#F4E9D3", of("warm", white))
        assertEquals("#3A2E21", of("warm", black))
        val mid = PdfPageColors.apply(PdfPageColors.matrix("warm"), 0xFF808080.toInt())
        assertTrue(r(mid) > g(mid) && g(mid) > b(mid), "a warm mid-tone: ${hex(mid)}")
    }

    @Test fun extra_dim_scales_every_theme_and_black_stays_black() {
        assertEquals("#808080", of("light", white, 0.5)) // 127.5 rounds up
        assertEquals("#000000", of("light", black, 0.5))
        assertEquals("#000000", of("black", white, 0.3))
        assertEquals(hex(0xFF3B3A37.toInt()), of("black", black, 0.3)) // C4C0B8 x 0.3
        assertEquals(hex(0xFF625D54.toInt()), of("warm", white, 0.4)) // F4E9D3 x 0.4
        assertEquals("#0D0E10", of("dark", white, 0.4)) // 212427 x 0.4
        // the strongest level is 15 %; 1 and above is off
        assertEquals(of("light", white, 0.15), of("light", white, 0.05))
        assertNull(PdfPageColors.matrix("light", 1.2))
        assertEquals(of("black", black), of("black", black, 1.0))
        // the surround dims with the page
        assertEquals("#646463", hex(PdfPageColors.surround("light", 0.4))) // FBFAF7 x 0.4
        assertEquals("#FBFAF7", hex(PdfPageColors.surround("light")))
        for (t in listOf("dark", "black", "warm")) for (d in listOf(1.0, 0.4)) assertEquals(of(t, white, d), hex(PdfPageColors.surround(t, d)), "$t $d")
    }
    /** C-118 (6): highlights keep their swatch colour on every theme (not inverted), 0.3 / 0.4 opacity as in EPUB, dimmed with the page. */
    @Test fun highlight_colours_stay_recognizable_on_dark_themes_and_dim_with_the_page() {
        val yellow = 0xFFFDD835.toInt()
        assertEquals(0x4DFDD835, PdfPageColors.mark(yellow, "light"))
        assertEquals(0x4DFDD835, PdfPageColors.mark(yellow, "warm"))
        assertEquals(0x66FDD835, PdfPageColors.mark(yellow, "dark"), "the same hue, a little stronger")
        assertEquals(0x66FDD835, PdfPageColors.mark(yellow, "black"))
        assertEquals(0xFFFDD835.toInt(), PdfPageColors.mark(yellow, "dark", underline = true), "underlines are opaque")
        val dimmed = PdfPageColors.mark(yellow, "dark", 0.5)
        assertEquals(0x66, dimmed ushr 24)
        assertEquals("#7F6C1B", hex(dimmed or (0xFF shl 24))) // FD D8 35 x 0.5
        assertEquals(PdfPageColors.mark(yellow, "light", 0.15), PdfPageColors.mark(yellow, "light", 0.01), "the strongest dim is 15 %")
    }
}
