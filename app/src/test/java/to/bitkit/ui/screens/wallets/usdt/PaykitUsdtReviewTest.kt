package to.bitkit.ui.screens.wallets.usdt

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.data.SettingsData
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.SendUiState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PaykitUsdtReviewTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a request that no longer takes usdt asks for no other quote while its review closes`() {
        val state = MutableStateFlow(UsdtSendState(busy = true))
        val viewModel = mock<UsdtViewModel>()
        whenever(viewModel.wallet).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever(viewModel.settings).thenReturn(MutableStateFlow(SettingsData()))
        whenever(viewModel.state).thenReturn(state)
        var uiState by mutableStateOf(
            SendUiState(isPaymentRequest = true, paykitUsesUsdt = true, paykitAmount = "5", usdtRecipient = "0xabc"),
        )
        composeRule.setContent {
            AppThemeSurface {
                PaykitUsdtReview(
                    uiState = uiState,
                    app = mock(),
                    onBack = {},
                    onDone = {},
                    onLockChange = {},
                    viewModel = viewModel,
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.runOnUiThread {
            uiState = uiState.copy(paykitUsesUsdt = false, usdtRecipient = null)
            state.value = UsdtSendState()
        }
        composeRule.waitForIdle()

        verify(viewModel, never()).quote(any(), any(), any(), any(), any())
    }

    @Test
    fun `the result shows once the payment was submitted, until the review closes`() {
        val state = MutableStateFlow(UsdtSendState(busy = true))
        val viewModel = mock<UsdtViewModel>()
        whenever(viewModel.wallet).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever(viewModel.settings).thenReturn(MutableStateFlow(SettingsData()))
        whenever(viewModel.state).thenReturn(state)
        val app = mock<AppViewModel>()
        var isShown by mutableStateOf(true)
        composeRule.setContent {
            AppThemeSurface {
                if (isShown) {
                    PaykitUsdtReview(
                        uiState = SendUiState(paykitUsesUsdt = true, paykitAmount = "5", usdtRecipient = "0xabc"),
                        app = app,
                        onBack = {},
                        onDone = {},
                        onLockChange = {},
                        viewModel = viewModel,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        verify(app, never()).onPaymentResultShown(true)

        composeRule.runOnUiThread { state.value = UsdtSendState(submitted = true) }
        composeRule.waitForIdle()
        val order = inOrder(app)
        order.verify(app).onPaymentResultShown(true)

        composeRule.runOnUiThread { isShown = false }
        composeRule.waitForIdle()
        order.verify(app).onPaymentResultShown(false)
    }
}
