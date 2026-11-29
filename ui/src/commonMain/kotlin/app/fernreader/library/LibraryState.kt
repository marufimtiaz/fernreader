package app.fernreader.library

import app.fernreader.core.data.BookActivity
import app.fernreader.core.data.CollectionEntity
import app.fernreader.core.data.LibraryBook
import app.fernreader.core.data.LibraryOps
import app.fernreader.core.data.ScanFailureEntity
import app.fernreader.core.data.SettingsPort
import app.fernreader.core.data.SettingsStore
import app.fernreader.core.library.ScanEvent
import app.fernreader.core.library.ScanState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import app.fernreader.ui.Copy

enum class LibraryLayout { GRID, LIST }
enum class LibrarySort { RECENT, ADDED, TITLE, AUTHOR }

/** What the library screen shows (F-028): all books, one collection, the folder tree, or one folder. */
sealed interface LibraryView {
    data object All : LibraryView
    data class Collection(val id: String) : LibraryView
    data object Folders : LibraryView
    data class Folder(val path: String) : LibraryView
}

/** A collection in the navigation drawer, with the number of library books in it. */
data class CollectionSummary(val id: String, val name: String, val count: Int)

data class LibraryUi(
    val books: List<LibraryBook> = emptyList(),
    val total: Int = 0,
    val query: String = "",
    /** C-077: the top bar shows the search field instead of the title and icons. */
    val searchOpen: Boolean = false,
    val layout: LibraryLayout = LibraryLayout.GRID,
    val sort: LibrarySort = LibrarySort.RECENT,
    /** C-121: the filters (saved like the sort). */
    val filter: LibraryFilter = LibraryFilter(),
    /** C-121: books in the view that pass the filters, before the search (0 with books in view: the filters' empty state). */
    val filtered: Int = 0,
    val scan: ScanState = ScanState(),
    val failures: List<ScanFailureEntity> = emptyList(),
    val failureNoticeVisible: Boolean = false,
    val loaded: Boolean = false,
    /** F-018: the entry the user tapped whose file is gone (dialog: remove or rescan). */
    val missing: LibraryBook? = null,
    val view: LibraryView = LibraryView.All,
    /** The view's name: a collection's name or a folder's; null for all books and the folder list. */
    val viewTitle: String? = null,
    /** Books in the view before the search filter (the view's empty state when 0). */
    val inView: Int = 0,
    val collections: List<CollectionSummary> = emptyList(),
    /** F-024 selection mode while not empty (book ids). */
    val selected: Set<String> = emptySet(),
    val drawerOpen: Boolean = false,
    /** The view was reached from another view (a folder from the folder list): the screen shows a way up. */
    val nested: Boolean = false,
    val folderViewEnabled: Boolean = true,
    val folderTree: List<FolderNode> = emptyList(),
    /** C-074: the drawer's folder rows (empty while the folder view is off). */
    val drawerFolders: DrawerFolders = DrawerFolders(),
    val includeSubfolders: Boolean = false,
    /** C-092: every library book that has been read, most recent first (whatever the view and search show). */
    val read: List<LibraryBook> = emptyList(),
) {
    /** C-092: the screen may show the Resume button (not before the saved layout is known, nor while selecting). */
    val showsResume: Boolean get() = loaded && selected.isEmpty()
}

/**
 * The library screen's state (F-020, F-022, F-023, F-016). [books] is every library entry; the UI gets them
 * filtered by the search query and sorted. Layout and sort are persisted in [settings].
 */
