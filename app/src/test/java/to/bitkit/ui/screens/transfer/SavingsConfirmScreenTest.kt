package to.bitkit.ui.screens.transfer

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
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
        setContent(state(isPricing = true))

        composeRule.onNodeWithText("SPARK FEE", substring = true, ignoreCase = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").assertDoesNotExist()
    }

    @Test
    fun `an unpriced spark fee shows the quote error with a retry that prices it again`() {
        var retries = 0
        setContent(state(), onSparkFeeRetry = { retries++ })
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())

        composeRule.onNodeWithText("Bitkit couldn't get the fees", substring = true).assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").performScrollTo().performClick()

        assertEquals(1, retries)
    }

    @Test
    fun `a spark amount too low to withdraw says so without a retry`() {
        setContent(state(isSparkTooSmall = true))

        composeRule.onNodeWithText("Amount is too low to transfer to savings.").assertExists()
        composeRule.onNodeWithTag("SavingsSparkFeeRetry").assertDoesNotExist()
    }

    @Test
    fun `the transfer waits for its fee`() {
        val pending = state(isPricing = true)
        assertEquals(SPARK_SATS, pending.sparkAmount)
        assertTrue(pending.isSparkFeePricing && pending.isSparkUnpriced)

        val priced = state(sparkFeeSats = SPARK_FEE)
        assertEquals(SPARK_SATS, priced.sparkAmount)
        assertFalse(priced.isSparkFeePricing || priced.isSparkUnpriced || priced.isNothingToMove)

        val tooSmall = state(isSparkTooSmall = true)
        assertEquals(0uL, tooSmall.sparkAmount)
        assertTrue(tooSmall.isNothingToMove)
    }

    @Test
    fun `a quote that lands after the swipe changes nothing on the screen`() {
        val uiState = mutableStateOf(state(sparkFeeSats = SPARK_FEE))
        val swipes = mutableListOf<Pair<ULong, ULong?>>()
        setContent(uiState) { sats, fee ->
            swipes.add(sats to fee)
            swipes.size > 1
        }

        // The first commit is refused, and shows how long a swipe takes from its release to its commit.
        composeRule.mainClock.autoAdvance = false
        drag(steps = 15)
        release()
        var framesToCommit = 0
        while (swipes.isEmpty() && framesToCommit < 200) {
            composeRule.mainClock.advanceTimeByFrame()
            framesToCommit++
        }
        assertEquals(1, swipes.size)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        // The quote lands after the second swipe was accepted, within the 300 ms before its commit.
        composeRule.mainClock.autoAdvance = false
        drag(steps = 15)
        release()
        repeat(framesToCommit - 8) { composeRule.mainClock.advanceTimeByFrame() }
        assertEquals(1, swipes.size, "committed before the quote landed")
        uiState.value = state(isSparkTooSmall = true)
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("Amount is too low to transfer to savings.").assertDoesNotExist()

        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertEquals(listOf<Pair<ULong, ULong?>>(SPARK_SATS to SPARK_FEE, SPARK_SATS to SPARK_FEE), swipes)
        composeRule.onNodeWithText("Amount is too low to transfer to savings.").assertDoesNotExist()
    }

    @Test
    fun `a drag under way when the fee changes starts over`() {
        val uiState = mutableStateOf(state(sparkFeeSats = SPARK_FEE - 1uL))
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

    private fun drag(steps: Int) = composeRule.onNodeWithTag("GRAB").performTouchInput {
        down(center)
        repeat(steps) { moveBy(Offset(x = 21.dp.toPx(), y = 0f)) }
    }

    private fun release() = composeRule.onNodeWithTag("GRAB").performTouchInput { up() }

    private fun state(
        sparkFeeSats: ULong? = null,
        isSparkTooSmall: Boolean = false,
        isPricing: Boolean = false,
    ) = savingsConfirmUiState(
        sparkSats = SPARK_SATS,
        sparkFeeSats = sparkFeeSats,
        isSparkTooSmall = isSparkTooSmall,
        isPricing = isPricing,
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
