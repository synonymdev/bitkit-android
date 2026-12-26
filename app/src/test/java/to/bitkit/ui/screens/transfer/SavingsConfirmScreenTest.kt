package to.bitkit.ui.screens.transfer

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.hasProgressBarRangeInfo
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SavingsConfirmScreenTest {
    private companion object {
        const val SPARK_SATS = 12_000uL
        const val SPARK_FEE = 1_470uL
    }

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the spark fee row shows while the fee is being priced`() {
        setContent(state(hasChannels = false, isPricing = true))

        composeRule.onNodeWithText("SPARK FEE", substring = true, ignoreCase = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").assertDoesNotExist()
    }

    @Test
    fun `an unpriced spark fee shows the quote error with a retry that prices it again`() {
        var retries = 0
        setContent(state(hasChannels = false, hasQuoteFailed = true), onSparkFeeRetry = { retries++ })
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())

        composeRule.onNodeWithText("Bitkit couldn't get the fees", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").performScrollTo().performClick()

        assertEquals(1, retries)
    }

    @Test
    fun `a spark amount too low to withdraw says so without a retry`() {
        setContent(state(hasChannels = false, isSparkTooSmall = true))

        composeRule.onNodeWithText("Amount is too low to transfer to savings.").assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").assertDoesNotExist()
    }

    @Test
    fun `a failed quote with channels says spark stays, offers a retry and shows only the channel amount`() {
        var retries = 0
        setContent(state(hasQuoteFailed = true), onSparkFeeRetry = { retries++ })
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())

        composeRule.onNodeWithText("Bitkit couldn't get the fees", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkStays").assertExists()
        composeRule.onNodeWithText("stays in your spending balance", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").performScrollTo().performClick()

        assertEquals(1, retries)
    }

    @Test
    fun `channels can be swiped alone while spark is priced, and spark alone waits for its fee`() {
        val pending = state(isPricing = true)
        assertEquals(0uL, pending.sparkAmount)
        assertFalse(pending.isSparkFeePricing, "the swipe spins for spark's quote")
        assertFalse(pending.isSparkUnpriced, "the channels waited for spark")
        assertTrue(pending.isSparkStaying && pending.isSparkPending)

        val priced = state(sparkFeeSats = SPARK_FEE)
        assertEquals(SPARK_SATS, priced.sparkAmount)
        assertFalse(priced.isSparkUnpriced || priced.isSparkStaying)

        val sparkAlone = state(hasChannels = false, isPricing = true)
        assertEquals(SPARK_SATS, sparkAlone.sparkAmount)
        assertTrue(sparkAlone.isSparkFeePricing && sparkAlone.isSparkUnpriced)

        assertEquals(0uL, state(isSparkTooSmall = true).sparkAmount)
    }

    @Test
    fun `a quote that lands after the swipe changes nothing on the screen`() {
        val uiState = mutableStateOf(state(isPricing = true))
        val swipes = mutableListOf<Pair<ULong, ULong?>>()
        setContent(uiState, onSwipeConfirm = { sats, fee -> swipes.add(sats to fee) })
        composeRule.onNodeWithText("ready to move yet", substring = true).assertExists()

        composeRule.mainClock.autoAdvance = false
        drag(steps = 15)
        release()
        var frames = 0
        while (!isSwipeSpinning() && frames++ < 200) composeRule.mainClock.advanceTimeByFrame()
        assertEquals(emptyList(), swipes, "committed before the quote landed")
        uiState.value = state(sparkFeeSats = SPARK_FEE)
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("SavingsSparkStays").assertExists()
        composeRule.onNodeWithText("SPARK FEE", substring = true, ignoreCase = true).assertDoesNotExist()

        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertEquals(listOf<Pair<ULong, ULong?>>(0uL to null), swipes)
        composeRule.onNodeWithTag("SavingsSparkStays").assertExists()
    }

    @Test
    fun `a drag under way when spark joins the transfer starts over`() {
        val uiState = mutableStateOf(state(isPricing = true))
        val swipes = mutableListOf<Pair<ULong, ULong?>>()
        setContent(uiState, onSwipeConfirm = { sats, fee -> swipes.add(sats to fee) })

        drag(steps = 15)
        composeRule.waitForIdle()
        uiState.value = state(sparkFeeSats = SPARK_FEE)
        composeRule.waitForIdle()
        release()
        composeRule.waitForIdle()
        assertEquals(emptyList(), swipes, "a swipe approved a fee shown after it began")

        drag(steps = 15)
        release()
        composeRule.waitForIdle()
        assertEquals(listOf<Pair<ULong, ULong?>>(SPARK_SATS to SPARK_FEE), swipes)
    }

    @Test
    fun `the swipe waits while another transfer runs`() {
        val uiState = mutableStateOf(state(sparkFeeSats = SPARK_FEE).copy(isTransferRunning = true))
        val swipes = mutableListOf<Pair<ULong, ULong?>>()
        setContent(uiState, onSwipeConfirm = { sats, fee -> swipes.add(sats to fee) })
        composeRule.mainClock.autoAdvance = false

        drag(steps = 15)
        release()
        composeRule.mainClock.advanceTimeBy(1_000)

        assertTrue(isSwipeSpinning())
        assertEquals(emptyList(), swipes)
    }

    private fun isSwipeSpinning() = composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
        .fetchSemanticsNodes().isNotEmpty()

    private fun drag(steps: Int) = composeRule.onNodeWithTag("GRAB").performTouchInput {
        down(center)
        repeat(steps) { moveBy(Offset(x = 21.dp.toPx(), y = 0f)) }
    }

    private fun release() = composeRule.onNodeWithTag("GRAB").performTouchInput { up() }

    private fun state(
        hasChannels: Boolean = true,
        sparkFeeSats: ULong? = null,
        isSparkTooSmall: Boolean = false,
        isPricing: Boolean = false,
        hasQuoteFailed: Boolean = false,
    ) = savingsConfirmUiState(
        channelsAmount = if (hasChannels) 50_000uL else 0uL,
        hasChannels = hasChannels,
        sparkSats = SPARK_SATS,
        sparkFeeSats = sparkFeeSats,
        isSparkTooSmall = isSparkTooSmall,
        isPricing = isPricing,
        hasQuoteFailed = hasQuoteFailed,
    )

    private fun setContent(
        uiState: SavingsConfirmUiState,
        onSparkFeeRetry: () -> Unit = {},
    ) = setContent(mutableStateOf(uiState), onSparkFeeRetry)

    private fun setContent(
        uiState: State<SavingsConfirmUiState>,
        onSparkFeeRetry: () -> Unit = {},
        onSwipeConfirm: (ULong, ULong?) -> Boolean = { _, _ -> true },
    ) {
        composeRule.setContent {
            AppThemeSurface {
                SavingsConfirmContent(
                    uiState = uiState.value,
                    onSparkFeeRetry = onSparkFeeRetry,
                    onSwipeConfirm = onSwipeConfirm,
                )
            }
        }
    }
}
