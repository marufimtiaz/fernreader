package app.fernreader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.fernreader.reader.BarsRevealWatch
import app.fernreader.reader.BarsVisibility
import app.fernreader.reader.ReaderWindowInputs
import app.fernreader.reader.WindowApplier
import app.fernreader.reader.WindowLook
import app.fernreader.reader.preferredRate
import app.fernreader.reader.readerPageInsets
import app.fernreader.reader.readerWindowState
import app.fernreader.reader.rememberReaderShown
import android.view.WindowManager
import app.fernreader.reader.display.ReadingTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import app.fernreader.bench.BenchCommands
import app.fernreader.bench.BenchMarker
import app.fernreader.bench.Probe
import app.fernreader.core.data.SourceRef
import app.fernreader.library.LibraryState
import app.fernreader.library.releaseCoverMemory
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.android.awaitFrame
import app.fernreader.library.FileWatch
import app.fernreader.library.StorageAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.fernreader.reader.EventProbe
import app.fernreader.reader.ReaderController
import app.fernreader.reader.ReaderEngine
import app.fernreader.reader.ReaderSurface
import app.fernreader.reader.contents.contentsEdgeSwipe
import app.fernreader.reader.TextActions
import app.fernreader.reader.bridge.WebTexts
import app.fernreader.ui.App
import app.fernreader.ui.Copy
import app.fernreader.ui.Navigator
import app.fernreader.ui.Route

/** A backup of thousands of books is a few MB; anything far larger is not one of ours. */
private const val MAX_BACKUP_BYTES = 16 shl 20

