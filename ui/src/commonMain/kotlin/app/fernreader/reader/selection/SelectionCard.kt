package app.fernreader.reader.selection

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.fernreader.core.data.HighlightColors
import app.fernreader.core.data.ReadingThemeId
import app.fernreader.ui.Copy
import app.fernreader.ui.theme.AppIcons
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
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

/**
 * What the card shows: the selection's place and the system text actions for More (empty: no More). [session] counts the
 * card's openings: a show in the same session (back after a handle drag) only fades in, a new one also scales (C-125 (4)).
 */
@Immutable
data class SelectionCardUi(val anchor: CardAnchor, val apps: List<TextAppAction>, val session: Int = 0)

/**
 * C-124: the selection card's state, fed by the view that owns the selection (the reader WebView or the PDF page view).
 * [show] as soon as a long press selects text (C-128: the finger may still be down) or when the selection comes back to
 * rest at a new place; [hide] while a finger grows the selection, a handle is dragged or the page moves (the card comes
 * back as it was, the More list too); [close] when the selection ends. Main thread.
 */
class SelectionCardModel(
    /** The installed system text actions, read when the card opens (the activity caches them). */
    var apps: () -> List<TextAppAction> = { emptyList() },
) {
    /** C-128: the reader shows a book and no card was shown yet: [apps] may be read ahead (off the main thread). */
    var prepare: () -> Unit = {}

    private val _ui = MutableStateFlow<SelectionCardUi?>(null)
    val ui: StateFlow<SelectionCardUi?> = _ui

    /** C-125 (3): the More list is shown in place of the colours and buttons. */
    private val _more = MutableStateFlow(false)
    val more: StateFlow<Boolean> = _more

    private var open = false
    private var session = 0
    private var sessionApps: List<TextAppAction>? = null

    val shown: Boolean get() = _ui.value != null

    /** Tests (C-126 timing): called with the card's alpha each time the shown card's layer is drawn. */
    var onDrawn: ((alpha: Float) -> Unit)? = null

    fun show(anchor: CardAnchor) {
        if (!open) { open = true; session++; sessionApps = apps() }
        _ui.value = SelectionCardUi(anchor, sessionApps.orEmpty(), session)
    }

    /** Out of the way for now (a handle drag, the page moving): the next [show] brings back the same card. */
    fun hide() {
        _ui.value = null
    }

    /** The selection ended: the next [show] opens a new card on its colours and buttons. */
    fun close() {
        open = false; sessionApps = null
        _more.value = false
        _ui.value = null
    }

    fun openMore() { if (shown) _more.value = true }

    /** Back from the More list to the colours and buttons; false when the list was not open. */
    fun closeMore(): Boolean {
        if (!_more.value) return false
        _more.value = false
        return true
    }
}

/** Where the card goes: its top-left (window px), whether it is above the selection, and its pointer's x in the card. */
data class CardPlacement(val x: Int, val y: Int, val above: Boolean, val pointerX: Int)

/**
 * C-124 (1): the card above the selection with its pointer, or below it (under the handles) when there is no room above;
 * never covering the selection while either fits; always inside [bounds] (the screen less the system bars) less [margin]
 * (top and bottom) and [marginX] (the sides). When neither side fits (a selection taller than the screen) it goes on the
 * roomier side, clamped into the bounds. [pointerInset]: how far the pointer's centre keeps from the card's sides (its
 * rounded corners). Called with the card's current size, so a card growing for the More list stays placed (C-125).
 */
