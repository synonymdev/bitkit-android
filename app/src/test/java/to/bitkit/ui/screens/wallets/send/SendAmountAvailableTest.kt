package to.bitkit.ui.screens.wallets.send

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.models.NodeLifecycleState
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.previewAmountInputViewModel
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendAmountAvailableTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val hardwareState = SendUiState(
        payMethod = SendMethod.ONCHAIN,
        hardwareWalletId = "jade:test",
        hardwareAvailableSats = 46_400uL,
    )

    private fun clicksOnAvailable(uiState: SendUiState): List<Long> {
        val clicks = mutableListOf<Long>()
        composeRule.setContent {
            AppThemeSurface {
                SendAmountContent(
                    nodeLifecycleState = NodeLifecycleState.Running,
                    uiState = uiState,
                    amountInputViewModel = previewAmountInputViewModel(),
                    onClickMax = { clicks += it },
                )
            }
        }
        // Clicks within the debounce window after first composition are dropped.
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag("AvailableAmount").performClick()
        return clicks
    }

    @Test
    fun `available picks the hardware maximum`() {
        assertEquals(listOf(46_400L), clicksOnAvailable(hardwareState))
    }

    @Test
    fun `available does nothing while a hardware source loads`() {
        assertEquals(emptyList(), clicksOnAvailable(hardwareState.copy(isFundingSourceLoading = true)))
    }
}
