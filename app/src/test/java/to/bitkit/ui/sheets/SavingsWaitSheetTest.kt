package to.bitkit.ui.sheets

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.SavingsWait
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(sdk = [34], qualifiers = "w360dp-h640dp")
@RunWith(RobolectricTestRunner::class)
class SavingsWaitSheetTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a long wait says why and can be closed`() {
        var closed = 0
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            AppThemeSurface { SavingsWaitSheet(isLong = true, onClose = { closed++ }) }
        }
        composeRule.mainClock.advanceTimeBy(500)

        composeRule.onNodeWithText("still syncing", substring = true).assertIsDisplayed()
        // The button ignores a click in the first moments of the system clock
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag("SavingsWaitClose").assertIsDisplayed().performClick()
        composeRule.mainClock.advanceTimeBy(500)
        assertEquals(1, closed)
    }

    @Test
    fun `the send sheet shows the wait at once and for a prepared request only when it is long`() {
        assertTrue(showsSavingsWait(SavingsWait.STARTED, isPreparingRequest = false, isPastSubmission = false))
        assertFalse(showsSavingsWait(SavingsWait.STARTED, isPreparingRequest = true, isPastSubmission = false))
        assertTrue(showsSavingsWait(SavingsWait.LONG, isPreparingRequest = true, isPastSubmission = false))
        assertFalse(showsSavingsWait(SavingsWait.LONG, isPreparingRequest = false, isPastSubmission = true))
        assertFalse(showsSavingsWait(SavingsWait.NONE, isPreparingRequest = false, isPastSubmission = false))
    }
}
