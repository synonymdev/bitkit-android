package to.bitkit.wear.ui.components

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnLayoutInfo
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScreenScaffoldDefaults
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec

/** Bottom space a page of a `HorizontalPagerScaffold` keeps clear for the page indicator drawn over it. */
val PageIndicatorPadding = 20.dp

/**
 * Extra bottom padding for a [ListScreen]: [PageIndicatorPadding] on a page of a `HorizontalPagerScaffold`, whose
 * page indicator overlays the bottom edge, so the last item can scroll clear of it. None elsewhere. A screen with an
 * edge button keeps the padding its scaffold gives it.
 */
val LocalListBottomInset = staticCompositionLocalOf { 0.dp }

/**
 * A screen whose items scroll in a [TransformingLazyColumn], morphing at the round screen's edges, with an optional
 * [edgeButton] that collapses as the list scrolls. The rotary input scrolls the list. A screen that also holds a text
 * field passes [rotaryFocusRequester] and requests focus through it to hand the rotary back to the list. With
 * [isCentered] the items sit in the middle of the screen while they all fit, and scroll only when they do not.
 */
@Composable
fun ListScreen(
    modifier: Modifier = Modifier,
    rotaryFocusRequester: FocusRequester? = null,
    isCentered: Boolean = false,
    edgeButton: (@Composable BoxScope.() -> Unit)? = null,
    items: TransformingLazyColumnScope.(TransformationSpec) -> Unit,
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    if (edgeButton != null) {
        ScreenScaffold(scrollState = listState, edgeButton = edgeButton, modifier = modifier) { contentPadding ->
            val padding = if (isCentered) contentPadding.centeredIn(listState) else contentPadding
            List(listState, padding, rotaryFocusRequester) { items(transformationSpec) }
        }
    } else {
        val padding = ScreenScaffoldDefaults.contentPadding.plus(bottom = LocalListBottomInset.current)
        ScreenScaffold(scrollState = listState, contentPadding = padding, modifier = modifier) { contentPadding ->
            val listPadding = if (isCentered) contentPadding.centeredIn(listState) else contentPadding
            List(listState, listPadding, rotaryFocusRequester) { items(transformationSpec) }
        }
    }
}

@Composable
private fun List(
    state: TransformingLazyColumnState,
    contentPadding: PaddingValues,
    rotaryFocusRequester: FocusRequester?,
    items: TransformingLazyColumnScope.() -> Unit,
) {
    if (rotaryFocusRequester == null) {
        TransformingLazyColumn(state = state, contentPadding = contentPadding, content = items)
        return
    }
    TransformingLazyColumn(
        state = state,
        contentPadding = contentPadding,
        rotaryScrollableBehavior = null,
        content = items,
        modifier = Modifier.rotaryScrollable(
            behavior = RotaryScrollableDefaults.behavior(state),
            focusRequester = rotaryFocusRequester,
        )
    )
}

@Composable
private fun PaddingValues.centeredIn(state: TransformingLazyColumnState): PaddingValues {
    val density = LocalDensity.current
    val paddingPx = with(density) { (calculateTopPadding() + calculateBottomPadding()).roundToPx() }
    val freePx by remember(state, paddingPx) { derivedStateOf { state.layoutInfo.freeHeight(paddingPx) } }
    return plus(top = with(density) { (freePx / 2).toDp() })
}

private fun TransformingLazyColumnLayoutInfo.freeHeight(paddingPx: Int): Int {
    if (visibleItems.isEmpty() || visibleItems.size < totalItemsCount) return 0
    val first = visibleItems.first()
    val last = visibleItems.last()
    val gaps = last.offset - first.offset - visibleItems.dropLast(1).sumOf { it.transformedHeight }
    val contentHeight = visibleItems.sumOf { it.measuredHeight } + gaps
    return (viewportSize.height - paddingPx - contentHeight).coerceAtLeast(0)
}

@Composable
private fun PaddingValues.plus(top: Dp = 0.dp, bottom: Dp = 0.dp): PaddingValues {
    if (top == 0.dp && bottom == 0.dp) return this
    val layoutDirection = LocalLayoutDirection.current
    return PaddingValues(
        start = calculateStartPadding(layoutDirection),
        top = calculateTopPadding() + top,
        end = calculateEndPadding(layoutDirection),
        bottom = calculateBottomPadding() + bottom,
    )
}
