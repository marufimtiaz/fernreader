package app.fernreader.reader.selection

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FormatUnderlined
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import app.fernreader.ui.Copy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/** A rect in window px. */
@Immutable
data class WindowRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX: Int get() = (left + right) / 2
}

/**
 * Where the selection is on screen (window px): [text] the selected text's bounds, [belowGap] the room the selection
 * handles take under it (the card below keeps clear of them).
 */
@Immutable
data class CardAnchor(val text: WindowRect, val belowGap: Int = 0)

/** C-124 (3): an installed system text action (a PROCESS_TEXT activity): [key] names it for the launcher. */
@Immutable
data class TextAppAction(val key: String, val label: String, val icon: ImageBitmap? = null)

/** What the card shows: the selection's place and the system text actions for More (empty: no More). */
@Immutable
data class SelectionCardUi(val anchor: CardAnchor, val apps: List<TextAppAction>)

/**
 * C-124: the selection card's state, fed by the view that owns the selection (the reader WebView or the PDF page view).
 * [show] when the selection settled (finger up) or came back to rest at a new place; [hide] while a handle is dragged or the
 * page moves, and when the selection ends. Main thread.
 */
class SelectionCardModel(
    /** The installed system text actions, read when the card opens (the activity caches them). */
    var apps: () -> List<TextAppAction> = { emptyList() },
) {
    private val _ui = MutableStateFlow<SelectionCardUi?>(null)
    val ui: StateFlow<SelectionCardUi?> = _ui

    val shown: Boolean get() = _ui.value != null

    fun show(anchor: CardAnchor) {
        _ui.value = SelectionCardUi(anchor, _ui.value?.apps ?: apps())
    }

    fun hide() {
        _ui.value = null
    }
}

/** Where the card goes: its top-left (window px), whether it is above the selection, and its pointer's x in the card. */
data class CardPlacement(val x: Int, val y: Int, val above: Boolean, val pointerX: Int)

/**
 * C-124 (1): the card above the selection with its pointer, or below it (under the handles) when there is no room above;
 * never covering the selection while either fits; always inside [bounds] (the screen less the system bars) less [margin].
 * When neither side fits (a selection taller than the screen) it goes on the roomier side, clamped into the bounds.
 * [pointerInset]: how far the pointer's centre keeps from the card's sides (its rounded corners).
 */
fun placeSelectionCard(
    anchor: CardAnchor, cardW: Int, cardH: Int, pointerH: Int, gap: Int, margin: Int, pointerInset: Int, bounds: WindowRect,
): CardPlacement {
    val top = bounds.top + margin
    val bottom = bounds.bottom - margin
    val sel = anchor.text
    val aboveY = sel.top - gap - pointerH - cardH
    val belowY = sel.bottom + anchor.belowGap + gap + pointerH
    val above = when {
        aboveY >= top -> true
        belowY + cardH <= bottom -> false
        else -> sel.top - top >= bottom - (sel.bottom + anchor.belowGap) // the roomier side
    }
    val y = (if (above) aboveY else belowY).coerceAtMost(bottom - cardH).coerceAtLeast(top)
    val minX = bounds.left + margin
    val maxX = bounds.right - margin - cardW
    val x = if (maxX <= minX) minX else (sel.centerX - cardW / 2).coerceIn(minX, maxX)
    val px = if (cardW <= 2 * pointerInset) cardW / 2 else (sel.centerX - x).coerceIn(pointerInset, cardW - pointerInset)
    return CardPlacement(x, y, above, px)
}

/** What the card's buttons do (each one ends the selection and closes the card). */
class SelectionCardActions(
    val color: (String) -> Unit,
    val underline: () -> Unit,
    val copy: () -> Unit,
    val search: () -> Unit,
    val share: () -> Unit,
    val app: (String) -> Unit,
)

private val PointerW = 18.dp
private val PointerH = 9.dp
private val Corner = 20.dp

/**
 * C-124: the selection card over the page, placed from [model] (nothing while it is hidden). [lastColor]: the last-used
 * highlight colour (marked; Underline uses it). Coloured by the reading theme's Material 3 scheme.
 */
