package to.bitkit.wear.ui.screens.send

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.wear.ui.components.WearPreview
import to.bitkit.wear.ui.screens.home.DisplayAmount

/** The result of a send as it reads awake and on the always-on screen, which shows no amount. */
@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class SendResultTest {
    private companion object {
        val AMOUNT = DisplayAmount(symbol = "₿", text = "1 000")
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `a pending result shows its amount`() {
        setResult(SendStep.Done(SendResult.Pending, AMOUNT), isAmbient = false)

        composeRule.onNodeWithTag("WatchSendPending").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchSendResultAmount").assertTextEquals("1 000")
    }

    @Test
    fun `a pending result of an amount not known shows without one`() {
        setResult(SendStep.Done(SendResult.Pending, amount = null), isAmbient = false)

        composeRule.onNodeWithTag("WatchSendPending").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchSendResultAmount").assertDoesNotExist()
    }

    @Test
    fun `a pending result stays readable in ambient mode, without its amount`() {
        setResult(SendStep.Done(SendResult.Pending, AMOUNT), isAmbient = true)

        composeRule.onNodeWithTag("WatchSendPending").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchSendResultAmount").assertDoesNotExist()
        composeRule.onNodeWithTag("WatchSendHidden").assertDoesNotExist()
    }

    @Test
    fun `an unknown result stays readable in ambient mode`() {
        setResult(SendStep.Done(SendResult.Unknown, AMOUNT), isAmbient = true)

        composeRule.onNodeWithTag("WatchSendUnknown").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchSendResultAmount").assertDoesNotExist()
    }

    @Test
    fun `a sent result hides in ambient mode, with its amount`() {
        setResult(SendStep.Done(SendResult.Sent, AMOUNT), isAmbient = true)

        composeRule.onNodeWithTag("WatchSendHidden").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchSendSent").assertDoesNotExist()
        composeRule.onNodeWithTag("WatchSendResultAmount").assertDoesNotExist()
    }

    @Test
    fun `a slow send shows the ring alone unless it waits for the network`() {
        setResult(SendStep.Sending(isWaiting = false), isAmbient = false)

        composeRule.onNodeWithTag("WatchSendSending").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchSendWaiting").assertDoesNotExist()
    }

    private fun setResult(step: SendStep, isAmbient: Boolean) {
        composeRule.setContent {
            WearPreview {
                Content(
                    uiState = SendUiState(step = step),
                    isAmbient = isAmbient,
                    onAmountChange = {},
                    onAmountConfirm = {},
                    onHoldComplete = {},
                    onCloseClick = {},
                )
            }
        }
    }
}
