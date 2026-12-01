package app.fernreader.reader

import app.fernreader.core.data.Annotation
import app.fernreader.core.data.AnnotationPort
import app.fernreader.core.data.AnnotationStyle
import app.fernreader.core.data.Bookmark
import app.fernreader.core.data.HighlightColors
import app.fernreader.core.search.PdfIndexKey
import app.fernreader.reader.selection.SelectionCardModel
import app.fernreader.core.data.BookmarkPort
import app.fernreader.core.data.BookFormat
import app.fernreader.core.data.LibraryRepository
import app.fernreader.core.data.OpenedBookInfo
import app.fernreader.core.data.PositionWriter
import app.fernreader.core.data.Align
import app.fernreader.core.data.Flow
import app.fernreader.core.data.PageNumbers
import app.fernreader.core.data.PageAnimation
import app.fernreader.core.data.SwipeDirection
import app.fernreader.core.data.ScrollChapters
import app.fernreader.core.data.ReaderSettings
import app.fernreader.core.data.SearchHistoryPort
import app.fernreader.core.data.ReaderSheetTab
import app.fernreader.core.data.SettingsPort
import app.fernreader.core.data.SourceRef
import app.fernreader.core.epub.PositionMap
import app.fernreader.core.epub.pages.BookPages
import app.fernreader.core.epub.pages.PageSource
import app.fernreader.core.epub.TextPos
import app.fernreader.core.epub.chunk.ChunkMap
import app.fernreader.core.epub.meta.BookIdentity
import app.fernreader.reader.bridge.BridgeJson
import app.fernreader.reader.bridge.FromWeb
import app.fernreader.reader.bridge.ToWeb
import app.fernreader.reader.bridge.TocItem
import app.fernreader.reader.bridge.WebSettings
import app.fernreader.reader.bridge.WebAnnotation
import app.fernreader.reader.bridge.WebTexts
import app.fernreader.reader.search.ReaderSearch
import app.fernreader.reader.search.SearchBookRef
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import app.fernreader.core.data.AnnotationUnion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface ReaderError {
    data class Open(val reason: OpenFailure) : ReaderError
    data class Engine(val kind: String, val message: String) : ReaderError
    /** R-008: the open book's file was deleted or replaced; the book was closed. */
    data object FileChanged : ReaderError
}

/** C-104: how long system bars swiped in over the fullscreen reader stay before they hide again by themselves. */
const val BARS_REVEAL_MS = 3_000L

/**
 * C-130: bottom messages only for what failed or could not be done, or for data just lost that Undo brings back;
 * never to confirm a change the screen already shows.
 */
enum class Notice { MissingTarget, HitNotFound, NoAppForLink, HighlightRemoved }

data class ReaderUiState(
    val open: Boolean = false,
    val loading: Boolean = false,
    val title: String = "",
    /** The book's authors from `opened` (C-073: the title dialog). */
    val authors: List<String> = emptyList(),
    val toc: List<TocItem> = emptyList(),
    val currentTocHref: String? = null,
    /** Book fraction of the current location (seek slider, F-034). */
    val fraction: Double = 0.0,
    val chromeVisible: Boolean = false,
    /**
     * C-104: the system bars are showing over the fullscreen reader because the user swiped them in from the top or bottom
     * edge, without the controls. They hide again after [BARS_REVEAL_MS] or at the next tap on the page.
     */
    val barsRevealed: Boolean = false,
    val tocVisible: Boolean = false,
    /** The Contents panel's tab (F-041, F-062); opening the panel always starts on Contents. */
    val contentsTab: ContentsTab = ContentsTab.Contents,
    /** F-041: the open book's bookmarks, in book order (live). */
    val bookmarks: List<Bookmark> = emptyList(),
    /** F-041: the visible page holds a bookmark: the marker is drawn and the bookmark button is filled. */
    val bookmarked: Boolean = false,
    val searchVisible: Boolean = false,
    /** C-095: the reader's settings sheet (its tab is [ReaderSettings.sheetTab]). */
    val sheetVisible: Boolean = false,
    /** F-043: the footnote popup is shown (in the web page); Back closes it. */
    val footnoteOpen: Boolean = false,
    /** F-044: an external link waiting for the reader's confirmation (a dialog); Back cancels it. */
    val externalLink: ExternalLink? = null,
    /** F-062: the open book's highlights and underlines, in book order (live; read once the first page is painted). */
    val annotations: List<Annotation> = emptyList(),
    /** F-061: the sheet of a tapped highlight (colour, style, note, remove); Back or a tap on the page closes it. */
    val annotationSheet: AnnotationSheet? = null,
    val notice: Notice? = null,
    /** C-083: book page labels of the bookmarks and highlights, by their stored (original) CFI; filled as they resolve. */
    val bookPageLabels: Map<String, String> = emptyMap(),
    /** C-083: the "Go to page" dialog is shown (Book pages only). */
    val goToPageVisible: Boolean = false,
    val error: ReaderError? = null,
    val source: SourceRef? = null,
    /** C-118: the open book is a PDF, shown by the PDF page view instead of the WebView. */
    val pdf: Boolean = false,
    /** C-120: the picture shown in the full-screen image viewer over the page; Back, a tap or a flick down closes it; a long-press on the picture opens it. */
    val image: ShownImage? = null,
    /** C-122: the open book's library id, once `opened` has recorded it (its tab learns which book it holds). */
    val bookId: String? = null,
    /** C-122: the tab switcher is shown over the page; Back closes it. */
    val tabsVisible: Boolean = false,
)

/** C-120: a picture of the open book in the image viewer: its entry [path] in session [sessionId], and its [alt] text. */
data class ShownImage(val sessionId: String, val path: String, val alt: String)

/**
 * Drives one open book at a time: open → `opened` (identity, record, resume) → `relocate` (positions) → close.
 * Confined to [scope] (the main thread in the app). Never blocks: database and file work are suspending calls
 * on their own dispatchers, and close() returns at once (R-005).
 *
 * [positions] is a Deferred because PositionWriter.create seeds its clock from the database (suspend, IO); it is
 * awaited only when a position is stored.
 *
 * The close-out (last position, session release) runs on [closeScope], an app-scoped scope, so it also completes
 * when [scope] (the activity's lifecycleScope) is already cancelled, e.g. from onDestroy.
 *
 * Failures (database, opener) never escape: each event is handled on its own, and a failure the reader can see is
 * shown as [ReaderError] (R-002).
 */