fun placeSelectionCard(
    anchor: CardAnchor, cardW: Int, cardH: Int, pointerH: Int, gap: Int, margin: Int, pointerInset: Int, bounds: WindowRect,
    marginX: Int = margin,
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
    val minX = bounds.left + marginX
    val maxX = bounds.right - marginX - cardW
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


/**
 * C-125 (1): the card's own neutral colours, standing apart from the page: white on Light and Sepia, dark grey on Dark and
 * Black, never the theme's tint; [outline] a hairline (Light only).
 */
@Immutable
data class SelectionCardColors(val surface: Color, val content: Color, val outline: Color?) {
    companion object {
        /** [theme]: the theme the page shows (resolved, so never SYSTEM). */
        fun of(theme: ReadingThemeId): SelectionCardColors = when (theme) {
            ReadingThemeId.DARK, ReadingThemeId.BLACK -> SelectionCardColors(Color(0xFF2C2C2E), Color(0xFFE8E8EA), null)
            ReadingThemeId.WARM -> SelectionCardColors(Color.White, Color(0xFF1F1F1F), null)
            ReadingThemeId.SYSTEM, ReadingThemeId.LIGHT -> SelectionCardColors(Color.White, Color(0xFF1F1F1F), Color(0x29000000))
        }
    }
}

private val PointerW = 16.dp
private val PointerH = 8.dp
private val Corner = 14.dp
/** A button's (and a dot's) touch slot: 40 dp wide, a row high. */
private val Slot = 40.dp
private val RowH = 44.dp
/** The dots' spacing: 24 dp dots 4 dp apart; their 40 dp slots overlap and a tap goes to the nearest dot. */
private val DotStep = 28.dp
private val DotSize = 24.dp
private val IconSize = 22.dp
private val PadV = 2.dp
private val MarginX = 4.dp
private val Margin = 8.dp
private const val AppearMs = 150
private const val FadeMs = 100
private const val SwitchMs = 200
/**
 * C-126: the card appears from a visible start (it is seen in the first frame after the finger lifts, then grows to full
 * over [AppearMs]); it comes back after a handle drag from at least [AppearAlpha] too.
 */
private const val AppearScale = 0.9f
/** C-128: what the hidden card is composed with before the first selection (never placed). */
private val Unshown = SelectionCardUi(CardAnchor(WindowRect(0, 0, 0, 0)), emptyList(), session = -1)
private const val AppearAlpha = 0.4f

/**
 * C-124/C-125: the selection card over the page, placed from [model] (nothing while it is hidden). [lastColor]: the
 * last-used highlight colour (ringed; Underline uses it). Appears with a fade and a scale from its pointer (C-126: from a
 * visible start, in the first frame after the show), fades when it goes or steps aside for a handle drag; the More list
 * cross-fades in while the card's size animates. Still otherwise.
 */
@Composable
fun SelectionCardHost(
    model: SelectionCardModel, lastColor: String, colors: SelectionCardColors, actions: SelectionCardActions,
    /** C-128: the book's first page is on screen: the hidden card may be composed ahead of the first selection. */
    ready: Boolean = true,
) {
    val ui by model.ui.collectAsState()
    val more by model.more.collectAsState()
    val current = ui
    // the card last shown, kept while it fades out
    var kept by remember { mutableStateOf<SelectionCardUi?>(null) }
    // C-126: once shown the card stays composed while it is hidden (not placed: neither drawn nor touched): the next show
    // only places it, a frame without composing the buttons again
    var last by remember { mutableStateOf<SelectionCardUi?>(null) }
    SideEffect { if (current != null) { kept = current; last = current } }
    // C-128: before the first selection the card is composed hidden once the book shows (a frame after it), so the first
    // long press only places it (composing it then took about 100 ms on the emulator, more than the card's budget)
    var warm by remember { mutableStateOf(false) }
    LaunchedEffect(ready) { if (ready && !warm) { withFrameNanos { }; model.prepare(); warm = true } }
    val alpha = remember { Animatable(0f) }
    val scale = remember { Animatable(1f) }
    var appeared by remember { mutableIntStateOf(-1) }
    LaunchedEffect(current != null, current?.session) {
        if (current != null) {
            if (current.session != appeared) { // a new card: fade and scale in from the pointer
                appeared = current.session
                scale.snapTo(AppearScale); alpha.snapTo(AppearAlpha)
                launch { scale.animateTo(1f, tween(AppearMs)) }
                alpha.animateTo(1f, tween(AppearMs))
            } else { // back after a handle drag: only a fade
                if (alpha.value < AppearAlpha) alpha.snapTo(AppearAlpha)
                alpha.animateTo(1f, tween(FadeMs))
            }
        } else if (kept != null) {
            alpha.animateTo(0f, tween(FadeMs))
            kept = null
        }
    }
    val u = current ?: kept ?: last ?: (if (warm) Unshown else return)
    val placed = current != null || kept != null
    // C-126: the frame that first shows the card draws it at the appear start already (the effect above snaps the
    // animations only after that frame's composition): seen at once, never a frame or two at alpha 0. Read in the layers.
    fun shownAlpha(): Float = when {
        current == null -> alpha.value
        current.session != appeared -> AppearAlpha
        else -> maxOf(alpha.value, AppearAlpha)
    }
    fun shownScale(): Float = if (current != null && current.session != appeared) AppearScale else scale.value
    var origin by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current
    val dir = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing
    var above by remember { mutableStateOf(true) } // read when the pointer draws: a flip only redraws it
    Box(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInWindow() }) {
        Layout(
            content = {
                Surface(
                    // hidden, the composed card is out of the accessibility tree too (an unplaced node is still in it)
                    Modifier.layoutId("card").then(if (placed) Modifier.semantics { contentDescription = Copy.selCard } else Modifier.clearAndSetSemantics {}),
                    shape = RoundedCornerShape(Corner), color = colors.surface, contentColor = colors.content,
                    shadowElevation = 6.dp, border = colors.outline?.let { BorderStroke(Dp.Hairline, it) },
                ) {
                    AnimatedContent(
                        more,
                        transitionSpec = {
                            fadeIn(tween(SwitchMs)) togetherWith fadeOut(tween(SwitchMs)) using SizeTransform(clip = true) { _, _ -> tween(SwitchMs) }
                        },
                        label = "selectionCard",
                    ) { list ->
                        if (list) TextAppList(u.apps, colors, actions.app, onBack = { model.closeMore() })
                        else CardButtons(lastColor, showMore = u.apps.isNotEmpty(), colors, actions, onMore = model::openMore)
                    }
                }
                Canvas(Modifier.layoutId("pointer").size(PointerW, PointerH)) {
                    val w = size.width; val h = size.height
                    val p = Path()
                    if (above) { p.moveTo(0f, 0f); p.lineTo(w / 2, h); p.lineTo(w, 0f) } else { p.moveTo(0f, h); p.lineTo(w / 2, 0f); p.lineTo(w, h) }
                    val edges = Path().apply { addPath(p) }
                    p.close()
                    drawPath(p, colors.surface)
                    colors.outline?.let { drawPath(edges, it, style = Stroke(1f)) }
                }
            },
        ) { measurables, constraints ->
            if (!placed) {
                // hidden: measured (at the screen's width) but not placed, so the next show only places it
                if (u === Unshown) measurables.first { it.layoutId == "card" }.measure(Constraints(maxWidth = constraints.maxWidth, maxHeight = constraints.maxHeight))
                return@Layout layout(constraints.maxWidth, constraints.maxHeight) {}
            }
            val ox = origin.x.roundToInt(); val oy = origin.y.roundToInt()
            val b = WindowRect(
                ox + insets.getLeft(density, dir), oy + insets.getTop(density),
                ox + constraints.maxWidth - insets.getRight(density, dir), oy + constraints.maxHeight - insets.getBottom(density),
            )
            val margin = Margin.roundToPx(); val marginX = MarginX.roundToPx()
            val ph = PointerH.roundToPx(); val pw = PointerW.roundToPx()
            val card = measurables.first { it.layoutId == "card" }.measure(
                Constraints(maxWidth = (b.right - b.left - 2 * marginX).coerceAtLeast(0), maxHeight = (b.bottom - b.top - 2 * margin - ph).coerceAtLeast(0)),
            )
            val pointer = measurables.first { it.layoutId == "pointer" }.measure(Constraints.fixed(pw, ph))
            val pl = placeSelectionCard(u.anchor, card.width, card.height, ph, 4.dp.roundToPx(), margin, Corner.roundToPx() + pw / 2, b, marginX)
            above = pl.above
            // the pointer's tip, in the card's and the pointer's own size: the point the card scales from
            val cw = card.width.coerceAtLeast(1).toFloat(); val chh = card.height.coerceAtLeast(1).toFloat()
            val cardPivot = TransformOrigin(pl.pointerX / cw, if (pl.above) (card.height + ph) / chh else -ph / chh)
            val pointerPivot = TransformOrigin(0.5f, if (pl.above) 1f else 0f)
            layout(constraints.maxWidth, constraints.maxHeight) {
                val x = pl.x - ox; val y = pl.y - oy
                card.placeWithLayer(x, y) {
                    this.alpha = shownAlpha(); scaleX = shownScale(); scaleY = shownScale(); transformOrigin = cardPivot
                    if (current != null) model.onDrawn?.invoke(this.alpha)
                }
                pointer.placeWithLayer(x + pl.pointerX - pw / 2, if (pl.above) y + card.height - 1 else y - ph + 1) {
                    this.alpha = shownAlpha(); scaleX = shownScale(); scaleY = shownScale(); transformOrigin = pointerPivot
                }
            }
        }
    }
}

