package app.fernreader.reader.tabs

import app.fernreader.core.data.SettingsPort
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** C-122: the tab model (add, switch, dedupe, close, close all, persistence; no limit on the number of tabs). */
class ReaderTabsTest {
    private class FakeSettings : SettingsPort {
        val map = mutableMapOf<String, String>()
        var puts = 0
        override suspend fun get(key: String) = map[key]
        override suspend fun put(key: String, value: String) { map[key] = value; puts++ }
    }

    private fun TabSet.keys() = tabs.map { it.key }

    @Test fun opening_adds_tabs_in_order_and_the_newest_is_current() {
        val s = TabSet().open("/a.epub").open("/b.pdf")
        assertEquals(listOf("/a.epub", "/b.pdf"), s.keys())
        assertEquals("/b.pdf", s.current)
    }

    @Test fun reopening_an_open_book_switches_instead_of_duplicating() {
        val s = TabSet().open("/a.epub").open("/b.epub").open("/a.epub")
        assertEquals(listOf("/a.epub", "/b.epub"), s.keys())
        assertEquals("/a.epub", s.current)
        assertEquals("/b.epub", s.open("/b.epub").current) // and back
    }

    @Test fun closing_another_tab_keeps_the_current_one() {
        val s = TabSet().open("/a").open("/b").open("/c").close("/a")
        assertEquals(listOf("/b", "/c"), s.keys()); assertEquals("/c", s.current)
    }

    @Test fun closing_the_current_tab_switches_to_the_most_recently_used_one() {
        // used order: a, c, b; then c is current again
        val s = TabSet().open("/a").open("/b").open("/c").open("/b").open("/c").close("/c")
        assertEquals("/b", s.current)
        assertEquals("/a", s.close("/b").current)
        assertNull(s.close("/b").close("/a").current) // the last one: none
        assertEquals(s, s.close("/nope"))
    }

    @Test fun close_all_leaves_no_tabs() {
        val s = TabSet().open("/a").open("/b").closeAll()
        assertEquals(emptyList(), s.tabs); assertNull(s.current)
    }

    @Test fun there_is_no_limit_on_the_number_of_tabs() {
        val s = (1..40).fold(TabSet()) { t, i -> t.open("/book$i.epub") }
        assertEquals(40, s.tabs.size)
        assertEquals("/book1.epub", s.tabs.first().key)
        assertEquals("/book40.epub", s.current)
    }

    @Test fun the_same_book_from_another_source_becomes_one_tab_with_the_local_file() {
        var s = TabSet().open("/lib/a.epub").open("/b.epub").identify("/lib/a.epub", "A", "Book A").identify("/b.epub", "B", "Book B")
        // the library's file opened again from another app (a content URI): a new tab until the book is known
        s = s.open("content://files/a").identify("content://files/a", "A", "Book A")
        assertEquals(listOf("/lib/a.epub", "/b.epub"), s.keys())
        assertEquals("/lib/a.epub", s.current) // the merged tab is current, under the file that lasts
        assertEquals("Book A", s.tab("/lib/a.epub")!!.title)
        assertEquals(s.clock, s.tab("/lib/a.epub")!!.used)
    }

    @Test fun two_content_uris_of_one_book_keep_the_first_place_and_the_newest_key() {
        val s = TabSet().open("content://x/1").identify("content://x/1", "A", "A").open("/c.epub").open("content://y/2").identify("content://y/2", "A", "A")
        assertEquals(listOf("content://y/2", "/c.epub"), s.keys())
        assertEquals("content://y/2", s.current)
    }

    @Test fun identify_records_the_book_and_keeps_a_known_title() {
        val s = TabSet().open("/a").identify("/a", "A", "Title").identify("/a", "A", "")
        assertEquals(OpenTab("/a", "A", "Title", 1), s.tab("/a"))
        assertEquals(s, s.identify("/missing", "Z", "Z"))
    }

    @Test fun encoding_round_trips_and_bad_input_gives_no_tabs() {
        val s = TabSet().open("/a").open("content://b").identify("/a", "A", "Ä \"quoted\"")
        assertEquals(s, TabSet.decode(s.encode()))
        assertEquals(TabSet(), TabSet.decode(null))
        assertEquals(TabSet(), TabSet.decode("not json"))
        val odd = TabSet.decode("""{"tabs":[{"key":"/a","used":5},{"key":"/a","used":6},{"key":""}],"current":"/zz","extra":1}""")
        assertEquals(listOf("/a"), odd.keys()); assertNull(odd.current); assertEquals(5, odd.clock)
    }

    @Test fun tabs_survive_a_restart() = runTest {
        val store = FakeSettings()
        val a = ReaderTabs(store, backgroundScope); a.load(); runCurrent()
        a.open("/a"); a.open("/b"); a.open("/a"); runCurrent()
        val b = ReaderTabs(store, backgroundScope); b.load(); runCurrent()
        assertEquals(listOf("/a", "/b"), b.state.value.keys())
        assertEquals("/a", b.current)
        b.close("/a"); runCurrent()
        assertEquals("/b", ReaderTabs(store, backgroundScope).also { it.load(); runCurrent() }.current)
    }

    @Test fun changes_before_the_stored_set_is_read_apply_on_top_of_it() = runTest {
        val store = FakeSettings().apply { map[ReaderTabs.KEY] = TabSet().open("/a").open("/b").encode() }
        val t = ReaderTabs(store, backgroundScope)
        t.open("/c") // a cold open-with, before the read
        assertEquals("/c", t.current)
        t.load(); runCurrent()
        assertEquals(listOf("/a", "/b", "/c"), t.state.value.keys())
        assertEquals("/c", t.current)
        assertEquals(t.state.value, TabSet.decode(store.map[ReaderTabs.KEY]))
    }

    @Test fun nothing_is_written_while_nothing_changes() = runTest {
        val store = FakeSettings()
        val t = ReaderTabs(store, backgroundScope); t.load(); runCurrent()
        assertEquals(0, store.puts)
        t.open("/a"); runCurrent(); assertEquals(1, store.puts)
        t.close("/nope"); runCurrent(); assertEquals(1, store.puts)
    }
}
