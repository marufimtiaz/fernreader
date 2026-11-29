package app.fernreader.reader

import android.content.Context
import android.graphics.Rect
import android.util.Log
import android.view.ActionMode
import android.view.Menu
import android.view.MenuInflater
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import android.widget.PopupMenu
import app.fernreader.reader.selection.CardAnchor
import app.fernreader.reader.selection.SelectionCardModel
import app.fernreader.reader.selection.WindowRect

/**
 * The reader WebView. C-124: a text selection shows FernReader's card ([SelectionCardModel]) instead of the system's
 * floating toolbar. The WebView still owns the selection and its handles: its request for a floating action mode is
 * answered with a [CardActionMode], an action mode that draws nothing itself. The WebView keeps driving it as it would
 * the system's (hide while a handle is dragged or the page scrolls, a new content rect when the selection moves, finish
 * when the selection ends), and the mode passes that on to the card. Refusing the mode instead (null) would make the
 * WebView drop the selection. Other action modes (none for book text) go to the system as before.
 */
class ReaderWebView(context: Context) : WebView(context) {
    /** The card the selection shows (the controller's); null: the system's toolbar as before (tests of the bare view). */
    var selectionCard: SelectionCardModel? = null
    private var mode: CardActionMode? = null
    private var fingerDown = false

    override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? {
        val card = selectionCard
        if (callback == null || card == null || type != ActionMode.TYPE_FLOATING) return super.startActionMode(callback, type)
        mode?.finish()
        val m = CardActionMode(this, callback, card)
        if (!m.create()) return null
        mode = m
        m.refresh()
        return m
    }

    /** The card waits for the finger to lift (C-124 (4)): it appears after a long press or a handle drag ends. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { fingerDown = true; mode?.refresh() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { fingerDown = false; mode?.refresh() }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Tests: the card's action mode is alive (the WebView holds a selection with its handles). */
    val selectionModeAlive: Boolean get() = mode != null

    private val handleHeight: Int by lazy {
        val a = context.obtainStyledAttributes(intArrayOf(android.R.attr.textSelectHandle))
        try { a.getDrawable(0)?.intrinsicHeight ?: 0 } catch (e: Exception) { 0 } finally { a.recycle() }
    }

    /**
     * The WebView's floating action mode, shown as our card. Its menu is a real one (a [PopupMenu]'s, never shown) that
     * the WebView may fill; nothing reads it. hide/show follow FloatingActionMode, but for the WebView's show delay
     * ([cardHideMs]): `hide(d)` hides for d ms (at most [MAX_HIDE]) while a handle is dragged or the page scrolls, `hide(0)`
     * and a short hide (the WebView's "show again soon" when the drag or scroll ended) show at once.
     */
    private class CardActionMode(
        private val view: ReaderWebView,
        private val callback: ActionMode.Callback,
        private val card: SelectionCardModel,
    ) : ActionMode() {
        private val menu: Menu = PopupMenu(view.context, view).menu
        private var title: CharSequence? = null
        private var subtitle: CharSequence? = null
        private var custom: View? = null
        private var hidden = false
        private var finished = false
        private val unhide = Runnable { hidden = false; refresh() }

        init { type = TYPE_FLOATING }

        fun create(): Boolean {
            val ok = callback.onCreateActionMode(this, menu)
            if (ok) callback.onPrepareActionMode(this, menu)
            return ok
        }

        /** Shows the card at the selection's place now, or hides it (finger down, hidden, nothing on screen). */
        fun refresh() {
            if (finished) return
            if (hidden || view.fingerDown || !view.isAttachedToWindow) { card.hide(); return }
            val r = Rect()
            (callback as? ActionMode.Callback2)?.onGetContentRect(this, view, r) ?: r.set(0, 0, view.width, view.height)
            if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "content rect $r view ${view.width}x${view.height}")
            // the part of the selection on screen (scrolled flow: it may run past the view's edges)
            if (!r.intersect(0, 0, view.width, view.height)) { card.hide(); return }
            val loc = IntArray(2)
            view.getLocationInWindow(loc)
            card.show(CardAnchor(WindowRect(loc[0] + r.left, loc[1] + r.top, loc[0] + r.right, loc[1] + r.bottom), belowGap = view.handleHeight))
        }

        override fun invalidateContentRect() = refresh()

        override fun hide(duration: Long) {
            if (finished) return
            val d = cardHideMs(duration, android.view.ViewConfiguration.getDefaultActionModeHideDuration())
            view.removeCallbacks(unhide)
            if (d <= 0) { hidden = false; refresh(); return }
            hidden = true
            card.hide()
            view.postDelayed(unhide, d)
        }

        override fun finish() {
            if (finished) return
            finished = true
            view.removeCallbacks(unhide)
            if (view.mode === this) view.mode = null
            card.close()
            callback.onDestroyActionMode(this)
        }

        override fun invalidate() { if (!finished) callback.onPrepareActionMode(this, menu) }
        override fun getMenu(): Menu = menu
        override fun getMenuInflater(): MenuInflater = MenuInflater(view.context)
        override fun setTitle(title: CharSequence?) { this.title = title }
        override fun setTitle(resId: Int) { title = if (resId == 0) null else view.context.getText(resId) }
        override fun setSubtitle(subtitle: CharSequence?) { this.subtitle = subtitle }
        override fun setSubtitle(resId: Int) { subtitle = if (resId == 0) null else view.context.getText(resId) }
        override fun getTitle(): CharSequence? = title
        override fun getSubtitle(): CharSequence? = subtitle
        override fun setCustomView(view: View?) { custom = view }
        override fun getCustomView(): View? = custom

        companion object {
            /** Diagnostics: `setprop log.tag.EPRSEL DEBUG`. */
            const val TAG = "EPRSEL"
        }
    }
}

/** As FloatingActionMode's limit: a longer hide is cut to this (the WebView repeats its hides while needed). */
internal const val MAX_HIDE = 3_000L

/**
 * C-126: how long the card stays hidden for the WebView's `ActionMode.hide(requested)`; 0: it shows at once.
 * [defaultHide]: `ViewConfiguration.getDefaultActionModeHideDuration()`, what [ActionMode.DEFAULT_HIDE_DURATION] means.
 *
 * The WebView hides its menu for [defaultHide] while a handle is dragged or the page scrolls or flings, repeating the call
 * before it runs out; when the drag or scroll ends it asks for a short hide (300 ms) so the menu comes back after it. A
 * hide shorter than [defaultHide] is that "show again soon": the card shows now, as the finger lifts (C-126: within a frame
 * or two). The finger itself is tracked apart ([ReaderWebView.dispatchTouchEvent]); a handle's touches go to its own window.
 */
internal fun cardHideMs(requested: Long, defaultHide: Long): Long {
    val d = if (requested == ActionMode.DEFAULT_HIDE_DURATION.toLong()) defaultHide else requested
    return if (d < defaultHide) 0 else d.coerceAtMost(MAX_HIDE)
}
