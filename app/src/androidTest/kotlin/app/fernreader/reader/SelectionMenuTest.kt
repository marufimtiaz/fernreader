package app.fernreader.reader

import app.fernreader.settled
import android.app.Activity
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.fernreader.EpubReaderApp
import app.fernreader.MainActivity
import app.fernreader.core.data.Flow
import app.fernreader.core.data.ReaderSettings
import app.fernreader.core.data.ReadingThemeId
import app.fernreader.core.data.SourceRef
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.ui.Copy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections

/**
 * C-124 (F-060/F-051) on the device, EPUB: a real long-press on a word (UiDevice, at the word's on-screen rectangle) shows
 * FernReader's selection card and no system toolbar; a colour dot highlights in one tap, Underline, Copy (exact text on
 * the clipboard), Search in book, Share, More (a PROCESS_TEXT test activity gets the text); the card moves after a handle
 * drag, sits above or below the selection as there is room, follows the reading theme, and a tap elsewhere or Back only
 * closes it. War and Peace from the corpus.
 */
@RunWith(AndroidJUnit4::class)
class SelectionMenuTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val dev = UiDevice.getInstance(inst)
    private val graph get() = (inst.targetContext.applicationContext as EpubReaderApp).graph

    private suspend fun ActivityScenario<MainActivity>.jsValue(expr: String): Any? =
        JSONTokener(js("JSON.stringify($expr)")).nextValue().let { if (it is String) JSONTokener(it).nextValue() else null }

    /** The first on-screen whole-word [word]'s rectangle on the screen (px), or null when it is not on screen. */
    private suspend fun ReaderHarness.wordOnScreen(word: String): Rect? {
        val r = sc.jsValue("window.__readerTest.wordRect(${JSONObject.quote(word)})") as? JSONObject ?: return null
        val loc = IntArray(2)
        sc.onActivity { it.reader.webView.getLocationOnScreen(loc) }
        val dpr = r.getDouble("dpr")
        val x = r.getDouble("x"); val y = r.getDouble("y")
        return Rect(loc[0] + (x * dpr).toInt(), loc[1] + (y * dpr).toInt(), loc[0] + ((x + r.getDouble("w")) * dpr).toInt(), loc[1] + ((y + r.getDouble("h")) * dpr).toInt())
    }

    /** Long-presses the first on-screen whole-word [word] for real and waits for the web side's settled selection. */
    private suspend fun ReaderHarness.longPress(word: String): FromWeb.Selection {
        val r = wordOnScreen(word)
        assertNotNull("\"$word\" on screen", r)
        drain()
        assertTrue(dev.swipe(r!!.centerX(), r.centerY(), r.centerX(), r.centerY(), 150)) // ~0.75 s without moving: a long-press
        return next(5_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi != null } }
    }

    /** The card, once it stands still on screen. */
    private fun card(ms: Long = 5_000): UiObject2 = dev.settled(By.desc(Copy.selCard), ms) ?: error("no selection card; screen: ${screenTexts()}")

    /** The card's bounds once they stop changing (after a move). */
    private fun cardBounds(ms: Long = 5_000): Rect {
        if (android.os.Build.VERSION.SDK_INT >= 34) inst.uiAutomation.clearCache()
        return card(ms).visibleBounds
    }

    private fun cardGone(ms: Long = 3_000): Boolean = dev.wait(Until.gone(By.desc(Copy.selCard)), ms)

    /** A button of the card, by its spoken label. */
    private fun button(label: String): UiObject2 = dev.settled(By.desc(label), 3_000) ?: error("card button \"$label\" not found; screen: ${screenTexts()}")

    private fun screenTexts() = dev.findObjects(By.textStartsWith("")).mapNotNull { it.text }.filter { it.isNotBlank() }

    /** No system floating toolbar: none of its usual item titles on screen (our card's buttons have no text nodes). */
    private fun assertNoSystemToolbar() {
        val texts = screenTexts()
        for (t in listOf("Copy", "Share", "Select all", "Web search", "Paste", "Highlight")) assertFalse("system toolbar item \"$t\": $texts", texts.any { it.equals(t, ignoreCase = true) })
    }

    private suspend fun ActivityScenario<MainActivity>.selectionText(): String? = jsValue("window.__readerTest.selectionText()") as? String

    private suspend fun clipboard(sc: ActivityScenario<MainActivity>): String = withTimeout(5_000) {
        var t: String? = null
        while (t == null) {
            sc.onActivity { a -> t = a.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString() }
            if (t == null) delay(100)
        }
        t!!
    }

    /** Catches (and blocks) the app's next activity start with [action]; the intents seen go to the list. */
    private fun block(action: String): Pair<Instrumentation.ActivityMonitor, MutableList<Intent>> {
        val seen = Collections.synchronizedList(mutableListOf<Intent>())
        val m = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? =
                if (intent.action == action) { seen += Intent(intent); Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null) } else null
        }
        inst.addMonitor(m)
        return m to seen
    }

    private suspend fun waitFor(ms: Long, what: String, ok: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + ms
        while (!ok()) { assertTrue("timed out: $what", SystemClock.uptimeMillis() < end); delay(50) }
    }

    private fun shot(name: String) = File(inst.targetContext.getExternalFilesDir(null), name).also { dev.takeScreenshot(it) }

    private fun run(settings: (ReaderSettings) -> ReaderSettings = { it }, block: suspend CoroutineScope.(ReaderHarness, ActivityScenario<MainActivity>) -> Unit): Unit = runBlocking {
        val wp = warAndPeace()
        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            val hr = ReaderHarness(sc, this)
            hr.ready()
            try {
                sc.onActivity { it.getSystemService(ClipboardManager::class.java).clearPrimaryClip() }
                sc.onActivity { it.controller.updateSettings { s -> settings(ReaderSettings()).copy(sheetTab = s.sheetTab) } }
                hr.a.settingsStored()
                hr.open(wp)
                hr.tocJump("CHAPTER I"); hr.quiet()
                block(hr, sc)
            } finally {
                dev.pressBack(); hr.still() // a card or panel left open
                sc.onActivity { it.controller.updateSettings { ReaderSettings() } }
                hr.a.settingsStored()
                hr.stop()
            }
        }
    }

    @Test fun long_press_shows_our_card_and_no_system_toolbar_and_copy_puts_the_exact_selection_on_the_clipboard(): Unit = run({ it.copy(theme = ReadingThemeId.LIGHT) }) { hr, sc ->
        val sel = hr.longPress("Prince")
        val word = hr.wordOnScreen("Prince")!!
        val box = cardBounds()
        val pageSelection = sc.selectionText()
        assertEquals("the web side reports the page's own selection string", pageSelection, sel.text)
        assertEquals("Prince", pageSelection!!.trim())
        shot("C124-epub-light.png")
        assertNoSystemToolbar()
        var alive = false
        sc.onActivity { alive = (it.reader.webView as ReaderWebView).selectionModeAlive }
        assertTrue("the WebView's selection mode is ours", alive)
        // Both rows: six colours and Underline; Copy, Search, Share (More only with a text action installed: the test APK has one).
        for (id in app.fernreader.core.data.HighlightColors.ALL) button(Copy.highlightColorName(id))
        for (l in listOf(Copy.selUnderline, Copy.selCopy, Copy.selSearch, Copy.selShare, Copy.selMore)) button(l)
        // Every button a 48 dp target.
        val min = (48 * inst.targetContext.resources.displayMetrics.density).toInt() - 1
        for (l in listOf(Copy.selUnderline, Copy.selCopy, Copy.selSearch, Copy.selShare, Copy.selMore, Copy.highlightColorName("yellow"))) {
            val b = button(l).visibleBounds
            assertTrue("$l is ${b.width()}x${b.height()} px, at least $min", b.width() >= min && b.height() >= min)
        }
        assertFalse("the card does not cover the word: card $box, word $word", Rect.intersects(box, word))
        assertFalse("selection still there with the card open", sc.selectionText().isNullOrEmpty())
        button(Copy.selCopy).click()
        assertEquals(pageSelection, clipboard(sc))
        hr.next(3_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi == null } }
        assertNull("the selection is cleared after Copy", sc.selectionText())
        assertTrue("the card closes", cardGone())
    }

    @Test fun a_colour_dot_highlights_in_that_colour_in_one_tap(): Unit = run { hr, sc ->
        val bookId = graph.library.knownBookId(SourceRef.File(warAndPeace().path))!!
        val before = graph.annotations.annotations(bookId).first().size
        val sel = hr.longPress("Prince")
        card()
        button(Copy.highlightColorName("yellow")).let { o -> assertTrue("yellow (the default) is marked: checked=${o.isChecked} clickable=${o.isClickable}", o.isChecked && o.isClickable) }
        button(Copy.highlightColorName("green")).click()
        val rows = withTimeout(5_000) { graph.annotations.annotations(bookId).first { it.size == before + 1 } }
        val a = rows.last { it.text == "Prince" }
        assertEquals(sel.cfi, a.cfi) // identity map until M8
        assertEquals("highlight", a.style)
        assertEquals("green", a.color)
        assertEquals("green is the last-used colour now", "green", hr.a.controller.settings.value.highlightColor)
        assertTrue("the card closes", cardGone())
        var drawn = false
        repeat(50) { if (!drawn) { drawn = sc.js("window.__readerTest.overlayCount(${sel.sectionIndex})").toInt() > 0; if (!drawn) delay(100) } }
        assertTrue("highlight drawn in section ${sel.sectionIndex}", drawn)
        // No colour row afterwards: nothing with the colour names on screen.
        delay(300)
        assertFalse("no colour row after the highlight", dev.hasObject(By.desc(Copy.highlightColorName("blue"))))
        graph.annotations.remove(a.id)
    }

    @Test fun underline_takes_the_last_used_colour(): Unit = run({ it.copy(highlightColor = "blue") }) { hr, _ ->
        val bookId = graph.library.knownBookId(SourceRef.File(warAndPeace().path))!!
        val before = graph.annotations.annotations(bookId).first().size
        hr.longPress("Prince")
        card()
        assertTrue("blue (last used) is marked and still a button", button(Copy.highlightColorName("blue")).let { it.isChecked && it.isClickable })
        assertFalse(button(Copy.highlightColorName("yellow")).isChecked)
        button(Copy.selUnderline).click()
        val a = withTimeout(5_000) { graph.annotations.annotations(bookId).first { it.size == before + 1 } }.last { it.text == "Prince" }
        assertEquals("underline", a.style)
        assertEquals("blue", a.color)
        assertTrue(cardGone())
        graph.annotations.remove(a.id)
    }

    @Test fun search_in_book_runs_the_selected_word(): Unit = run { hr, _ ->
        val sel = hr.longPress("Prince")
        button(Copy.selSearch).click()
        val st = withTimeout(30_000) { hr.a.controller.searcher.state.first { it.submitted == "Prince" && it.done && it.results.isNotEmpty() } }
        assertTrue(hr.a.controller.state.value.searchVisible)
        assertEquals(selectionQuery(sel.text), st.query)
        assertTrue("results: ${st.total}", st.total > 100)
        assertFalse(dev.hasObject(By.desc(Copy.selCard)))
    }

    @Test fun share_sends_the_selected_text(): Unit = run { hr, sc ->
        val sel = hr.longPress("Prince")
        val (m, seen) = block(Intent.ACTION_CHOOSER)
        try {
            button(Copy.selShare).click()
            waitFor(5_000, "the share sheet") { seen.isNotEmpty() }
            @Suppress("DEPRECATION") val send = seen.single().getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals(sel.text, send.getStringExtra(Intent.EXTRA_TEXT))
        } finally { inst.removeMonitor(m) }
        assertTrue(cardGone())
        hr.next(3_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi == null } }
        assertNull(sc.selectionText())
    }

    @Test fun more_lists_the_system_text_actions_and_one_gets_the_text(): Unit = run { hr, sc ->
        val sel = hr.longPress("Prince")
        button(Copy.selMore).click()
        val entry = button("C124 Test Action")
        assertTrue("the list is in the card", card().visibleBounds.contains(entry.visibleBounds))
        assertFalse("the rows are replaced by the list", dev.hasObject(By.desc(Copy.selCopy)))
        assertFalse("no Select all", dev.hasObject(By.desc("Select all")) || dev.hasObject(By.text("Select all")))
        assertFalse("no Web search", dev.hasObject(By.desc("Web search")) || dev.hasObject(By.text("Web search")))
        shot("C124-more-list.png")
        val (m, seen) = block(Intent.ACTION_PROCESS_TEXT)
        try {
            entry.click()
            waitFor(5_000, "the text action's launch") { seen.isNotEmpty() }
            val i = seen.single()
            assertEquals("app.fernreader.reader.TextActionTestActivity", i.component?.className)
            assertEquals(sel.text, i.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString())
            assertTrue("read-only", i.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false))
        } finally { inst.removeMonitor(m) }
        assertTrue(cardGone())
        hr.next(3_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi == null } }
        assertNull(sc.selectionText())
    }

    /** The candidates' on-screen rectangles (the ones on screen), top first. */
    private suspend fun ReaderHarness.words(vararg ws: String): List<Pair<String, Rect>> =
        ws.mapNotNull { w -> wordOnScreen(w)?.let { w to it } }.sortedBy { it.second.top }

    private val candidates = arrayOf("CHAPTER", "Well", "Prince", "Genoa", "Lucca", "Buonapartes", "Antichrist", "faithful", "slave", "Anna", "Pavlovna", "July", "Vasili", "Petersburg", "influenza", "footman", "evening")

    @Test fun the_card_moves_after_a_handle_drag(): Unit = run { hr, sc ->
        val on = hr.words(*candidates.filter { it != "CHAPTER" }.toTypedArray()) // both in the body text
        val upper = on.first().let { (w, r) -> on.firstOrNull { it.second.top >= r.bottom }?.let { (w to r) to it } }
        assertNotNull("two words a line or more apart: $on", upper)
        val (a, b) = upper!!
        val sel = hr.longPress(b.first)
        val before = cardBounds()
        val bRect = hr.wordOnScreen(b.first)!!
        // The start handle hangs under the selection's start; drag it up to the upper word.
        val handleH = handleHeight()
        val from = android.graphics.Point(bRect.left - handleH / 4, bRect.bottom + handleH / 2)
        val to = android.graphics.Point(from.x + (a.second.left - bRect.left), from.y + (a.second.top - bRect.top))
        hr.drain()
        assertTrue(dev.drag(from.x, from.y, to.x, to.y, 40))
        hr.next(5_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi != null && it.cfi != sel.cfi } }
        delay(800) // the last report after the finger lifted
        hr.drain()
        val grown = FromWeb.Selection(sessionId = "", text = sc.selectionText().orEmpty())
        assertTrue("the selection grew up to the line of \"${a.first}\": \"${grown.text}\"", grown.text.trim().endsWith(b.first) && grown.text.length > sel.text.length + 5)
        delay(600) // the WebView shows its (our) mode again 300 ms after the drag
        val after = cardBounds()
        assertNotEquals("the card moved with the selection", before, after)
        val top = hr.wordOnScreen(a.first)!!
        assertFalse("still clear of the selection's first line", Rect.intersects(after, top))
        assertFalse("and its last", Rect.intersects(after, hr.wordOnScreen(b.first)!!))
    }

    private fun handleHeight(): Int {
        val a = inst.targetContext.obtainStyledAttributes(intArrayOf(android.R.attr.textSelectHandle))
        return try { a.getDrawable(0)?.intrinsicHeight ?: 60 } finally { a.recycle() }
    }

    @Test fun the_card_is_above_a_word_with_room_above_it(): Unit = run { hr, _ ->
        val on = hr.words(*candidates)
        for (w in listOf(on.first(), on.last())) {
            hr.longPress(w.first)
            val b = cardBounds()
            val r = hr.wordOnScreen(w.first)!!
            if (r.top - safeTop() > b.height() + b.height() / 4) assertTrue("above \"${w.first}\": card $b, word $r", b.bottom <= r.top)
            else assertTrue("below \"${w.first}\": card $b, word $r", b.top >= r.bottom)
            dev.pressBack(); assertTrue(cardGone())
        }
        val low = on.last().second
        assertTrue("the lower word had room above it: $on", low.top - safeTop() > 600)
    }

    /** Scrolled flow, the word scrolled up to just under the top: no room above, so the card goes below it and its handles. */
    @Test fun near_the_top_of_the_screen_the_card_goes_below_the_selection(): Unit = run({ it.copy(flow = Flow.SCROLLED) }) { hr, _ ->
        val w0 = hr.wordOnScreen("Prince")!!
        val dy = w0.top - (safeTop() + 40)
        if (dy > 0) {
            val x = dev.displayWidth / 2; val y0 = dev.displayHeight * 3 / 4
            dev.swipe(x, y0, x, y0 - dy, 200) // slow: no fling
            hr.quiet()
        }
        val w = hr.wordOnScreen("Prince")!!
        hr.longPress("Prince")
        val b = cardBounds()
        assertTrue("too little room above \"Prince\" (${w.top - safeTop()} px) for the card (${b.height()} px)", w.top - safeTop() < b.height())
        assertTrue("below the word: card $b, word $w", b.top >= w.bottom + handleHeight() / 2)
        assertTrue("inside the screen", b.bottom <= dev.displayHeight && b.left >= 0 && b.right <= dev.displayWidth)
    }

    private fun safeTop(): Int {
        var top = 0
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            // the activity's window insets: status bar (when shown) and cutout
            val act = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).first()
            val ins = act.window.decorView.rootWindowInsets
            top = if (ins == null) 0 else androidx.core.view.WindowInsetsCompat.toWindowInsetsCompat(ins)
                .getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout()).top
        }
        return top
    }

    @Test fun the_card_follows_the_reading_theme(): Unit = run { hr, sc ->
        for (t in listOf(ReadingThemeId.LIGHT, ReadingThemeId.WARM, ReadingThemeId.DARK, ReadingThemeId.BLACK)) {
            sc.onActivity { it.controller.updateSettings { s -> s.copy(theme = t) } }
            hr.quiet()
            hr.longPress("Prince")
            val b = cardBounds()
            val f = shot("C124-epub-${t.name.lowercase()}.png")
            val bmp = BitmapFactory.decodeFile(f.path)
            val c = bmp.getPixel(b.left + 6, b.centerY()) // the card's own colour, left of the first button
            bmp.recycle()
            val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
            val light = t == ReadingThemeId.LIGHT || t == ReadingThemeId.WARM
            assertTrue("$t card colour #${Integer.toHexString(c)} (luminance $lum)", if (light) lum > 170 else lum < 90)
            dev.pressBack(); assertTrue(cardGone())
        }
    }

    @Test fun a_tap_outside_closes_the_card_and_does_nothing_else(): Unit = run { hr, sc ->
        val from = hr.settle()
        hr.longPress("Prince")
        val box = cardBounds()
        // A tap in the page's middle (would toggle the controls), away from the card, while text is selected.
        val loc = IntArray(2); var w = 0; var h = 0
        sc.onActivity { val v = it.reader.webView; v.getLocationOnScreen(loc); w = v.width; h = v.height }
        val y = loc[1] + (h * 0.8).toInt()
        assertFalse("the tap is outside the card", box.contains(loc[0] + w / 2, y))
        dev.click(loc[0] + w / 2, y)
        hr.next(3_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi == null } } // the app heard it is gone
        assertTrue("the card closes", cardGone())
        delay(500) // the window in which the tap must not bring up the controls: fixed
        assertNull("selection gone", sc.selectionText())
        assertFalse("the controls stay hidden", hr.a.controller.state.value.chromeVisible)
        assertEquals("no page turn", from.cfi, hr.settle().cfi)
    }

    /** I4 (review): Back with text selected dismisses the selection and its card; the book stays open on its page. */
    @Test fun back_with_a_selection_only_dismisses_it(): Unit = run { hr, sc ->
        val from = hr.settle()
        hr.longPress("Prince")
        card()
        dev.pressBack()
        hr.next(3_000) { e -> (e as? FromWeb.Selection)?.takeIf { it.cfi == null } }
        assertNull("selection gone", sc.selectionText())
        assertTrue("card gone", cardGone())
        var top: app.fernreader.ui.Route? = null
        sc.onActivity { top = it.nav.top }
        assertEquals("still in the reader", app.fernreader.ui.Route.Reader, top)
        assertTrue(hr.a.controller.state.value.open)
        assertEquals("same page", from.cfi, hr.settle().cfi)
    }

    @Test fun scrolled_flow_long_press_and_copy(): Unit = run({ it.copy(flow = Flow.SCROLLED) }) { hr, sc ->
        val sel = hr.longPress("Prince")
        card()
        assertNoSystemToolbar()
        button(Copy.selCopy).click()
        assertEquals(sel.text, clipboard(sc))
    }
}
