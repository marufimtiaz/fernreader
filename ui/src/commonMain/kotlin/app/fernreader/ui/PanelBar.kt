package app.fernreader.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.fernreader.ui.theme.AppIcons

/**
 * C-123: the top bar of a full-screen panel (Material 3's small top app bar): a plain close (x) icon button at the start
 * ([navIcon], [navLabel]: a back arrow where the panel navigates back), then [content] (a [PanelTitle], or a field), then
 * [actions] ([PanelTextAction]s). The icon's label is its spoken name and tooltip; its target is 48 dp ([BarIcon]).
 */
@Composable
fun PanelBar(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    navIcon: ImageVector = AppIcons.Close,
    navLabel: String = Copy.close,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable RowScope.() -> Unit,
) {
    Row(modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BarIcon(navIcon, navLabel, onClick = onClose)
        content()
        actions()
    }
}

/** C-123: a [PanelBar]'s title, taking the room the actions leave. */
@Composable
fun RowScope.PanelTitle(text: String) {
    Text(
        text, Modifier.weight(1f).padding(start = 12.dp, end = 4.dp),
        style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/** C-123: a text action in a [PanelBar] ("Close all"): a plain text button, no icon. */
@Composable
fun PanelTextAction(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled) { Text(label) }
}
