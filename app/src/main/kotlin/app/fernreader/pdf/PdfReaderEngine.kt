package app.fernreader.pdf

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import app.fernreader.bench.Probe
import app.fernreader.core.pdf.PdfLocator
import app.fernreader.core.pdf.PdfOutlineEntry
import app.fernreader.core.pdf.PdfProgress
import app.fernreader.core.pdf.flatten
import app.fernreader.reader.PdfBooks
import app.fernreader.reader.ReaderEvents
import app.fernreader.reader.ReaderPort
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.reader.bridge.ToWeb
import app.fernreader.reader.bridge.TocItem
import app.fernreader.reader.bridge.WebSettings
import app.fernreader.reader.display.PdfPageColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * C-118 (2), (3) / ADR 0002: the PDF reader behind the same [ReaderPort] protocol as the WebView ([app.fernreader.reader.ReaderEngine]),
 * so the controller, the position writer, bookmarks and the Contents panel work unchanged. It owns the [PdfPageView]
 * and answers the messages natively:
 *
 * - `open` → `opened` (fixed layout, one section per page, the outline as the contents, section sizes from
 *   [PdfProgress]), then the page at the stored position, `relocate` and, once drawn, `painted`.
 * - `next`/`prev` turn; `goTo` takes a `pdf:` position (page, zoom, offset) or range, or a contents entry (`pdf:p=N`);
 *   `goToFraction` (the slider), `goToOffset` (go to page) and `goToText` (a search hit) go to their page.
 * - `setSettings`: Pages or Scroll, the swipe direction and the turn animation; the theme and Extra dim as the page
 *   paint's colour matrix (C-118 (4), [PdfPageColors]: no render). Text-only settings (font, size, spacing, margins,
 *   alignment) do not apply to a PDF and are ignored; the settings sheet hides them.
 * - `setBookmarks`/`textOffsets` answer from the `pdf:` locators (page = section, offset 0).
 * - `goToText` (C-118 (5), a search hit: page = section, offset and length = PDFium char indices) goes to the page and
 *   outlines the hit ([PdfPageView.showHit]); the outline stays until the next hit, `clearSearchHighlight` or the book
 *   closes, as the EPUB reader's does. A hit whose chars have no rects is `hit_not_found`, as for EPUB.
 * - Links (F-042/F-044): a tap on an internal link puts the position on the followed-links history (`history`) and
 *   goes to its destination (C-132 (5): the place on the page the PDF names, [PdfPageView.goToDest]); `back` returns
 *   there. An external link goes to the app as `externalLink` (it confirms and opens).
 * - Selection and highlights (C-118 (6), part 5, [PdfMarks]): a long press selects the word, handles extend it (across
 *   page breaks in Scroll mode); the settled selection goes out as `selection` with its `pdf:` range as the CFI, its
 *   start page as the section and its copy text (hyphenated words joined), so the controller's menu actions, store and
 *   list work unchanged. `setAnnotations`/`addAnnotation`/`removeAnnotation` draw the user's marks; a tap on one is
 *   `annotationTapped`; `clearSelection` ends the selection. The settled selection shows the [selectionCard].
 *
 * Every `relocate` carries the position (`pdf:p=..;z=..;x=..;y=..`, [PdfPositions]) as its CFI and the page as its
 * section, so the controller stores it like an EPUB position (C-108 (e): the writer stores at most every 5 s and on
 * leave, background and close). Main thread.
 */
