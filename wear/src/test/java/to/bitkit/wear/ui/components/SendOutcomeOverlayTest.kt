package to.bitkit.wear.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.wear.ui.ShownOutcome
import to.bitkit.wear.ui.screens.home.DisplayAmount
import kotlin.test.assertEquals

/**
 * The outcome overlay as a screen reader gets it: one line with the status and the amount, which is also its pane
 * title. Whether TalkBack says it as it appears is a manual test.
 */
@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class SendOutcomeOverlayTest {
    private companion object {
        val AMOUNT = DisplayAmount(symbol = "₿", text = "1 000")

        /** A few frames, enough for a change of state to show, well within the confetti's 2 s. */
        const val FRAMES_MS = 100L

        fun isPane(title: String) = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title)
        val isLiveRegion = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun advanceFrames() {
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeBy(FRAMES_MS)
    }

    @Test
    fun `a sent outcome is a pane titled with its status and amount`() {
        composeRule.setContent { WearPreview { OutcomeContent(ShownOutcome("id", isSent = true, AMOUNT)) } }

        composeRule.onNodeWithTag("WatchOutcomeSent")
            .assertContentDescriptionEquals("Sent, ₿ 1 000")
            .assert(isPane("Sent, ₿ 1 000"))
            // Not a live region as well, which could have it said twice.
            .assert(!isLiveRegion)
        composeRule.onNodeWithTag("WatchOutcomeFailed").assertDoesNotExist()
    }

    @Test
    fun `a failed outcome is a pane titled with its status and amount`() {
        composeRule.setContent { WearPreview { OutcomeContent(ShownOutcome("id", isSent = false, AMOUNT)) } }

        composeRule.onNodeWithTag("WatchOutcomeFailed")
            .assertContentDescriptionEquals("Payment failed, ₿ 1 000")
            .assert(isPane("Payment failed, ₿ 1 000"))
    }

    @Test
    fun `a sent outcome shown for the first time lets the confetti fall, and a failed one has none`() {
        composeRule.mainClock.autoAdvance = false
        var outcome by mutableStateOf(ShownOutcome("id", isSent = true, AMOUNT))
        composeRule.setContent { WearPreview { OutcomeContent(outcome, isCelebrated = outcome.isSent) } }
        advanceFrames()
        composeRule.onNodeWithTag("WatchConfetti").assertExists()

        outcome = ShownOutcome("id-1", isSent = false, AMOUNT)
        advanceFrames()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()
    }

    @Test
    fun `an outcome that is not celebrated, as one shown again after ambient mode, has no confetti`() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { WearPreview { OutcomeContent(ShownOutcome("id", isSent = true, AMOUNT)) } }
        advanceFrames()

        composeRule.onNodeWithTag("WatchOutcomeSent").assertExists()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()
    }

    @Test
    fun `an outcome hidden by ambient mode or cut short plays neither its haptic nor its confetti again`() {
        composeRule.mainClock.autoAdvance = false
        val haptic = RecordingHapticFeedback()
        val sent = ShownOutcome("id", isSent = true, AMOUNT)
        var outcome by mutableStateOf<ShownOutcome?>(sent)
        var isAmbient by mutableStateOf(false)
        composeRule.setContent {
            WearPreview {
                CompositionLocalProvider(LocalHapticFeedback provides haptic) {
                    OutcomeOverlay(outcome = outcome, isAmbient = isAmbient)
                }
            }
        }
        advanceFrames()
        composeRule.onNodeWithTag("WatchConfetti").assertExists()
        assertEquals(listOf(HapticFeedbackType.Confirm), haptic.played)

        isAmbient = true
        advanceFrames()
        composeRule.onNodeWithTag("WatchOutcomeSent").assertDoesNotExist()
        isAmbient = false
        advanceFrames()
        composeRule.onNodeWithTag("WatchOutcomeSent").assertExists()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()

        // As when the lock screen or leaving the app cuts it short, and it shows again after.
        outcome = null
        advanceFrames()
        outcome = sent
        advanceFrames()
        composeRule.onNodeWithTag("WatchOutcomeSent").assertExists()
        composeRule.onNodeWithTag("WatchConfetti").assertDoesNotExist()
        assertEquals(listOf(HapticFeedbackType.Confirm), haptic.played)
    }

    @Test
    fun `the next outcome plays its own haptic and confetti`() {
        composeRule.mainClock.autoAdvance = false
        val haptic = RecordingHapticFeedback()
        var outcome by mutableStateOf<ShownOutcome?>(ShownOutcome("id", isSent = false, AMOUNT))
        composeRule.setContent {
            WearPreview {
                CompositionLocalProvider(LocalHapticFeedback provides haptic) {
                    OutcomeOverlay(outcome = outcome, isAmbient = false)
                }
            }
        }
        advanceFrames()
        outcome = ShownOutcome("id-1", isSent = true, AMOUNT)
        advanceFrames()

        composeRule.onNodeWithTag("WatchConfetti").assertExists()
        assertEquals(listOf(HapticFeedbackType.Reject, HapticFeedbackType.Confirm), haptic.played)
    }

    @Test
    fun `the outcome is one node, with nothing of its own beneath for a screen reader to step through`() {
        composeRule.setContent { WearPreview { OutcomeContent(ShownOutcome("id", isSent = true, AMOUNT)) } }

        composeRule.onNodeWithTag("WatchOutcomeAmount").assertDoesNotExist()
    }
}
