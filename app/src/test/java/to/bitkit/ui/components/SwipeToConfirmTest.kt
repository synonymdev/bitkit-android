package to.bitkit.ui.components

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SwipeToConfirmTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val calls = mutableListOf<String>()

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
        val isEnabled = mutableStateOf(true)
        render(isAccepted = true, isEnabled = isEnabled)
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(x = 21.dp.toPx(), y = 0f)) }
        }
        composeRule.waitForIdle()
        isEnabled.value = false
        composeRule.waitForIdle()
        isEnabled.value = true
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

    private fun swipe() {
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            // Past the threshold but short of the end, so the rest is animated
            repeat(10) { moveBy(Offset(x = 21.dp.toPx(), y = 0f)) }
            up()
        }
    }

    private fun render(isAccepted: Boolean, isEnabled: State<Boolean> = mutableStateOf(true)) {
        composeRule.setContent {
            AppThemeSurface {
                SwipeToConfirm(
                    onConfirm = { calls += "confirm" },
                    modifier = Modifier.width(300.dp),
                    onRelease = {
                        calls += "release"
                        isAccepted
                    },
                    enabled = isEnabled.value,
                )
            }
        }
    }
}
