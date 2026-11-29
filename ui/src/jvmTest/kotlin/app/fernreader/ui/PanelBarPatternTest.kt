package app.fernreader.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * C-123: no panel or screen closes with an icon-and-"Close" text button any more, and no top-bar text action carries a
 * close icon: the shared [PanelBar] (close or back icon at the start) and [PanelTextAction] (plain text) replace them.
 */
class PanelBarPatternTest {
    private val sources = File("src/commonMain/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test fun no_close_text_button_with_an_icon_remains() {
        assertTrue(sources.size > 50, "the ui sources were not found from ${File(".").absolutePath}")
        val old = Regex("""IconLabel\(\s*AppIcons\.(Close|Back)\b""")
        val hits = sources.flatMap { f -> f.readLines().withIndex().filter { old.containsMatchIn(it.value) }.map { "${f.name}:${it.index + 1}" } }
        assertEquals(emptyList(), hits)
    }

    @Test fun the_panels_use_the_shared_bar() {
        for (name in listOf("ContentsPanel.kt", "SearchPanel.kt", "TabSwitcher.kt")) {
            val f = sources.single { it.name == name }
            assertTrue("PanelBar(" in f.readText(), "$name has no PanelBar")
        }
    }
}