/**
 * C-127 (1): always two rows, each 44 dp high: the six colour dots and Underline; then Copy, Search, Share and More (icons
 * only, More only with a text action installed) spread evenly under the first row.
 */
@Composable
private fun CardButtons(lastColor: String, showMore: Boolean, colors: SelectionCardColors, actions: SelectionCardActions, onMore: () -> Unit) {
    Layout(
        content = {
            CardDots(lastColor, colors, actions.color, Modifier.layoutId("dots"))
            CardIcon(Icons.Filled.FormatUnderlined, Copy.selUnderline, colors, actions.underline)
            CardIcon(Icons.Filled.ContentCopy, Copy.selCopy, colors, actions.copy)
            CardIcon(Icons.Filled.Search, Copy.selSearch, colors, actions.search)
            CardIcon(Icons.Filled.Share, Copy.selShare, colors, actions.share)
            if (showMore) CardIcon(Icons.Filled.MoreHoriz, Copy.selMore, colors, onMore)
        },
        modifier = Modifier.padding(vertical = PadV),
    ) { ms, _ ->
        val slot = Slot.roundToPx(); val rowH = RowH.roundToPx()
        val dots = ms.first { it.layoutId == "dots" }.measure(Constraints())
        val buttons = ms.filter { it.layoutId == null }.map { it.measure(Constraints.fixed(slot, rowH)) }
        val w = dots.width + slot
        val rest = buttons.drop(1)
        val xs = spreadEvenly(w, slot, rest.size)
        layout(w, 2 * rowH) {
            dots.place(0, 0)
            buttons[0].place(dots.width, 0)
            rest.forEachIndexed { i, p -> p.place(xs[i], rowH) }
        }
    }
}

