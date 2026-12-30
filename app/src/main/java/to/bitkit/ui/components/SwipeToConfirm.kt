package to.bitkit.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.shared.util.primaryButtonStyle
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import kotlin.math.roundToInt

private val CircleSize = 60.dp
private val GrabSize = 120.dp
private val InvisibleBorder = (GrabSize - CircleSize) / 2
private val Padding = 8.dp

/** The part of the track a swipe has to be dragged over to count. */
private const val RELEASE_DISTANCE = 0.8f

private fun contentAlpha(isLookingOn: Boolean, isShowingProgress: Boolean) =
    if (isLookingOn || isShowingProgress) 1f else 0.5f

private suspend fun AwaitPointerEventScope.awaitAllPointersUp() {
    while (currentEvent.changes.any { it.pressed }) awaitPointerEvent()
}

/**
 * Calls [onRelease] as a full swipe is released, before its animation ends and [onConfirm] runs. If it returns false,
 * the swipe is refused and the circle goes back.
 *
 * [confirms] is what the swipe approves, as shown. With it, a button that goes off and on again leaves a swipe under
 * way alone: at its end it counts if the button is on and [confirms] is what it was as the finger touched the circle,
 * else the circle goes back. Without it, nothing tells whether the same is still shown, so the circle goes back as the
 * button goes off.
 *
 * The button looks off under a finger that can't complete the swipe any more, until that finger lifts.
 */