class LibraryState(
    books: Flow<List<LibraryBook>>,
    failures: Flow<List<ScanFailureEntity>>,
    scan: StateFlow<ScanState>,
    private val settings: SettingsPort,
    private val remove: suspend (String) -> Unit,
    private val scope: CoroutineScope,
    /** Whether a local file exists (one stat, off the main thread); content:// sources are not checked here. */
    private val exists: suspend (String) -> Boolean = { true },
    /** Where search and sort run (R-005: not the main thread). */
    compute: CoroutineDispatcher = Dispatchers.Default,
    private val ops: LibraryOps? = null,
    /** F-017: whether the folder view is on (settings; on by default, C-074). */
    folderView: Flow<Boolean> = flowOf(true),
    /** C-121: progress, annotations and bookmarks by book id (one live query); collected only while a filter needs them. */
    activity: Flow<Map<String, BookActivity>> = flowOf(emptyMap()),
) {
    private data class Prefs(val query: String = "", val layout: LibraryLayout = LibraryLayout.GRID, val sort: LibrarySort = LibrarySort.RECENT,
                             val dismissed: ScanEvent.Complete? = null, val missing: LibraryBook? = null, val loaded: Boolean = false,
                             val views: List<LibraryView> = listOf(LibraryView.All), val selected: Set<String> = emptySet(),
                             val drawerOpen: Boolean = false, val includeSubfolders: Boolean = false, val collapsed: Set<String> = emptySet(),
                             val drawerExpanded: Set<String> = emptySet(), val searchOpen: Boolean = false,
                             val filter: LibraryFilter = LibraryFilter())
    private val prefs = MutableStateFlow(Prefs())
    /** Every library book, unfiltered (pickers and the delete dialog's file count). */
    val allBooks: Flow<List<LibraryBook>> = books
    private val collectionsFlow: Flow<List<CollectionEntity>> = ops?.collections() ?: flowOf(emptyList())

    /** C-121: [BookFacts] by book id; [loaded] false while no filter needs them (nothing is queried then). */
    private class Facts(val loaded: Boolean, val byBook: Map<String, BookFacts>)
    /**
     * Only while a filter needs them, so the reader's position writes cost the library nothing otherwise; reduced to
     * what can change a match, so a page turn inside a book being read changes nothing downstream.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val facts: Flow<Facts> = prefs.map { it.filter.needsFacts }.distinctUntilChanged().flatMapLatest { need ->
        if (!need) flowOf(Facts(false, emptyMap()))
        else activity.map { m -> m.mapValues { BookFacts.of(it.value) } }.distinctUntilChanged().map { Facts(true, it) }
    }

    val ui: StateFlow<LibraryUi> = combine(
        books, failures, scan, prefs, combine(collectionsFlow, folderView, facts) { c, f, x -> Triple(c, f, x) },
    ) { all, fails, s, p, (cols, folderOn, facts) ->
        // a filter that needs facts not read yet: keep what is shown (no flash of a wrong or empty list)
        if (p.filter.needsFacts && !facts.loaded) return@combine null
        val view = p.views.last()
        val inView = inView(all, view, p.includeSubfolders)
        val passing = filter(inView, p.filter, facts.byBook)
        val shown = arrange(passing, p.query, p.sort)
        val visible = all.mapTo(HashSet()) { it.id }
        val folders = if (folderOn || view == LibraryView.Folders) folderBooks(all) else emptyMap()
        LibraryUi(
            books = shown, total = all.size, query = p.query, searchOpen = p.searchOpen, layout = p.layout, sort = p.sort,
            filter = p.filter, filtered = passing.size, scan = s,
            failures = fails,
            failureNoticeVisible = fails.isNotEmpty() && !s.running && s.lastComplete != null && s.lastComplete !== p.dismissed,
            loaded = p.loaded, missing = p.missing, // shown once the saved layout/sort are known (no flash)
            view = view,
            viewTitle = when (view) {
                is LibraryView.Collection -> cols.firstOrNull { it.id == view.id }?.name
                is LibraryView.Folder -> view.path.trimEnd('/').substringAfterLast('/')
                else -> null
            },
            inView = inView.size,
            collections = cols.map { c -> CollectionSummary(c.id, c.name, all.count { c.id in it.collectionIds }) },
            selected = p.selected.filterTo(LinkedHashSet()) { it in visible },
            drawerOpen = p.drawerOpen, nested = p.views.size > 2, folderViewEnabled = folderOn, includeSubfolders = p.includeSubfolders,
            folderTree = if (view == LibraryView.Folders) FolderTree.build(folders, p.collapsed) else emptyList(),
            drawerFolders = if (folderOn) DrawerFolders.build(folders, p.drawerExpanded) else DrawerFolders(),
            read = readOrder(all),
        )
    }.filterNotNull().flowOn(compute).stateIn(scope, SharingStarted.Eagerly, LibraryUi()) // R-005: filtering and sorting off the main thread

    private val resumeChecks = MutableStateFlow(0)
    /**
     * C-092: the book the Resume button offers: the most recently read one that can still be opened, null when there
     * is none. Derived from [ui], so the library is not queried a second time; a stat or two, off the main thread (R-005).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val resume: StateFlow<LibraryBook?> = combine(ui.map { it.read }.distinctUntilChanged(), resumeChecks) { read, _ -> read }
        .mapLatest { read -> read.firstOrNull { openablePath(it) != null } }
        .flowOn(compute).stateIn(scope, SharingStarted.Eagerly, null)

    /** C-092: looks at the files again; no event reaches the app when one is deleted (the library came into view, the app came back). */
    fun checkResume() { resumeChecks.value++ }

    /** True once the screen has composed a non-empty library (the app waits for it before heavy main-thread work). */
    val shown = MutableStateFlow(false)

    init { reloadPrefs() }

    /** Reads the saved layout and sort (at start, and after a restore). */
    fun reloadPrefs() {
        scope.launch {
            val layout = settings.get(SettingsStore.LIBRARY_LAYOUT)?.let { v -> LibraryLayout.entries.firstOrNull { it.name == v } }
            val sort = settings.get(SettingsStore.LIBRARY_SORT)?.let { v -> LibrarySort.entries.firstOrNull { it.name == v } }
            val filter = settings.get(SettingsStore.LIBRARY_FILTER)?.let(LibraryFilter::decode)
            prefs.value = prefs.value.copy(layout = layout ?: prefs.value.layout, sort = sort ?: prefs.value.sort, filter = filter ?: prefs.value.filter, loaded = true)
        }
    }

    private fun edit(f: (Prefs) -> Prefs) { prefs.value = f(prefs.value) }

    // --- F-028 navigation: a small stack of views inside the library route -------------------------------------

    /** From the drawer: [v] on top of all books. */
    fun openView(v: LibraryView) = edit {
        it.copy(views = if (v == LibraryView.All) listOf(v) else listOf(LibraryView.All, v), selected = emptySet(), drawerOpen = false, query = "", searchOpen = false)
    }
    /** Deeper (a folder from the folder list). */
    fun pushView(v: LibraryView) = edit { it.copy(views = it.views + v, selected = emptySet(), query = "", searchOpen = false) }
    fun setDrawer(open: Boolean) = edit { it.copy(drawerOpen = open) }
    fun setIncludeSubfolders(on: Boolean) = edit { it.copy(includeSubfolders = on) }
    fun toggleFolder(path: String) = edit { it.copy(collapsed = if (path in it.collapsed) it.collapsed - path else it.collapsed + path) }
    /** C-074: folds or unfolds a folder's subfolders in the drawer (they start folded). */
    fun toggleDrawerFolder(path: String) = edit { it.copy(drawerExpanded = if (path in it.drawerExpanded) it.drawerExpanded - path else it.drawerExpanded + path) }
    private val _messages = Channel<String>(Channel.BUFFERED)
    /** Short confirmations ("Added 3 books to “Classics”"), each shown once by the screen's snackbar. */
    val messages: ReceiveChannel<String> = _messages
    private fun say(m: String) { _messages.trySend(m) }

    /** System Back inside the library: closes the drawer, ends selection, closes the search, leaves a view. False: nothing left to undo. */
    fun back(): Boolean {
        val p = prefs.value
        when {
            p.drawerOpen -> edit { it.copy(drawerOpen = false) }
            p.selected.isNotEmpty() -> edit { it.copy(selected = emptySet()) }
            p.searchOpen -> closeSearch()
            p.views.size > 1 -> edit { it.copy(views = it.views.dropLast(1), query = "") }
            else -> return false
        }
        return true
    }

    // --- F-024 selection -----------------------------------------------------------------------------------------

    fun startSelection(id: String) = edit { it.copy(selected = it.selected + id) }
    fun toggleSelection(id: String) = edit { it.copy(selected = if (id in it.selected) it.selected - id else it.selected + id) }
    fun selectAll() = edit { p -> p.copy(selected = p.selected + ui.value.books.map { it.id }) }
    fun clearSelection() = edit { it.copy(selected = emptySet()) }
    private fun takeSelection(): List<String> = ui.value.selected.toList().also { clearSelection() }

    // --- F-026 collections -------------------------------------------------------------------------------------

    fun createCollection(name: String, thenAddSelected: Boolean = false) {
        val ids = if (thenAddSelected) takeSelection() else emptyList()
        scope.launch {
            val ops = ops ?: return@launch
            val id = ops.createCollection(name)
            if (ids.isNotEmpty()) { ops.addToCollection(id, ids); say(Copy.added(ids.size, name.trim())) }
        }
    }
    fun renameCollection(id: String, name: String) { scope.launch { ops?.renameCollection(id, name) } }
    fun deleteCollection(id: String) {
        edit { p -> p.copy(views = p.views.filter { it != LibraryView.Collection(id) }.ifEmpty { listOf(LibraryView.All) }) }
        scope.launch { ops?.deleteCollection(id) }
    }
    fun addSelectedTo(collectionId: String) {
        val ids = takeSelection()
        val name = ui.value.collections.firstOrNull { it.id == collectionId }?.name ?: ""
        scope.launch { ops?.addToCollection(collectionId, ids); say(Copy.added(ids.size, name)) }
    }
    /** F-026 "add books from a picker inside the collection". */
    fun addToCurrentCollection(bookIds: List<String>) {
        val v = prefs.value.views.last() as? LibraryView.Collection ?: return
        scope.launch { ops?.addToCollection(v.id, bookIds) }
    }
    fun removeSelectedFromCollection() {
        val v = prefs.value.views.last() as? LibraryView.Collection ?: return
        val ids = takeSelection()
        scope.launch { ops?.removeFromCollection(v.id, ids) }
    }

    // --- F-025 delete ------------------------------------------------------------------------------------------

    /** Library only ([deleteFiles] false): the books are hidden. With files: every local copy is deleted. */
    fun deleteSelected(deleteFiles: Boolean) {
        val ids = takeSelection()
        if (ids.isEmpty()) return
        scope.launch {
            val r = ops?.deleteBooks(ids, deleteFiles) ?: return@launch
            say(Copy.deletedMessage(ids.size, deleteFiles, r.failed))
        }
    }

    fun setQuery(q: String) { prefs.value = prefs.value.copy(query = q) }
    /** C-077: the search icon expands the bar into the search field. */
    fun openSearch() = edit { it.copy(searchOpen = true) }
    /** C-077: Back or the field's close icon collapses it and clears the query. */
    fun closeSearch() = edit { it.copy(searchOpen = false, query = "") }
    /** C-077: the layout icon switches between grid and list. */
    fun toggleLayout() = setLayout(if (prefs.value.layout == LibraryLayout.GRID) LibraryLayout.LIST else LibraryLayout.GRID)
    fun setLayout(l: LibraryLayout) { prefs.value = prefs.value.copy(layout = l); scope.launch { settings.put(SettingsStore.LIBRARY_LAYOUT, l.name) } }
    fun setSort(s: LibrarySort) { prefs.value = prefs.value.copy(sort = s); scope.launch { settings.put(SettingsStore.LIBRARY_SORT, s.name) } }
    /** C-121: the filters, saved at once (like the sort). */
    fun setFilter(f: LibraryFilter) { prefs.value = prefs.value.copy(filter = f); scope.launch { settings.put(SettingsStore.LIBRARY_FILTER, f.encode()) } }
    fun clearFilters() = setFilter(LibraryFilter())
    fun dismissFailures() { prefs.value = prefs.value.copy(dismissed = ui.value.scan.lastComplete) }
    fun remove(bookId: String) { scope.launch { remove.invoke(bookId) } }

    /**
     * F-018: opens the first of the book's files that still exists (a duplicate copy may remain); if none does, shows
     * the missing-file dialog instead of a blank reader.
     */
    fun open(book: LibraryBook, onOpen: (path: String) -> Unit) {
        scope.launch {
            val path = openablePath(book)
            if (path != null) onOpen(path) else { prefs.value = prefs.value.copy(missing = book); checkResume() }
        }
    }
    private suspend fun openablePath(book: LibraryBook): String? = (listOf(book.path) + book.paths).distinct().firstOrNull { !it.startsWith("/") || exists(it) }
    fun dismissMissing() { prefs.value = prefs.value.copy(missing = null) }
    fun removeMissing() { prefs.value.missing?.let { remove(it.id) }; dismissMissing() }

    companion object {
        /** The books a view holds (before search and sort). */
        fun inView(all: List<LibraryBook>, view: LibraryView, includeSubfolders: Boolean): List<LibraryBook> = when (view) {
            LibraryView.All -> all
            is LibraryView.Collection -> all.filter { view.id in it.collectionIds }
            LibraryView.Folders -> emptyList()
            is LibraryView.Folder -> {
                val dir = view.path.trimEnd('/')
                all.filter { b -> b.folders.any { it == dir || (includeSubfolders && it.startsWith("$dir/")) } }
            }
        }

        /** C-121: the books that pass [filter] ([facts] by book id; a book without any: not started, nothing marked). */
        fun filter(books: List<LibraryBook>, filter: LibraryFilter, facts: Map<String, BookFacts>): List<LibraryBook> =
            if (!filter.active) books else books.filter { filter.matches(it, facts[it.id]) }

        /** C-092: the books that have been read, most recent first. */
        fun readOrder(all: List<LibraryBook>): List<LibraryBook> =
            all.filter { it.lastOpenedAt != null }.sortedWith(compareByDescending<LibraryBook> { it.lastOpenedAt }.thenBy { it.id })

        /** The books of each folder that directly holds one of their files (a duplicate is in each of its folders, once). */
        fun folderBooks(all: List<LibraryBook>): Map<String, Set<String>> {
            val m = HashMap<String, MutableSet<String>>()
            for (b in all) for (f in b.folders) m.getOrPut(f) { HashSet() } += b.id
            return m
        }

        /** F-023 search (case-insensitive substring over title and authors), then F-022 sort. */
        fun arrange(books: List<LibraryBook>, query: String, sort: LibrarySort): List<LibraryBook> {
            val q = query.trim()
            val hits = if (q.isEmpty()) books else books.filter { b -> b.title.contains(q, ignoreCase = true) || b.authors.any { it.contains(q, ignoreCase = true) } }
            val byTitle = compareBy<LibraryBook> { it.sortTitle }.thenBy { it.id } // sort keys are stored lowercase
            return hits.sortedWith(
                when (sort) {
                    // C-076: recency is the later of last opened and added, so a newly found book starts on top (in every view)
                    LibrarySort.RECENT -> compareByDescending<LibraryBook> { maxOf(it.lastOpenedAt ?: Long.MIN_VALUE, it.addedAt) }.thenByDescending { it.addedAt }.then(byTitle)
                    LibrarySort.ADDED -> compareByDescending<LibraryBook> { it.addedAt }.then(byTitle)
                    LibrarySort.TITLE -> byTitle
                    LibrarySort.AUTHOR -> compareBy<LibraryBook> { it.sortAuthor.ifEmpty { "￿" } }.then(byTitle)
                },
            )
        }
    }
}

/** Case-insensitive, non-overlapping ranges of [query] in [text] (for match emphasis). */
fun matchRanges(text: String, query: String): List<IntRange> {
    val q = query.trim()
    if (q.isEmpty()) return emptyList()
    val out = ArrayList<IntRange>()
    var i = text.indexOf(q, ignoreCase = true)
    while (i >= 0) { out += i until i + q.length; i = text.indexOf(q, i + q.length, ignoreCase = true) }
    return out
}
