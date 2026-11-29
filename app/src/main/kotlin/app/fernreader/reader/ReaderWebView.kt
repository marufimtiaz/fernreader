package app.fernreader.reader

import android.content.Context
import android.graphics.Rect
import android.util.Log
import android.view.ActionMode
import android.view.Menu
import android.view.MenuInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.textclassifier.TextClassifier
import android.webkit.WebSettings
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
 *
 * C-128: the card shows as the mode starts, also while the long press's finger is still down; it steps aside while a
 * finger on the page moves past the touch slop (growing the selection, a pan) and comes back as it lifts. The WebView's
 * text classifier is off ([TextClassifier.NO_OP]): with it, the WebView started the mode only after asking the system to
 * widen the word to an entity (hundreds of ms on some phones), and the card has no place for its suggestions. The
 * WebView's own Share, Web search and text-action items are off too: nothing reads the mode's menu, and filling them
 * (a package-manager query per selection) took 14-40 ms of each mode's start on the emulator.
 */
class ReaderWebView(context: Context) : WebView(context) {
    /** The card the selection shows (the controller's); null: the system's toolbar as before (tests of the bare view). */
    var selectionCard: SelectionCardModel? = null
        set(v) {
            field = v
            if (v != null) {
                if (android.os.Build.VERSION.SDK_INT >= 27) setTextClassifier(TextClassifier.NO_OP)
                settings.disabledActionModeMenuItems = WebSettings.MENU_ITEM_SHARE or WebSettings.MENU_ITEM_WEB_SEARCH or WebSettings.MENU_ITEM_PROCESS_TEXT
            }
        }
    private var mode: CardActionMode? = null
    /** A finger on the page moved past the touch slop since it went down, or a second one came (C-128). */
    private var fingerMoved = false
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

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

    /**
     * C-128: a finger held still keeps the card (the long press that made the selection, a tap's down); once it moves past
     * the touch slop (it grows the selection or pans the page) or a second finger comes, the card steps aside until the
     * finger lifts, and then shows at once where the selection is ([CardActionMode.refresh]; the WebView's own hides still
     * apply). A handle's touches go to its own window, not here.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = ev.x; downY = ev.y; fingerMoved = false }
            MotionEvent.ACTION_MOVE -> if (!fingerMoved && movedPastSlop(downX, downY, ev.x, ev.y, touchSlop)) { fingerMoved = true; mode?.refresh() }
            MotionEvent.ACTION_POINTER_DOWN -> if (!fingerMoved) { fingerMoved = true; mode?.refresh() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (fingerMoved) { fingerMoved = false; mode?.refresh() }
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

        /** Shows the card at the selection's place now, or hides it (a finger moving, hidden, nothing on screen). */
        fun refresh() {
            if (finished) return
            if (hidden || view.fingerMoved || !view.isAttachedToWindow) { card.hide(); return }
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

/** C-128: a finger that went down at ([x0], [y0]) and is now at ([x], [y]) has moved past [slop] px (it drags). */
internal fun movedPastSlop(x0: Float, y0: Float, x: Float, y: Float, slop: Int): Boolean {
    val dx = x - x0; val dy = y - y0
    return dx * dx + dy * dy > slop.toFloat() * slop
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
 * or two). A finger on the page is tracked apart ([ReaderWebView.dispatchTouchEvent]); a handle's touches go to its own window.
 */
internal fun cardHideMs(requested: Long, defaultHide: Long): Long {
    val d = if (requested == ActionMode.DEFAULT_HIDE_DURATION.toLong()) defaultHide else requested
    return if (d < defaultHide) 0 else d.coerceAtMost(MAX_HIDE)
}
