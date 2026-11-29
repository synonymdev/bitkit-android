package to.bitkit.wear.ui.screens.send

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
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
import kotlin.test.assertEquals

/** The result of a send as it reads awake and on the always-on screen, which shows no amount. */
@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class SendResultTest {
    private companion object {
        val AMOUNT = DisplayAmount(symbol = "₿", text = "1 000")

        /** A few frames, enough for a change of state to show, well within the confetti's 2 s. */
        const val FRAMES_MS = 100L
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Tells Compose of the test's own changes of state, then lets a few frames run, as the clock is driven here. */
    private fun advanceFrames() {
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeBy(FRAMES_MS)
    }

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
    fun `a sent result pops its check in under confetti that falls once and is gone within 2 s`() {
        composeRule.mainClock.autoAdvance = false
        setResult(SendStep.Done(SendResult.Sent, AMOUNT), isAmbient = false)
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.onNodeWithTag("WatchSendSent").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchConfetti").assertExists()

        composeRule.mainClock.advanceTimeBy(2_100)
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()
        composeRule.onNodeWithTag("WatchSendSent").assertIsDisplayed()
    }

    @Test
    fun `a sent result celebrates once, and waking from ambient mode does not play it again`() {
        composeRule.mainClock.autoAdvance = false
        var isAmbient by mutableStateOf(false)
        setResult(SendStep.Done(SendResult.Sent, AMOUNT), isAmbient = { isAmbient })
        advanceFrames()
        composeRule.onNodeWithTag("WatchConfetti").assertExists()

        isAmbient = true
        advanceFrames()
        composeRule.onNodeWithTag("WatchSendHidden").assertExists()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()

        isAmbient = false
        advanceFrames()
        composeRule.onNodeWithTag("WatchSendSent").assertExists()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()
    }

    @Test
    fun `a payment sent while in ambient mode has no confetti on waking`() {
        composeRule.mainClock.autoAdvance = false
        var isAmbient by mutableStateOf(true)
        setResult(SendStep.Done(SendResult.Sent, AMOUNT), isAmbient = { isAmbient })
        advanceFrames()

        isAmbient = false
        advanceFrames()
        composeRule.onNodeWithTag("WatchSendSent").assertExists()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()
    }

    @Test
    fun `only a sent result has confetti`() {
        setResult(SendStep.Done(SendResult.Pending, AMOUNT), isAmbient = false)

        composeRule.onNodeWithTag("WatchSendPending").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()
    }

    @Test
    fun `a pending result that turns sent or failed changes the one live line, which a screen reader is told of`() {
        val isLive = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        var step by mutableStateOf<SendStep>(SendStep.Done(SendResult.Pending, AMOUNT))
        composeRule.setContent {
            WearPreview {
                Content(
                    uiState = SendUiState(step = step),
                    isAmbient = false,
                    onAmountChange = {},
                    onAmountConfirm = {},
                    onHoldComplete = {},
                    onCloseClick = {},
                )
            }
        }
        // Compose reports a live region only for a node that was already there, so the line has to stay the same
        // node. Whether TalkBack then says it is a manual test.
        val line = composeRule.onNodeWithTag("WatchSendPending").assert(isLive).fetchSemanticsNode().id

        step = SendStep.Done(SendResult.Sent, AMOUNT)
        val sent = composeRule.onNodeWithTag("WatchSendSent").assert(isLive).assertTextEquals("Sent")
        assertEquals(line, sent.fetchSemanticsNode().id)
        composeRule.onNodeWithTag("WatchSendClose").assertDoesNotExist()

        step = SendStep.Done(SendResult.Pending, AMOUNT)
        composeRule.waitForIdle()
        step = SendStep.Failed(SendFailure.Failed)
        val failed = composeRule.onNodeWithTag("WatchSendError").assert(isLive).assertTextEquals("Payment failed")
        assertEquals(line, failed.fetchSemanticsNode().id)
        composeRule.onNodeWithTag("WatchSendResultAmount").assertDoesNotExist()
        composeRule.onNodeWithTag("WatchSendClose").assertIsDisplayed()
    }

    @Test
    fun `a slow send shows the ring alone unless it waits for the network`() {
        setResult(SendStep.Sending(isWaiting = false), isAmbient = false)

        composeRule.onNodeWithTag("WatchSendSending").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchSendWaiting").assertDoesNotExist()
    }

    private fun setResult(step: SendStep, isAmbient: Boolean) = setResult(step, isAmbient = { isAmbient })

    private fun setResult(step: SendStep, isAmbient: () -> Boolean) {
        composeRule.setContent {
            WearPreview {
                Content(
                    uiState = SendUiState(step = step),
                    isAmbient = isAmbient(),
                    onAmountChange = {},
                    onAmountConfirm = {},
                    onHoldComplete = {},
                    onCloseClick = {},
                )
            }
        }
    }
}