/**
 * C-127 (1): the left edges of [n] slots [slot] wide spread evenly across [width]: equal space before, between and after
 * them (none when they do not fit, then packed from the left).
 */
fun spreadEvenly(width: Int, slot: Int, n: Int): List<Int> {
    if (n <= 0) return emptyList()
    val free = (width - n * slot).coerceAtLeast(0)
    return List(n) { i -> (free * (i + 1)) / (n + 1) + i * slot }
}

/**
 * The six colour dots (24 dp, the last-used one ringed). Each has a 40 dp slot (its accessibility node and touch target);
 * neighbouring slots overlap, and a tap goes to the dot nearest to it.
 */
@Composable
private fun CardDots(lastColor: String, colors: SelectionCardColors, onPick: (String) -> Unit, modifier: Modifier) {
    val ids = HighlightColors.ALL
    val density = LocalDensity.current
    Layout(
        content = { for (id in ids) CardDot(id, id == lastColor, colors) { onPick(id) } },
        modifier = modifier.pointerInput(ids) {
            detectTapGestures { pos ->
                val slot = with(density) { Slot.toPx() }; val step = with(density) { DotStep.toPx() }
                onPick(ids[((pos.x - slot / 2) / step).roundToInt().coerceIn(0, ids.size - 1)])
            }
        },
    ) { ms, _ ->
        val slot = Slot.roundToPx(); val rowH = RowH.roundToPx(); val step = DotStep.roundToPx()
        val ps = ms.map { it.measure(Constraints.fixed(slot, rowH)) }
        layout(slot + (ps.size - 1) * step, rowH) { ps.forEachIndexed { i, p -> p.place(i * step, 0) } }
    }
}

