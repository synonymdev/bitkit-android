package to.bitkit.wear.ui.screens.activity

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.ui.components.WearPreview

/** A payment's detail: its note, hidden in ambient mode, and a status that every round screen reaches. */
@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class ActivityDetailContentTest {
    private companion object {
        val NOTED = PreviewPayment.copy(feeSats = 250uL, message = "Coffee and two croissants at the corner bakery")
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var isAmbient by mutableStateOf(false)

    @Test
    fun `a sent payment with a fee and a note scrolls to its status`() = assertStatusReached()

    @Test
    @Config(sdk = [34], qualifiers = "w192dp-h192dp-round")
    fun `a sent payment with a fee and a note scrolls to its status on the smallest round screen`() =
        assertStatusReached()

    @Test
    fun `the note shows awake and hides in ambient mode, with the amount`() {
        setContent()
        composeRule.onNodeWithTag("WatchActivityDetailMessage").assertTextEquals(NOTED.message.orEmpty())

        isAmbient = true
        composeRule.onNodeWithTag("WatchActivityDetailMessage").assertDoesNotExist()
        composeRule.onNodeWithTag("WatchActivityDetailAmount", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("WatchActivityDetailStatus").assertIsDisplayed()
    }

    private fun assertStatusReached() {
        setContent()
        composeRule.onNodeWithTag("WatchActivityDetailAmount", useUnmergedTree = true).assertIsDisplayed()

        composeRule.onRoot().performTouchInput { swipeUp() }

        composeRule.onNodeWithTag("WatchActivityDetailStatus").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchActivityDetailTime").assertIsDisplayed()
    }

    private fun setContent() {
        composeRule.setContent {
            WearPreview {
                ActivityDetailContent(payment = NOTED, unit = BitcoinDisplayUnit.MODERN, isAmbient = isAmbient)
            }
        }
    }
}
