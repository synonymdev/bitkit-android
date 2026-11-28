package to.bitkit.wear.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.LiveRegionMode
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

/** The outcome overlay as a screen reader gets it: one line with the status and the amount, said as it appears. */
@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class SendOutcomeOverlayTest {
    private companion object {
        val AMOUNT = DisplayAmount(symbol = "₿", text = "1 000")
        val isAnnounced = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `a sent outcome is announced with its amount`() {
        composeRule.setContent { WearPreview { OutcomeContent(ShownOutcome("id", isSent = true, AMOUNT)) } }

        composeRule.onNodeWithTag("WatchOutcomeSent")
            .assertContentDescriptionEquals("Sent, ₿ 1 000")
            .assert(isAnnounced)
        composeRule.onNodeWithTag("WatchOutcomeFailed").assertDoesNotExist()
    }

    @Test
    fun `a failed outcome is announced with its amount`() {
        composeRule.setContent { WearPreview { OutcomeContent(ShownOutcome("id", isSent = false, AMOUNT)) } }

        composeRule.onNodeWithTag("WatchOutcomeFailed")
            .assertContentDescriptionEquals("Payment failed, ₿ 1 000")
            .assert(isAnnounced)
    }

    @Test
    fun `the outcome is one node, with nothing of its own beneath for a screen reader to step through`() {
        composeRule.setContent { WearPreview { OutcomeContent(ShownOutcome("id", isSent = true, AMOUNT)) } }

        composeRule.onNodeWithTag("WatchOutcomeAmount").assertDoesNotExist()
    }
}
