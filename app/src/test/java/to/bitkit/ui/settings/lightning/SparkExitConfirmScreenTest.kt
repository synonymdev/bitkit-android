package to.bitkit.ui.settings.lightning

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.repositories.SparkExitQuote
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SparkExitConfirmScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the swipe stays at its end while the force transfer starts and goes back if that fails`() {
        var uiState by mutableStateOf(SparkExitUiState(quote = SparkExitQuote(prepared = mock())))
        composeRule.setContent {
            AppThemeSurface {
                SparkExitConfirmContent(
                    uiState = uiState,
                    onSwipe = { uiState = uiState.copy(isStarting = true) },
                )
            }
        }
        composeRule.waitForIdle()
        val start = circleLeft()

        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(20) { moveBy(Offset(x = width * 0.25f, y = 0f)) }
            up()
        }
        composeRule.waitForIdle()
        assertTrue(uiState.isStarting)
        assertTrue(circleLeft() > start, "left ${circleLeft()}, started at $start")

        composeRule.runOnUiThread { uiState = uiState.copy(isStarting = false) }
        composeRule.waitForIdle()
        assertEquals(start, circleLeft())
    }

    private fun circleLeft() = composeRule.onNodeWithTag("GRAB", useUnmergedTree = true)
        .fetchSemanticsNode().positionInRoot.x
}
