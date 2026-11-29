package app.fernreader.reader.selection

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.fernreader.core.data.HighlightColors
import app.fernreader.ui.Copy

/**
 * The six highlight colours (F-060) by HighlightColors id. Same values as reader-web/src/reader/annotations.ts
 * HIGHLIGHT_COLORS (the page draws them at 0.3 opacity, 0.4 on the dark themes; the swatches show them solid).
 */
object HighlightPalette {
    val colors: Map<String, Color> = mapOf(
        HighlightColors.YELLOW to Color(0xFFFDD835),
        HighlightColors.GREEN to Color(0xFF66BB6A),
        HighlightColors.BLUE to Color(0xFF42A5F5),
        HighlightColors.PINK to Color(0xFFF06292),
        HighlightColors.ORANGE to Color(0xFFFFA726),
        HighlightColors.PURPLE to Color(0xFFAB47BC),
    )
}

/** The six colour swatches in a row (48 dp targets); [current] is marked (ring, smaller dot, "selected"). */
@Composable
fun ColorSwatches(
    current: String, onPick: (String) -> Unit, modifier: Modifier = Modifier, spacing: Dp = 2.dp,
    /** RadioButton: a choice (the sheet). Button: each dot is an action, the marked one too (the selection card). */
    role: Role = Role.RadioButton,
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(spacing)) {
        for (id in HighlightColors.ALL) {
            val selected = id == current
            Box(
                // one accessibility node: its name, role, selected state and click (C-124 (5))
                Modifier.size(48.dp).clip(CircleShape).clickable(role = role) { onPick(id) }
                    .clearAndSetSemantics {
                        this.selected = selected; contentDescription = Copy.highlightColorName(id); this.role = role
                        onClick { onPick(id); true }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(34.dp).clip(CircleShape)
                        .border(BorderStroke(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(Modifier.size(if (selected) 26.dp else 32.dp), shape = CircleShape, color = HighlightPalette.colors.getValue(id)) {}
                }
            }
        }
    }
}
