package to.bitkit.wear.ui.screens.activity

import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import to.bitkit.wear.ext.UiDateStyle
import to.bitkit.wear.ext.is24HourTimeFormat
import to.bitkit.wear.ext.uiDateText
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.models.WatchPayment
import to.bitkit.wear.ui.components.WearPreview
import java.time.ZoneId
import java.util.TimeZone
import kotlin.test.assertTrue

/**
 * A payment's detail: in the middle of the screen when it fits, its note hidden in ambient mode, and a status that
 * every round screen reaches.
 */
@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class ActivityDetailContentTest {
    private companion object {
        val NOTED = PreviewPayment.copy(feeSats = 250uL, message = "Coffee and two croissants at the corner bakery")
        val SHORT = PreviewPayment.copy(isSent = false, feeSats = 0uL)

        /** How far the middle of a centered detail may sit from the middle of the screen. */
        val CENTER_TOLERANCE = 6.dp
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
    fun `a payment that fits sits in the middle of the screen`() = assertCentered()

    @Test
    @Config(sdk = [34], qualifiers = "w192dp-h192dp-round")
    fun `a payment that fits sits in the middle of the smallest round screen`() = assertCentered()

    @Test
    fun `the note shows awake and hides in ambient mode, with the amount`() {
        setContent()
        composeRule.onNodeWithTag("WatchActivityDetailMessage").assertTextEquals(NOTED.message.orEmpty())

        isAmbient = true
        composeRule.onNodeWithTag("WatchActivityDetailMessage").assertDoesNotExist()
        composeRule.onNodeWithTag("WatchActivityDetailAmount", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("WatchActivityDetailStatus").assertIsDisplayed()
    }

    @Test
    fun `the time is written again in the zone the watch moves to`() {
        val before = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            setContent(SHORT)
            val is24Hour = composeRule.activity.is24HourTimeFormat
            composeRule.onNodeWithTag("WatchActivityDetailTime").assertTextEquals(timeIn(ZoneId.of("UTC"), is24Hour))

            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            composeRule.activity.sendBroadcast(
                Intent(Intent.ACTION_TIMEZONE_CHANGED).putExtra(Intent.EXTRA_TIMEZONE, "Asia/Tokyo"),
            )
            shadowOf(Looper.getMainLooper()).idle()

            composeRule.onNodeWithTag("WatchActivityDetailTime")
                .assertTextEquals(timeIn(ZoneId.of("Asia/Tokyo"), is24Hour))
        } finally {
            TimeZone.setDefault(before)
        }
    }

    private fun timeIn(zone: ZoneId, is24Hour: Boolean) =
        uiDateText(SHORT.timestampSecs, UiDateStyle.DATE_TIME, is24Hour, zone = zone)

    private fun assertStatusReached() {
        setContent()
        composeRule.onNodeWithTag("WatchActivityDetailAmount", useUnmergedTree = true).assertIsDisplayed()

        composeRule.onRoot().performTouchInput { swipeUp() }

        composeRule.onNodeWithTag("WatchActivityDetailStatus").assertIsDisplayed()
        composeRule.onNodeWithTag("WatchActivityDetailTime").assertIsDisplayed()
    }

    private fun assertCentered() {
        setContent(SHORT)
        composeRule.waitForIdle()

        val screen = composeRule.onRoot().getUnclippedBoundsInRoot()
        val top = composeRule.onNodeWithTag("WatchActivityDetailAmount", useUnmergedTree = true)
            .getUnclippedBoundsInRoot().top
        val bottom = composeRule.onNodeWithTag("WatchActivityDetailStatus").getUnclippedBoundsInRoot().bottom
        val offset = (top + bottom) / 2 - (screen.top + screen.bottom) / 2
        assertTrue(offset < CENTER_TOLERANCE && -offset < CENTER_TOLERANCE, "content middle is $offset off center")
    }

    private fun setContent(payment: WatchPayment = NOTED) {
        composeRule.setContent {
            WearPreview {
                ActivityDetailContent(payment = payment, unit = BitcoinDisplayUnit.MODERN, isAmbient = isAmbient)
            }
        }
    }
}
