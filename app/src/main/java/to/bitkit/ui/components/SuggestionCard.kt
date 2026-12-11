package to.bitkit.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ShapeDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import to.bitkit.R
import to.bitkit.models.Suggestion
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.modifiers.rememberDebouncedClick
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.Colors
import kotlin.math.ceil

private const val GLOW_ANIMATION_MILLIS = 1100
private const val MIN_ALPHA_GRADIENT = 0.24f
private const val MAX_ALPHA_GRADIENT = 0.9f

/** Widest a suggestion card grows before the grid adds a column, so tablets keep phone-sized cards */
private val SUGGESTION_CARD_MAX_WIDTH = 240.dp

/** Gap between suggestion cards in a grid */
val SUGGESTION_GRID_SPACING = 16.dp

/** Columns of a suggestion grid as wide as [width]: two on phones, more as the screen widens */
fun suggestionGridColumns(width: Dp): Int =
    ceil(
        (width + SUGGESTION_GRID_SPACING) / (SUGGESTION_CARD_MAX_WIDTH + SUGGESTION_GRID_SPACING)
    ).toInt().coerceAtLeast(2)

@Composable
fun SuggestionCard(
    modifier: Modifier = Modifier,
    gradientColor: Color,
    title: String,
    description: String,
    @DrawableRes icon: Int,
    onClose: (() -> Unit)? = null,
    disableGlow: Boolean = false,
    captionColor: Color = Colors.White64,
    aspectRatio: Float = 1f,
    onClick: () -> Unit,
) {
    val isDismissible = onClose != null

    // Glow animation for non-dismissible cards
    val infiniteTransition = rememberInfiniteTransition(label = "glow")
    val glowAlpha by infiniteTransition.animateFloat(
        initialValue = MIN_ALPHA_GRADIENT,
        targetValue = MAX_ALPHA_GRADIENT,
        animationSpec = infiniteRepeatable(
            animation = tween(GLOW_ANIMATION_MILLIS),
            repeatMode = RepeatMode.Reverse
        ),
        label = "glow_alpha"
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(aspectRatio)
            .clip(ShapeDefaults.Large)
            .then(
                if (isDismissible || disableGlow) {
                    Modifier.gradientBackground(gradientColor)
                } else {
                    val (borderColor, centerColor) =
                        when (gradientColor) {
                            Colors.Purple24 -> Pair(
                                Color(185, 92, 232),
                                Color(65, 32, 80)
                            )

                            Colors.Red24 -> Pair(
                                Color(255, 68, 0),
                                Color(100, 24, 0)
                            )

                            else -> Pair(
                                gradientColor,
                                gradientColor.copy(alpha = MIN_ALPHA_GRADIENT)
                            )
                        }

                    Modifier
                        .gradientRadialBackground(centerColor, glowAlpha)
                        .border(width = 1.dp, color = borderColor, shape = ShapeDefaults.Large)
                }
            )
            .clickableAlpha { onClick() }
    ) {
        Column(
            verticalArrangement = Arrangement.Bottom,
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                Image(
                    painter = painterResource(icon),
                    contentDescription = null,
                    alignment = Alignment.TopStart,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .defaultMinSize(minHeight = 80.dp)
                        .align(Alignment.BottomStart)
                )

                if (onClose != null) {
                    IconButton(
                        onClick = rememberDebouncedClick(onClick = onClose),
                        modifier = Modifier
                            .size(16.dp)
                            .align(Alignment.TopEnd)
                            .testTag("SuggestionDismiss")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_x),
                            contentDescription = null,
                            tint = Colors.White64,
                        )
                    }
                }
            }

            Headline20(
                text = AnnotatedString(title.uppercase()),
                color = Colors.White,
                modifier = Modifier.padding(top = 4.dp),
            )

            CaptionB(
                text = description,
                color = captionColor,
            )
        }
    }
}

private fun Modifier.gradientRadialBackground(
    centerColor: Color,
    glowAlpha: Float = 1f,
): Modifier {
    return this
        .background(
            brush = Brush.radialGradient(
                colors = listOf(
                    centerColor.copy(alpha = glowAlpha * 0.10f),
                    centerColor.copy(alpha = glowAlpha),
                ),
            )
        )
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    LazyVerticalGrid(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        columns = GridCells.Fixed(2),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(Suggestion.entries) { item ->
            SuggestionCard(
                gradientColor = item.color,
                title = stringResource(item.title),
                description = stringResource(item.description),
                icon = item.icon,
                onClose = {},
                onClick = {}, // All cards are clickable
            )
        }
    }
}