@Composable
fun SelectionCardHost(model: SelectionCardModel, lastColor: String, actions: SelectionCardActions) {
    val ui by model.ui.collectAsState()
    val u = ui ?: return
    var origin by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current
    val dir = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing
    Box(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInWindow() }) {
        // a new selection starts on the two rows, not on a list opened for an earlier one
        key(u.apps) {
            var more by remember { mutableStateOf(false) }
            var above by remember { mutableStateOf(true) } // read when the pointer draws: a flip only redraws it
            val color = MaterialTheme.colorScheme.surfaceContainerHigh
            Layout(
                content = {
                    Surface(
                        Modifier.layoutId("card").semantics { contentDescription = Copy.selCard },
                        shape = RoundedCornerShape(Corner), color = color, shadowElevation = 3.dp,
                    ) {
                        if (more) TextAppList(u.apps, actions.app)
                        else CardRows(lastColor, showMore = u.apps.isNotEmpty(), actions, onMore = { more = true })
                    }
                    Canvas(Modifier.layoutId("pointer").size(PointerW, PointerH)) {
                        val p = Path()
                        if (above) { p.moveTo(0f, 0f); p.lineTo(size.width, 0f); p.lineTo(size.width / 2, size.height) }
                        else { p.moveTo(0f, size.height); p.lineTo(size.width, size.height); p.lineTo(size.width / 2, 0f) }
                        p.close()
                        drawPath(p, color)
                    }
                },
            ) { measurables, constraints ->
                val ox = origin.x.roundToInt(); val oy = origin.y.roundToInt()
                val b = WindowRect(
                    ox + insets.getLeft(density, dir), oy + insets.getTop(density),
                    ox + constraints.maxWidth - insets.getRight(density, dir), oy + constraints.maxHeight - insets.getBottom(density),
                )
                val margin = 8.dp.roundToPx()
                val ph = PointerH.roundToPx(); val pw = PointerW.roundToPx()
                val card = measurables.first { it.layoutId == "card" }.measure(
                    Constraints(maxWidth = (b.right - b.left - 2 * margin).coerceAtLeast(0), maxHeight = (b.bottom - b.top - 2 * margin - ph).coerceAtLeast(0)),
                )
                val pointer = measurables.first { it.layoutId == "pointer" }.measure(Constraints.fixed(pw, ph))
                val pl = placeSelectionCard(u.anchor, card.width, card.height, ph, 4.dp.roundToPx(), margin, Corner.roundToPx() + pw / 2, b)
                above = pl.above
                layout(constraints.maxWidth, constraints.maxHeight) {
                    val x = pl.x - ox; val y = pl.y - oy
                    card.place(x, y)
                    pointer.place(x + pl.pointerX - pw / 2, if (pl.above) y + card.height - 1 else y - ph + 1)
                }
            }
        }
    }
}

/** Row 1: the six colours and Underline; row 2: Copy, Search, Share and More. */
@Composable
private fun CardRows(lastColor: String, showMore: Boolean, actions: SelectionCardActions, onMore: () -> Unit) {
    Column(Modifier.width(IntrinsicSize.Max).padding(horizontal = 4.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ColorSwatches(lastColor, actions.color, spacing = 0.dp, role = Role.Button)
            CardButton(Icons.Filled.FormatUnderlined, null, Copy.selUnderline, actions.underline, Modifier.size(48.dp))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            val w = Modifier.weight(1f)
            CardButton(Icons.Filled.ContentCopy, Copy.selCopy, Copy.selCopy, actions.copy, w)
            CardButton(Icons.Filled.Search, Copy.selSearchShort, Copy.selSearch, actions.search, w)
            CardButton(Icons.Filled.Share, Copy.selShare, Copy.selShare, actions.share, w)
            if (showMore) CardButton(Icons.Filled.MoreHoriz, Copy.selMoreShort, Copy.selMore, onMore, w)
        }
    }
}

/** An icon with an optional [label] under it; [spoken] is its accessibility label. At least 48 dp each way. */
@Composable
private fun CardButton(icon: ImageVector, label: String?, spoken: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.widthIn(min = 48.dp).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)
            .clearAndSetSemantics { contentDescription = spoken; role = Role.Button; onClick { onClick(); true } }
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurface)
        if (label != null) {
            Spacer(Modifier.size(2.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** C-124 (3): the system text actions, each with its app's icon and label (a long list scrolls). */
@Composable
private fun TextAppList(apps: List<TextAppAction>, onApp: (String) -> Unit) {
    Column(Modifier.widthIn(min = 200.dp, max = 320.dp).heightIn(max = 336.dp).verticalScroll(rememberScrollState()).padding(vertical = 6.dp)) {
        for (a in apps) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) { onApp(a.key) }
                    .clearAndSetSemantics { contentDescription = a.label; role = Role.Button; onClick { onApp(a.key); true } }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val icon = a.icon
                if (icon != null) Image(icon, null, Modifier.size(24.dp)) else Spacer(Modifier.size(24.dp))
                Spacer(Modifier.size(16.dp))
                Text(a.label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
