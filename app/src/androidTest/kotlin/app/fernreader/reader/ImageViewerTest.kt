package app.fernreader.reader

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.fernreader.MainActivity
import app.fernreader.TestBooks
import app.fernreader.core.data.ReaderSettings
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.reader.image.ImageViewerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * C-120: a tap on a large picture opens the image viewer with that picture; pinch and double tap zoom and it stays sharp;
 * Back, a tap and a flick down close it and the page is where it was; a small inline picture and a linked one keep the
 * normal tap; a raster picture in an SVG wrapper opens too; tap zones still turn pages elsewhere. A book built here.
 */
@RunWith(AndroidJUnit4::class)
class ImageViewerTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val dev = UiDevice.getInstance(inst)

    private fun picture(w: Int, h: Int, format: Bitmap.CompressFormat): ByteArray = ByteArrayOutputStream().also { o ->
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        c.drawColor(Color.rgb(30, 80, 120))
        val p = android.graphics.Paint().apply { color = Color.rgb(240, 200, 60) }
        for (i in 0 until w step 40) c.drawRect(i.toFloat(), 0f, i + 4f, h.toFloat(), p) // fine stripes: blur shows at a zoom
        b.compress(format, 90, o)
    }.toByteArray()

    private fun book(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            val mt = "application/epub+zip".toByteArray()
            z.putNextEntry(ZipEntry("mimetype").apply { method = ZipEntry.STORED; size = mt.size.toLong(); compressedSize = size; crc = CRC32().apply { update(mt) }.value })
            z.write(mt); z.closeEntry()
            fun put(name: String, bytes: ByteArray) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() }
            fun page(title: String, body: String) = """<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:xlink="http://www.w3.org/1999/xlink"><head><title>$title</title></head><body>$body</body></html>""".toByteArray()
            fun text(n: Int, what: String) = (1..n).joinToString("") { "<p>$what paragraph $it. " + "The quick brown fox jumps over the lazy dog. ".repeat(4) + "</p>" }
            put("META-INF/container.xml", """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
            val docs = listOf("big", "small", "linked", "cover", "target")
            put("OEBPS/content.opf", ("""<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="uid">urn:uuid:c1200000-0000-4000-8000-000000000120</dc:identifier><dc:title>Image viewer test</dc:title><dc:language>en</dc:language></metadata><manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""" +
                """<item id="i1" href="images/harbour.jpg" media-type="image/jpeg"/><item id="i2" href="images/dot.png" media-type="image/png"/><item id="i3" href="images/cover.jpg" media-type="image/jpeg"/>""" +
                docs.joinToString("") { """<item id="$it" href="text/$it.xhtml" media-type="application/xhtml+xml"${if (it == "cover") " properties=\"svg\"" else ""}/>""" } +
                "</manifest><spine>" + docs.joinToString("") { """<itemref idref="$it"/>""" } + "</spine></package>").toByteArray())
            put("OEBPS/nav.xhtml", """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>Contents</title></head><body><nav epub:type="toc"><ol>${docs.joinToString("") { """<li><a href="text/$it.xhtml">$it</a></li>""" }}</ol></nav></body></html>""".toByteArray())
            put("OEBPS/images/harbour.jpg", picture(BIG_W, BIG_H, Bitmap.CompressFormat.JPEG))
            put("OEBPS/images/dot.png", picture(48, 48, Bitmap.CompressFormat.PNG))
            put("OEBPS/images/cover.jpg", picture(900, 1200, Bitmap.CompressFormat.JPEG))
            put("OEBPS/text/big.xhtml", page("Big", "<p>A map follows.</p><p><img id=\"big\" src=\"../images/harbour.jpg\" alt=\"$ALT\" style=\"width:90%\"/></p>" + text(12, "Big")))
            put("OEBPS/text/small.xhtml", page("Small", "<p id=\"withdot\">An inline <img id=\"dot\" src=\"../images/dot.png\" alt=\"\" style=\"width:1em;height:1em\"/> picture in the text.</p>" + text(12, "Small")))
            put("OEBPS/text/linked.xhtml", page("Linked", "<p><a href=\"target.xhtml\"><img id=\"linked\" src=\"../images/harbour.jpg\" alt=\"to the target\" style=\"width:80%\"/></a></p>" + text(4, "Linked")))
            put("OEBPS/text/cover.xhtml", page("Cover", """<div><svg xmlns="http://www.w3.org/2000/svg" width="100%" height="100%" viewBox="0 0 900 1200" preserveAspectRatio="xMidYMid meet"><image width="900" height="1200" xlink:href="../images/cover.jpg"/></svg></div>"""))
            put("OEBPS/text/target.xhtml", page("Target", text(60, "Target")))
        }
        return out.toByteArray()
    }

    private fun MainActivity.viewer(): ImageViewerView? {
        fun find(v: View): ImageViewerView? = v as? ImageViewerView ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return find(window.decorView)
    }

    private fun <T> ReaderHarness.onViewer(read: (ImageViewerView) -> T): T? {
        var r: T? = null
        sc.onActivity { a -> r = a.viewer()?.let(read) }
        return r
    }

    /** Device pixel at the centre of the first on-screen element matching [selector], or null. */
    private suspend fun ReaderHarness.point(selector: String, fx: Double = 0.5, fy: Double = 0.5): Pair<Int, Int>? {
        val raw = JSONTokener(sc.js("JSON.stringify(window.__readerTest.elementRect(${JSONObject.quote(selector)}))")).nextValue() as? String ?: return null
        val r = JSONTokener(raw).nextValue() as? JSONObject ?: return null
        val loc = IntArray(2)
        sc.onActivity { it.reader.webView.getLocationOnScreen(loc) }
        val dpr = r.getDouble("dpr")
        return loc[0] + ((r.getDouble("x") + r.getDouble("w") * fx) * dpr).toInt() to loc[1] + ((r.getDouble("y") + r.getDouble("h") * fy) * dpr).toInt()
    }

    private suspend fun ReaderHarness.goTo(index: Int) = step("go to section $index") {
        drain(); sc.js("window.__readerTest.goIndex($index)")
        relocate(10_000) { it.sectionIndex == index }
        still(); drain()
    }

    /** Names the step a timeout happened in (a bare TimeoutCancellationException says nothing). */
    private suspend fun <T> step(name: String, block: suspend () -> T): T =
        try { block() } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("timed out: $name", e) }

    private suspend fun ReaderHarness.viewerShown() = step("viewer shown") { withTimeout(10_000) { while (onViewer { it.shown } != true) delay(30) } }
    private suspend fun ReaderHarness.viewerGone() = step("viewer gone") {
        withTimeout(5_000) {
            a.controller.state.first { it.image == null }
            while (onViewer { true } != null) delay(30)
        }
    }
    private suspend fun ReaderHarness.imageOpened() = step("image state") { withTimeout(5_000) { a.controller.state.first { it.image != null } } }

    /** Waits until the viewer's zoom satisfies [ok] and it no longer redraws (a zoom animation or a tile decode ended). */
    private suspend fun ReaderHarness.zoomSettles(ok: (Float) -> Boolean): Float = step("zoom settles") { withTimeout(10_000) {
        var last = -1
        while (true) {
            val (z, d) = onViewer { it.zoom to it.draws } ?: error("viewer closed")
            if (ok(z) && d == last) return@withTimeout z
            last = d
            delay(400)
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    } }

    private fun tapAt(x: Float, y: Float, down: Long) {
        val ui = inst.uiAutomation
        fun ev(action: Int, t: Long) = MotionEvent.obtain(down, t, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        ui.injectInputEvent(ev(MotionEvent.ACTION_DOWN, down), true)
        ui.injectInputEvent(ev(MotionEvent.ACTION_UP, down + 40), true)
    }

    /** ~0.75 s at one spot: a long-press (as SelectionMenuTest presses words). */
    private fun ReaderHarness.longPress(p: Pair<Int, Int>) { drain(); assertTrue(dev.swipe(p.first, p.second, p.first, p.second, 150)) }

    /** Nothing opens: no `imageLongPressed` for [ms] and no picture shown. */
    private suspend fun ReaderHarness.noViewer(what: String, ms: Long = 1_500) {
        assertNull("$what opened the viewer", withTimeoutOrNull(ms) { next { it as? FromWeb.ImageLongPressed } })
        assertNull(a.controller.state.value.image)
    }

    /** Clears a selection a long-press may have made (as Back would). */
    private fun ReaderHarness.clearSelection() = sc.onActivity { if (it.controller.state.value.image == null) it.controller.backInside() }

    private fun doubleTap(x: Int, y: Int) {
        val t = SystemClock.uptimeMillis()
        tapAt(x.toFloat(), y.toFloat(), t)
        tapAt(x.toFloat(), y.toFloat(), t + 120)
    }

    private fun run(block: suspend (ReaderHarness) -> Unit) = runBlocking {
        warAndPeace() // storage access
        val file = TestBooks.write(inst.targetContext, "c120-images.epub", book())
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val h = ReaderHarness(sc, this)
            try {
                h.ready()
                sc.onActivity { it.controller.updateSettings { ReaderSettings(tapZones = true) } }
                h.open(file, withToc = false)
                h.still(); h.drain()
                if (h.at!!.sectionIndex != 0) h.goTo(0) // an earlier test's position is resumed
                block(h)
            } finally {
                sc.onActivity { it.controller.closeImage(); it.controller.updateSettings { ReaderSettings() } }
                h.a.settingsStored()
                h.stop()
            }
        }
    }

    @Test fun a_large_picture_opens_zooms_sharp_and_back_returns_to_the_same_page() = run { h ->
        val before = h.at!!
        val p = checkNotNull(h.point("#big")) { "the picture is not on screen" }
        h.longPress(p)
        h.imageOpened()
        assertEquals(ShownImage(before.sessionId, "OEBPS/images/harbour.jpg", ALT), h.a.controller.state.value.image)
        h.viewerShown()
        // fitted: decoded at the resolution the screen needs, not the file's 4000 x 3000
        val screen = dev.displayWidth.toLong() * dev.displayHeight
        val px = h.onViewer { it.largestBitmapPixels }!!
        assertTrue("fitted bitmap $px px for a $screen px screen", px in 1..screen * 4 && px < BIG_W * BIG_H)
        // the alt text is the picture's description for screen readers (and pinch it through that)
        val obj = checkNotNull(dev.wait(Until.findObject(By.desc(ALT)), 3_000)) { "no view described as '$ALT'" }
        // still: nothing redraws
        h.zoomSettles { it == 1f }
        val d0 = h.onViewer { it.draws }!!
        delay(1_500)
        assertEquals("a still viewer drew", d0, h.onViewer { it.draws })
        // pinch: zoomed, and once at rest the part on screen is decoded sharp
        obj.pinchOpen(0.9f, 1500)
        val z = h.zoomSettles { it > 1.5f }
        step("sharp") { withTimeout(5_000) { while ((h.onViewer { it.sharpness } ?: 0f) < 0.99f) delay(50) } }
        assertTrue("pinched zoom $z", z > 1.5f)
        assertTrue("tile ${h.onViewer { it.largestBitmapPixels }} px", h.onViewer { it.largestBitmapPixels }!! <= screen * 4)
        val d1 = h.onViewer { it.draws }!!
        delay(1_000)
        assertEquals("a still zoomed viewer drew", d1, h.onViewer { it.draws })
        // double tap: zoomed → fit, fit → zoomed at the tapped spot, sharp again
        val cx = dev.displayWidth / 2; val cy = dev.displayHeight / 2
        doubleTap(cx, cy)
        h.zoomSettles { it == 1f }
        doubleTap(cx, cy)
        assertEquals(2.5f, h.zoomSettles { it > 2f }, 0.01f)
        step("sharp") { withTimeout(5_000) { while ((h.onViewer { it.sharpness } ?: 0f) < 0.99f) delay(50) } }
        // a single tap while zoomed doesn't close
        tapAt(cx.toFloat(), cy.toFloat(), SystemClock.uptimeMillis()); delay(600)
        assertNotNull(h.a.controller.state.value.image)
        // Back closes; the page didn't move and nothing was sent to it
        h.drain()
        dev.pressBack()
        h.viewerGone()
        assertNull("the page moved under the viewer", withTimeoutOrNull(800) { h.next { it as? FromWeb.Relocate } })
        assertEquals(before.cfi, h.at!!.cfi)
        assertTrue("the reader is still open", h.a.controller.state.value.open)
    }

    @Test fun a_tap_on_the_fitted_picture_and_a_flick_down_close_it() = run { h ->
        val before = h.at!!
        var p = checkNotNull(h.point("#big"))
        h.longPress(p)
        h.viewerShown(); h.zoomSettles { it == 1f }
        dev.click(dev.displayWidth / 2, dev.displayHeight / 2)
        h.viewerGone()
        p = checkNotNull(h.point("#big"))
        h.longPress(p)
        h.viewerShown(); h.zoomSettles { it == 1f }
        dev.swipe(dev.displayWidth / 2, dev.displayHeight / 3, dev.displayWidth / 2, dev.displayHeight * 5 / 6, 12)
        h.viewerGone()
        assertNull(withTimeoutOrNull(800) { h.next { it as? FromWeb.Relocate } })
        assertEquals(before.cfi, h.at!!.cfi)
    }

    @Test fun a_tap_on_a_picture_stays_a_tap_small_and_linked_ones_never_open_and_an_svg_wrapped_picture_opens() = run { h ->
        // a tap on the large picture: a plain tap (the middle band: the controls), never the viewer
        val big = checkNotNull(h.point("#big")) { "the picture is not on screen" }
        h.drain()
        dev.click(big.first, big.second)
        step("tap on the large picture") { h.next(5_000) { it as? FromWeb.Tap ?: (it as? FromWeb.ImageLongPressed)?.let { e -> error("a tap opened: $e") } } }
        withTimeout(3_000) { h.a.controller.state.first { it.chromeVisible } }
        assertNull(h.a.controller.state.value.image)
        h.sc.onActivity { it.controller.toggleChrome() }; delay(300)
        // a long-press on a small inline picture: not the viewer
        h.goTo(1)
        h.longPress(checkNotNull(h.point("#dot")) { "the inline picture is not on screen" })
        h.noViewer("a small picture")
        h.clearSelection(); delay(300)
        // a linked picture: a long-press doesn't open it; a tap follows the link
        h.goTo(2)
        val linked = checkNotNull(h.point("#linked"))
        h.longPress(linked)
        h.noViewer("a linked picture")
        h.clearSelection(); delay(300)
        h.still(); h.drain()
        dev.click(linked.first, linked.second)
        step("linked picture followed") { h.relocate(10_000) { it.sectionIndex == 4 } }
        assertNull(h.a.controller.state.value.image)
        // a raster picture in an SVG wrapper (a cover page): a tap shows the controls, a long-press opens it
        h.goTo(3)
        val cover = checkNotNull(h.point("image")) { "the SVG image is not on screen" }
        dev.click(cover.first, cover.second)
        withTimeout(3_000) { h.a.controller.state.first { it.chromeVisible } }
        h.sc.onActivity { it.controller.toggleChrome() }; delay(300)
        h.longPress(cover)
        h.imageOpened()
        assertEquals("OEBPS/images/cover.jpg", h.a.controller.state.value.image?.path)
        assertNull("the long-press selected text", withTimeoutOrNull(800) { h.next { (it as? FromWeb.Selection)?.takeIf { e -> e.cfi != null } } })
        h.viewerShown()
        dev.pressBack()
        h.viewerGone()
        assertEquals(3, h.at!!.sectionIndex)
    }

    @Test fun a_long_press_on_text_still_selects_it() = run { h ->
        h.goTo(4)
        val p0 = JSONTokener(JSONTokener(h.sc.js("JSON.stringify(window.__readerTest.wordRect('quick'))")).nextValue() as String).nextValue() as JSONObject
        val loc = IntArray(2)
        h.sc.onActivity { it.reader.webView.getLocationOnScreen(loc) }
        val dpr = p0.getDouble("dpr")
        val at = loc[0] + ((p0.getDouble("x") + p0.getDouble("w") / 2) * dpr).toInt() to loc[1] + ((p0.getDouble("y") + p0.getDouble("h") / 2) * dpr).toInt()
        h.longPress(at)
        val sel = step("text selected") { h.next(5_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi != null } ?: (e as? FromWeb.ImageLongPressed)?.let { error("text opened the viewer") } } }
        assertEquals("quick", sel.text.trim())
        assertNull(h.a.controller.state.value.image)
        h.clearSelection()
    }

    @Test fun tap_zones_still_turn_pages_on_text() = run { h ->
        h.goTo(4)
        val from = h.at!!
        dev.click(dev.displayWidth * 19 / 20, dev.displayHeight / 2)
        val next = h.relocate(5_000) { it.cfi != from.cfi }
        assertEquals(4, next.sectionIndex)
        assertFalse(h.a.controller.state.value.image != null)
        h.still(); h.drain()
        dev.click(dev.displayWidth / 20, dev.displayHeight / 2)
        assertEquals(from.cfi, h.relocate(5_000) { it.cfi != next.cfi }.cfi)
    }

    private companion object {
        const val ALT = "Harbour map"
        const val BIG_W = 4000
        const val BIG_H = 3000
    }
}
