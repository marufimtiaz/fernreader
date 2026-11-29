package app.fernreader.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** C-124 (3): the More list's entries (PROCESS_TEXT activities) and their keys. */
class TextAppsTest {
    private fun e(pkg: String, cls: String, label: String) = TextAppEntry(pkg, cls, label)

    @Test fun keeps_the_package_managers_order_without_our_own_blank_labels_or_repeats() {
        val found = listOf(
            e("com.google.android.apps.translate", "com.google.android.apps.translate.TranslateActivity", "Translate"),
            e("app.fernreader", "app.fernreader.Something", "Ours"),
            e("org.example.dict", "org.example.dict.Lookup", "Dictionary"),
            e("org.example.blank", "org.example.blank.A", " "),
            e("org.example.dict", "org.example.dict.Lookup", "Dictionary"),
            e("com.example.tts", "com.example.tts.Speak", "Read aloud"),
        )
        assertEquals(listOf("Translate", "Dictionary", "Read aloud"), textAppEntries(found, "app.fernreader").map { it.label })
    }

    @Test fun none_installed_is_an_empty_list() {
        assertEquals(emptyList<TextAppEntry>(), textAppEntries(emptyList(), "app.fernreader"))
    }

    @Test fun a_key_names_its_package_and_activity() {
        val k = e("org.example.dict", "org.example.dict.Lookup", "Dictionary").key
        assertEquals("org.example.dict" to "org.example.dict.Lookup", textAppTarget(k))
        assertNull(textAppTarget("nopackage"))
        assertNull(textAppTarget("/x"))
        assertNull(textAppTarget("x/"))
    }
}