/** One dot: drawn only; its node carries its name, role, marked state and click (C-124 (5)). */
@Composable
private fun CardDot(id: String, marked: Boolean, colors: SelectionCardColors, onPick: () -> Unit) {
    val fill = HighlightPalette.colors.getValue(id)
    Canvas(
        Modifier.clearAndSetSemantics {
            selected = marked; contentDescription = Copy.highlightColorName(id); role = Role.Button
            onClick { onPick(); true }
        },
    ) {
        val r = DotSize.toPx() / 2
        if (marked) {
            val ring = 2.dp.toPx()
            drawCircle(colors.content, r - ring / 2, style = Stroke(ring))
            drawCircle(fill, r - ring - 2.dp.toPx())
        } else {
            drawCircle(fill, r)
            drawCircle(colors.content.copy(alpha = 0.14f), r - 0.5.dp.toPx(), style = Stroke(1.dp.toPx()))
        }
    }
}

/** An icon-only button (22 dp icon in a 40 dp slot): [spoken] is its accessibility label and its long-press tooltip. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardIcon(icon: ImageVector, spoken: String, colors: SelectionCardColors, onClick: () -> Unit) {
    TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(), tooltip = { PlainTooltip { Text(spoken) } }, state = rememberTooltipState()) {
        Box(
            Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)
                .clearAndSetSemantics { contentDescription = spoken; role = Role.Button; onClick { onClick(); true } },
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(IconSize), tint = colors.content)
        }
    }
}

/**
 * C-124 (3) / C-125 (3): the system text actions in place of the colours and buttons, each with its app's icon and label (a
 * long list scrolls), under a back-arrow row that returns to them.
 */
@Composable
private fun TextAppList(apps: List<TextAppAction>, colors: SelectionCardColors, onApp: (String) -> Unit, onBack: () -> Unit) {
    Column(Modifier.width(IntrinsicSize.Max).widthIn(min = 180.dp, max = 300.dp).padding(vertical = PadV)) {
        ListRow(Copy.back, onBack) { Icon(AppIcons.Back, null, Modifier.size(IconSize), tint = colors.content) }
        Column(Modifier.heightIn(max = RowH * 6).verticalScroll(rememberScrollState())) {
            for (a in apps) ListRow(a.label, { onApp(a.key) }) {
                val icon = a.icon
                if (icon != null) Image(icon, null, Modifier.size(24.dp)) else Spacer(Modifier.size(24.dp))
                Spacer(Modifier.width(12.dp))
                Text(a.label, style = MaterialTheme.typography.bodyMedium, color = colors.content, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ListRow(spoken: String, onClick: () -> Unit, content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(RowH).clickable(role = Role.Button, onClick = onClick)
            .clearAndSetSemantics { contentDescription = spoken; role = Role.Button; onClick { onClick(); true } }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}
