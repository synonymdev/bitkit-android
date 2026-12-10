package to.bitkit.ui.screens.wallets.send

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.NodeLifecycleState
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.previewAmountInputViewModel
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendAmountBackTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `system back resets the amount before leaving`() {
        val calls = mutableListOf<String>()
        composeRule.setContent {
            AppThemeSurface {
                SendAmountScreen(
                    uiState = SendUiState(payMethod = SendMethod.ONCHAIN, hardwareWalletId = "jade:test"),
                    nodeLifecycleState = NodeLifecycleState.Running,
                    canGoBack = true,
                    onBack = { calls += "back" },
                    onEvent = { if (it == SendEvent.AmountReset) calls += "reset" },
                    amountInputViewModel = previewAmountInputViewModel(),
                )
            }
        }

        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()

        assertEquals(listOf("reset", "back"), calls)
    }

    @Test
    fun `system back is not taken when amount cannot go back`() {
        val calls = mutableListOf<String>()
        composeRule.setContent {
            AppThemeSurface {
                SendAmountScreen(
                    uiState = SendUiState(payMethod = SendMethod.ONCHAIN),
                    nodeLifecycleState = NodeLifecycleState.Running,
                    canGoBack = false,
                    onBack = { calls += "back" },
                    onEvent = { if (it == SendEvent.AmountReset) calls += "reset" },
                    amountInputViewModel = previewAmountInputViewModel(),
                )
            }
        }

        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()

        assertTrue(calls.isEmpty())
    }
}
