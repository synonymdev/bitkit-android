package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.AmountInputHandler
import to.bitkit.repositories.CurrencyState
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AmountInputViewModel
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import kotlin.test.assertEquals

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendAmountKeypadTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a balance picked again without an amount starts the keypad anew`() {
        val input = AmountInputViewModel(AmountInputHandler.stub())
        val currencies = CurrencyState()
        var state by mutableStateOf(SendUiState(payMethod = SendMethod.ONCHAIN, amount = 20_000uL))
        composeRule.setContent {
            AppThemeSurface {
                SendAmountScreen(
                    uiState = state,
                    nodeLifecycleState = NodeLifecycleState.Running,
                    canGoBack = true,
                    onBack = {},
                    onEvent = {},
                    currencies = currencies,
                    amountInputViewModel = input,
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(20_000L, input.uiState.value.sats)

        composeRule.runOnUiThread { state = state.copy(payMethod = SendMethod.LIGHTNING, amount = 0uL) }
        composeRule.waitForIdle()
        assertEquals("" to 0L, input.uiState.value.let { it.text to it.sats })

        composeRule.runOnUiThread { input.handleNumberPadInput("2", currencies) }
        assertEquals(2L, input.uiState.value.sats)
    }
}
