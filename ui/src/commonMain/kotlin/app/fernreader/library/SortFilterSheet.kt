package app.fernreader.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.selectable
import app.fernreader.ui.Copy
import app.fernreader.ui.theme.AppIcons

/**
 * C-121: one sheet for the library's order and filters. Sort: the four orders (F-022), the current one checked; a
 * choice applies at once and the sheet stays, so filters can follow. Filter: chips by group, and Clear filters.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SortFilterSheet(sort: LibrarySort, filter: LibraryFilter, onSort: (LibrarySort) -> Unit, onFilter: (LibraryFilter) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            Heading(Copy.sortBy, Modifier.padding(start = 24.dp, end = 24.dp, bottom = 4.dp))
            LibrarySort.entries.forEach { s ->
                val current = s == sort
                Row(
                    Modifier.fillMaxWidth().selectable(current, role = Role.RadioButton) { onSort(s) }.padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(sortIcon(s), null)
                    Text(Copy.sortName(s), Modifier.weight(1f).padding(start = 16.dp), style = MaterialTheme.typography.bodyLarge)
                    if (current) Icon(AppIcons.Check, null, tint = MaterialTheme.colorScheme.primary) else Spacer(Modifier.size(24.dp))
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Heading(Copy.filter, Modifier.weight(1f))
                TextButton(onClick = { onFilter(LibraryFilter()) }, enabled = filter.active) { Text(Copy.clearFilters) }
            }
            Group(Copy.formatGroup) {
                FormatFilter.entries.forEach { f -> Chip(Copy.formatName(f), f in filter.formats) { onFilter(filter.toggle(f)) } }
            }
            Group(Copy.progressGroup) {
                ProgressFilter.entries.forEach { p -> Chip(Copy.progressName(p), p in filter.progress) { onFilter(filter.toggle(p)) } }
            }
            Group(Copy.marksGroup) {
                Chip(Copy.hasHighlights, filter.highlights) { onFilter(filter.copy(highlights = !filter.highlights)) }
                Chip(Copy.bookmarked, filter.bookmarked) { onFilter(filter.copy(bookmarked = !filter.bookmarked)) }
            }
        }
    }
}

@Composable
private fun Heading(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Group(label: String, chips: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { chips() }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) =
    FilterChip(selected = selected, onClick = onClick, label = { Text(label) },
        leadingIcon = if (selected) { { Icon(AppIcons.Check, null, Modifier.size(18.dp)) } } else null)

/** C-086: the sort choice's icon for each order. */
internal fun sortIcon(s: LibrarySort) = when (s) {
    LibrarySort.RECENT -> AppIcons.SortRecent
    LibrarySort.ADDED -> AppIcons.SortAdded
    LibrarySort.TITLE -> AppIcons.SortTitle
    LibrarySort.AUTHOR -> AppIcons.SortAuthor
}
