package app.fernreader.reader.image

import app.fernreader.core.pdf.PdfLayout
import app.fernreader.core.pdf.PdfMode
import app.fernreader.core.pdf.PdfSize
import app.fernreader.core.pdf.PdfZoom
import app.fernreader.core.pdf.Viewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageSamplingTest {
    @Test fun the_fitted_picture_keeps_at_least_the_screen_pixels_and_never_two_times_more() {
        assertEquals(4, ImageSampling.sampleFor(8000, 6000, 1080, 810)) // 2000 x 1500 ≥ 1080 x 810
        assertEquals(1, ImageSampling.sampleFor(600, 400, 1080, 720)) // smaller than the screen: whole
        assertEquals(2, ImageSampling.sampleFor(2160, 1440, 1080, 720)) // exactly twice
        assertEquals(1, ImageSampling.sampleFor(2159, 1440, 1080, 720))
        for ((w, h) in listOf(8000 to 6000, 3000 to 9000, 1200 to 1200)) {
            val n = ImageSampling.sampleFor(w, h, 1080, 2000)
            assertTrue(w / n >= 1080 || h / n >= 2000 || n == 1)
            assertTrue(n == 1 || (w / (n * 2) < 1080 || h / (n * 2) < 2000))
        }
    }

    @Test fun a_zoomed_tile_decodes_only_the_part_on_screen_at_the_resolution_its_zoom_needs() {
        val img = 8000 to 6000
        val l = PdfLayout(PdfMode.PAGES, listOf(PdfSize(img.first.toFloat(), img.second.toFloat())), 1080, 2000)
        val fit = l.content(0)
        val v = PdfZoom.zoomAt(Viewport(), 4f, 540f, 1000f, fit, 1080, 2000)
        val tile = l.tile(0, v)!!
        val r = ImageSampling.region(tile, img.first, img.second)
        // At zoom 4 the 8000 px picture is drawn 4320 px wide: a quarter of it shows, 2000 image px for 1080 screen px.
        assertEquals(4320, tile.drawWidth)
        assertEquals(2000.0, r.width.toDouble(), 3.0)
        assertEquals(1, r.sample)
        assertTrue("decoded tile ${r.width / r.sample} px wide", r.width / r.sample <= 2 * 1080)
        assertTrue(r.left >= 0 && r.right <= img.first && r.top >= 0 && r.bottom <= img.second)
        // At zoom 2 the needed resolution halves: a 2x subsample of a larger part.
        val r2 = ImageSampling.region(l.tile(0, PdfZoom.zoomAt(Viewport(), 2f, 540f, 1000f, fit, 1080, 2000))!!, img.first, img.second)
        assertTrue(r2.width / r2.sample >= 1080 && r2.width / r2.sample <= 2 * 1080)
    }

    @Test fun a_tile_is_needed_only_when_the_fitted_bitmap_is_a_stretched_subsample() {
        assertTrue(ImageSampling.needsTile(drawWidth = 4000, baseWidth = 2000, imageWidth = 8000))
        assertFalse(ImageSampling.needsTile(drawWidth = 2050, baseWidth = 2000, imageWidth = 8000))
        assertFalse(ImageSampling.needsTile(drawWidth = 4000, baseWidth = 600, imageWidth = 600)) // the whole image already
    }

    @Test fun a_drag_down_closes_when_far_enough_or_flicked_and_never_upwards() {
        val d = 2.75f
        assertTrue(FlickClose.closes(dy = 450f, vy = 0f, height = 2000, density = d))
        assertFalse(FlickClose.closes(dy = 300f, vy = 100f, height = 2000, density = d))
        assertTrue(FlickClose.closes(dy = 120f, vy = 3000f, height = 2000, density = d))
        assertFalse(FlickClose.closes(dy = 30f, vy = 3000f, height = 2000, density = d)) // a twitch
        assertFalse(FlickClose.closes(dy = -800f, vy = -5000f, height = 2000, density = d))
        assertEquals(1f, FlickClose.backgroundAlpha(0f, 2000), 1e-6f)
        assertEquals(0.4f, FlickClose.backgroundAlpha(2000f, 2000), 1e-6f)
    }
}