class ReaderController(
    private val reader: ReaderPort,
    private val opener: BookOpenerPort,
    private val library: LibraryRepository,
    private val positions: Deferred<PositionWriter>,
    private val scope: CoroutineScope,
    private val texts: WebTexts,
    private val probe: EventProbe = EventProbe.None,
    private val closeScope: CoroutineScope = scope,
    /** Where [settings] are stored (F-100 persistence); null in tests that do not care. */
    private val settingsStore: SettingsPort? = null,
    /** In-book search (F-050); null in tests that do not care. The panel is useless without it but harmless. */
    private val search: SearchPort? = null,
    /** Where the per-book search history lives; null in tests that do not care. */
    private val searchHistory: SearchHistoryPort? = null,
    /** Opens external links in another app (F-044); null in tests that do not care (links are then dropped). */
    private val links: ExternalLinkOpener? = null,
    /** Bookmarks (F-041); null in tests that do not care (the bookmark button then does nothing). */
    private val bookmarks: BookmarkPort? = null,
    /** Highlights and underlines (F-060, F-061); null in tests that do not care (those menu items then do nothing). */
    private val annotations: AnnotationPort? = null,
    /** The selection menu's Copy and Share (F-060); null in tests that do not care. */
    private val textActions: TextActions? = null,
    /** C-109: the phone's brightness, which the display panel's slider matches. */
    val screenBrightness: app.fernreader.reader.display.ScreenBrightness = app.fernreader.reader.display.ScreenBrightness.Unknown,
    /** R-008 / C-108 (b): the open book's file, checked before a write that depends on it; null: not watched. */
    private val bookFile: BookFileCheck? = null,
    /**
     * C-113 (b): where work the reader is not waiting on runs (the stored screen-page counts, read and written); the app
     * passes its background-priority threads. Empty: the calling coroutine's dispatcher.
     */
    private val background: CoroutineContext = EmptyCoroutineContext,
    /**
     * C-118: the PDF page view, which speaks the same protocol as the WebView [reader]; a book the opener reports as a
     * PDF is shown there. Null: no PDF view (tests that do not care); a PDF then opens in [reader] like any book.
     */
    private val pdfReader: ReaderPort? = null,
) {
    /**
     * [map] is the opened book's (M8: its ChunkMap when a huge document was split): every CFI, section index and text
     * position the web side sends is virtual and becomes original through it before it is stored or compared with
     * stored data; every stored one becomes virtual before it is sent.
     */
    private class Session(
        val id: String, val ref: SourceRef, val cdDigest: String, val size: Long, val hadPosition: Boolean,
        val map: PositionMap = PositionMap.Identity,
        /** C-118: a PDF, shown by the PDF page view. */
        val pdf: Boolean = false,
        /** C-131: the stored format ([BookFormat]); MOBI and FB2 show in the WebView through foliate's converters. */
        val format: String = if (pdf) BookFormat.PDF else BookFormat.EPUB,
        /** C-131: the library identity the opener computed (MOBI, FB2); null = from `opened`'s identifier and [cdDigest]. */
        val identityKey: String? = null,
    ) {
        /** The search index's key: [cdDigest], or for a PDF that with the PDF text version (C-132 (3)). */
        val searchKey: String get() = if (pdf) PdfIndexKey.of(cdDigest) else cdDigest
        var bookId: String? = null
        var last: PositionWriter.Update? = null
        var painted = false
        var stats: List<SectionStat>? = null
        var sections = 0
        /** Section sizes from `opened`, for where a seek lands (C-073). */
        var sizes: List<Long> = emptyList()
        /**
         * Id of the slider seek sent while its preview shows: the preview stays until the next `relocate` (where it
         * landed) or that seek's `seeked` (which also comes when there was no location to report). A new drag clears it.
         */
        var seekSent: Int? = null
        /** The book's page-progression-direction from `opened` ("ltr" | "rtl"). */
        var dir = "ltr"
        /** A fixed-layout book (`opened`): C-087, it always shows its own pages (book pages), under every Page numbers setting. */
        var fixedLayout = false
        /**
         * Id of the resume jump sent after `opened` (same book, new source) until the web side answers `seeked`.
         * Relocates before that are where the book opened (its start), not where the reader is: not stored (R-009).
         */
        var seek: Int? = null
        /**
         * F-042: entries in the web side's followed-links history, as last reported (`history`) and lowered at once by
         * each Back sent, so Back decides synchronously (R-005) and repeated Backs never wait for the web side.
         */
        var linkDepth = 0
        /** `back` commands sent and not yet answered by a `history`. */
        var pendingBacks = 0
        /** C-132 (7): the followed-links history itself (virtual CFIs, oldest first), as last reported or handed over. */
        var linkEntries: List<String> = emptyList()
        /** F-041: the book's bookmarks as last read (book order), watched from `opened` until the session ends. */
        var bookmarkList: List<Bookmark> = emptyList()
        var bookmarkJob: Job? = null
        /** Virtual CFIs of the bookmarks on the visible page, as the web side reported them (edited at once by add/remove). */
        var marks: Set<String> = emptySet()
        /** The latest location, which a new bookmark takes. */
        var at: FromWeb.Relocate? = null
        /** An add/remove is being written: a second tap meanwhile is ignored (no duplicate bookmarks). */
        var bookmarkBusy = false
        /** F-060: the settled text selection as the web side last reported it (virtual CFI); null when there is none. */
        var selection: FromWeb.Selection? = null
        /** F-062: the book's annotations as last read (book order), watched from the first `painted` until the session ends. */
        var annotationList: List<Annotation> = emptyList()
        var annotationJob: Job? = null
        /**
         * F-061: what the web side draws, by id (virtual CFIs), so each change is sent once: null until the first
         * `setAnnotations`; then every list change goes as a delta, and changes made here are not sent twice.
         */
        var drawn: MutableMap<String, WebAnnotation>? = null
        /** The annotation removed last, for Undo. */
        var removed: Annotation? = null
        /** C-083: list CFIs (original) asked of the web side for their book pages, and the open requests by id. */
        val pagesAsked = HashSet<String>()
        val pageRequests = HashMap<Int, List<String>>()
        /** C-108 (c): the screen-page counter's latest layout generation (`countReady`) and its key. */
        var countGen = -1
        var countKey: String? = null
        /** The generation the web side was asked to count (and not told to stop), or -1. */
        var countAsked = -1
        /** The generation whose counts came from storage, or -1. */
        var countStored = -1
        /** The asked generation's counts as they arrive, stored once complete. */
        var countLinear: List<Int>? = null
        val countAcc = HashMap<Int, Int>()
        /** C-127: the open `rangeText` requests (a merged annotation's text) by id. */
        val rangeTexts = HashMap<Int, CompletableDeferred<String?>>()
    }

    private val _state = MutableStateFlow(ReaderUiState())
    val state: StateFlow<ReaderUiState> = _state
    private val _contentsDrag = MutableStateFlow<Float?>(null)
    /** C-097: where a finger holds the Contents panel (0 = off screen, 1 = open), null when none does. */
    val contentsDrag: StateFlow<Float?> = _contentsDrag
    private val _seekPreview = MutableStateFlow<SeekPreview?>(null)
    /** C-073: where the dragged slider would land (chapter and page); null when it is not dragged. */
    val seekPreview: StateFlow<SeekPreview?> = _seekPreview
    private var session: Session? = null
    /** C-118: the view that shows the open book (the WebView [reader], or [pdfReader] for a PDF); messages go there. */
    private var readerView: ReaderPort = reader
    private var openJob: Job? = null
    private var closing: Job? = null
    private var seeks = 0
    /** Text sizes of the open book's spine items (page estimates); null until loaded or if unreadable. */
    val sectionStats: List<SectionStat>? get() = session?.stats
    private val totals = PageTotals(probe)
    /** Page indicator: "page N", then "page N of ≈ M", then exact (F-034, C-016, C-017). */
    val page: StateFlow<PageIndicator> = totals.state
    private val bookNumbers = BookPageNumbers()
    /** C-083: the book page at the visible location (null page until the book's pages are known). */
    val bookPage: StateFlow<PageIndicator> = bookNumbers.state
    /** C-083: the book's pages could not be computed (an unreadable book): Book pages falls back to screen pages. */
    private val bookPagesMissing = MutableStateFlow(false)
    /** C-087: the open book is fixed-layout (`opened`): its own pages are shown under every Page numbers setting. */
    private val fixedLayoutBook = MutableStateFlow(false)
    private var listRequests = 0
    /** Counted pages of a section in the current layout (diagnostics for the C-003 agreement test). */
    fun countedPages(index: Int): Int? = totals.counted(index)
    private val _settings = MutableStateFlow(ReaderSettings())
    /** Display settings (F-070..F-075), one value for every book. */
    val settings: StateFlow<ReaderSettings> = _settings
    private val _powerSave = MutableStateFlow(false)
    /** C-107: Battery Saver applies to the reader now: the phone is in power save mode and the setting follows it. */
    val batterySaving: StateFlow<Boolean> = combine(_settings, _powerSave) { set, p -> set.batterySaving(p) }
        .stateIn(scope, SharingStarted.Eagerly, false)
    /** C-107: the settings the reader shows ([ReaderSettings.effective]); [settings] stays what the reader chose and saved. */
    val shownSettings: StateFlow<ReaderSettings> = combine(_settings, _powerSave) { set, p -> set.effective(p) }
        .stateIn(scope, SharingStarted.Eagerly, ReaderSettings())
    private fun saving() = _settings.value.batterySaving(_powerSave.value)
    /**
     * C-083: what the indicator, the bar and the lists show: book pages or screen pages, as the Page numbers setting says.
     * C-107: while Battery Saver applies, the position in percent where screen pages would show (the counter is off).
     */
    val shownPage: StateFlow<PageIndicator> = combine(
        combine(_settings, _powerSave, bookPagesMissing, fixedLayoutBook) { set, p, missing, fixed -> ShownPages(useBookPages(set, fixed) && !missing, set.batterySaving(p)) },
        totals.state, bookNumbers.state, _state.map { it.fraction }.distinctUntilChanged(),
    ) { src, screen, book, fraction -> shownIndicator(src.bookPages, src.saving, screen, book, fraction) }
        .stateIn(scope, SharingStarted.Eagerly, PageIndicator(null, null, false, false))
    private data class ShownPages(val bookPages: Boolean, val saving: Boolean)
    /**
     * C-083: Book pages are what the reader shows (the setting, or a fixed-layout book (C-087), and the book has them):
     * go to page and the lists' book pages.
     */
    val bookPagesInUse: StateFlow<Boolean> = combine(_settings, bookPagesMissing, fixedLayoutBook) { set, missing, fixed -> useBookPages(set, fixed) && !missing }
        .stateIn(scope, SharingStarted.Eagerly, false)
    private val bookPagesShown: Boolean get() = useBookPages(_settings.value, fixedLayoutBook.value) && bookNumbers.pages != null
    /** Book pages under the Page numbers setting; a fixed-layout book shows its own pages under every setting (C-087). */
    private fun useBookPages(set: ReaderSettings, fixedLayout: Boolean) = fixedLayout || set.pageNumbers == PageNumbers.BOOK_PAGES
    /**
     * C-108 (c): the screen-page counts are shown ([shownPage] shows screen pages): a Screen setting, or Book pages for a
     * book without them, and Battery Saver does not apply (C-107: a percentage instead). Only then does the counter run.
     */
    private fun screenPagesShown() = !saving() && !(useBookPages(_settings.value, fixedLayoutBook.value) && !bookPagesMissing.value)
    /**
     * C-132 (7): each tab's followed-links history (F-042) while another tab is shown: original CFIs (or `pdf:` positions),
     * oldest first, by library book id (or by source key for a book not yet in the library). Kept when a book closes for
     * another (a tab switch), handed back when it opens again, dropped with its tab ([forgetLinkHistory]). Memory only:
     * a tab restored after a restart starts with no history, as a book opened from the library does.
     */
    private val linkHistories = HashMap<String, List<String>>()

    /** C-132 (7): the tab of [key] (library book [bookId]) closed: its followed-links history goes. */
    fun forgetLinkHistory(key: String, bookId: String?) {
        linkHistories.remove(key)
        bookId?.let { linkHistories.remove(it) }
    }

    /** C-132 (7): all tabs closed. */
    fun forgetAllLinkHistories() = linkHistories.clear()

    /** C-132 (7): the closing session's history stays with its tab (the entries Back has not popped yet). */
    private fun keepLinkHistory(s: Session) {
        val entries = s.linkEntries.take(s.linkDepth.coerceAtLeast(0)).map(s.map::cfiToOriginal)
        linkHistories.remove(s.ref.key)
        s.bookId?.let { linkHistories.remove(it) }
        if (entries.isNotEmpty()) linkHistories[s.bookId ?: s.ref.key] = entries
    }

    /** F-050 search state for the open book (reset when another opens). */
    val searcher = ReaderSearch(
        scope, search, searchHistory, probe,
        book = { session?.let { s -> s.bookId?.let { SearchBookRef(it, s.searchKey, s.id) } } },
        toc = { _state.value.toc },
        jump = { h -> goToText(TextPos(h.spineIndex, h.offset), h.length, h.text) },
        // Hits are in original sections, the contents' indexes in the reader's (virtual) ones.
        section = { h -> session?.map?.textToVirtual(TextPos(h.spineIndex, h.offset))?.spineIndex ?: h.spineIndex },
        hidePanel = ::hideSearch,
    )
    private var landscape = false
    private val _systemDark = MutableStateFlow(false)
    /** C-105: the phone's dark mode, which the System theme follows (see [setSystemDark]). */
    val systemDark: StateFlow<Boolean> = _systemDark.asStateFlow()
    private var topInset = 0
    private var saveJob: Job? = null
    /** Settings are read before the first open is sent, so a book never opens with the defaults first. */
    private val settingsLoaded: Deferred<Unit> = scope.async {
        try {
            settingsStore?.get(ReaderSettings.KEY)?.let { _settings.value = ReaderSettings.decode(it) }
            totals.scope = _settings.value.pageNumbers.screenScope
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed("reading settings", e, showIfOpen = false)
        }
    }

    init {
        // C-118: each view's events count only while it shows the book (a WebView error never reaches an open PDF).
        for (source in listOfNotNull(reader, pdfReader)) scope.launch {
            source.events.collect { m ->
                if (source !== readerView) return@collect
                try {
                    on(m)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed("event ${m::class.simpleName}", e, showIfOpen = m is FromWeb.Opened)
                }
            }
        }
    }

    /** Logs a failure; shows it when the reader is still open and the failure means the book cannot be used. */
    private fun failed(where: String, e: Exception, showIfOpen: Boolean) {
        println("ReaderController: $where failed: $e")
        probe.ev("controller_error", "$where: $e")
        if (showIfOpen && _state.value.open) {
            _state.update { it.copy(loading = false, error = ReaderError.Engine(STORAGE, e.message ?: e.toString())) }
        }
    }

    fun open(ref: SourceRef) {
        close()
        totals.reset()
        bookNumbers.reset(); bookPagesMissing.value = false; fixedLayoutBook.value = false
        searcher.reset()
        _state.value = ReaderUiState(open = true, loading = true, source = ref); _seekPreview.value = null
        val previous = closing
        openJob = scope.launch {
            previous?.join() // the last position of the book just closed is stored before we read positions
            val (known, saved) = try {
                library.knownBookId(ref).let { it to it?.let { id -> library.position(id) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("open: reading the library", e, showIfOpen = true)
                return@launch
            }
            // Not cancellable: a session the opener produced must be seen here, so a Back during the open (which
            // cancels this job) releases it at once instead of leaving it registered until the next open.
            var produced: OpenResult? = null
            val r = try {
                withContext(NonCancellable) { opener.open(ref).also { produced = it } }
            } catch (e: CancellationException) {
                (produced as? OpenResult.Ok)?.let { release(it.sessionId) }
                throw e
            } catch (e: Exception) { // BookOpener maps its own failures; this is the last guard (R-002)
                failed("open: opening the file", e, showIfOpen = false)
                OpenResult.Failed(OpenFailure.NO_ACCESS)
            }
            if (!isActive) { // closed (Back) while the opener was working
                if (r is OpenResult.Ok) release(r.sessionId)
                return@launch
            }
            when (r) {
                is OpenResult.Failed -> _state.update { it.copy(loading = false, error = ReaderError.Open(r.reason)) }
                is OpenResult.Ok -> try {
                    val pdf = r.format == BookFormat.PDF && pdfReader != null
                    val s = Session(r.sessionId, ref, r.cdDigest, r.size, hadPosition = saved != null, map = r.map, pdf = pdf,
                        format = if (pdf) BookFormat.PDF else r.format, identityKey = r.identityKey).also { it.bookId = known }
                    val p = if (pdf) pdfReader!! else reader
                    if (pdf) _state.update { it.copy(pdf = true) } // the PDF view takes the WebView's place (ReaderSurface)
                    p.isReady.first { it }
                    settingsLoaded.await()
                    readerView = p
                    session = s
                    // C-132 (7): the tab's followed-links history from its last session; Back walks it as before the switch
                    val history = (known?.let { linkHistories[it] } ?: linkHistories[ref.key]).orEmpty().map(s.map::cfiToVirtual)
                    s.linkEntries = history; s.linkDepth = history.size
                    probe.ev("open_sent", ref.key)
                    readerView.send(ToWeb.Open(sessionId = s.id, position = saved?.cfi?.let(s.map::cfiToVirtual), texts = texts, settings = web(),
                        continued = (s.map as? ChunkMap)?.continuedSections?.takeIf { it.isNotEmpty() },
                        format = s.format.takeIf { it == BookFormat.MOBI || it == BookFormat.FB2 },
                        history = history.takeIf { it.isNotEmpty() }))
                } catch (e: CancellationException) {
                    release(r.sessionId)
                    throw e
                }
            }
        }
    }

    /**
     * Per-section text sizes for the page estimate, after the first page is on screen (never delays it): from the
     * book cache for this file version, else extracted on the opener's I/O thread and cached. Then the C-083 book pages.
     * Stats never wait for the pages pass: cached ones are published first; a chunked book (M8) gets its own (its
     * parts) before the pages pass over the original document, one pass at a time (both at once would hold the huge
     * document's text twice, the memory pressure C-003 met); only an unchunked book's first open takes them from the
     * pages pass, which reads the book once for both.
     */
    private fun loadStats(s: Session) {
        scope.launch {
            val id = s.bookId ?: return@launch
            try {
                val kind = statsKind(s.map)
                val publish: (List<SectionStat>?) -> Unit = { st ->
                    if (session === s) {
                        s.stats = st
                        probe.ev("stats_ready", "${st?.size}")
                        onStats(s)
                    }
                }
                var stats = library.cached(id, kind, s.cdDigest)?.let { runCatching { BridgeJson.decodeFromString(STATS, it) }.getOrNull() }
                var statsTried = stats != null
                suspend fun ownStats() {
                    statsTried = true
                    stats = opener.sectionStats(s.id)?.also { library.storeCache(id, kind, s.cdDigest, BridgeJson.encodeToString(STATS, it)) }
                }
                val shared = s.map === PositionMap.Identity // the pages pass can give the stats
                if (stats == null && !shared) ownStats()
                if (statsTried) publish(stats)
                if (session !== s) return@launch
                // C-083: the book pages, stored with the book once computed. A fixed-layout book's are its own pages
                // (C-087): print labels from a page list, else 1..N; if they can't be computed, the 1..N it has shown
                // since `opened`.
                val computed = try {
                    library.bookPages(id, s.cdDigest) ?: opener.bookPages(s.id, withStats = !statsTried, fixedLayout = s.fixedLayout)?.let { r ->
                        if (!statsTried && r.stats != null) {
                            statsTried = true
                            stats = r.stats
                            library.storeCache(id, kind, s.cdDigest, BridgeJson.encodeToString(STATS, r.stats))
                            publish(stats)
                        }
                        library.storeBookPages(id, s.cdDigest, r.pages)
                        r.pages
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed("loading book pages", e, showIfOpen = false); null
                }
                val pages = computed ?: if (s.fixedLayout) bookNumbers.pages else null
                if (session !== s) return@launch
                bookNumbers.setPages(pages, s.map)
                bookPagesMissing.value = pages == null
                resolveCount(s) // a book without book pages shows screen pages
                probe.ev("book_pages_ready", pages?.let { "${it.source} ${it.count}" } ?: "none")
                requestListPages(s)
                if (!statsTried) {
                    ownStats()
                    publish(stats)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("loading section stats", e, showIfOpen = false)
            }
            // The search index starts last, so its text pass never competes with the first page or the stats (5.1).
            try {
                if (session === s) {
                    search?.ensureIndex(id, s.searchKey, s.id) // C-118 (5): a PDF's pages too, the same way
                    searcher.watchTextLayer() // a scanned PDF says it has no searchable text
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("starting the search index", e, showIfOpen = false)
            }
        }
    }

    private fun onStats(s: Session) = totals.setStats(s.stats, s.sections)

    /**
     * C-108 (c): what the screen-page counter does for the latest layout generation. Screen pages not shown: nothing (a
     * running count stops). Shown: the counts stored for this book and layout, else the web side counts them.
     */
    private fun resolveCount(s: Session) {
        val gen = s.countGen
        val key = s.countKey ?: return
        if (session !== s) return
        if (!screenPagesShown()) {
            if (s.countAsked == gen) { s.countAsked = -1; readerView.send(ToWeb.CountPages(sessionId = s.id, gen = gen, run = false)) }
            return
        }
        if (s.countAsked == gen || s.countStored == gen) return
        val bookId = s.bookId ?: return
        scope.launch {
            val stored = try {
                withContext(background) {
                    library.cached(bookId, countsKind(s.map, key), s.cdDigest)?.let { runCatching { BridgeJson.decodeFromString(StoredCounts.serializer(), it) }.getOrNull() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("reading stored page counts", e, showIfOpen = false); null
            }
            if (session !== s || s.countGen != gen || s.countAsked == gen || s.countStored == gen || !screenPagesShown()) return@launch
            if (stored != null) {
                s.countStored = gen
                probe.ev("page_counts_stored", "gen=$gen")
                totals.onCounts(FromWeb.PageCounts(sessionId = s.id, gen = gen, linear = stored.linear, counts = stored.counts, done = true))
            } else {
                s.countAsked = gen
                readerView.send(ToWeb.CountPages(sessionId = s.id, gen = gen, run = true))
            }
        }
    }

    /** C-108 (c): the asked generation's counts; once complete they are stored for this book and layout. */
    private fun collectCounts(s: Session, m: FromWeb.PageCounts) {
        if (m.gen != s.countGen || m.gen != s.countAsked) return
        m.linear?.let { s.countLinear = it }
        for (c in m.counts) if (c.size == 2) s.countAcc[c[0]] = c[1]
        if (!m.done) return
        val linear = s.countLinear ?: return
        val bookId = s.bookId ?: return
        if (!linear.all { it in s.countAcc }) return
        val counts = StoredCounts(linear, linear.map { listOf(it, s.countAcc.getValue(it)) })
        val kind = countsKind(s.map, s.countKey ?: return)
        closeScope.launch(background) {
            try { library.storeCache(bookId, kind, s.cdDigest, BridgeJson.encodeToString(StoredCounts.serializer(), counts)) } catch (e: CancellationException) { throw e } catch (e: Exception) { failed("storing page counts", e, showIfOpen = false) }
        }
    }

    /** C-073: the slider is dragged to [fraction]: preview the chapter (contents entry) and page a release lands on. */
    fun previewSeek(fraction: Double) {
        val s = session ?: return
        val f = fraction.coerceIn(0.0, 1.0)
        val (section, inSection) = sectionAt(s.sizes, f) ?: run { s.seekSent = null; _seekPreview.value = SeekPreview(f, null, PageIndicator(null, null, false, false)); return }
        val st = _state.value
        val entry = tocEntryAt(st.toc, section, inSection, st.currentTocHref.takeIf { s.at?.sectionIndex == section })
        val page = when {
            bookPagesShown -> bookNumbers.previewAt(section, inSection)
            saving() -> percentIndicator(f) // C-107: no screen pages while Battery Saver applies
            else -> totals.previewAt(section, inSection)
        }
        s.seekSent = null // a new drag: the preview is the user's, not a seek's waiting to land
        _seekPreview.value = SeekPreview(f, entry?.label?.trim()?.takeIf { it.isNotEmpty() }, page)
    }

    /** C-073: the drag ended without a seek: the bar shows the current position again. */
    fun cancelSeek() { _seekPreview.value = null }

    /**
     * F-034 seek slider: jump to [fraction] of the book. A preview (C-073) stays until the jump has landed: its
     * `relocate`, or its `seeked` (the command carries an id).
     */
    fun seek(fraction: Double) {
        val s = session ?: return
        val id = ++seeks
        s.seekSent = id.takeIf { _seekPreview.value != null }
        probe.ev("seek_cmd", "$fraction")
        readerView.send(ToWeb.GoToFraction(fraction = fraction.coerceIn(0.0, 1.0), id = id))
    }

    /** Releases a session that never became [session] (the open was cancelled); never throws. */
    private suspend fun release(sessionId: String) = withContext(NonCancellable) {
        try {
            opener.close(sessionId)
        } catch (e: Exception) {
            failed("open: releasing a cancelled session", e, showIfOpen = false)
        }
    }

    /** Back from the reader (R-005): returns immediately; the engine and the session close in the background. */
    fun close() {
        openJob?.cancel(); openJob = null
        barsJob?.cancel(); barsJob = null
        val s = session
        session = null
        s?.bookmarkJob?.cancel()
        s?.annotationJob?.cancel()
        s?.let(::saveNote) // a sheet open when the book closes keeps its note
        s?.let(::keepLinkHistory) // C-132 (7): a tab switch keeps the tab's history
        searcher.reset()
        selectionCard.hide()
        bookNumbers.reset(); fixedLayoutBook.value = false
        _state.value = ReaderUiState(); _seekPreview.value = null; _contentsDrag.value = null
        if (s == null) return
        readerView.send(ToWeb.Close())
        s.bookId?.let { id -> runCatching { search?.bookClosed(id) } } // an unfinished index is finished later (idle job)
        closing = closeScope.launch {
            try {
                s.last?.let { positions.await().writeNow(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("close: storing the last position", e, showIfOpen = false)
            }
            try {
                opener.close(s.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("close: releasing the book", e, showIfOpen = false)
            }
        }
    }

    /**
     * C-108 (e): stores the newest reading position now instead of after the writer's wait: the reader is left (another
     * screen on top) or the app goes to the background. Closing the book stores it too ([close]).
     */
    fun flushPosition() {
        if (session?.last == null) return
        closeScope.launch {
            try { positions.await().flush() } catch (e: CancellationException) { throw e } catch (e: Exception) { failed("storing the position", e, showIfOpen = false) }
        }
    }

    /**
     * Changes the display settings: clamped, applied at once on the page (live preview, F-075), stored 300 ms after the
     * last change (a slider drag writes once).
     */
    fun updateSettings(change: (ReaderSettings) -> ReaderSettings) {
        val before = _settings.value
        val wasSaving = saving()
        val changed = change(before).clamped()
        if (changed == before) return
        val next = changed.withChoicesFrom(before) // C-105/C-106: the reader's choices survive a later change of default
        _settings.value = next
        totals.scope = next.pageNumbers.screenScope
        if (next.pageNumbers != before.pageNumbers) session?.let { requestListPages(it); resolveCount(it) }
        else if (saving() != wasSaving) session?.let { resolveCount(it) } // C-107: "Follow Battery Saver" switched
        if (web(before) != web(next)) {
            // C-110: Extra dim only repaints the page; nothing moves, so no layout change to pin the page number across
            if (web(before).copy(dim = 1.0) != web(next).copy(dim = 1.0)) { bookNumbers.pinHere(); probe.ev("layout_change", "") }
            readerView.send(ToWeb.SetSettings(settings = web()))
        }
        saveJob?.cancel()
        saveJob = closeScope.launch {
            kotlinx.coroutines.delay(300)
            try { settingsStore?.put(ReaderSettings.KEY, next.encode()) } catch (e: CancellationException) { throw e } catch (e: Exception) { failed("storing settings", e, showIfOpen = false) }
        }
    }

    /** C-004: in AUTO flow the orientation decides between pages (portrait) and scrolling (landscape). */
    fun setLandscape(value: Boolean) {
        if (value == landscape) return
        val before = web()
        landscape = value
        if (web() != before) { bookNumbers.pinHere(); probe.ev("layout_change", "flow"); readerView.send(ToWeb.SetSettings(settings = web())) }
    }

    /**
     * C-099: the band at the top of the page the display cutout takes, in CSS px (0 when the page doesn't draw under it).
     * The window's, not a reading setting: the surface reports it, and it goes with the settings to the web side.
     */
    fun setTopInset(value: Int) {
        if (value == topInset) return
        topInset = value
        bookNumbers.pinHere()
        probe.ev("layout_change", "topInset")
        readerView.send(ToWeb.SetSettings(settings = web()))
    }

    /**
     * C-105: whether the phone is in dark mode, which the System theme follows. The activity sets it before the first
     * open and on every configuration change, so the page switches live.
     */
    fun setSystemDark(value: Boolean) {
        if (value == _systemDark.value) return
        val before = web()
        _systemDark.value = value
        if (web() != before) { bookNumbers.pinHere(); probe.ev("layout_change", "systemDark"); readerView.send(ToWeb.SetSettings(settings = web())) }
    }

    /**
     * C-107: whether the phone's Battery Saver (power save mode) is on. The activity sets it when it starts and on every
     * change the system announces; while it applies ([batterySaving]) the page is Black, turns without animation and the
     * screen-page counter does not run. All of it switches live, and back, with the book open; the saved settings stay.
     */
    fun setPowerSave(value: Boolean) {
        if (value == _powerSave.value) return
        val before = web()
        val wasSaving = saving()
        _powerSave.value = value
        if (saving() == wasSaving) return
        probe.ev("battery_saving", "${saving()}")
        if (web() != before) { bookNumbers.pinHere(); probe.ev("layout_change", "batterySaver"); readerView.send(ToWeb.SetSettings(settings = web())) }
        session?.let { resolveCount(it) }
    }

    /**
     * The settings as the web side applies them (AUTO flow resolved by orientation, the System theme by dark mode,
     * C-107 Battery Saver's Black and no animation).
     */
    private fun web(saved: ReaderSettings = _settings.value) = saved.effective(_powerSave.value).let { s -> WebSettings(
        fontScale = s.fontScale, fontFamily = s.fontFamily, lineHeight = s.lineHeight, marginPercent = s.marginPercent,
        align = when (s.align) { Align.PUBLISHER -> "publisher"; Align.START -> "start"; Align.JUSTIFY -> "justify" },
        theme = s.theme.resolve(_systemDark.value).name.lowercase(),
        flow = when (s.flow) { Flow.PAGED -> "paginated"; Flow.SCROLLED -> "scrolled"; Flow.AUTO -> if (landscape) "scrolled" else "paginated" },
        swipeDirection = when (s.swipeDirection) { SwipeDirection.AUTO -> "auto"; SwipeDirection.LTR -> "ltr"; SwipeDirection.RTL -> "rtl" },
        pageAnimation = if (s.pageAnimation == PageAnimation.NONE) "none" else "slide",
        chapters = if (s.scrollChapters == ScrollChapters.ONE_AT_A_TIME) "one-at-a-time" else "continuous",
        topInset = topInset,
        dim = s.pageDim,
    ) }

    /** One page turn through the web side's queue (same path as the bench's `next`/`prev`). */
    private fun turn(t: PageTurn) {
        // C-124 (4): a page turn ends a selection and closes its card
        session?.let { if (it.selection != null || selectionCard.shown) endSelection(it) }
        readerView.send(if (t == PageTurn.Next) ToWeb.Next() else ToWeb.Prev())
    }

    /** The bench's `next`/`prev`: one turn in whichever view shows the book. */
    fun turnPage(next: Boolean) = turn(if (next) PageTurn.Next else PageTurn.Prev)

    /**
     * Volume keys (F-032, C-005), called by the activity for every volume key event on the reader route. Returns true
     * when the event is the reader's (consume it: no volume change, no volume UI): a book is open, no panel or sheet is
     * shown and the setting is not OFF. Only a [press] (key down, not an auto-repeat) turns a page: one page per press;
     * the release and the repeats are consumed too, so the volume never changes in between.
     */
    fun onVolumeKey(volumeDown: Boolean, press: Boolean): Boolean {
        val st = _state.value
        if (session == null || somethingOverThePage(st)) return false
        val t = volumeTurn(volumeDown, _settings.value.volumeKeys) ?: return false
        if (press) { probe.ev("volume_turn", t.name); turn(t) }
        return true
    }

    private fun somethingOverThePage(st: ReaderUiState) = st.error != null || st.tocVisible || st.searchVisible || st.sheetVisible ||
        st.footnoteOpen || st.externalLink != null || st.annotationSheet != null || st.image != null || st.tabsVisible

    /**
     * C-102: whether a gesture from the right edge may take hold of the Contents panel now: a book is shown, with nothing over
     * the page and no text selected (a drag from the strip may be a selection handle's). The app recognises the gesture above
     * the page ([contentsEdgeSwipe]); while the finger holds the panel it goes through [dragContents].
     */
    fun edgeSwipeAllowed(): Boolean {
        val st = _state.value
        val s = session ?: return false
        return st.open && !st.loading && !somethingOverThePage(st) && s.selection == null
    }

    /** C-097: the edge gesture let go of the panel: it opens, or slides back (a release short of opening, or the system took it). */
    fun releaseEdge(open: Boolean) {
        if (open && session != null) showToc()
        _contentsDrag.value = null
    }

    /**
     * C-097: a finger holds the panel at [fraction]. C-115: always, whatever the page-turn animation and Battery Saver: those
     * apply to page turns only.
     */
    fun dragContents(fraction: Float) { _contentsDrag.value = fraction }

    /** C-097: the finger left the panel, after a rightward swipe on it. */
    fun releaseContents(close: Boolean) {
        if (close) hideToc()
        _contentsDrag.value = null
    }

    /** R-008: the book's file went away or was rewritten under the reader: close it safely and say so. */
    fun fileGone() {
        if (!_state.value.open) return
        close()
        _state.value = ReaderUiState(open = true, error = ReaderError.FileChanged); _seekPreview.value = null
    }

    /**
     * Handles Back inside the reader. Returns false if Back should leave the reader. Order: the external-link dialog,
     * a text selection, the footnote popup, panels and sheets, then the followed-links history (F-042: back to where the link was tapped),
     * then leave. Decided from state already here, never waiting for the web side (R-005).
     */
    fun backInside(): Boolean {
        val st = _state.value
        val s = session
        return when {
            st.tabsVisible -> { hideTabs(); true } // C-122: the switcher covers everything
            st.image != null -> { closeImage(); true }
            st.externalLink != null -> { cancelExternalLink(); true }
            // C-073: Back during a slider drag cancels it: the controls close (the slider with them), nothing seeks.
            _seekPreview.value != null && s?.seekSent == null && st.chromeVisible -> { cancelSeek(); _state.update { it.copy(chromeVisible = false) }; true }
            // C-125 (3): Back in the card's More list returns to its colours and buttons first.
            s != null && selectionCard.closeMore() -> true
            // A selection first: Back never reaches the WebView (OnBackInvokedCallback), so it is dismissed here.
            s != null && (s.selection != null || selectionCard.shown) -> { endSelection(s); true }
            st.annotationSheet != null -> { closeAnnotationSheet(); true }
            st.footnoteOpen -> { _state.update { it.copy(footnoteOpen = false) }; readerView.send(ToWeb.CloseFootnote()); true }
            st.searchVisible -> { hideSearch(); true }
            st.sheetVisible -> { hideSheet(); true }
            st.tocVisible -> { hideToc(); true }
            s != null && s.linkDepth > 0 -> { s.linkDepth--; s.pendingBacks++; probe.ev("link_back", "${s.linkDepth}"); readerView.send(ToWeb.Back()); true }
            else -> false
        }
    }

    /** F-044 dialog: Open. */
    fun confirmExternalLink() {
        val l = _state.value.externalLink ?: return
        _state.update { it.copy(externalLink = null) }
        openExternal(l)
    }

    /** F-044 dialog: Cancel (or Back, or a tap outside). */
    fun cancelExternalLink() = _state.update { it.copy(externalLink = null) }

    private fun openExternal(l: ExternalLink) {
        probe.ev("external_open", l.label)
        val ok = try { links?.open(l.url) ?: false } catch (e: Exception) { failed("opening a link", e, showIfOpen = false); false }
        if (!ok) _state.update { it.copy(notice = Notice.NoAppForLink) }
    }

    /** Opening the controls while swiped-in bars show (C-104) makes the bars theirs: they hide again with the controls. */
    fun toggleChrome() {
        barsJob?.cancel(); barsJob = null
        _state.update { it.copy(chromeVisible = !it.chromeVisible, barsRevealed = false) }
    }

    private var barsJob: Job? = null

    /**
     * C-104: the user swiped the system bars in over the fullscreen reader. Only the bars show (the controls stay hidden);
     * they hide again by themselves after [BARS_REVEAL_MS], or at the next tap on the page, whichever comes first.
     */
    fun revealBars() {
        if (_state.value.chromeVisible) return
        barsJob?.cancel()
        _state.update { it.copy(barsRevealed = true) }
        barsJob = scope.launch {
            kotlinx.coroutines.delay(BARS_REVEAL_MS)
            barsJob = null
            _state.update { it.copy(barsRevealed = false) }
        }
    }

    private fun hideRevealedBars() {
        barsJob?.cancel(); barsJob = null
        _state.update { it.copy(barsRevealed = false) }
    }
    fun showToc() { probe.ev("toc_cmd", ""); _state.update { it.copy(tocVisible = true, contentsTab = ContentsTab.Contents, chromeVisible = false) } }
    fun hideToc() = _state.update { it.copy(tocVisible = false) }
    fun showSearch() { probe.ev("search_open", ""); _state.update { it.copy(searchVisible = true, chromeVisible = false) }; searcher.loadHistory() }
    fun hideSearch() = _state.update { it.copy(searchVisible = false) }
    /** C-122: the tab switcher (also over an error screen: another tab may still open). */
    fun showTabs() { probe.ev("tabs_open", ""); _state.update { it.copy(tabsVisible = true, chromeVisible = false) } }
    fun hideTabs() = _state.update { it.copy(tabsVisible = false) }

    /** F-051 entry point: opens the search panel and runs [text] (the selected text, from M6). */
    fun searchFor(text: String) {
        if (session == null) return
        showSearch()
        searcher.submit(text)
    }
    /** C-095: the settings sheet, on the last tab unless a [tab] is asked for (the bench's `display`). */
    fun showSheet(tab: ReaderSheetTab = _settings.value.sheetTab) {
        probe.ev("display_cmd", "")
        selectSheetTab(tab)
        _state.update { it.copy(sheetVisible = true, chromeVisible = false) }
    }
    fun hideSheet() = _state.update { it.copy(sheetVisible = false) }
    /** C-095: a tab picked in the sheet, stored like the other settings so the sheet reopens there. */
    fun selectSheetTab(tab: ReaderSheetTab) = updateSettings { it.copy(sheetTab = tab) }

    /** Opens the Contents panel on a tab (the Highlights tab is filled by the annotations list). */
    fun selectContentsTab(tab: ContentsTab) = _state.update { it.copy(contentsTab = tab) }

    /**
     * F-041, the controls' bookmark button: a bookmark on the visible page is removed, otherwise the page is
     * bookmarked (the page's relocate CFI, a range from its first visible position, against the original documents;
     * a jump to it lands on that very page, which a bare point at a line break does not, see bridge-protocol.md.
     * Also the book fraction, section and current chapter label). No message (C-130): the page marker and the button
     * show it. Does nothing before the book is known and a location has arrived, or while the last tap is written.
     */
    fun toggleBookmark() {
        val s = session ?: return
        val port = bookmarks ?: return
        val bookId = s.bookId ?: return
        val at = s.at ?: return
        if (s.bookmarkBusy) return
        val here = s.bookmarkList.filter { s.map.cfiToVirtual(it.cfi) in s.marks }
        val st = _state.value
        val chapter = chapterTitle(st.toc, st.currentTocHref, st.title)
        s.bookmarkBusy = true
        scope.launch {
            try {
                if (here.isNotEmpty()) {
                    port.removeAll(here.map { it.id }) // one write (R-009)
                    if (session !== s) return@launch
                    s.bookmarkList = s.bookmarkList.filter { b -> here.none { it.id == b.id } }
                    s.marks = s.marks - here.map { s.map.cfiToVirtual(it.cfi) }.toSet()
                    publishBookmarks(s)
                } else {
                    if (bookFile?.unchanged() == false) return@launch // R-008: the book is closing; nothing goes into the old file's data
                    val b = port.add(bookId, s.map.cfiToOriginal(at.cfi), s.map.textToOriginal(TextPos(at.sectionIndex, 0)).spineIndex, at.fraction, chapter)
                    if (session !== s) return@launch
                    s.bookmarkList = s.bookmarkList + b
                    s.marks = s.marks + s.map.cfiToVirtual(b.cfi)
                    publishBookmarks(s)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("toggling a bookmark", e, showIfOpen = false)
            } finally {
                s.bookmarkBusy = false
            }
        }
    }

    /** The list's remove button (F-041): removes that bookmark; the page marker follows if it was on this page. */
    fun removeBookmark(b: Bookmark) {
        val s = session ?: return
        val port = bookmarks ?: return
        scope.launch {
            try {
                port.remove(b.id)
                if (session !== s) return@launch
                s.bookmarkList = s.bookmarkList.filter { it.id != b.id }
                publishBookmarks(s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("removing a bookmark", e, showIfOpen = false)
            }
        }
    }

    /** The list's row (F-041): jump to the bookmark and close the panel. */
    fun onBookmarkSelected(b: Bookmark) {
        val s = session ?: return
        _state.update { it.copy(tocVisible = false) }
        readerView.send(ToWeb.GoTo(target = s.map.cfiToVirtual(b.cfi)))
    }

    /** Shows the session's list and page marker. */
    private fun publishBookmarks(s: Session) {
        if (session !== s) return
        val on = s.bookmarkList.any { s.map.cfiToVirtual(it.cfi) in s.marks }
        _state.update { it.copy(bookmarks = s.bookmarkList, bookmarked = on) }
        requestListPages(s)
    }

    /**
     * C-083: asks the web side where the bookmarks and highlights not yet known start (their book pages for the lists),
     * only while Book pages are shown. One request per change; each CFI is asked once per session.
     */
    private fun requestListPages(s: Session) {
        if (session !== s || !bookPagesShown) return
        val want = (s.bookmarkList.map { it.cfi } + s.annotationList.map { it.cfi }).distinct().filter { it !in s.pagesAsked }
        if (want.isEmpty()) return
        s.pagesAsked += want
        val id = ++listRequests
        s.pageRequests[id] = want
        readerView.send(ToWeb.TextOffsets(sessionId = s.id, id = id, cfis = want.map(s.map::cfiToVirtual)))
    }

    /** C-083: the book page label of a search hit ([spineIndex], [offset] original), when Book pages are shown. */
    fun searchHitPage(spineIndex: Int, offset: Int): String? = if (bookPagesShown) bookNumbers.labelAt(TextPos(spineIndex, offset)) else null

    /** C-083: "Go to page" (the page label in the bottom bar), offered while Book pages are shown. */
    fun showGoToPage() { if (session != null && bookPagesShown) _state.update { it.copy(goToPageVisible = true) } }
    fun hideGoToPage() = _state.update { it.copy(goToPageVisible = false) }
    /** The first and the last book page label ("Go to page" shows the range). */
    fun bookPageRange(): Pair<String, String>? = bookNumbers.pages?.let { it.label(0) to it.label(it.count - 1) }

    /**
     * C-083 go to page: [input] is a page label as the book prints it ("xii", any case) or, for virtual pages, a
     * number. Jumps to that page's start and returns true; false (nothing happens) if the book has no such page.
     */
    fun goToPage(input: String): Boolean {
        val s = session ?: return false
        if (!bookPagesShown) return false
        val (index, at) = bookNumbers.goTo(input) ?: return false
        probe.ev("goto_page", "${index + 1}")
        _state.update { it.copy(goToPageVisible = false, chromeVisible = false) }
        readerView.send(ToWeb.GoToOffset(sectionIndex = at.spineIndex, offset = at.offset))
        return true
    }

    /** Follows the book's bookmarks: every change goes to the web side (which reports the ones on the page) and to the state. */
    private fun watchBookmarks(s: Session, bookId: String) {
        val port = bookmarks ?: return
        s.bookmarkJob = scope.launch {
            try {
                port.bookmarks(bookId).collect { list ->
                    if (session !== s) return@collect
                    s.bookmarkList = list
                    readerView.send(ToWeb.SetBookmarks(sessionId = s.id, cfis = list.map { s.map.cfiToVirtual(it.cfi) }))
                    publishBookmarks(s)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("reading bookmarks", e, showIfOpen = false)
            }
        }
    }
    fun dismissNotice() = _state.update { it.copy(notice = null) }

    // ---- F-060 / C-124 selection card (its buttons call these; each one ends the selection and closes the card) ----

    /**
     * C-124: the card over a text selection (EPUB and PDF alike). The view that owns the selection places and hides it;
     * the controller closes it whenever the selection ends here.
     */
    val selectionCard = SelectionCardModel()

    /** The selection ends: the card closes and the view is told to remove it. */
    private fun endSelection(s: Session) {
        s.selection = null
        selectionCard.close()
        readerView.send(ToWeb.ClearSelection())
    }

    /** The current selection, taken: the web side is told to remove it, so the next action needs a new one. */
    private fun takeSelection(s: Session): FromWeb.Selection? {
        val sel = s.selection?.takeIf { it.cfi != null }
        if (sel == null) { if (selectionCard.shown) endSelection(s); return null }
        endSelection(s)
        return sel
    }

    /** C-124 (3): a system text action (Translate, a dictionary, ...) gets the selected text. */
    fun processTextSelection(app: String) {
        val s = session ?: return
        val t = textActions ?: return
        val sel = takeSelection(s) ?: return
        try { t.processText(app, sel.text) } catch (e: Exception) { failed("sending the selection to $app", e, showIfOpen = false) }
    }

    /** Copy: exactly the selected text (Selection.toString(), whitespace as the browser gives it) as plain text. */
    fun copySelection() {
        val s = session ?: return
        val t = textActions ?: return
        val sel = takeSelection(s) ?: return
        probe.ev("selection_copy", "${sel.text.length}")
        try { t.copy(sel.text) } catch (e: Exception) { failed("copying the selection", e, showIfOpen = false) }
    }

    /** Share: the selected text to another app (the system share sheet). */
    fun shareSelection() {
        val s = session ?: return
        val t = textActions ?: return
        val sel = takeSelection(s) ?: return
        try { t.share(sel.text) } catch (e: Exception) { failed("sharing the selection", e, showIfOpen = false) }
    }

    /** F-051 Search in book: the search panel runs the selected text (trimmed, whitespace collapsed, capped). */
    fun searchSelection() {
        val s = session ?: return
        val sel = takeSelection(s) ?: return
        val q = selectionQuery(sel.text)
        if (q.isNotEmpty()) searchFor(q)
    }

    /** C-124 (2): a highlight in [color] (which becomes the last-used colour), or in the last-used one. */
    fun highlightSelection(color: String? = null) {
        if (color != null && color in HighlightColors.ALL && color != _settings.value.highlightColor) updateSettings { it.copy(highlightColor = color) }
        annotateSelection(AnnotationStyle.HIGHLIGHT)
    }

    /** C-124 (2): an underline in the last-used colour. */
    fun underlineSelection() = annotateSelection(AnnotationStyle.UNDERLINE)

    /**
     * Highlight/Underline: stored at once in the last-used colour (original CFI and section, current chapter label) and
     * drawn on the page (virtual CFI). No colour row follows (C-124: the card's dots pick the colour first).
     *
     * C-127 (2): highlights and underlines are separate layers. A new one that overlaps annotations of its style, or lies
     * inside one, joins them into one ([AnnotationUnion]): the union's range and text (read from the page, which has the
     * document), the colour just chosen, the notes joined, the earliest one's id; the others are tombstoned, all in one
     * write. Inside (or equal to) a single one, it is only recoloured. PDF: a union across pages only in Scroll mode.
     */
    private fun annotateSelection(style: String) {
        val s = session ?: return
        val port = annotations ?: return
        val bookId = s.bookId ?: return
        val sel = takeSelection(s) ?: return
        val cfi = sel.cfi ?: return
        val color = _settings.value.highlightColor.takeIf { it in HighlightColors.ALL } ?: HighlightColors.YELLOW
        val st = _state.value
        val href = if (s.pdf) pdfChapterHref(st.toc, sel.sectionIndex) ?: st.currentTocHref else st.currentTocHref
        val chapter = chapterTitle(st.toc, href, st.title)
        val spine = s.map.textToOriginal(TextPos(sel.sectionIndex, 0)).spineIndex
        val crossPages = !s.pdf || web().flow == "scrolled"
        val original = s.map.cfiToOriginal(cfi)
        val text = annotationText(sel.text)
        scope.launch {
            try {
                annotating.withLock {
                    if (bookFile?.unchanged() == false) return@launch // R-008, as for a bookmark
                    for (attempt in 0..1) {
                        val existing = port.annotations(bookId).first()
                        when (val plan = AnnotationUnion.plan(existing, original, spine, style, crossPages)) {
                            AnnotationUnion.Add -> {
                                val a = port.add(bookId, original, spine, text, chapter, color, style)
                                if (session !== s) return@launch
                                probe.ev("annotation_added", style)
                                drawAnnotation(s, a)
                                return@launch
                            }
                            is AnnotationUnion.Recolor -> {
                                val a = existing.first { it.id == plan.id }
                                if (a.color != color) port.update(a.id, color = color)
                                if (session !== s) return@launch
                                probe.ev("annotation_recoloured", style)
                                drawAnnotation(s, a.copy(color = color))
                                return@launch
                            }
                            is AnnotationUnion.Merge -> {
                                writeMerge(s, port, plan, color, style = null, newText = text, chapter = chapter)
                                    ?: continue // one of them changed meanwhile: plan again
                                return@launch
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("adding a highlight", e, showIfOpen = false)
            }
        }
    }

    /** C-127: one annotation write at a time, so two quick highlights plan from each other's result. */
    private val annotating = Mutex()

    /**
     * C-127/C-129, the one write of every merge (new, restyled, at opening): the union's text read by the page (stitched
     * from the pieces' texts, [newText] for a new selection's, when it cannot), stored in one transaction in the plan's
     * colour (or [color]) and [style] (null: the kept one's), and redrawn at once: the removed ones erased, the union
     * drawn. Null when one of them changed meanwhile (nothing written; the caller plans again).
     */
    private suspend fun writeMerge(
        s: Session, port: AnnotationPort, plan: AnnotationUnion.Merge, color: String, style: String?, newText: String, chapter: String,
    ): Annotation? {
        val read = if (session === s) rangeText(s, s.map.cfiToVirtual(plan.cfi)) else null
        val union = read?.let(::annotationText)?.takeIf { it.isNotEmpty() } ?: AnnotationUnion.stitch(plan.pieces, newText)
        val a = port.merge(plan.keep.id, plan.remove.map { it.id }, plan.cfi, plan.spineIndex, union, plan.chapter ?: chapter, plan.color ?: color, plan.note, style)
            ?: return null
        if (session !== s) return a
        probe.ev("annotation_merged", "${plan.remove.size + 1}")
        val gone = plan.remove.mapTo(HashSet()) { it.id }
        s.annotationList = s.annotationList.filter { it.id !in gone }.map { if (it.id == a.id) a else it }
        for (r in plan.remove) eraseAnnotation(s, r.id)
        drawAnnotation(s, a)
        return a
    }

    /**
     * C-129: annotation [id], which has just become [style] (or come back with an undo, in its own style), joins the
     * overlapping annotations of that style by the rule ([AnnotationUnion.restyle]), in its colour, with [note]. Called
     * holding [annotating]. Returns the merged annotation, or null when nothing was joined ([write] then stores what
     * changed, if anything) or the annotation is gone.
     */
    private suspend fun joinRestyled(s: Session, port: AnnotationPort, bookId: String, id: String, style: String, note: String?, write: suspend () -> Unit): Annotation? {
        val crossPages = !s.pdf || web().flow == "scrolled"
        for (attempt in 0..1) {
            val existing = port.annotations(bookId).first()
            val cur = existing.firstOrNull { it.id == id } ?: return null
            when (val plan = AnnotationUnion.restyle(existing, cur.copy(note = note), style, crossPages)) {
                is AnnotationUnion.Merge -> return writeMerge(s, port, plan, cur.color, style, newText = "", chapter = cur.chapter) ?: continue
                else -> { write(); return null }
            }
        }
        return null
    }

    /**
     * C-129: annotations of one style that already overlap (made before the rule covered restyles, or brought by a backup)
     * are merged once per opening, after the first page shows, in the most recently updated one's colour. No overlaps (the
     * usual case): one sweep over the list off the main thread and nothing written.
     */
    private fun tidyAnnotations(s: Session, port: AnnotationPort, bookId: String) {
        scope.launch {
            try {
                annotating.withLock {
                    if (session !== s || bookFile?.unchanged() == false) return@launch
                    val existing = port.annotations(bookId).first()
                    val plans = withContext(background) { AnnotationUnion.tidy(existing) }
                    for (plan in plans) {
                        if (session !== s) return@launch
                        writeMerge(s, port, plan, plan.color ?: plan.keep.color, style = null, newText = "", chapter = plan.chapter ?: plan.keep.chapter)
                    }
                    if (plans.isNotEmpty()) probe.ev("annotations_tidied", "${plans.size}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("merging highlights", e, showIfOpen = false)
            }
        }
    }

    /** C-127: the page's text for the virtual range [cfi], or null (no answer in time, or it did not resolve). */
    private suspend fun rangeText(s: Session, cfi: String): String? {
        val id = ++listRequests
        val answer = CompletableDeferred<String?>()
        s.rangeTexts[id] = answer
        try {
            readerView.send(ToWeb.RangeText(sessionId = s.id, id = id, cfi = cfi))
            return withTimeoutOrNull(RANGE_TEXT_MS) { answer.await() }
        } finally {
            s.rangeTexts.remove(id)
        }
    }

    private fun webAnnotation(s: Session, a: Annotation) = WebAnnotation(id = a.id, cfi = s.map.cfiToVirtual(a.cfi), color = a.color, style = a.style)

    /** Draws (or redraws) [a] on the page, unless the web side already draws exactly that. */
    private fun drawAnnotation(s: Session, a: Annotation) {
        val w = webAnnotation(s, a)
        if (s.drawn?.get(a.id) == w) return
        s.drawn?.set(a.id, w)
        readerView.send(ToWeb.AddAnnotation(sessionId = s.id, id = w.id, cfi = w.cfi, color = w.color, style = w.style))
    }

    private fun eraseAnnotation(s: Session, id: String) {
        val drawn = s.drawn
        if (drawn != null && id !in drawn) return
        drawn?.remove(id)
        readerView.send(ToWeb.RemoveAnnotation(sessionId = s.id, id = id))
    }

    /**
     * F-061/F-062: follows the book's annotations once its first page is on screen (never on the open path, P-010):
     * the first list goes to the web side whole (`setAnnotations`), every later one as the differences. The state's
     * list feeds the Highlights tab; an open sheet follows its annotation (and closes if it went away).
     */
    private fun watchAnnotations(s: Session) {
        val port = annotations ?: return
        val bookId = s.bookId ?: return
        if (!s.painted || s.annotationJob != null) return
        tidyAnnotations(s, port, bookId)
        s.annotationJob = scope.launch {
            try {
                port.annotations(bookId).collect { list ->
                    if (session !== s) return@collect
                    s.annotationList = list
                    requestListPages(s)
                    val web = LinkedHashMap<String, WebAnnotation>().apply { for (a in list) put(a.id, webAnnotation(s, a)) }
                    val drawn = s.drawn
                    if (drawn == null) {
                        s.drawn = web
                        readerView.send(ToWeb.SetAnnotations(sessionId = s.id, items = web.values.toList()))
                    } else {
                        for ((id, w) in web) if (drawn[id] != w) { drawn[id] = w; readerView.send(ToWeb.AddAnnotation(sessionId = s.id, id = id, cfi = w.cfi, color = w.color, style = w.style)) }
                        for (id in drawn.keys - web.keys) { drawn.remove(id); readerView.send(ToWeb.RemoveAnnotation(sessionId = s.id, id = id)) }
                    }
                    _state.update { st ->
                        val sheet = st.annotationSheet?.let { sh -> list.firstOrNull { it.id == sh.id }?.let { a -> sh.copy(color = a.color, style = a.style) } }
                        st.copy(annotations = list, annotationSheet = sheet)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("reading highlights", e, showIfOpen = false)
            }
        }
    }

    /** F-061: a tap on a highlight on the page opens its sheet (another sheet open closes first, saving its note). */
    /** A tap on the page at [x] (fraction of its width). */
    private fun onTap(s: Session, x: Double) {
        val set = _settings.value
        val action = tapAction(x, set.tapZones, effectiveRtl(set.swipeDirection, s.dir))
        // C-104: a tap while swiped-in bars show hides them, and that is all it does (no turn, no controls).
        val barsWere = _state.value.barsRevealed
        if (barsWere) hideRevealedBars()
        when {
            _state.value.annotationSheet != null -> closeAnnotationSheet()
            _state.value.sheetVisible -> hideSheet() // a tap on the page closes the sheet
            barsWere -> Unit
            action == TapAction.Controls -> toggleChrome()
            // F-032 tap zones; while the controls are shown an edge tap hides them instead of turning
            action == TapAction.Next || action == TapAction.Prev ->
                if (_state.value.chromeVisible) toggleChrome() else turn(if (action == TapAction.Next) PageTurn.Next else PageTurn.Prev)
            else -> Unit
        }
    }

    /**
     * C-120: a long-press on a large picture opens it in the image viewer, over the page and the controls (they hide). With a
     * panel, sheet or dialog over the page, or text selected, nothing happens.
     */
    private fun openImage(s: Session, image: ShownImage) {
        val st = _state.value
        if (somethingOverThePage(st) || s.selection != null || selectionCard.shown) return
        if (st.barsRevealed) hideRevealedBars()
        probe.ev("image_open", "")
        _state.update { it.copy(image = image, chromeVisible = false) }
    }

    /** C-120: the image viewer closed (Back, a tap, a flick down): the page under it is as it was. */
    fun closeImage() = _state.update { it.copy(image = null) }

    private fun openAnnotation(s: Session, id: String) {
        val a = s.annotationList.firstOrNull { it.id == id } ?: return
        saveNote(s)
        probe.ev("annotation_sheet", a.style)
        _state.update { it.copy(annotationSheet = AnnotationSheet(a.id, a.text, a.color, a.style, a.note ?: ""), chromeVisible = false) }
    }

    /** The sheet's colour swatches: recoloured at once on the page and stored (the default colour stays as it is). */
    fun setAnnotationColor(color: String) {
        if (color !in HighlightColors.ALL) return
        changeSheet { it.copy(color = color) }
    }

    /**
     * The sheet's Highlight | Underline toggle: redrawn at once in the new style. C-129: it then joins the overlapping
     * annotations of its new style by the overlap rule, in its colour, with the sheet's note; the sheet then shows the
     * merged annotation (its own id may be gone). Nothing to join: only the style is stored.
     */
    fun setAnnotationStyle(style: String) {
        if (style != AnnotationStyle.HIGHLIGHT && style != AnnotationStyle.UNDERLINE) return
        val s = session ?: return
        val port = annotations ?: return
        val bookId = s.bookId ?: return
        val sh = _state.value.annotationSheet ?: return
        if (sh.style == style) return
        val a = s.annotationList.firstOrNull { it.id == sh.id } ?: return
        val note = noteToStore(sh.note)
        _state.update { it.copy(annotationSheet = sh.copy(style = style)) }
        val changed = a.copy(style = style)
        s.annotationList = s.annotationList.map { if (it.id == a.id) changed else it }
        drawAnnotation(s, changed)
        scope.launch {
            try {
                annotating.withLock {
                    val m = joinRestyled(s, port, bookId, a.id, style, note) { port.update(a.id, style = style) } ?: return@launch
                    if (session !== s) return@launch
                    _state.update { st ->
                        val open = st.annotationSheet
                        if (open == null || (open.id != a.id && open.id != m.id)) st
                        else st.copy(annotationSheet = AnnotationSheet(m.id, m.text, m.color, m.style, m.note ?: ""))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("changing a highlight", e, showIfOpen = false)
            }
        }
    }

    private fun changeSheet(change: (AnnotationSheet) -> AnnotationSheet) {
        val s = session ?: return
        val port = annotations ?: return
        val sh = _state.value.annotationSheet ?: return
        val next = change(sh)
        if (next == sh) return
        val a = s.annotationList.firstOrNull { it.id == sh.id } ?: return
        _state.update { it.copy(annotationSheet = next) }
        val changed = a.copy(color = next.color, style = next.style)
        s.annotationList = s.annotationList.map { if (it.id == a.id) changed else it }
        drawAnnotation(s, changed)
        scope.launch {
            try {
                port.update(a.id, color = next.color.takeIf { it != sh.color }, style = next.style.takeIf { it != sh.style })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("changing a highlight", e, showIfOpen = false)
            }
        }
    }

    /** The note field: the draft as typed (saved when the sheet closes). */
    fun editNote(text: String) = _state.update { st -> st.copy(annotationSheet = st.annotationSheet?.copy(note = text)) }

    /** Done, Back, a tap on the page: the sheet closes and its note is saved (trimmed; blank = no note). */
    fun closeAnnotationSheet() {
        session?.let(::saveNote)
        _state.update { it.copy(annotationSheet = null) }
    }

    /**
     * Stores the open sheet's draft note now, keeping the sheet open (R-009): the activity calls it when it stops, as the
     * process may be killed in the background without onDestroy.
     */
    fun flushNote() { session?.let(::saveNote) }

    /** Stores the open sheet's note if it changed; never throws. */
    private fun saveNote(s: Session) {
        val sh = _state.value.annotationSheet ?: return
        val port = annotations ?: return
        val a = s.annotationList.firstOrNull { it.id == sh.id } ?: return
        val note = noteToStore(sh.note)
        if (note == a.note) return
        s.annotationList = s.annotationList.map { if (it.id == a.id) it.copy(note = note) else it }
        closeScope.launch { // also when the reader closes meanwhile
            try { port.update(a.id, note = note ?: "") } catch (e: CancellationException) { throw e } catch (e: Exception) { failed("saving a note", e, showIfOpen = false) }
        }
    }

    /**
     * The sheet's Remove, or the Highlights tab's remove button: erased at once. C-130: only an annotation with a note shows
     * "Highlight removed" with Undo; a plain one goes with no message (and ends an earlier one's Undo).
     */
    fun removeAnnotation(id: String) {
        val s = session ?: return
        val port = annotations ?: return
        val a = s.annotationList.firstOrNull { it.id == id } ?: return
        val sh = _state.value.annotationSheet
        s.annotationList = s.annotationList - a
        val removed = if (sh?.id == id) a.copy(note = noteToStore(sh.note)) else a
        val undoable = !removed.note.isNullOrBlank()
        s.removed = removed.takeIf { undoable }
        eraseAnnotation(s, id)
        _state.update { st ->
            st.copy(annotationSheet = st.annotationSheet?.takeIf { it.id != id }, annotations = st.annotations.filter { it.id != id },
                notice = if (undoable) Notice.HighlightRemoved else st.notice.takeIf { it != Notice.HighlightRemoved })
        }
        scope.launch {
            try { port.remove(id) } catch (e: CancellationException) { throw e } catch (e: Exception) { failed("removing a highlight", e, showIfOpen = false) }
        }
    }

    /** Undo in the removal confirmation: the same row comes back (same id, F-115) with its note, in one write (R-009). */
    fun undoRemoveAnnotation() {
        val s = session ?: return
        val port = annotations ?: return
        val a = s.removed ?: return
        s.removed = null
        _state.update { it.copy(notice = null) }
        scope.launch {
            try {
                annotating.withLock {
                    val back = port.restore(a.id, a.note) ?: return@launch
                    if (session !== s) return@launch
                    drawAnnotation(s, back)
                    // C-129: what was added over it meanwhile joins it (the restored one is the latest change)
                    s.bookId?.let { bookId -> joinRestyled(s, port, bookId, back.id, back.style, back.note) {} }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("restoring a highlight", e, showIfOpen = false)
            }
        }
    }

    /** A row of the Highlights tab (F-062): jump to the page holding its start and close the panel. */
    fun onAnnotationSelected(a: Annotation) {
        val s = session ?: return
        _state.update { it.copy(tocVisible = false) }
        readerView.send(ToWeb.GoTo(target = s.map.cfiToVirtual(a.cfi)))
    }

    /** R-001: a missing target shows a notice and the page stays; otherwise jump (href is the reader's own). */
    fun onTocSelected(item: TocItem) {
        if (item.missing) { _state.update { it.copy(notice = Notice.MissingTarget) }; return }
        _state.update { it.copy(tocVisible = false) }
        readerView.send(ToWeb.GoTo(target = item.href))
    }

    /** F-050: jump to a search hit ([p] in original coordinates) and highlight it until the next jump. */
    fun goToText(p: TextPos, length: Int, needle: String) {
        val s = session ?: return
        val v = s.map.textToVirtual(p)
        readerView.send(ToWeb.GoToText(sectionIndex = v.spineIndex, offset = v.offset, length = length, needle = needle))
    }

    private suspend fun on(m: FromWeb) {
        val s = session ?: return
        when (m) {
            is FromWeb.Opened -> if (m.sessionId == s.id) {
                val identity = s.identityKey ?: BookIdentity.of(m.identifier, s.cdDigest)
                val rec = library.recordOpened(OpenedBookInfo(identity, m.title, m.authors, s.ref, s.size, s.format))
                s.bookId = rec.bookId
                if (session !== s) return // closed (or another book opened) while recording
                searcher.bookKnown()
                // Same book reached through a new source (e.g. picked again): resume where it was left. Positions are
                // stored again once the jump has landed (`seeked`); the web side holds the jump until its open settled.
                if (!s.hadPosition) rec.position?.let {
                    val id = ++seeks
                    s.seek = id
                    readerView.send(ToWeb.GoTo(target = s.map.cfiToVirtual(it.cfi), id = id))
                }
                s.sections = m.sections
                s.sizes = m.sizes
                s.dir = m.dir
                s.fixedLayout = m.fixedLayout
                if (m.fixedLayout && m.sections > 0) {
                    // C-087: a comic's pages are known from `opened` (one per section): never a blank number while
                    // the pages pass looks for print labels.
                    fixedLayoutBook.value = true
                    bookNumbers.setPages(BookPages.fixedLayout(m.sections), s.map)
                }
                _state.update { it.copy(title = m.title, authors = m.authors, toc = m.toc, bookId = rec.bookId) }
                watchBookmarks(s, rec.bookId)
                watchAnnotations(s) // only if the first page was already painted
                if (m.fixedLayout) {
                    // C-087: its stored pages (a print page list's labels and total) at once, not only after the first
                    // paint: a book whose page list differs from 1..N would otherwise change its number on every open.
                    val stored = try { library.bookPages(rec.bookId, s.cdDigest) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                    if (stored != null && session === s && bookNumbers.pages?.source == PageSource.FIXED) bookNumbers.setPages(stored, s.map)
                }
            }
            is FromWeb.Relocate -> if (m.sessionId == s.id) {
                probe.ev("relocate", m.cfi)
                if (s.seek == null) s.bookId?.let { id ->
                    val u = PositionWriter.Update(id, s.map.cfiToOriginal(m.cfi), storedFraction(m, s.sections), s.map.textToOriginal(TextPos(m.sectionIndex, 0)).spineIndex)
                    s.last = u
                    bookFile?.let { f -> scope.launch { f.unchanged() } } // C-108 (b): a change closes the book (R-008)
                    positions.await().submit(u)
                }
                if (session === s) {
                    s.at = m
                    s.marks = m.bookmarks?.toSet() ?: emptySet()
                    _state.update { it.copy(currentTocHref = m.tocHref, fraction = m.fraction) }
                    publishBookmarks(s)
                    totals.onRelocate(m)
                    bookNumbers.onRelocate(m)
                    if (s.seekSent != null) { s.seekSent = null; _seekPreview.value = null }
                }
            }
            is FromWeb.PageBookmarks -> if (m.sessionId == s.id) { s.marks = m.cfis.toSet(); publishBookmarks(s) }
            is FromWeb.PageCounts -> if (m.sessionId == s.id) { totals.onCounts(m); collectCounts(s, m) }
            is FromWeb.CountReady -> if (m.sessionId == s.id) {
                s.countGen = m.gen; s.countKey = m.key; s.countLinear = null; s.countAcc.clear()
                resolveCount(s)
            }
            is FromWeb.RangeText -> if (m.sessionId == s.id) s.rangeTexts[m.id]?.complete(m.text)
            is FromWeb.TextOffsets -> if (m.sessionId == s.id) {
                val cfis = s.pageRequests.remove(m.id) ?: return
                val labels = HashMap<String, String>()
                for ((cfi, o) in cfis.zip(m.offsets)) {
                    if (o.size != 2 || o[0] < 0) continue
                    bookNumbers.labelAt(s.map.textToOriginal(TextPos(o[0], o[1])))?.let { labels[cfi] = it }
                }
                if (labels.isNotEmpty()) _state.update { it.copy(bookPageLabels = it.bookPageLabels + labels) }
            }
            is FromWeb.Seeked -> if (m.sessionId == s.id) {
                if (m.id == s.seek) { s.seek = null; probe.ev("seeked", "") }
                if (m.id == s.seekSent) { s.seekSent = null; _seekPreview.value = null } // landed without a relocate
            }
            is FromWeb.Painted -> if (m.sessionId == s.id) {
                probe.ev("painted", "")
                if (!s.painted) { s.painted = true; probe.ev("painted_first", ""); _state.update { it.copy(loading = false) }; loadStats(s); watchAnnotations(s) }
            }
            is FromWeb.Tap -> if (m.sessionId == s.id) onTap(s, m.x)
            is FromWeb.ImageLongPressed -> if (m.sessionId == s.id) openImage(s, ShownImage(s.id, m.path, m.alt))
            is FromWeb.History -> if (m.sessionId == s.id) {
                // The web side answers every `back` with one `history`; Backs not answered yet will still pop entries.
                if (s.pendingBacks > 0) s.pendingBacks--
                s.linkDepth = (m.depth - s.pendingBacks).coerceAtLeast(0)
                m.entries?.let { s.linkEntries = it }
            }
            is FromWeb.Footnote -> if (m.sessionId == s.id) {
                _state.update { it.copy(footnoteOpen = m.open, chromeVisible = if (m.open) false else it.chromeVisible) }
            }
            is FromWeb.Selection -> if (m.sessionId == s.id) {
                s.selection = m.takeIf { it.cfi != null }
                if (s.selection == null) selectionCard.hide() // gone in the view (a tap elsewhere, a turn)
            }
            is FromWeb.AnnotationTapped -> if (m.sessionId == s.id) openAnnotation(s, m.id)
            is FromWeb.ExternalLink -> if (m.sessionId == s.id) {
                val l = externalLinkTarget(m.href) ?: return
                if (_settings.value.confirmExternalLinks) _state.update { it.copy(externalLink = l) } else openExternal(l)
            }
            is FromWeb.Error -> if (m.sessionId == null || m.sessionId == s.id) {
                if (m.kind == HIT_NOT_FOUND) _state.update { it.copy(notice = Notice.HitNotFound) }
                else _state.update { it.copy(loading = false, error = ReaderError.Engine(m.kind, m.message)) }
            }
            else -> Unit
        }
    }
}

private const val STORAGE = "storage"
private const val HIT_NOT_FOUND = "hit_not_found"
/** C-127: how long a merge waits for the page to read the union's text before it stitches the pieces' texts. */
private const val RANGE_TEXT_MS = 2_000L
private const val STATS_KIND = "section-stats.v1"

/**
 * The `book_cache` kind of the section stats (M4) for the layout the reader shows: per spine item, or for a chunked
 * book (M8) per virtual section under that chunk policy, so an unchunked and a chunked layout never share a row.
 */
internal fun statsKind(map: PositionMap): String = (map as? ChunkMap)?.takeUnless { it.isIdentity }?.let { "$STATS_KIND@${it.policyKey}" } ?: STATS_KIND
private val STATS = kotlinx.serialization.builtins.ListSerializer(SectionStat.serializer())

/** C-108 (c): a layout's screen-page counts as stored in `book_cache`: the counted sections and [index, pages] pairs. */
@kotlinx.serialization.Serializable
internal data class StoredCounts(val linear: List<Int>, val counts: List<List<Int>>)

private const val COUNTS_KIND = "screen-pages.v1"

/**
 * The `book_cache` kind of a layout's screen-page counts: the web side's layout [key], under the chunk policy of a chunked
 * book (M8, as [statsKind]); the row's digest ties it to the file version.
 */
internal fun countsKind(map: PositionMap, key: String): String =
    ((map as? ChunkMap)?.takeUnless { it.isIdentity }?.let { "$COUNTS_KIND@${it.policyKey}" } ?: COUNTS_KIND) + "|" + key