class MainActivity : ComponentActivity() {
    lateinit var reader: ReaderEngine
        private set
    /** C-118: the PDF page view's engine (a PDF opens there instead of the WebView). */
    lateinit var pdfReader: app.fernreader.pdf.PdfReaderEngine
        private set
    lateinit var controller: ReaderController
        private set
    lateinit var nav: Navigator
        private set
    lateinit var library: LibraryState
        private set
    private lateinit var settingsState: app.fernreader.settings.SettingsState
    private lateinit var backupState: app.fernreader.settings.BackupState
    private val access = StorageAccess(this) { onAccessMaybeGranted() }
    /** Access was just granted: the first full scan starts (F-003). Tests replace it. */
    var onAccessGranted: () -> Unit = {}
    private var resumedOnce = false
    /**
     * How the open book came from another app (F-013) and where Back goes for it ([OpenWithBack]; C-132 (8): after the
     * reader moved on to another tab, through the library first). One activity instance only (singleTask: one reader
     * engine, one opener).
     */
    private val openWith = OpenWithBack()
    private var watch: FileWatch? = null
    private val probe = EventProbe { n, x -> Probe.ev(n, x) }
    private var webViewTooOld by mutableStateOf(false)
    /** C-118: the open book is a PDF (its own surface); a StateFlow, so a page turn does not recompose the root. */
    private lateinit var pdfFlag: kotlinx.coroutines.flow.StateFlow<Boolean>
    /** C-120: the picture the image viewer shows (null: closed). */
    private lateinit var imageShown: kotlinx.coroutines.flow.StateFlow<app.fernreader.reader.ShownImage?>

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        // Keep access across restarts for the recent list; some providers do not allow it (then: this session only).
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        openBook(SourceRef.Content(uri.toString()))
    }

    /** F-090: "Back up now" → system save dialog with a dated default name. */
    private val saveBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val graph = (application as EpubReaderApp).graph
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val text = graph.backup.export(BuildConfig.VERSION_NAME)
                    contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
                }.isSuccess
            }
            if (ok) backupState.saved(displayName(uri) ?: backupFileName()) else backupState.saveFailed()
        }
    }

    /** F-090: "Restore" → pick a backup file. */
    private val pickBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? -> if (uri != null) offerRestore(uri) }

    /** F-011: the discovery folder, chosen with the system folder picker. */
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val path = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            ?.takeIf { uri.authority == "com.android.externalstorage.documents" }
            ?.let(app.fernreader.settings.FolderPaths::fromTreeDocumentId)
        if (path == null) android.widget.Toast.makeText(this, Copy.folderNotOnDevice, android.widget.Toast.LENGTH_LONG).show()
        else settingsState.chooseFolder(path)
    }

    private fun backupFileName(): String {
        val c = java.util.Calendar.getInstance()
        return app.fernreader.core.data.Backup.fileName(c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH))
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    /** Reads a backup file (capped: a backup is small; anything huge is not ours) and offers to restore it. */
    private fun offerRestore(uri: Uri) {
        lifecycleScope.launch {
            val text: String? = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)!!.use { s ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(64 shl 10)
                        while (true) {
                            val n = s.read(buf); if (n < 0) break
                            out.write(buf, 0, n)
                            if (out.size() > MAX_BACKUP_BYTES) return@use null
                        }
                        out.toByteArray().decodeToString()
                    }
                }.getOrNull()
            }
            if (text == null) backupState.readFailed() else backupState.offer(text)
        }
    }

    private fun formatDate(ms: Long): String = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(ms))

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge() // status/navigation bar icons follow the system light/dark setting, like the app theme
        super.onCreate(savedInstanceState)
        val graph = (application as EpubReaderApp).graph
        onAccessGranted = graph.scans::onAccessGranted
        // Decided before the first frame, so neither screen flashes (F-001).
        nav = Navigator(if (access.granted()) Route.Library else Route.Onboarding)
        reader = ReaderEngine(this, graph.server)
        pdfReader = app.fernreader.pdf.PdfReaderEngine(this, graph.opener, tapZones = { controller.settings.value.tapZones }, saving = { controller.batterySaving.value })
        controller = ReaderController(
            reader, graph.opener, graph.library, graph.positions, lifecycleScope, WebTexts(Copy.missingPart, Copy.nextChapter, Copy.previousChapter, Copy.nextChapterUntitled, Copy.previousChapterUntitled), probe,
            settingsStore = graph.settings,
            search = graph.bookSearch, searchHistory = graph.searchHistory,
            links = ::openExternalLink,
            bookmarks = graph.bookmarks,
            annotations = graph.annotations,
            textActions = textActions,
            screenBrightness = app.fernreader.reader.SystemBrightness(contentResolver), // C-109
            bookFile = { watch?.unchanged() ?: true },
            closeScope = graph.appScope, // onDestroy's close-out must not run on the already-cancelled lifecycleScope
            background = graph.background, // C-113 (b): the stored screen-page counts
            pdfReader = pdfReader, // C-118
        )
        // C-124: a text selection (EPUB or PDF) shows the controller's card; More lists the system text actions.
        controller.selectionCard.apps = textApps::get
        controller.selectionCard.prepare = textApps::prefetch
        reader.selectionCard = controller.selectionCard
        pdfReader.selectionCard = controller.selectionCard
        val library = LibraryState(graph.library.libraryLive(graph.scans.state.map { it.found }), graph.library.failures(), graph.scans.state, graph.settings, graph.removal::remove, lifecycleScope,
            exists = { withContext(Dispatchers.IO) { java.io.File(it).exists() } }, ops = graph.library, folderView = graph.prefs.folderView,
            activity = graph.library.bookActivity())
        this.library = library
        settingsState = app.fernreader.settings.SettingsState(
            graph.settings, graph.library.library(), graph.library.hiddenBooks(), hide = graph.library::hide, unhide = graph.library::unhide,
            rescan = graph.scans::rescan, scope = lifecycleScope,
        )
        backupState = app.fernreader.settings.BackupState(
            parse = app.fernreader.core.data.Backup::parse, restore = { f -> graph.backup.restore(f) }, scope = lifecycleScope,
            onRestored = {
                // Settings held in memory follow the restored values at once (F-100: no restart).
                val rs = app.fernreader.core.data.ReaderSettings.decode(withContext(Dispatchers.IO) { graph.settings.get(app.fernreader.core.data.ReaderSettings.KEY) })
                controller.updateSettings { rs }
                graph.prefs.reload(); library.reloadPrefs(); settingsState.reload()
                graph.scans.rescan()
            },
        )
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!goBack()) { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
        // Only what the window depends on (a StateFlow drops equal values): a page turn (new location) neither recomposes
        // the root below nor touches the window (I2, P-026).
        pdfFlag = controller.state.map { it.pdf }.stateIn(lifecycleScope, SharingStarted.Eagerly, false)
        imageShown = controller.state.map { it.image }.stateIn(lifecycleScope, SharingStarted.Eagerly, null)
        val windowInputs = controller.state.map(ReaderWindowInputs::of)
            .stateIn(lifecycleScope, SharingStarted.Eagerly, ReaderWindowInputs.of(controller.state.value))
        // C-122: the open book's tab learns which library book it holds (and merges with another tab of the same book).
        lifecycleScope.launch {
            controller.state.map { st -> st.bookId?.let { id -> st.source?.let { Triple(it.key, id, st.title) } } }.distinctUntilChanged().collect { t ->
                if (t != null) graph.tabs.identify(t.first, t.second, t.third)
            }
        }
        controller.setSystemDark(resources.configuration.systemDark()) // C-105: before the first open, so no light flash
        readPowerSave() // C-107: likewise for Battery Saver's Black
        setContent {
            val rs by controller.settings.collectAsState()
            val shown by controller.shownSettings.collectAsState() // C-107: Battery Saver's Black
            val saving by controller.batterySaving.collectAsState()
            val systemDark by controller.systemDark.collectAsState()
            val theme = ReadingTheme.of(shown.theme, systemDark)
            val mode by graph.prefs.theme.collectAsState()
            val dark = when (mode) {
                app.fernreader.settings.AppThemeMode.SYSTEM -> isSystemInDarkTheme()
                app.fernreader.settings.AppThemeMode.LIGHT -> false
                app.fernreader.settings.AppThemeMode.DARK -> true
            }
            androidx.compose.runtime.LaunchedEffect(mode) { withContext(Dispatchers.IO) { app.fernreader.settings.AppThemeCache.write(this@MainActivity, mode) } }
            val dateFormat = androidx.compose.runtime.remember { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT) } // bookmark dates (F-041)
            val inReader = nav.top == Route.Reader
            val pdfShown by pdfFlag.collectAsState()
            // C-108 (e): a screen over the reader (settings, details) stores the newest position at once.
            androidx.compose.runtime.LaunchedEffect(inReader) { if (!inReader) controller.flushPosition() }
            // P-015: the reader's window (bars hidden: a system insets animation that redraws every frame) is applied one
            // frame after the reader's first frame, never with it. Applied with it, the next frame's draw waits for the
            // render thread to finish the first one (its first WebView draw, 100-300 ms on the emulator), and the main
            // thread stalls right at the open. Leaving the reader restores the library's window at once.
            val readerShown = rememberReaderShown(inReader)
            val winInputs by windowInputs.collectAsState()
            val win = readerWindowState(readerShown, winInputs, rs, lowestRefresh = saving) // C-107: the lowest rate under Battery Saver
            val brightness = if (readerShown) rs.brightness?.toFloat() ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            SideEffect { windowLook.update(WindowLook(brightness, lightBars = if (readerShown) theme.isLight else !dark, win)) }
            BarsVisibility(::barsVisibilityChanged)
            // C-102: kept across recompositions, so a recomposition never restarts a gesture in progress.
            val pageGestures = remember { Modifier.contentsEdgeSwipe(controller) { nav.top == Route.Reader } }
            // C-111: the page's fixed insets, for the page (ReaderSurface) and its furniture (ReaderScreen) alike.
            androidx.compose.runtime.CompositionLocalProvider(app.fernreader.reader.LocalPageInsets provides readerPageInsets(rs.fullscreen)) {
            Box {
                App(
                    dark = dark, webViewTooOld = webViewTooOld, nav = nav, library = library, reader = controller, probe = probe,
                    readerSurface = {
                        // C-118: a PDF shows in the PDF page view over the WebView, which stays attached (alpha 0: no draws).
                        ReaderSurface(reader, covered = nav.top != Route.Reader, background = theme.background, fullscreen = rs.fullscreen, loading = { controller.state.value.let { it.loading || it.pdf } }, onTopInset = controller::setTopInset, pageGestures = pageGestures)
                        if (pdfShown) app.fernreader.reader.PdfSurface(pdfReader, background = theme.background, fullscreen = rs.fullscreen, pageGestures = pageGestures)
                    },
                    fonts = fonts, formatDate = { ms -> dateFormat.format(java.util.Date(ms)) },
                    onOpenPicker = { pick.launch(PICK_TYPES) },
                    onGrantAccess = access::request, onLeave = ::finish,
                    onOpen = ::openBook, onBack = { goBack() }, onRescan = graph.scans::rescan,
                    onLibraryShown = graph.scans::onViewShown,
                    onForget = { ref -> graph.tabs.close(ref.key); graph.appScope.launch { graph.library.forget(ref) } },
                    tabs = tabsUi,
                    pages = { route ->
                        AppPages(route, nav, graph, settingsState, controller, pageActions, BuildConfig.VERSION_NAME,
                            readAsset = { name -> assets.open(name).use { it.readBytes().decodeToString() } })
                    },
                    overlay = {
                        val b by backupState.ui.collectAsState()
                        app.fernreader.settings.BackupDialogs(b, onConfirm = backupState::confirm, onDismiss = backupState::dismiss, date = ::formatDate)
                    },
                )
                // C-120: the image viewer over everything while a picture is shown (Back goes through goBack).
                val image by imageShown.collectAsState()
                if (inReader) image?.let { app.fernreader.reader.image.ImageViewer(it, graph.server, onClose = controller::closeImage) }
                if (Probe.enabled) BenchMarker.Draw()
            }
            }
        }
        if (savedInstanceState == null) openFromIntent(intent, cold = true)
        if (Probe.enabled) {
            watchBackKeys()
            BenchCommands.register("openPath") { openBook(SourceRef.File(it)) }
            BenchCommands.register("back") { backKeyAt = SystemClock.uptimeMillis(); goBack() }
            BenchCommands.register("rescan") { graph.scans.rescan() }
            BenchCommands.register("next") { controller.turnPage(next = true) }
            BenchCommands.register("prev") { controller.turnPage(next = false) }
            BenchCommands.register("toc") { controller.showToc() }
            // M4: display settings, rotation, chapter ends (bench/groups/action.sh, pagetotal.sh)
            BenchCommands.register("fontStep") { d -> controller.updateSettings { it.stepFont(d.trim().toIntOrNull() ?: 1) } }
            BenchCommands.register("fontScale") { v -> v.trim().toDoubleOrNull()?.let { f -> controller.updateSettings { it.copy(fontScale = f) } } }
            BenchCommands.register("resetSettings") { controller.updateSettings { app.fernreader.core.data.ReaderSettings() } }
            // C-108 (c): the screen-page counter runs only while screen pages are shown (`pageNumbers screen`; `book` = default)
            BenchCommands.register("pageNumbers") { v ->
                val p = if (v.trim() == "screen") app.fernreader.core.data.PageNumbers.SCREEN_BOOK else app.fernreader.core.data.PageNumbers.BOOK_PAGES
                controller.updateSettings { it.copy(pageNumbers = p) }
            }
            // C-079: reading mode for the scroll-mode fling checks (paged | scrolled | auto)
            BenchCommands.register("flow") { f -> runCatching { app.fernreader.core.data.Flow.valueOf(f.trim().uppercase()) }.getOrNull()?.let { v -> controller.updateSettings { it.copy(flow = v) } } }
            BenchCommands.register("display") { controller.showSheet(app.fernreader.core.data.ReaderSheetTab.DISPLAY) }
            BenchCommands.register("hideDisplay") { controller.hideSheet() }
            BenchCommands.register("lastPage") { reader.webView.evaluateJavascript("window.__readerTest.lastPage()", null) }
            BenchCommands.register("orient") { o ->
                requestedOrientation = when (o.trim()) {
                    "land" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    "port" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
            // M5: in-book search (bench/groups/search.sh)
            BenchCommands.register("search") { controller.searchFor(it) }
            BenchCommands.register("searchWhole") { text ->
                if (!controller.searcher.state.value.wholeWord) controller.searcher.toggleWholeWord()
                controller.searchFor(text)
            }
            BenchCommands.register("hideSearch") { controller.hideSearch() }
            BenchCommands.register("tocJump") { label ->
                controller.state.value.toc.firstOrNull { it.label.contains(label, ignoreCase = true) }?.let(controller::onTocSelected)
            }
            // M6 (tools/run_checks.sh, rendering compatibility): TOC entry by position, search result by position
            BenchCommands.register("tocIndex") { n -> n.trim().toIntOrNull()?.let { controller.state.value.toc.getOrNull(it) }?.let(controller::onTocSelected) }
            BenchCommands.register("searchHit") { n -> n.trim().toIntOrNull()?.let { controller.searcher.state.value.results.getOrNull(it) }?.let(controller.searcher::select) }
            // M9 P-063: `seedLibrary 1000` adds 1000 books with their own cover thumbnails; `seedLibrary 0` removes them
            BenchCommands.register("seedLibrary") { n ->
                val thumbs = java.io.File(filesDir, "thumbs")
                val seeder = app.fernreader.core.data.LibrarySeeder(
                    graph.db, graph.clock,
                    copyThumb = { from, id -> java.io.File(from).copyTo(java.io.File(thumbs, id + "." + java.io.File(from).extension), overwrite = true).path },
                    deleteThumb = { java.io.File(it).delete() },
                )
                graph.appScope.launch { Probe.ev("seeded", seeder.seed(n.trim().toIntOrNull() ?: 0).toString()) }
            }
        }
        // Pre-warm after the first frame so it never delays the library (P-001). Creating the WebView blocks the main
        // thread for ~0.3-0.5 s, so on the library it waits until the books are on screen (or a first scan found
        // none, P-050 "first book visible"), at most 2 s. On the reader route (open-with) it starts at once.
        window.decorView.post {
            Probe.ev("first_frame")
            graph.scans.onAppStart() // incremental scan, after the first frame (P-001)
            graph.tabs.load() // C-122: the stored tabs, after the first frame too
            lifecycleScope.launch {
                if (nav.top == Route.Library) withTimeoutOrNull(2_000) {
                    library.ui.first { it.loaded && (it.total > 0 || it.scan.lastComplete != null) }
                    library.shown.first { it || library.ui.value.total == 0 } // composed (LibraryScreen sets it)
                    awaitFrame(); awaitFrame() // and drawn
                }
                // WEBVIEW_TOO_OLD (or no WebView at all): show a full-screen message instead of crashing (R16).
                runCatching { reader.prewarm() }.onFailure { webViewTooOld = true }
            }
        }
    }

    private val pageActions by lazy {
        PageActions(
            pickFolder = { pickFolder.launch(null) },
            backUp = { saveBackup.launch(backupFileName()) },
            restore = { pickBackup.launch(arrayOf("application/json", "application/octet-stream", "text/plain", "*/*")) },
            date = ::formatDate,
        )
    }

    /** Bundled faces for the display panel's previews (F-071), from the same asset files the reader serves. */
    private val fonts by lazy {
        mapOf(
            "literata" to FontFamily(Font("reader/fonts/literata.ttf", assets)),
            "source-sans" to FontFamily(Font("reader/fonts/source-sans-3.ttf", assets)),
            "atkinson" to FontFamily(Font("reader/fonts/atkinson-regular.ttf", assets)),
        )
    }

    /**
     * Reader window state: app-controlled brightness only while reading (F-035 via F-075, "follow system" = none),
     * and bar icons that stay readable on the reading theme's strips.
     */
    private var appliedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    /** Applies the window look only when it changed (I2: each call costs a window relayout on the main thread). */
    private val windowLook = WindowApplier(::applyReaderWindow)

    /** The refresh rate the window last asked for (instrumented tests, C-107: the emulator's panel has one rate). */
    var requestedRefresh = app.fernreader.reader.RefreshRate.ANY
        private set

    /** How often the window was changed (instrumented tests: a page turn must not change it, I2). */
    var windowApplies = 0
        private set

    /** What [applyReaderWindow] asked of the system bars and what they did (C-103). */
    private val barsReveal = BarsRevealWatch()

    /**
     * C-103: the bars' visibility changed. When the user swiped them back over the fullscreen reader, only the bars show
     * (C-104): the reader keeps them in until its timeout or the next tap on the page, and the controls stay hidden.
     */
    private fun barsVisibilityChanged(visible: Boolean) {
        if (barsReveal.seen(visible, hasWindowFocus()) && nav.top == Route.Reader && !controller.state.value.chromeVisible) {
            controller.revealBars()
        }
    }

    private fun applyReaderWindow(look: WindowLook) {
        windowApplies++
        val win = look.win
        // C-108 (d): the reading refresh rate while a book is shown, no request elsewhere. One attributes change for both.
        requestedRefresh = win.refresh
        val rate = preferredRate(win.refresh, panelRates())
        val attrs = window.attributes
        if (attrs.screenBrightness != look.brightness || attrs.preferredRefreshRate != rate) {
            window.attributes = attrs.apply { screenBrightness = look.brightness; preferredRefreshRate = rate }
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = look.lightBars
            isAppearanceLightNavigationBars = look.lightBars
            // C-103: the default behaviour, not "transient bars by swipe": with the bars hidden the system keeps its gestures
            // (Back on both edges, the first time); a swipe from the top or bottom brings the bars back for good, and
            // [barsVisibilityChanged] tells the reader, which keeps them in for a while (C-104).
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            barsReveal.requested(hidden = win.barsHidden)
            if (win.barsHidden) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
        }
        if (win.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Only on a change, so the bench `orient` command keeps winning until the lock or the route changes.
        if (win.orientation != appliedOrientation) { appliedOrientation = win.orientation; requestedOrientation = win.orientation }
    }

    /** The panel's refresh rates at the current resolution (the modes a requested rate is matched against). */
    private fun panelRates(): List<Float> {
        @Suppress("DEPRECATION")
        val d = (if (android.os.Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay) ?: return emptyList()
        val now = d.mode
        return d.supportedModes.filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }.map { it.refreshRate }
    }

    /**
     * Opens a book (library, picker, open-with, bench) in the reader. C-122: in its tab: a new one, or the one already open
     * for it. The controller closes the book shown before (its last position stored first) and opens this one where it
     * was left: switching tabs is this same open, with every open-time optimisation.
     */
    fun openBook(ref: SourceRef) = openBook(ref, fromIntent = false)

    private fun openBook(ref: SourceRef, fromIntent: Boolean) {
        if (webViewTooOld) return
        if (!fromIntent) openWith.openedInApp() // C-132 (8)
        Probe.ev("tap_book", ref.key)
        val graph = (application as EpubReaderApp).graph
        graph.tabs.open(ref.key)
        watch?.stop()
        watch = (ref as? SourceRef.File)?.let { FileWatch(it.path) { controller.fileGone() }.start() }
        controller.open(ref)
        graph.covers.setPaused(true)
        releaseCoverMemory(this)
        if (nav.top != Route.Reader) nav.push(Route.Reader)
    }

    /** C-122: what the reader screen's tabs button and switcher use. */
    private val tabsUi by lazy {
        val graph = (application as EpubReaderApp).graph
        app.fernreader.reader.tabs.TabsUi(
            graph.tabs.state,
            details = { tab -> withContext(Dispatchers.IO) { tabDetails(tab) } },
            switchTo = ::switchTab, close = ::closeTab, closeAll = ::closeAllTabs,
        )
    }

    /** C-122: a tab's book as the switcher shows it: the library's title and cover thumbnail, and the stored position. */
    private suspend fun tabDetails(tab: app.fernreader.reader.tabs.OpenTab): app.fernreader.reader.tabs.TabDetails? {
        val graph = (application as EpubReaderApp).graph
        val id = tab.bookId ?: graph.library.knownBookId(SourceRef.fromKey(tab.key)) ?: return null
        val b = graph.db.libraryDao().byId(id)
        return app.fernreader.reader.tabs.TabDetails(b?.title, b?.coverThumb?.ifEmpty { null }, graph.library.position(id)?.fraction)
    }

    /** C-122: the switcher's tap: the current book stays as it is; another opens in its place, where it was left. */
    fun switchTab(key: String) {
        val st = controller.state.value
        if (key == (application as EpubReaderApp).graph.tabs.current && st.open && st.error == null && st.source?.key == key) { controller.hideTabs(); return }
        Probe.ev("tab_switch", key)
        openBook(SourceRef.fromKey(key))
    }

    /**
     * C-122: closes a tab. Closing the current one opens the most recently used remaining tab (the switcher stays, over
     * it), or, for the last one, returns to the library.
     */
    fun closeTab(key: String) {
        val tabs = (application as EpubReaderApp).graph.tabs
        val wasCurrent = key == tabs.current
        val bookId = tabs.state.value.tab(key)?.bookId
        tabs.close(key)
        if (wasCurrent && nav.top == Route.Reader) {
            val next = tabs.current
            if (next == null) leaveReader()
            else { openBook(SourceRef.fromKey(next)); controller.showTabs() }
        }
        controller.forgetLinkHistory(key, bookId) // C-132 (7): after the close above kept it
    }

    /** C-122: "Close all": no tabs, back to the library. */
    fun closeAllTabs() {
        (application as EpubReaderApp).graph.tabs.closeAll()
        if (nav.top == Route.Reader) leaveReader()
        controller.forgetAllLinkHistories() // C-132 (7)
    }

    /**
     * F-044: an external link (http, https or mailto; already checked by the controller) in the app that handles it,
     * usually the browser. The reader's WebView never navigates (ReaderEngine.allowNavigation). False when no app can.
     */
    private fun openExternalLink(url: String): Boolean = try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        if (!url.startsWith("mailto:")) intent.addCategory(Intent.CATEGORY_BROWSABLE) // like a link tapped in a browser
        startActivity(intent)
        true
    } catch (e: android.content.ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }

    /** F-060 Copy (plain text, exactly the selected text) and Share (the system share sheet). */
    private val textActions = object : TextActions {
        override fun copy(text: String) {
            val cm = getSystemService(android.content.ClipboardManager::class.java) ?: return
            cm.setPrimaryClip(android.content.ClipData.newPlainText(Copy.selCopy, text))
        }

        override fun share(text: String) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            try { startActivity(Intent.createChooser(send, null)) } catch (e: android.content.ActivityNotFoundException) { /* nothing can share */ }
        }

        override fun processText(app: String, text: String) { textApps.launch(app, text) }
    }

    /** C-124 (3): the system text actions for the selection card's More list (read again after each resume). */
    private val textApps by lazy { app.fernreader.reader.TextApps(this) }

    /** F-013: an EPUB or (C-118) a PDF opened from another app (file manager, browser, mail). Back returns to that app. */
    private fun openFromIntent(intent: Intent?, cold: Boolean): Boolean {
        if (intent?.action != Intent.ACTION_VIEW) return false
        val uri = intent.data ?: return false
        // F-090: a backup file opened from a file manager offers restore; the app stays where it is.
        if (isBackupFile(intent, uri)) { offerRestore(uri); return true }
        val ref = when (uri.scheme) {
            "file" -> uri.path?.let { SourceRef.File(it) }
            "content" -> {
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } // often refused: fine
                SourceRef.Content(uri.toString())
            }
            else -> null
        } ?: return false
        openWith.openedFromIntent(cold)
        openBook(ref, fromIntent = true)
        return true
    }

    private fun isBackupFile(intent: Intent, uri: Uri): Boolean {
        val type = intent.type ?: runCatching { contentResolver.getType(uri) }.getOrNull()
        val name = (uri.lastPathSegment ?: "").lowercase()
        return type == "application/json" || type == "text/json" || name.endsWith(".json")
    }

    /** Closes the book shown and leaves the reader (Back, C-122 closing the last tab). Never waits for the engine (R-005). */
    private fun leaveReader() {
        watch?.stop(); watch = null
        controller.close()
        (application as EpubReaderApp).graph.covers.setPaused(false)
        when (openWith.leaveReader()) {
            OpenWithBack.Action.FINISH -> finish()
            OpenWithBack.Action.LIBRARY_AND_BACKGROUND -> { nav.pop(); moveTaskToBack(true) }
            OpenWithBack.Action.LIBRARY -> {
                nav.pop(); Probe.ev("home_shown")
                // R-005 (bench/robust_r005.sh): the first frame drawn with the library, after the Back key
                if (Probe.enabled) window.decorView.postOnAnimation { window.decorView.post { Probe.ev("home_frame", "since_back_key=${SystemClock.uptimeMillis() - backKeyAt}") } }
            }
        }
    }

    /** C-132 (8): Back on the library after an open-with the reader moved on from: to the calling app; false: not that case. */
    private fun backToCallingApp(): Boolean = when (openWith.backFromLibrary()) {
        OpenWithBack.Action.FINISH -> { finish(); true }
        OpenWithBack.Action.LIBRARY_AND_BACKGROUND -> { moveTaskToBack(true); true }
        else -> false
    }

    /** Returns false when Back should leave the app. Leaving the reader never waits for the engine (R-005). */
    fun goBack(): Boolean = when (nav.top) {
        Route.Reader -> {
            if (!controller.backInside()) leaveReader() // C-122: the tabs stay
            true
        }
        Route.Library -> library.back() || backToCallingApp()
        Route.Onboarding -> false
        else -> nav.pop() // settings, about, hidden books, licences, details
    }

    /**
     * F-032/C-005 volume keys: on the reader route the controller decides (book open, no panel or sheet, setting not
     * OFF); its keys are consumed here, before the window's default handling (the volume change runs only for a key the
     * activity did not take), so the media volume does not change and no volume UI shows. Down, up and auto-repeats
     * are all consumed; only the first down turns a page. (onKeyDown/onKeyUp: dispatchKeyEvent is a restricted API
     * on ComponentActivity, lint RestrictedApi.)
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean =
        volumeKey(keyCode, press = event.repeatCount == 0) || super.onKeyDown(keyCode, event)

    /** Bench only (R-005): when the last Back went down (a key's input time stamp, or the `back` command's arrival). */
    private var backKeyAt = 0L

    /** Bench only (R-005): notes each Back key as the window receives it (predictive back never calls onKeyDown). */
    private fun watchBackKeys() {
        val inner = window.callback
        window.callback = object : android.view.Window.Callback by inner {
            override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
                if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_DOWN) {
                    backKeyAt = event.eventTime; Probe.ev("back_key", "age=${SystemClock.uptimeMillis() - event.eventTime}")
                }
                return inner.dispatchKeyEvent(event)
            }
        }
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean =
        volumeKey(keyCode, press = false) || super.onKeyUp(keyCode, event)

    private fun volumeKey(code: Int, press: Boolean): Boolean =
        (code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN || code == android.view.KeyEvent.KEYCODE_VOLUME_UP) && nav.top == Route.Reader &&
            controller.onVolumeKey(volumeDown = code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN, press = press)

    private fun android.content.res.Configuration.systemDark() =
        uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        controller.setSystemDark(newConfig.systemDark()) // C-105: the System theme switches live
        Probe.ev("config_changed", "orientation=${newConfig.orientation}") // P-022 starts here
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openFromIntent(intent, cold = false)
    }

    /**
     * C-107: the phone's Battery Saver, followed while the activity is started: the system's broadcast reports each
     * change (no polling), and [onStart] reads the mode, which may have changed while the app was away.
     */
    private val powerSaveReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) = readPowerSave()
    }

    private fun readPowerSave() {
        val pm = getSystemService(android.os.PowerManager::class.java) ?: return
        controller.setPowerSave(pm.isPowerSaveMode)
    }

    override fun onStart() {
        super.onStart()
        androidx.core.content.ContextCompat.registerReceiver(this, powerSaveReceiver,
            android.content.IntentFilter(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        readPowerSave()
        reader.setForeground(true) // C-113 (a)
        pdfReader.setForeground(true)
    }

    override fun onResume() {
        super.onResume()
        textApps.invalidate() // an app with a text action may have been installed or removed meanwhile
        if (nav.top == Route.Reader) textApps.prefetch() // C-128: ready before the first card
        // Back from another app into the reader: the bars and flags as the reader wants them. Not on the library: its
        // window is the system default, and re-applying it on every hot start costs P-002 time.
        if (nav.top == Route.Reader) windowLook.reapply()
        onAccessMaybeGranted()
        library.checkResume() // C-092: a file may have been deleted while the app was away
        // F-012/C-075: back in the foreground onto the library or a folder view → incremental scan. The first resume is the
        // app start. C-108 (f): a return to the reader (or another screen) does not scan; the library scans when it comes
        // back into view (Back from the reader or settings, onLibraryShown).
        if (resumedOnce) {
            Probe.ev("app_foreground")
            watch?.checkNow() // R-008 / C-108 (b): the open book may have changed while the app was away
            (application as EpubReaderApp).graph.scans.onForeground(libraryShown = nav.top == Route.Library)
        }
        resumedOnce = true
    }

    /** Back from the system permission screen (or the API 26–29 dialog): with access, the library opens at once. */
    private fun onAccessMaybeGranted() {
        if (nav.top != Route.Onboarding || !access.granted()) return
        nav.replaceRoot(Route.Library)
        onAccessGranted()
    }

    /** R-009: the process may be killed in the background without onDestroy, so a note being typed (and the position) is stored now. */
    override fun onStop() {
        unregisterReceiver(powerSaveReceiver) // C-107
        barsReveal.away() // C-108 (h): the bars shown on the return are the system's, not the user's swipe
        controller.flushNote()
        controller.flushPosition() // C-108 (e): positions are otherwise written at most every 5 s
        // C-113 (a): the reader page does no work in the background. After the flushes above, which use only what the
        // controller already holds (the last position, the open note), never the page.
        reader.setForeground(false)
        pdfReader.setForeground(false) // C-113 for PDFs: no render, prefetch or animation; the engine goes idle
        super.onStop()
    }

    /** C-113 / ADR 0002: short of memory in the background: the PDF view keeps only the visible page. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION") // the levels still arrive; BACKGROUND and above: the app is in the background and memory is short
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && ::pdfReader.isInitialized) pdfReader.trimMemory()
    }

    override fun onDestroy() {
        watch?.stop()
        controller.close()
        reader.destroy()
        pdfReader.destroy()
        super.onDestroy()
    }
}

/** The picker's types (F-013, C-118; C-131: MOBI/AZW/AZW3 and FB2, plain or zipped); providers often say octet-stream. */
private val PICK_TYPES = arrayOf(
    "application/epub+zip", "application/pdf", "application/octet-stream",
    "application/x-mobipocket-ebook", "application/vnd.amazon.ebook", "application/vnd.amazon.mobi8-ebook", "application/x-mobi8-ebook",
    "application/x-fictionbook+xml", "application/x-fictionbook", "text/fb2+xml", "application/x-zip-compressed-fb2", "application/zip",
)
