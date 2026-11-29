package app.fernreader.reader.tabs

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.fernreader.library.BookCover
import app.fernreader.ui.BarIcon
import app.fernreader.ui.Copy
import app.fernreader.ui.IconLabel
import app.fernreader.ui.theme.AppIcons

/** C-122: what the reader screen needs for tabs: the set, the books' details, and what the switcher's actions do (the app). */
class TabsUi(
    val state: kotlinx.coroutines.flow.StateFlow<TabSet>,
    val details: suspend (OpenTab) -> TabDetails?,
    val switchTo: (String) -> Unit,
    val close: (String) -> Unit,
    val closeAll: () -> Unit,
)

/** C-122: what the switcher shows of a tab's book, from the library (null fields: not known there). */
data class TabDetails(val title: String?, val cover: String?, val fraction: Double?)

/** The title a tab shows: the library's, else the one last seen, else the file's name. */
internal fun tabTitle(tab: OpenTab, details: TabDetails?): String =
    details?.title?.takeIf { it.isNotBlank() } ?: tab.title.ifBlank { tab.key.trimEnd('/').substringAfterLast('/').substringBeforeLast('.').ifBlank { tab.key } }

/**
 * C-122: the open books, full screen over the reader: cover, title and progress of each, the current one marked. A tap
 * switches to a book; its close button or a sideways swipe closes it; "Close all" closes every one. A scrolling list
 * (there is no limit on tabs). Details are read for the rows on screen only, once each, when the switcher opens; the
 * current book's progress is the reader's own (live, not the stored position, which may be a few seconds behind).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TabSwitcher(
    tabs: TabSet,
    details: suspend (OpenTab) -> TabDetails?,
    currentFraction: Double?,
    onSwitch: (String) -> Unit,
    onClose: (String) -> Unit,
    onCloseAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val current = tabs.current
    val list = rememberLazyListState(initialFirstVisibleItemIndex = tabs.tabs.indexOfFirst { it.key == current }.coerceAtLeast(0))
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                BarIcon(AppIcons.Back, Copy.back, onClick = onDismiss)
                Text(Copy.openBooks, Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = onCloseAll, enabled = tabs.tabs.isNotEmpty()) { IconLabel(AppIcons.Close, Copy.closeAllTabs) }
            }
            LazyColumn(Modifier.fillMaxSize(), state = list) {
                items(tabs.tabs, key = { it.key }) { tab ->
                    val d by produceState<TabDetails?>(null, tab.key, tab.bookId) { value = runCatching { details(tab) }.getOrNull() }
                    val isCurrent = tab.key == current
                    TabEntry(tab, d, if (isCurrent) currentFraction ?: d?.fraction else d?.fraction, isCurrent, onSwitch, onClose)
                    HorizontalDivider()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabEntry(tab: OpenTab, d: TabDetails?, fraction: Double?, isCurrent: Boolean, onSwitch: (String) -> Unit, onClose: (String) -> Unit) {
    val close by rememberUpdatedState { onClose(tab.key) }
    val swipe = rememberSwipeToDismissBoxState()
    LaunchedEffect(swipe.currentValue) { if (swipe.currentValue != SwipeToDismissBoxValue.Settled) close() }
    val title = tabTitle(tab, d)
    SwipeToDismissBox(swipe, backgroundContent = { Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHighest)) }) {
        Row(
            Modifier.fillMaxWidth()
                .background(if (isCurrent) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
                .semantics { selected = isCurrent }
                .clickable(role = Role.Button, onClick = { onSwitch(tab.key) })
                .padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BookCover(title, d?.cover, Modifier.size(width = 48.dp, height = 72.dp), small = true)
            Column(Modifier.padding(start = 12.dp).weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium.let { if (isCurrent) it.copy(fontWeight = FontWeight.Bold) else it },
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (isCurrent) Text(Copy.currentTab, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                if (fraction != null) {
                    Text(Copy.tabProgress(fraction), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    LinearProgressIndicator(progress = { fraction.toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(0.6f))
                }
            }
            BarIcon(AppIcons.Close, Copy.closeTab(title), onClick = close)
        }
    }
}
