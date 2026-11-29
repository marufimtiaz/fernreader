package app.fernreader.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.fernreader.core.data.SourceRef
import app.fernreader.reader.display.ReadingTheme
import app.fernreader.reader.search.SearchPanel
import app.fernreader.reader.contents.ContentsPanel
import app.fernreader.reader.contents.ContentsSlide
import app.fernreader.ui.theme.AppIcons
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.material3.Slider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.fernreader.ui.Copy
import app.fernreader.reader.controls.BookInfoDialog
import app.fernreader.reader.controls.ControlActions
import app.fernreader.reader.controls.ReaderBottomBar
import app.fernreader.reader.controls.ReaderTopBar
import app.fernreader.reader.controls.BarSlide
import app.fernreader.reader.settings.ReaderSheet
import app.fernreader.reader.selection.SelectionCardActions
import app.fernreader.reader.selection.SelectionCardColors
import app.fernreader.reader.selection.SelectionCardHost
import app.fernreader.reader.annotations.AnnotationSheetPanel
import app.fernreader.reader.contents.HighlightsList
import app.fernreader.reader.tabs.TabSwitcher
import app.fernreader.reader.tabs.TabsUi

/**
 * Reader chrome drawn over the WebView (which lies underneath, full size). Nothing here reflows the page.
 * While loading or on error the screen is opaque (P-015: frame + progress at once). The controls overlay is in [app.fernreader.reader.controls].
 */
