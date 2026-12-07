package to.bitkit.wear.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class HoldToPayTest {
    /** The watch's animation setting turned off: every animation ends at once. */
    private val animationsOff = object : MotionDurationScale {
        override val scaleFactor = 0f
    }

    @get:Rule
    val composeRule = createComposeRule(effectContext = animationsOff)

    private var completions = 0

    @Test
    fun `a short touch pays nothing when animations are off`() {
        setContent()

        holdFor(millis = 100)

        assertEquals(0, completions)
    }

    @Test
    fun `a full hold pays once when animations are off`() {
        setContent()

        holdFor(millis = HOLD_TO_PAY_DURATION.inWholeMilliseconds + 100)

        assertEquals(1, completions)
    }

    private fun setContent() {
        composeRule.setContent {
            val state = rememberHoldToPayState(enabled = true, onComplete = { completions++ })
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("Pay")
                    .clickable(interactionSource = state.interactionSource, indication = null) {}
            )
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
    }

    private fun holdFor(millis: Long) {
        composeRule.onNodeWithTag("Pay").performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(millis)
        composeRule.onNodeWithTag("Pay").performTouchInput { up() }
        composeRule.mainClock.advanceTimeBy(500)
    }
}
