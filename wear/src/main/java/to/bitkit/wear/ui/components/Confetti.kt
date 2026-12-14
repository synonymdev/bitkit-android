package to.bitkit.wear.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import to.bitkit.wear.ui.theme.Colors
import to.bitkit.wear.utils.Logger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

private const val TAG = "Confetti"

/** How many pieces fall: the phone's rain, thinned for a small screen and one short burst. */
private const val PIECES = 28

/** A piece's side as a share of the screen's width; the phone's are 32 px on its 2 000 px canvas, drawn larger here. */
private const val PIECE_SIZE = 0.035f

/** How long the burst lasts, every piece included: one fall, never a loop, within the 2 s a sent result shows. */
private const val DURATION_MS = 2_000

/** The latest start of a piece, as a share of the burst, so the pieces arrive one after another as on the phone. */
private const val MAX_DELAY = 0.35f

/** How far a piece sways to either side as it falls, as a share of the screen's width. */
private const val SWAY = 0.04f

/** The seed of the pieces, so every burst looks the same. */
private const val SEED = 2_105

/**
 * The phone's confetti (`NewTransactionSheet`'s Lottie `confetti_purple`) drawn natively, with no animation
 * library: squares in the phone's spending purple that fall from the top, swaying, turning and flipping as they go.
 * It plays once over [DURATION_MS] and then draws nothing, so nothing runs after it; the caller leaves it out in
 * ambient mode. With animations turned off it ends at once. It takes no touches.
 */
@Composable
fun Confetti(
    modifier: Modifier = Modifier,
    color: Color = Colors.Purple,
) {
    val pieces = remember { confettiPieces() }
    val progress = remember { Animatable(0f) }
    // Read while drawing only, so the burst redraws each frame without composing again.
    val isDone by remember { derivedStateOf { progress.value >= 1f } }
    LaunchedEffect(Unit) { progress.animateTo(1f, tween(DURATION_MS, easing = LinearEasing)) }
    if (isDone) return
    Canvas(modifier = modifier.fillMaxSize().testTag("WatchConfetti")) {
        val side = size.width * PIECE_SIZE
        val time = progress.value
        pieces.forEach { piece ->
            val fall = ((time - piece.delay) / piece.duration).takeIf { it in 0f..1f } ?: return@forEach
            val turn = 2 * PI.toFloat() * fall
            val x = size.width * (piece.x + SWAY * sin(turn * piece.sways + piece.phase))
            val y = -side + (size.height + 2 * side) * fall
            val center = Offset(x, y)
            rotate(degrees = piece.angle + piece.spin * fall, pivot = center) {
                // The phone's pieces flip about one axis as they fall, which reads as a flutter.
                scale(scaleX = 1f, scaleY = abs(cos(turn * piece.flips)).coerceAtLeast(MIN_FLIP), pivot = center) {
                    drawRect(color, topLeft = center - Offset(side / 2, side / 2), size = Size(side, side))
                }
            }
        }
    }
}

/**
 * What [rememberCelebration] decided for a success. [isFirstShown] holds on the frame it is first shown, awake or in
 * ambient mode, the frame its haptic plays. [isCelebrated] holds while its [Confetti] and [PopIn] show.
 */
@Immutable
data class Celebration(val isFirstShown: Boolean, val isCelebrated: Boolean)

/**
 * Whether the success [key] names is first shown and celebrated right now, with [Confetti] and [PopIn]. That is
 * decided once per success, on the frame it is first shown, the frame its haptic plays: only a success first shown
 * awake is celebrated, and only while it stays shown awake. Once the screen goes ambient or [key] turns null, as for
 * an outcome cut short, it is over, so neither waking the watch nor the same success shown again plays it or its
 * haptic again. The decision outlives the screen being made again, so a success is first shown and celebrated at most
 * once. A null [key] is no success; a caller whose success does not show in ambient mode passes null meanwhile.
 * A celebration logs one debug line as it starts, for an [isSuccess] only, which journeys read since a screen dump
 * misses the moving confetti.
 */
@Composable
fun rememberCelebration(key: String?, isAmbient: Boolean, isSuccess: Boolean = true): Celebration {
    var shownKey by rememberSaveable { mutableStateOf<String?>(null) }
    var celebratedKey by remember { mutableStateOf<String?>(null) }
    val isNew = key != null && key != shownKey
    SideEffect {
        if (isNew) {
            shownKey = key
            if (!isAmbient) {
                celebratedKey = key
                if (isSuccess) Logger.debug("Showed the success celebration for '$key'", context = TAG)
            }
        }
        if (isAmbient || key == null) celebratedKey = null
    }
    // Answered on the first frame already, so the confetti starts on the same frame as the haptic.
    return Celebration(
        isFirstShown = isNew,
        isCelebrated = key != null && !isAmbient && (isNew || key == celebratedKey),
    )
}

/** The thinnest a flipping piece gets, so it never vanishes edge on. */
private const val MIN_FLIP = 0.05f

/** The scale a success icon pops in from. */
private const val POP_FROM = 0.3f

/**
 * A success icon's entrance, with the confetti and the haptic of a success: [content] pops in from small with a
 * bounce, starting on the frame it is first shown, the frame its screen plays the haptic on.
 */
@Composable
fun PopIn(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val scale = remember { Animatable(POP_FROM) }
    LaunchedEffect(Unit) {
        scale.animateTo(1f, spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium))
    }
    Box(
        modifier = modifier.graphicsLayer {
            scaleX = scale.value
            scaleY = scale.value
            alpha = ((scale.value - POP_FROM) / (1f - POP_FROM)).coerceIn(0f, 1f)
        }
    ) {
        content()
    }
}

private class ConfettiPiece(
    val x: Float,
    val delay: Float,
    val duration: Float,
    val phase: Float,
    val sways: Float,
    val flips: Float,
    val angle: Float,
    val spin: Float,
)

private fun confettiPieces(): List<ConfettiPiece> {
    val random = Random(SEED)
    return List(PIECES) {
        val delay = random.nextFloat() * MAX_DELAY
        ConfettiPiece(
            x = 0.1f + random.nextFloat() * 0.8f,
            delay = delay,
            duration = (1f - delay) * (0.75f + random.nextFloat() * 0.25f),
            phase = random.nextFloat() * 2 * PI.toFloat(),
            sways = 0.8f + random.nextFloat() * 0.8f,
            flips = 1f + random.nextFloat() * 1.5f,
            angle = random.nextFloat() * 360f,
            spin = 180f + random.nextFloat() * 180f,
        )
    }
}