@Composable
fun ReaderScreen(
    c: ReaderController, onBack: () -> Unit, onForget: (SourceRef) -> Unit, probe: EventProbe, fonts: Map<String, FontFamily> = emptyMap(),
    /** Bookmark dates (locale and time zone are the platform's). */ formatDate: (Long) -> String = { it.toString() },
    /** C-122: the open books (tabs); null: no tabs button. */ tabs: TabsUi? = null,
) {
    val s by c.state.collectAsState()
    val settings by c.settings.collectAsState()
    val shown by c.shownSettings.collectAsState() // C-107: Battery Saver's Black and no animation; [settings] as saved
    val saving by c.batterySaving.collectAsState() // C-116: the settings it overrides are greyed out in the sheet
    val systemDark by c.systemDark.collectAsState() // C-105: the System theme follows the phone's dark mode
    val page by c.shownPage.collectAsState() // C-083: book or screen pages, as the setting says
    val bookPages by c.bookPagesInUse.collectAsState() // the setting, unless the book has none (fixed-layout, unreadable)
    val preview by c.seekPreview.collectAsState()
    var bookInfo by remember { mutableStateOf(false) }
    val tabSet = tabs?.state?.collectAsState()?.value
    LaunchedEffect(Unit) { withFrameNanos { }; probe.ev("reader_frame", "") }
    // F-074: the reader's own surfaces (loading screen, bars, panels) follow the reading theme, not the app theme.
    MaterialTheme(colorScheme = ReadingTheme.of(shown.theme, systemDark).colorScheme()) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val landscape = maxWidth > maxHeight
        LaunchedEffect(landscape) { c.setLandscape(landscape) } // C-004: AUTO flow follows the orientation
        when {
            s.error != null -> Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.Center) {
                    val err = s.error
                    Text(when (err) { is ReaderError.Open -> Copy.openFailure(err.reason); ReaderError.FileChanged -> Copy.fileChanged; else -> Copy.engineError }, style = MaterialTheme.typography.bodyLarge)
                    if (err is ReaderError.Engine) Text(Copy.engineDetail(err), style = MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(onClick = onBack) { Text(Copy.back) }
                        if (err is ReaderError.Open && err.reason == OpenFailure.NO_ACCESS) s.source?.let { src ->
                            TextButton(onClick = { onForget(src); onBack() }) { Text(Copy.removeFromRecent) }
                        }
                        // C-122: another open book is one tap away (the top bar is not shown over an error)
                        if (tabSet != null && tabSet.tabs.size > 1) TextButton(onClick = c::showTabs) { Text(Copy.openBooks) }
                    }
                }
            }
            s.loading -> Surface(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
        }
        val actions = ControlActions(
            back = onBack, search = c::showSearch, bookmark = c::toggleBookmark, contents = c::showToc,
            settings = { c.showSheet() }, seek = c::seek,
            previewSeek = c::previewSeek, cancelSeek = c::cancelSeek, bookInfo = { bookInfo = true },
            tabs = if (tabs != null) c::showTabs else null,
        )
        // C-119: the bars slide in and out with the system bars.
        BarSlide(s.chromeVisible && s.error == null, fromTop = true, "top", Modifier.align(Alignment.TopStart)) {
            ReaderTopBar(s.title, s.bookmarked, actions, tabCount = tabSet?.tabs?.size ?: 0)
        }
        if (bookInfo && s.error == null) BookInfoDialog(s.title, s.authors, onDismiss = { bookInfo = false })
        // C-111: the page's own fixed insets, so the marker stays put when the bars show or hide. C-112: no page number on
        // the page itself; the progress indicator is in the controls' bottom bar and the seek preview (F-034).
        val pageInsets = LocalPageInsets.current
        // F-041: the page marker, over the page's top-right corner; visible without the controls, never moves the text.
        if (s.bookmarked && !s.chromeVisible && !s.loading && s.error == null) {
            Icon(
                AppIcons.Bookmarked, Copy.bookmarkedPage,
                Modifier.align(Alignment.TopEnd).then(pageInsets?.let { Modifier.windowInsetsPadding(it.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)) } ?: Modifier.statusBarsPadding())
                    .padding(end = 12.dp).size(36.dp).offset(y = (-6).dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        BarSlide(s.chromeVisible && s.error == null, fromTop = false, "bottom", Modifier.align(Alignment.BottomCenter)) { leaving ->
            // C-073: while the slider is dragged (and until its seek lands) the row shows the target's chapter and page.
            val p = preview
            ReaderBottomBar(
                if (p != null) p.chapter else chapterLabel(s.toc, s.currentTocHref),
                Copy.pageLabelShort(p?.page ?: page), Copy.pageLabel(p?.page ?: page), p?.fraction ?: s.fraction, actions,
                onPageLabel = if (bookPages && page.page != null && p == null) c::showGoToPage else null,
                leaving = leaving,
            )
        }
        if (s.sheetVisible && s.error == null) {
            LaunchedEffect(Unit) { withFrameNanos { }; probe.ev("display_shown", "") }
            ReaderSheet(settings, fonts, onChange = c::updateSettings, onTab = c::selectSheetTab, modifier = Modifier.align(Alignment.BottomCenter), landscape = landscape, brightness = c.screenBrightness, saving = saving, pdf = s.pdf)
        }
        // The panel is got ready ahead while the reader stands still with a book shown: what it would show is the key.
        val prepare = if (s.open && !s.loading && s.error == null) listOf(s.toc, s.currentTocHref, s.title, s.contentsTab) else null
        ContentsSlide(s.tocVisible, c.contentsDrag, c::dragContents, c::releaseContents, prepare, quiet = s.fraction) {
            ContentsPanel(
                s.title, s.contentsTab, c::selectContentsTab, s.toc, s.currentTocHref, c::onTocSelected,
                s.bookmarks, page, formatDate, c::onBookmarkSelected, c::removeBookmark, c::hideToc, probe,
                highlights = { HighlightsList(s.annotations, c::onAnnotationSelected, { a -> c.removeAnnotation(a.id) }, bookPage = { a -> s.bookPageLabels[a.cfi].takeIf { bookPages } }) },
                bookPage = { b -> s.bookPageLabels[b.cfi].takeIf { bookPages } },
            )
        }
        if (s.searchVisible && s.error == null) SearchPanel(c.searcher, onDismiss = c::hideSearch, pageOf = c::searchHitPage)
        // C-124: the card over a text selection (placed and hidden by the view that owns the selection).
        if (s.error == null) SelectionCardHost(c.selectionCard, settings.highlightColor, SelectionCardColors.of(shown.theme.resolve(systemDark)), remember(c) {
            SelectionCardActions(
                color = { c.highlightSelection(it) }, underline = c::underlineSelection, copy = c::copySelection,
                search = c::searchSelection, share = c::shareSelection, app = c::processTextSelection,
            )
        }, ready = !s.loading)
        // F-061: the sheet of a tapped highlight (over the page, like the settings sheet).
        s.annotationSheet?.let { sh ->
            if (s.error == null) AnnotationSheetPanel(
                sh, onColor = c::setAnnotationColor, onStyle = c::setAnnotationStyle, onNote = c::editNote,
                onRemove = { c.removeAnnotation(sh.id) }, onDone = c::closeAnnotationSheet, modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        s.notice?.let {
            val undo = it == Notice.HighlightRemoved
            LaunchedEffect(it) { kotlinx.coroutines.delay(if (undo) 5_000 else 3_000); c.dismissNotice() }
            Snackbar(
                Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp),
                action = if (undo) { { TextButton(onClick = c::undoRemoveAnnotation) { Text(Copy.undo) } } } else null,
            ) {
                Text(when (it) { Notice.HitNotFound -> Copy.hitNotFound; Notice.NoAppForLink -> Copy.noAppForLink; Notice.MissingTarget -> Copy.missingTarget
                    Notice.BookmarkAdded -> Copy.bookmarkAdded; Notice.BookmarkRemoved -> Copy.bookmarkRemoved; Notice.HighlightRemoved -> Copy.highlightRemoved })
            }
        }
        // C-083: "Go to page" from the page label in the bottom bar (Book pages).
        if (s.goToPageVisible && s.error == null) GoToPageDialog(c.bookPageRange(), c::goToPage, c::hideGoToPage)
        // C-122: the tab switcher, over everything on the page.
        if (s.tabsVisible && tabs != null && tabSet != null) {
            LaunchedEffect(Unit) { withFrameNanos { }; probe.ev("tabs_shown", "") }
            TabSwitcher(tabSet, tabs.details, currentFraction = s.fraction.takeIf { s.open && !s.loading && s.error == null },
                onSwitch = tabs.switchTo, onClose = tabs.close, onCloseAll = tabs.closeAll, onDismiss = c::hideTabs)
        }
        // F-044: confirmation naming the link's host; Back or a tap outside cancels.
        s.externalLink?.let { l ->
            AlertDialog(
                onDismissRequest = c::cancelExternalLink,
                title = { Text(Copy.openLinkTitle(l.label, l.mail)) },
                text = { Text(Copy.openLinkBody(l.mail)) },
                confirmButton = { TextButton(onClick = c::confirmExternalLink) { Text(Copy.openLink) } },
                dismissButton = { TextButton(onClick = c::cancelExternalLink) { Text(Copy.cancel) } },
            )
        }
    }
    }
}
