package to.bitkit.wear.ui.components

import androidx.activity.ComponentActivity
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

/**
 * The outcome overlay as a screen reader gets it: one line with the status and the amount, which is also its pane
 * title. Whether TalkBack says it as it appears is a manual test.
 */
@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class SendOutcomeOverlayTest {
    private companion object {
        val AMOUNT = DisplayAmount(symbol = "₿", text = "1 000")
        fun isPane(title: String) = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title)
        val isLiveRegion = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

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
    fun `the outcome is one node, with nothing of its own beneath for a screen reader to step through`() {
        composeRule.setContent { WearPreview { OutcomeContent(ShownOutcome("id", isSent = true, AMOUNT)) } }

        composeRule.onNodeWithTag("WatchOutcomeAmount").assertDoesNotExist()
    }
}