class PdfReaderEngine(
    context: Context,
    private val books: PdfBooks,
    /** F-032: whether tap zones are on (the controller's setting), for the view's instant edge taps. */
    tapZones: () -> Boolean = { false },
    /** C-107: Battery Saver applies (the controller's), for the view's lighter prefetch. */
    saving: () -> Boolean = { false },
) : ReaderPort {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _events = ReaderEvents()
    override val events: SharedFlow<FromWeb> = _events.flow
    /** Always ready: nothing to load before a book (the engine thread starts with the first PDF). */
    override val isReady: StateFlow<Boolean> = MutableStateFlow(true)

    val view: PdfPageView = PdfPageView(context).also { it.tapZones = tapZones; it.saving = saving }

    /** C-124: the card a text selection shows (the controller's, as for the WebView). */
    var selectionCard: app.fernreader.reader.selection.SelectionCardModel?
        get() = view.marks.card
        set(v) { view.marks.card = v }

    private var sessionId: String? = null
    private var openJob: Job? = null
    private var toc: List<TocItem> = emptyList()
    private var outline: List<PdfOutlineEntry> = emptyList()
    private var bookmarks: List<String> = emptyList()
    private var lastCfi: String? = null
    private var lastPage = -1
    /** A `goTo`/`goToFraction` with an id, answered with `seeked` after its `relocate`. */
    private var seekId: Int? = null
    /** The open's time, for the bench (open to first page drawn). */
    private var openAt = 0L
    /** F-042: where each followed link was tapped (the `pdf:` position), newest last. Only links push. */
    private val linkHistory = ArrayList<String>()
    private var hitJob: Job? = null

    init {
        view.marks.listener = object : PdfMarks.Listener {
            override fun onSelection(range: PdfLocator.Range?, text: String) {
                val sid = sessionId ?: return
                _events.emit(if (range == null) FromWeb.Selection(sessionId = sid) else FromWeb.Selection(sessionId = sid, text = text, cfi = range.toString(), sectionIndex = range.page))
            }
            override fun onAnnotation(id: String) = Unit // taps come through the view's listener
        }
        view.listener = object : PdfPageView.Listener {
            override fun onTap(x: Double, y: Double) { sessionId?.let { _events.emit(FromWeb.Tap(sessionId = it, x = x, y = y)) } }
            override fun onSettled() = relocate()
            override fun onLink(link: app.fernreader.core.pdf.PdfLink) = followLink(link)
            override fun onAnnotation(id: String) { sessionId?.let { _events.emit(FromWeb.AnnotationTapped(sessionId = it, id = id)) } }
            override fun onPainted() {
                val sid = sessionId ?: return
                Probe.ev("pdf_painted", "ms=${android.os.SystemClock.uptimeMillis() - openAt}")
                _events.emit(FromWeb.Painted(sessionId = sid))
            }
        }
    }

    override fun send(m: ToWeb) { main.post { handle(m) } }

    private fun handle(m: ToWeb) {
        try {
            when (m) {
                is ToWeb.Open -> open(m)
                is ToWeb.Close -> close()
                is ToWeb.Next -> view.turn(1)
                is ToWeb.Prev -> view.turn(-1)
                is ToWeb.GoTo -> { goTo(m.target); seek(m.id) }
                is ToWeb.GoToFraction -> { view.goToPage(PdfProgress.pageAt(m.fraction, view.pageCount)); seek(m.id) }
                is ToWeb.GoToOffset -> view.goToPage(m.sectionIndex)
                is ToWeb.GoToText -> goToText(m)
                is ToWeb.ClearSearchHighlight -> { hitJob?.cancel(); view.clearHit() }
                is ToWeb.Back -> back()
                is ToWeb.SetSettings -> apply(m.settings)
                is ToWeb.SetBookmarks -> if (m.sessionId == sessionId) {
                    bookmarks = m.cfis
                    _events.emit(FromWeb.PageBookmarks(sessionId = m.sessionId, cfis = onPage(view.currentPage())))
                }
                is ToWeb.TextOffsets -> if (m.sessionId == sessionId) {
                    _events.emit(FromWeb.TextOffsets(sessionId = m.sessionId, id = m.id, offsets = m.cfis.map { c -> PdfLocator.parse(c)?.let { listOf(it.page, 0) } ?: listOf(-1, -1) }))
                }
                is ToWeb.RangeText -> if (m.sessionId == sessionId) rangeText(m)
                is ToWeb.Ping -> _events.emit(FromWeb.Pong(id = m.id))
                // C-118 (6): the user's marks and the selection
                is ToWeb.SetAnnotations -> if (m.sessionId == sessionId) view.marks.setAll(m.items)
                is ToWeb.AddAnnotation -> if (m.sessionId == sessionId) view.marks.put(m.id, m.cfi, m.color, m.style)
                is ToWeb.RemoveAnnotation -> if (m.sessionId == sessionId) view.marks.remove(m.id)
                is ToWeb.ClearSelection -> view.marks.clearSelection()
                // EPUB-only messages: nothing to do.
                else -> Unit
            }
        } catch (e: Exception) { // never let a message crash the app (R-002)
            Log.w("EPR", "pdf: ${m::class.simpleName} failed: $e")
        }
    }

    private fun open(m: ToWeb.Open) {
        close()
        val sid = m.sessionId
        val book = books.pdfBook(sid) ?: run {
            _events.emit(FromWeb.Error(sessionId = sid, kind = "open", message = "no such PDF session")); return
        }
        sessionId = sid
        m.history?.let { linkHistory.addAll(it) } // C-132 (7): the tab's history from its last session
        openAt = android.os.SystemClock.uptimeMillis()
        apply(m.settings)
        openJob = scope.launch {
            try {
                val doc = book.document
                val sizes = doc.pageSizes()
                val tree = try { doc.outline() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
                if (sessionId != sid) return@launch
                outline = tree.flatten()
                toc = outline.map { TocItem(label = it.title, href = if (it.page >= 0) "pdf:p=${it.page}" else "", depth = it.depth, missing = it.page < 0, index = it.page) }
                _events.emit(
                    FromWeb.Opened(
                        sessionId = sid, identifier = book.identifier, title = book.title, authors = book.authors, dir = "ltr",
                        fixedLayout = true, sections = sizes.size, toc = toc, sizes = PdfProgress.sectionSizes(sizes.size),
                    ),
                )
                val start = m.position?.let { PdfLocator.parse(it) }?.let { it as? PdfLocator.Position ?: PdfLocator.Position(it.page) }
                view.show(doc, sizes, start)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("EPR", "pdf open failed: $e")
                if (sessionId == sid) _events.emit(FromWeb.Error(sessionId = sid, kind = "open", message = e.message ?: e.toString()))
            }
        }
    }

    private fun close() {
        openJob?.cancel(); openJob = null
        sessionId = null
        toc = emptyList(); outline = emptyList(); bookmarks = emptyList()
        lastCfi = null; lastPage = -1; seekId = null
        linkHistory.clear()
        hitJob?.cancel(); hitJob = null
        view.close()
    }

    fun destroy() { close(); view.destroy(); scope.cancel() }

    private fun apply(s: WebSettings) {
        view.applySettings(scroll = s.flow == "scrolled", rtl = s.swipeDirection == "rtl", animated = s.pageAnimation != "none")
        view.setColors(PdfPageColors.matrix(s.theme, s.dim), PdfPageColors.surround(s.theme, s.dim))
        view.marks.setLook(s.theme, s.dim)
    }

    /** C-113: the activity stopped ([foreground] false) or started again: the view does no work in between. Main thread. */
    fun setForeground(foreground: Boolean) = view.setForeground(foreground)

    /** C-113: memory is short while in the background: keep only the visible page. Main thread. */
    fun trimMemory() = view.trimMemory()

    /** A contents entry or a stored locator: a position goes exactly there, a range or a bare page to the page's top. */
    private fun goTo(target: String) {
        when (val l = PdfLocator.parse(target)) {
            is PdfLocator.Position -> if (target.contains(";z=")) view.goTo(l) else view.goToPage(l.page)
            is PdfLocator.Range -> view.goToPage(l.page)
            null -> Log.w("EPR", "pdf: not a pdf locator: ${target.take(80)}")
        }
    }

    /**
     * C-118 (5): a search hit: its rects, then the page with the hit outlined (or the page and `hit_not_found`). The hit's
     * offsets are the index's ([PdfText.forIndex]: a hyphenated word whole), mapped back to the page's chars here.
     */
    private fun goToText(m: ToWeb.GoToText) {
        val sid = sessionId ?: return
        val doc = books.pdfBook(sid)?.document ?: return
        val page = m.sectionIndex
        hitJob?.cancel()
        view.clearHit()
        if (page !in 0 until view.pageCount) { notFound(sid); return }
        hitJob = scope.launch {
            val rects = try {
                if (m.length > 0 && m.offset >= 0) {
                    val x = app.fernreader.core.pdf.PdfText.forIndex(doc.text(page))
                    doc.rects(page, x.rawStart(m.offset), x.rawEnd(m.offset + m.length))
                } else emptyList()
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w("EPR", "pdf: hit rects failed: $e"); emptyList() }
            if (sessionId != sid) return@launch
            if (rects.isEmpty()) { view.goToPage(page); notFound(sid) } else view.showHit(page, rects)
        }
    }

    /** C-127: a range's text as a selection's is read (each page's part, joined by a line break); null if it does not parse. */
    private fun rangeText(m: ToWeb.RangeText) {
        val sid = m.sessionId
        val range = PdfLocator.parse(m.cfi) as? PdfLocator.Range
        val doc = books.pdfBook(sid)?.document
        if (range == null || doc == null) { _events.emit(FromWeb.RangeText(sessionId = sid, id = m.id, text = null)); return }
        scope.launch {
            val text = try {
                val pages = (range.page..range.endPage).associateWith { doc.text(it) }
                app.fernreader.core.pdf.PdfSelection.textOf(range) { pages[it].orEmpty() }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w("EPR", "pdf: range text failed: $e"); null }
            if (sessionId == sid) _events.emit(FromWeb.RangeText(sessionId = sid, id = m.id, text = text))
        }
    }

    private fun notFound(sid: String) =
        _events.emit(FromWeb.Error(sessionId = sid, kind = "hit_not_found", message = "The search result was not found on the page."))

    /** F-042/F-044: an internal link goes to its page with a history entry; an external one goes to the app. */
    private fun followLink(link: app.fernreader.core.pdf.PdfLink) {
        val sid = sessionId ?: return
        val target = link.page
        if (target != null && target in 0 until view.pageCount) {
            view.position()?.let { linkHistory += it.toString() }
            sendHistory(sid)
            // C-132 (5): at the destination's place on the page when the PDF says where; else the page's top
            link.dest?.let { view.goToDest(it) } ?: view.goToPage(target)
            return
        }
        val uri = link.uri?.trim().orEmpty()
        if (uri.isNotEmpty()) _events.emit(FromWeb.ExternalLink(sessionId = sid, href = uri))
    }

    /** F-042 Back: to where the last followed link was tapped; with nothing to go back to, only the depth is confirmed. */
    private fun back() {
        val sid = sessionId ?: return
        val at = linkHistory.removeLastOrNull()
        sendHistory(sid)
        if (at != null) goTo(at)
    }

    private fun sendHistory(sid: String) = _events.emit(FromWeb.History(sessionId = sid, depth = linkHistory.size, entries = linkHistory.toList()))

    private fun seek(id: Int?) { if (id != null) seekId = id; relocate(force = true) }

    private fun onPage(page: Int) = bookmarks.filter { PdfLocator.parse(it)?.page == page }

    /** The position, as the controller stores and shows it; sent when it changed (or for a seek). */
    private fun relocate(force: Boolean = false) {
        val sid = sessionId ?: return
        val pos = view.position() ?: return
        val page = view.currentPage()
        val cfi = pos.toString()
        if (cfi != lastCfi || page != lastPage || force) {
            lastCfi = cfi; lastPage = page
            val n = view.pageCount
            val marks = onPage(page)
            _events.emit(
                FromWeb.Relocate(
                    sessionId = sid, cfi = cfi, fraction = PdfProgress.fraction(page, n), sectionIndex = page, tocHref = tocHref(page),
                    page = 1, pages = 1, bookmarks = marks.ifEmpty { null }, textOffset = 0, textEnd = 0,
                ),
            )
        }
        seekId?.let { seekId = null; _events.emit(FromWeb.Seeked(sessionId = sid, id = it)) }
    }

    /** The contents entry the page belongs to: the last one (in reading order) starting on or before it. */
    private fun tocHref(page: Int): String? {
        var best: PdfOutlineEntry? = null
        for (e in outline) if (e.page in 0..page && (best == null || e.page >= best.page)) best = e
        return best?.let { "pdf:p=${it.page}" }
    }

    /** Tests and the bench: the view's last turn time (ms), or -1. */
    val lastTurnMs: Long get() = view.lastTurnMs
}
