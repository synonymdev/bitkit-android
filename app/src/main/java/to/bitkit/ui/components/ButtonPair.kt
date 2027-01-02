package to.bitkit.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A large secondary and primary button side by side, or stacked full width when [secondaryLabel] or [primaryLabel]
 * needs more than half the width on one line, as with a large font size, so a short label never breaks mid-word.
 * The choice comes from the labels, not the buttons, so a loading spinner in place of a label never moves them.
 */
@Composable
internal fun ButtonPair(
    secondaryLabel: String,
    primaryLabel: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val textMeasurer = rememberTextMeasurer()
    // A large button's label style.
    val style = MaterialTheme.typography.labelLarge
    Layout(content = content, modifier = modifier.fillMaxWidth()) { measurables, constraints ->
        val gap = 16.dp.roundToPx()
        val width = constraints.maxWidth
        val half = (width - gap) / 2
        fun fits(label: String, padding: Dp): Boolean {
            val labelWidth = textMeasurer.measure(label, style, softWrap = false, maxLines = 1).size.width
            return labelWidth + padding.roundToPx() * 2 <= half
        }
        val sideBySide = fits(secondaryLabel, ButtonSize.Large.secondaryHorizontalPadding) &&
            fits(primaryLabel, ButtonSize.Large.primaryHorizontalPadding)
        val placeables = measurables.map { it.measure(Constraints.fixedWidth(if (sideBySide) half else width)) }
        if (sideBySide) {
            val height = placeables.maxOf { it.height }
            layout(width, height) {
                placeables.forEachIndexed { index, placeable ->
                    placeable.placeRelative(index * (half + gap), (height - placeable.height) / 2)
                }
            }
        } else {
            val height = placeables.sumOf { it.height } + gap * (placeables.size - 1)
            layout(width, height) {
                var y = 0
                placeables.forEach {
                    it.placeRelative(0, y)
                    y += it.height + gap
                }
            }
        }
    }
}
