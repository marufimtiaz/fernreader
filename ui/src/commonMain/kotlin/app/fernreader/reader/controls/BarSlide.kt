package app.fernreader.reader.controls

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import app.fernreader.reader.LocalPageInsets

/**
 * C-119 test hook: each frame that gives a bar of the controls ("top", "bottom") a new place or size, its vertical
 * translation from its resting place (px; 0 = in place) and its height (px). Null (the default): nothing is reported.
 */
object BarTrace {
    @kotlin.concurrent.Volatile var sink: ((name: String, translationY: Float, heightPx: Float) -> Unit)? = null
}

/** C-119: about the system bars' own show and hide animations, which the bars go with. */
internal const val BAR_IN_MS = 275
internal const val BAR_OUT_MS = 340

/**
 * C-119/C-111: the insets the bars are laid out against: the page's fixed ones (the system bars' size whether shown or not),
 * so a bar's size never follows the system bars' animation; the visible bars where the platform gives none.
 */
@Composable
internal fun barInsets(): WindowInsets = LocalPageInsets.current ?: WindowInsets.systemBars

/**
 * C-119: a bar of the controls, shown while [visible]: it slides in from its edge ([fromTop]: the top one) and out to it,
 * in one motion with the system bars. Its size is fixed ([barInsets]); only its translation animates, in the layer (no
 * recomposition or layout per frame). [content] gets whether the bar is leaving (hidden, still sliding out): it takes no
 * new input then.
 */
@Composable
internal fun BarSlide(visible: Boolean, fromTop: Boolean, name: String, modifier: Modifier = Modifier, content: @Composable (leaving: Boolean) -> Unit) {
    AnimatedVisibility(visible, modifier, enter = EnterTransition.None, exit = ExitTransition.None) {
        val shown = transition.animateFloat(
            transitionSpec = { tween(if (targetState == EnterExitState.Visible) BAR_IN_MS else BAR_OUT_MS, easing = FastOutSlowInEasing) },
            label = "bar",
        ) { if (it == EnterExitState.Visible) 1f else 0f }
        val leaving = transition.targetState == EnterExitState.PostExit
        androidx.compose.foundation.layout.Box(Modifier.barSlide(name, fromTop, shown)) { content(leaving) }
    }
}

/** The bar's translation from [shown] (0 = off its edge, its shadow included; 1 = in place), set in its layer. */
private fun Modifier.barSlide(name: String, fromTop: Boolean, shown: State<Float>): Modifier = layout { m, c ->
    val p = m.measure(c)
    val off = p.height + SHADOW.toPx()
    layout(p.width, p.height) {
        p.placeWithLayer(0, 0) {
            translationY = (if (fromTop) -off else off) * (1f - shown.value)
            BarTrace.sink?.invoke(name, translationY, p.height.toFloat())
        }
    }
}

/** Beyond the bar's height, so its shadow is off screen too. */
private val SHADOW = 8.dp
