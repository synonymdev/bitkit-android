package to.bitkit.ui.screens.transfer

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.R
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class FundingScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `hardware row opens the hardware transfer once spark is ready`() {
        var clicks = 0
        composeRule.setContent {
            AppThemeSurface { FundingScreen(canFundWithSpark = true, onHardware = { clicks++ }) }
        }
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())

        composeRule.onNodeWithTag("FundHardware").performScrollTo().assertIsEnabled().performClick()

        assertEquals(1, clicks)
    }

    @Test
    fun `hardware row stays disabled while spark is not ready`() {
        var clicks = 0
        composeRule.setContent {
            AppThemeSurface { FundingScreen(canFundWithSpark = false, onHardware = { clicks++ }) }
        }
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())

        composeRule.onNodeWithTag("FundHardware").performScrollTo().assertIsNotEnabled().performClick()

        assertEquals(0, clicks)
    }

    @Test
    fun `on-chain funding rows stay disabled when spark watches another chain`() {
        composeRule.setContent {
            AppThemeSurface { FundingScreen(canFundWithSpark = true, canFundOnChain = false) }
        }

        composeRule.onNodeWithTag("FundTransfer").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("FundHardware").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("FundReceive").performScrollTo().assertIsEnabled()
    }

    @Test
    fun `savings that look empty because they are not ready show no advice to fund the wallet`() {
        var isWaiting by mutableStateOf(true)
        composeRule.setContent {
            AppThemeSurface { FundingScreen(canFundWithSpark = true, onSavingsEmpty = { isWaiting }) }
        }
        val advice = ApplicationProvider.getApplicationContext<Context>().getString(R.string.lightning__no_funds__title)

        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag("FundTransfer").performScrollTo().performClick()
        composeRule.onAllNodesWithText(advice).assertCountEquals(0)

        isWaiting = false
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag("FundTransfer").performClick()
        composeRule.onNodeWithText(advice).assertExists()
    }

    @Test
    fun `spark lists savings, hardware and other wallet in that order`() {
        composeRule.setContent {
            AppThemeSurface { FundingScreen(canFundWithSpark = true) }
        }

        val tops = listOf("FundTransfer", "FundHardware", "FundReceive")
            .map { composeRule.onNodeWithTag(it).getUnclippedBoundsInRoot().top }

        assertTrue(tops.zipWithNext().all { (above, below) -> above < below }, "tops are $tops")
    }

    @Test
    fun `learn more shows only while spark is not ready`() {
        var isSparkReady by mutableStateOf(true)
        composeRule.setContent {
            AppThemeSurface { FundingScreen(canFundWithSpark = isSparkReady) }
        }

        composeRule.onNodeWithTag("FundLearnMore").assertDoesNotExist()

        isSparkReady = false

        composeRule.onNodeWithTag("FundLearnMore").assertExists()
    }
}
