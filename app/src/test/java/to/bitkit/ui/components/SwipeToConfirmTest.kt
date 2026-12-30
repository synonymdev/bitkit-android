package to.bitkit.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private val WIDTH = 300.dp

/** What the circle travels: the width without the padding and the circle itself. */
private val TRACK = WIDTH - 16.dp - 60.dp

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SwipeToConfirmTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val calls = mutableListOf<String>()
    private val progress = mutableFloatStateOf(0f)
    private var isEnabled by mutableStateOf(true)
    private var isLoading by mutableStateOf(false)
    private var isConfirmed by mutableStateOf(false)
    private var confirms by mutableStateOf<Any?>(null)

    /** Another gesture, as of the sheet around the button, takes the pointer over. */
    private var isTakenOver = false

    @Test
    fun `a released swipe is reported before its animation confirms it`() {
        render(isAccepted = true)
        composeRule.mainClock.autoAdvance = false

        swipe()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(listOf("release"), calls)

        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(listOf("release", "confirm"), calls)
    }

    @Test
    fun `a refused release does not confirm`() {
        render(isAccepted = false)

        swipe()
        composeRule.waitForIdle()

        assertEquals(listOf("release"), calls)
    }

    @Test
    fun `touching the circle again after a release still confirms once`() {
        render(isAccepted = true)
        composeRule.mainClock.autoAdvance = false

        swipe()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(5) { moveBy(Offset(x = -20.dp.toPx(), y = 0f)) }
            up()
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertEquals(listOf("release", "confirm"), calls)
    }

    @Test
    fun `a drag interrupted by a refresh starts over`() {
        render(isAccepted = true)
        drag()
        isEnabled = false
        composeRule.waitForIdle()
        isEnabled = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }

        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(3) { moveBy(Offset(x = 10.dp.toPx(), y = 0f)) }
            up()
        }
        composeRule.waitForIdle()

        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a button off for a moment leaves a swipe under way alone`() {
        confirms = "10 to Ann"
        render(isAccepted = true)
        val switches = listOf<(Boolean) -> Unit>({ isEnabled = !it }, { isLoading = it })
        for (switchOff in switches) {
            calls.clear()
            drag()
            switchOff(true)
            composeRule.waitForIdle()
            switchOff(false)
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
            composeRule.waitForIdle()

            assertEquals(listOf("release", "confirm"), calls)
            // The screen it opened came back for another swipe
            isConfirmed = true
            composeRule.waitForIdle()
            isConfirmed = false
            composeRule.waitForIdle()
        }
    }

    @Test
    fun `a swipe that ends on another payment or a button that is off goes back`() {
        render(isAccepted = true)
        val changes = listOf({ confirms = "20 to Ann" }, { isEnabled = false }, { isLoading = true })
        for (change in changes) {
            confirms = "10 to Ann"
            isEnabled = true
            isLoading = false
            composeRule.waitForIdle()
            drag()
            change()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
            composeRule.waitForIdle()

            assertEquals(0f, progress.floatValue)
        }
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a swipe goes back as the button goes off when nothing tells what it confirms`() {
        render(isAccepted = true)
        drag()

        isLoading = true
        composeRule.waitForIdle()
        assertEquals(0f, progress.floatValue)

        isLoading = false
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a swipe the system takes over goes back`() {
        render(isAccepted = true)
        drag()

        composeRule.onNodeWithTag("GRAB").performTouchInput { cancel() }
        composeRule.waitForIdle()

        assertEquals(0f, progress.floatValue)
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a swipe under way as something else confirms is not released`() {
        confirms = "10 to Ann"
        render(isAccepted = true)
        drag()

        isConfirmed = true
        composeRule.waitForIdle()
        isConfirmed = false
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()

        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a swipe confirms only what was shown as the finger touched the circle`() {
        render(isAccepted = true)
        val changes = listOf({ confirms = "20 to Ann" }, { isEnabled = true })
        for ((index, change) in changes.withIndex()) {
            confirms = "10 to Ann"
            isEnabled = index == 0
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("GRAB").performTouchInput { down(center) }
            change()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("GRAB").performTouchInput {
                repeat(10) { moveBy(Offset(x = 21.dp.toPx(), y = 0f)) }
                up()
            }
            composeRule.waitForIdle()

            assertEquals(0f, progress.floatValue)
        }
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a circle caught on its way back has to be swiped all the way again`() {
        confirms = "10 to Ann"
        render(isAccepted = true)
        val ready = circleColor()
        drag()
        confirms = "20 to Ann"
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.mainClock.advanceTimeUntil { progress.floatValue < 0.8f }
        assertTrue(progress.floatValue > 0.4f)

        // To the end, though from where it was caught
        val rest = TRACK * (1.1f - progress.floatValue)
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            moveBy(Offset(x = viewConfiguration.touchSlop + 1f, y = 0f))
            repeat(5) { moveBy(Offset(x = rest.toPx() / 5, y = 0f)) }
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        // The rest of the track can no longer complete the swipe
        assertNotEquals(ready, circleColor(at = progress.floatValue))
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(emptyList(), calls)
        assertEquals(0f, progress.floatValue)

        swipe()
        composeRule.waitForIdle()
        assertEquals(listOf("release", "confirm"), calls)
    }

    @Test
    fun `a circle left at the end goes back at the next touch and confirms nothing`() {
        render(isAccepted = true)
        val ready = circleColor()
        swipe()
        composeRule.waitForIdle()
        assertEquals(1f, progress.floatValue)

        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(3) { moveBy(Offset(x = -10.dp.toPx(), y = 0f)) }
        }
        composeRule.waitForIdle()
        assertNotEquals(ready, circleColor(at = progress.floatValue))
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()

        assertEquals(listOf("release", "confirm"), calls)
        assertEquals(0f, progress.floatValue)
    }

    @Test
    fun `a swipe under way ends as something else confirms while its button is off`() {
        confirms = "10 to Ann"
        render(isAccepted = true)
        drag()

        isEnabled = false
        composeRule.waitForIdle()
        isConfirmed = true
        composeRule.waitForIdle()
        isConfirmed = false
        isEnabled = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()

        assertEquals(emptyList(), calls)
    }

    @Test
    fun `the button looks off under a finger that cannot complete the swipe`() {
        confirms = "10 to Ann"
        render(isAccepted = true)
        val ready = circleColor()
        isEnabled = false
        composeRule.waitForIdle()
        val off = circleColor()
        assertNotEquals(ready, off)

        // Down while the button was off, and still down as it goes on
        composeRule.onNodeWithTag("GRAB").performTouchInput { down(center) }
        isEnabled = true
        composeRule.waitForIdle()
        assertEquals(off, circleColor())
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(ready, circleColor())

        // Down on a payment that changes under it, and changes back
        composeRule.onNodeWithTag("GRAB").performTouchInput { down(center) }
        composeRule.waitForIdle()
        assertEquals(ready, circleColor())
        confirms = "20 to Ann"
        composeRule.waitForIdle()
        assertEquals(off, circleColor())
        confirms = "10 to Ann"
        composeRule.waitForIdle()
        assertEquals(ready, circleColor())
        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `the button stays off under a finger whose drag is taken over`() {
        render(isAccepted = true)
        val ready = circleColor()
        drag()

        isTakenOver = true
        composeRule.onNodeWithTag("GRAB").performTouchInput { moveBy(Offset(x = 10.dp.toPx(), y = 0f)) }
        composeRule.waitForIdle()
        assertEquals(0f, progress.floatValue)
        assertNotEquals(ready, circleColor())

        composeRule.onNodeWithTag("GRAB").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(ready, circleColor())
        assertEquals(emptyList(), calls)
    }

    /** The circle below the icon, [at] that part of its way. */
    private fun circleColor(at: Float = 0f): Color {
        val pixels = composeRule.onNodeWithTag("SWIPE").captureToImage().toPixelMap()
        val x = with(composeRule.density) { (38.dp + TRACK * at).roundToPx() }
        val y = with(composeRule.density) { 56.dp.roundToPx() }
        return pixels[x, y]
    }

    /** Past the threshold, with the finger still down. */
    private fun drag() {
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(x = 21.dp.toPx(), y = 0f)) }
        }
        composeRule.waitForIdle()
        assertTrue(progress.floatValue > 0.8f)
    }

    private fun swipe() {
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            // Past the threshold but short of the end, so the rest is animated
            repeat(10) { moveBy(Offset(x = 21.dp.toPx(), y = 0f)) }
            up()
        }
    }

    private fun render(isAccepted: Boolean) {
        composeRule.setContent {
            AppThemeSurface {
                Box(
                    modifier = Modifier.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (isTakenOver) event.changes.forEach { it.consume() }
                            }
                        }
                    }
                ) {
                    SwipeToConfirm(
                        onConfirm = { calls += "confirm" },
                        modifier = Modifier
                            .width(WIDTH)
                            .testTag("SWIPE"),
                        onRelease = {
                            calls += "release"
                            isAccepted
                        },
                        enabled = isEnabled,
                        loading = isLoading,
                        confirmed = isConfirmed,
                        confirms = confirms,
                        progress = progress,
                    )
                }
            }
        }
    }
}
