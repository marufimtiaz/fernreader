package app.fernreader.reader.tabs

import app.fernreader.core.data.SettingsPort
import app.fernreader.core.data.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * C-122: one open book ("tab"): the source it opens from ([key], a SourceRef key), the library book once known, the title
 * last seen (for the switcher before the library has it) and when it was last used (a counter, for which tab takes over
 * when the current one closes). A tab holds nothing else: its position is the book's stored reading position.
 */
@Serializable
data class OpenTab(val key: String, val bookId: String? = null, val title: String = "", val used: Long = 0)

/**
 * C-122: the open books, in the order they were opened, and the current one. Immutable; every change returns a new set.
 * No limit on the number of tabs (owner, 2026-11-29): an inactive tab costs only its row here.
 */
@Serializable
data class TabSet(val tabs: List<OpenTab> = emptyList(), val current: String? = null, val clock: Long = 0) {
    fun tab(key: String): OpenTab? = tabs.firstOrNull { it.key == key }

    /** Opening [key] (library, picker, open-with, the switcher): its tab if open, else a new one at the end; now current. */
    fun open(key: String): TabSet {
        val t = clock + 1
        val next = if (tab(key) != null) tabs.map { if (it.key == key) it.copy(used = t) else it } else tabs + OpenTab(key, used = t)
        return copy(tabs = next, current = key, clock = t)
    }

    /** Closes [key]. Closing the current tab makes the most recently used remaining one current (none: null). */
    fun close(key: String): TabSet {
        if (tab(key) == null) return this
        val rest = tabs.filter { it.key != key }
        return copy(tabs = rest, current = if (current == key) rest.maxByOrNull { it.used }?.key else current)
    }

    fun closeAll(): TabSet = copy(tabs = emptyList(), current = null)

    /**
     * The book open from [key] turned out to be library book [bookId] titled [title]. If another tab holds the same book
     * (the library's file and the same file opened from another app), they become one tab, where the first of them was:
     * the one with a local file (it opens after a restart; a content URI's grant may not last), used most recently.
     */
    fun identify(key: String, bookId: String, title: String): TabSet {
        val me = tab(key) ?: return this
        val updated = me.copy(bookId = bookId, title = title.ifEmpty { me.title })
        val group = tabs.filter { it.key == key || it.bookId == bookId }
        if (group.size == 1) return if (updated == me) this else copy(tabs = tabs.map { if (it.key == key) updated else it })
        val keep = group.firstOrNull { !it.key.contains("://") } ?: updated
        val merged = keep.copy(bookId = bookId, title = updated.title, used = group.maxOf { it.used })
        val keys = group.mapTo(HashSet()) { it.key }
        val at = tabs.indexOfFirst { it.key in keys }
        val rest = tabs.filter { it.key !in keys }.toMutableList().apply { add(at.coerceAtMost(size), merged) }
        return copy(tabs = rest, current = if (current in keys) merged.key else current)
    }

    fun encode(): String = JSON.encodeToString(serializer(), this)

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }

        /** A stored set; unreadable → none. Duplicate keys keep the first; a current that is not a tab is dropped. */
        fun decode(text: String?): TabSet {
            if (text.isNullOrBlank()) return TabSet()
            val s = runCatching { JSON.decodeFromString(serializer(), text) }.getOrNull() ?: return TabSet()
            val tabs = s.tabs.filter { it.key.isNotEmpty() }.distinctBy { it.key }
            return TabSet(tabs, s.current?.takeIf { c -> tabs.any { it.key == c } }, maxOf(s.clock, tabs.maxOfOrNull { it.used } ?: 0))
        }
    }
}

/**
 * C-122: the reader's tabs, kept across leaving the reader and restarting the app (the `setting` table, never in a backup:
 * the keys are this device's paths). Changes apply at once; the store is written after each change, newest wins. Confined
 * to [scope]'s thread (the main thread in the app). Changes made before [load] has read the stored set are applied on top
 * of it once read (a cold open-with opens before the read).
 */
class ReaderTabs(private val store: SettingsPort?, private val scope: CoroutineScope) {
    private val _state = MutableStateFlow(TabSet())
    val state: StateFlow<TabSet> = _state.asStateFlow()
    val current: String? get() = _state.value.current
    private var loaded = store == null
    private var loading = false
    private val pending = ArrayList<(TabSet) -> TabSet>()
    private val toStore = MutableStateFlow<TabSet?>(null)

    init {
        // One writer: a StateFlow keeps only the newest set while a write runs (no timer; idle when nothing changes).
        if (store != null) scope.launch {
            toStore.drop(1).filterNotNull().collect { s ->
                try { store.put(KEY, s.encode()) } catch (e: CancellationException) { throw e } catch (e: Exception) { println("ReaderTabs: storing failed: $e") }
            }
        }
    }

    /** Reads the stored tabs once (after the first frame: no database read before it, P-001). */
    fun load() {
        if (loaded || loading || store == null) return
        loading = true
        scope.launch {
            val stored = try { TabSet.decode(store.get(KEY)) } catch (e: CancellationException) { throw e } catch (e: Exception) { TabSet() }
            val changes = pending.toList(); pending.clear()
            loaded = true
            _state.value = changes.fold(stored) { s, f -> f(s) }
            if (changes.isNotEmpty()) toStore.value = _state.value
        }
    }

    private fun change(f: (TabSet) -> TabSet) {
        val before = _state.value
        _state.value = f(before)
        if (!loaded) { pending += f; return }
        if (_state.value != before) toStore.value = _state.value
    }

    fun open(key: String) = change { it.open(key) }
    fun close(key: String) = change { it.close(key) }
    fun closeAll() = change { it.closeAll() }
    fun identify(key: String, bookId: String, title: String) = change { it.identify(key, bookId, title) }

    companion object {
        const val KEY = SettingsStore.READER_TABS
    }
}