@Composable
fun SwipeToConfirm(
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    onRelease: () -> Boolean = { true },
    text: String = stringResource(R.string.other__swipe),
    color: Color = Colors.Brand,
    @DrawableRes icon: Int = R.drawable.ic_arrow_right,
    @DrawableRes endIcon: Int = R.drawable.ic_check,
    endIconTint: Color = Colors.Black,
    enabled: Boolean = true,
    loading: Boolean = false,
    confirmed: Boolean = false,
    confirms: Any? = null,
    progress: MutableFloatState? = null,
    textStyle: TextStyle = LocalTextStyle.current,
) {
    val scope = rememberCoroutineScope()
    val isReady = enabled && !loading && !confirmed
    val currentIsReady by rememberUpdatedState(isReady)
    val currentConfirms by rememberUpdatedState(confirms)
    val currentOnRelease by rememberUpdatedState(onRelease)
    val currentOnConfirm by rememberUpdatedState(onConfirm)
    val trailColor = remember(color) { color.copy(alpha = 0.24f) }

    var swiperWidth by remember { mutableFloatStateOf(0f) }
    val maxPanX = (swiperWidth - with(LocalDensity.current) { CircleSize.toPx() }).coerceAtLeast(1f)
    val currentMaxPanX by rememberUpdatedState(maxPanX)

    val panX = remember { Animatable(0f) }
    var isSwiping by remember { mutableStateOf(false) }
    // While a released swipe is animated to its end, touching the circle again does not cancel it
    var isConfirming by remember { mutableStateOf(false) }
    var isTouching by remember { mutableStateOf(false) }
    var touchedConfirms by remember { mutableStateOf<Any?>(null) }
    // The drag began too far along, on a circle caught on its way back, for the rest of the track to complete it
    var isOutOfReach by remember { mutableStateOf(false) }
    // No swipe this finger can complete runs, or what it came down on is no longer shown
    val isTouchSpent = isTouching && !isConfirming && (!isSwiping || isOutOfReach || touchedConfirms != confirms)
    val startedConfirmed = remember { confirmed }
    val loadingOpacity = remember { Animatable(0f) }
    val contentAlpha = contentAlpha(isLookingOn = enabled && !isTouchSpent, isShowingProgress = loading || confirmed)

    LaunchedEffect(loading) {
        loadingOpacity.animateTo(
            targetValue = if (loading) 1f else 0f,
            animationSpec = tween(500)
        )
    }

    LaunchedEffect(isReady, confirmed) {
        if (isReady || !isSwiping || !confirmed && confirms != null) return@LaunchedEffect
        isSwiping = false
        // Not in this effect, which ends as the button goes on again
        if (!confirmed) scope.launch { panX.animateTo(0f, spring()) }
    }

    LaunchedEffect(confirmed, maxPanX, enabled) {
        if (isConfirming || isSwiping) return@LaunchedEffect
        val target = if (confirmed) maxPanX else 0f
        if (startedConfirmed && confirmed) {
            panX.snapTo(target)
            return@LaunchedEffect
        }
        panX.animateTo(
            targetValue = target,
            animationSpec = spring()
        )
    }

    SideEffect {
        progress?.floatValue = (panX.value / maxPanX).coerceIn(0f, 1f)
    }

    Box(
        modifier = modifier
            .requiredHeight(CircleSize + Padding * 2)
            .clip(CircleShape)
            .primaryButtonStyle(
                isEnabled = !loading,
                shape = CircleShape,
            )
            .padding(Padding)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .alpha(contentAlpha)
                .onSizeChanged { size ->
                    swiperWidth = size.width.toFloat()
                }
        ) {
            // Trail
            Box(
                modifier = Modifier
                    .width(with(LocalDensity.current) { panX.value.toDp() + CircleSize })
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(trailColor)
            )

            // Text
            Text(
                text = text,
                style = textStyle,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.Center)
                    .alpha(1f - (panX.value / maxPanX))
            )

            // Draggable Circle
            Box(
                modifier = Modifier
                    .offset { IntOffset(x = (panX.value.toDp() - InvisibleBorder).toPx().roundToInt(), y = 0) }
                    .size(GrabSize)
                    .pointerInput(Unit) {
                        // This starts anew with another display density, without the end of a swipe under way
                        isSwiping = false
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            isTouching = true
                            try {
                                if (!currentIsReady || isSwiping || isConfirming) {
                                    // Kept until it lifts, so the button doesn't look ready under it
                                    awaitAllPointersUp()
                                    return@awaitEachGesture
                                }
                                isSwiping = true
                                isOutOfReach = false
                                val touched = currentConfirms
                                touchedConfirms = touched
                                // Touched on its way back, the circle has still to be swiped all the way from there
                                var startX = 0f
                                fun move(dragAmount: Float) {
                                    scope.launch {
                                        if (!isSwiping) return@launch
                                        panX.snapTo((panX.value + dragAmount).coerceIn(0f, currentMaxPanX))
                                    }
                                }
                                val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, overSlop ->
                                    change.consume()
                                    startX = panX.value
                                    isOutOfReach = currentMaxPanX - startX <= currentMaxPanX * RELEASE_DISTANCE
                                    move(overSlop)
                                }
                                val isReleased = drag != null && horizontalDrag(drag.id) {
                                    move(it.positionChange().x)
                                    it.consume()
                                }
                                // What the payer released on, even if the screen changes before this is launched
                                val release = currentOnRelease
                                val confirm = currentOnConfirm
                                val isSame = isReleased && currentIsReady && currentConfirms == touched
                                scope.launch {
                                    if (!isSwiping) return@launch
                                    isSwiping = false
                                    val isFarEnough = panX.value - startX > currentMaxPanX * RELEASE_DISTANCE
                                    if (isSame && isFarEnough && release()) {
                                        isConfirming = true
                                        panX.animateTo(currentMaxPanX, spring())
                                        confirm()
                                        isConfirming = false
                                    } else {
                                        panX.animateTo(0f, spring())
                                    }
                                }
                                // A drag another gesture took over leaves its finger down
                                awaitAllPointersUp()
                            } finally {
                                isTouching = false
                            }
                        }
                    }
                    .testTag("GRAB")
            ) {
                Box(
                    modifier = Modifier
                        .size(CircleSize)
                        .align(Alignment.Center)
                        .background(color, CircleShape)
                ) {
                    // Start Icon (Arrow)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha(1f - (panX.value / (maxPanX / 2)) - loadingOpacity.value)
                    ) {
                        Icon(
                            painter = painterResource(icon),
                            contentDescription = null,
                            tint = Color.Black,
                        )
                    }

                    // End Icon
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha((panX.value - maxPanX / 2) / (maxPanX / 2) - loadingOpacity.value)
                    ) {
                        Icon(
                            painter = painterResource(endIcon),
                            contentDescription = null,
                            tint = endIconTint,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }

                    // Loading Spinner
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha(loadingOpacity.value)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(34.dp)
                                .align(Alignment.Center),
                            color = Color.Black,
                            strokeWidth = 2.dp,
                        )
                    }
                }
            }
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    var isLoading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AppThemeSurface {
        ScreenColumn(
            verticalArrangement = Arrangement.Bottom,
            modifier = Modifier.padding(horizontal = 16.dp)
        ) {
            SwipeToConfirm(
                text = stringResource(R.string.wallet__send_swipe),
                color = Colors.Brand,
                loading = isLoading,
                onConfirm = {
                    scope.launch {
                        isLoading = true
                        delay(1500)
                        isLoading = false
                    }
                }
            )
        }
    }
}
