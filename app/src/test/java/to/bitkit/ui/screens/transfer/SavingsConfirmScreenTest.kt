package to.bitkit.ui.screens.transfer

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SavingsConfirmScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the spark fee row shows while the fee is being priced`() {
        setContent(isSparkFeePricing = true, isSparkUnpriced = true)

        composeRule.onNodeWithText("SPARK FEE", substring = true, ignoreCase = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").assertDoesNotExist()
    }

    @Test
    fun `an unpriced spark fee shows the quote error with a retry that prices it again`() {
        var retries = 0
        setContent(isSparkUnpriced = true, onSparkFeeRetry = { retries++ })
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())

        composeRule.onNodeWithText("Bitkit couldn't get the fees", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").performScrollTo().performClick()

        assertEquals(1, retries)
    }

    @Test
    fun `a spark amount too low to withdraw says so without a retry`() {
        setContent(isSparkUnpriced = true, isSparkTooSmall = true)

        composeRule.onNodeWithText("Amount is too low to transfer to savings.").assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").assertDoesNotExist()
    }

    @Test
    fun `a failed quote with channels says spark stays, offers a retry and shows only the channel amount`() {
        var retries = 0
        setContent(
            channelsAmount = 50_000u,
            sparkAmount = 0u,
            isSparkQuoteFailed = true,
            isSparkStaying = true,
            onSparkFeeRetry = { retries++ },
        )
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())

        composeRule.onNodeWithText("Bitkit couldn't get the fees", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkStays").assertExists()
        composeRule.onNodeWithText("stays in your spending balance", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").performScrollTo().performClick()

        assertEquals(1, retries)
    }

    @Test
    fun `channels leave spark out until it is priced, and spark alone waits`() {
        assertEquals(0uL, sparkSatsToMove(12_000uL, null, isSparkTooSmall = false, hasChannels = true))
        assertEquals(12_000uL, sparkSatsToMove(12_000uL, 1_470uL, isSparkTooSmall = false, hasChannels = true))
        assertEquals(12_000uL, sparkSatsToMove(12_000uL, null, isSparkTooSmall = false, hasChannels = false))
        assertEquals(0uL, sparkSatsToMove(500uL, null, isSparkTooSmall = true, hasChannels = false))
    }

    @Test
    fun `channels can be swiped while spark is still being priced`() {
        val swipes = mutableListOf<Pair<ULong, ULong?>>()
        setContent(
            channelsAmount = 50_000u,
            sparkAmount = 0u,
            isSparkStaying = true,
            isSparkPending = true,
            onSwipeConfirm = { sats, fee -> swipes.add(sats to fee) },
        )

        composeRule.onNodeWithTag("SavingsSparkStays").assertExists()
        composeRule.onNodeWithText("ready to move yet", substring = true).assertExists()
        composeRule.onNodeWithText("SPARK FEE", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").assertDoesNotExist()
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(15) { moveBy(Offset(x = 21.dp.toPx(), y = 0f)) }
            up()
        }
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.waitForIdle()

        assertEquals(listOf<Pair<ULong, ULong?>>(0uL to null), swipes)
    }

    private fun setContent(
        channelsAmount: ULong = 0u,
        sparkAmount: ULong = 12_000u,
        isSparkFeePricing: Boolean = false,
        isSparkQuoteFailed: Boolean = false,
        isSparkStaying: Boolean = false,
        isSparkPending: Boolean = false,
        isSparkUnpriced: Boolean = false,
        isSparkTooSmall: Boolean = false,
        onSparkFeeRetry: () -> Unit = {},
        onSwipeConfirm: (ULong, ULong?) -> Boolean = { _, _ -> true },
    ) {
        composeRule.setContent {
            AppThemeSurface {
                SavingsConfirmContent(
                    channelsAmount = channelsAmount,
                    sparkAmount = sparkAmount,
                    sparkFeeSats = null,
                    isSparkFeePricing = isSparkFeePricing,
                    isSparkUnpriced = isSparkUnpriced,
                    isSparkQuoteFailed = isSparkQuoteFailed,
                    isSparkStaying = isSparkStaying,
                    isSparkPending = isSparkPending,
                    isSparkTooSmall = isSparkTooSmall,
                    onSparkFeeRetry = onSparkFeeRetry,
                    onSwipeConfirm = onSwipeConfirm,
                )
            }
        }
    }
}
