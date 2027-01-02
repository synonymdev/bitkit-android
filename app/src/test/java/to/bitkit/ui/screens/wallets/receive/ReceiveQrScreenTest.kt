package to.bitkit.ui.screens.wallets.receive

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.R
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.repositories.WalletState
import to.bitkit.ui.LocalAppViewModel
import to.bitkit.ui.screens.wallets.usdt.DepositUiState
import to.bitkit.ui.screens.wallets.usdt.UsdtDepositViewModel
import to.bitkit.ui.screens.wallets.usdt.UsdtSendState
import to.bitkit.ui.screens.wallets.usdt.UsdtViewModel
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class ReceiveQrScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `without a way to receive over Lightning the spending and auto tabs are hidden`() {
        setContent(canReceiveWithSpark = false)

        composeRule.onNodeWithTag("Tab-savings").assertExists()
        composeRule.onNodeWithTag("Tab-spending").assertDoesNotExist()
        composeRule.onNodeWithTag("Tab-auto").assertDoesNotExist()
    }

    @Test
    fun `a usable spark wallet shows the spending and auto tabs`() {
        setContent(canReceiveWithSpark = true)

        composeRule.onNodeWithTag("Tab-spending").assertExists()
        composeRule.onNodeWithTag("Tab-auto").assertExists()
    }

    @Test
    fun `the usdt address page offers a request to a contact`() {
        var clicks = 0
        setUsdtContent(showPaymentRequestContacts = true) { clicks++ }

        composeRule.onNodeWithContentDescription(chooseRecipient()).performClick()

        assertEquals(1, clicks)
    }

    @Test
    fun `the usdt address page has no contacts button without a contact to ask`() {
        setUsdtContent(showPaymentRequestContacts = false) {}

        composeRule.onNodeWithContentDescription(chooseRecipient()).assertDoesNotExist()
    }

    private fun chooseRecipient() = ApplicationProvider.getApplicationContext<Context>()
        .getString(R.string.wallet__payment_request_choose_recipient)

    private fun setUsdtContent(showPaymentRequestContacts: Boolean, onClickContacts: () -> Unit) {
        val app = mock<AppViewModel> {
            on { isUsdtEnabled } doReturn MutableStateFlow(true)
            on { currentSheet } doReturn MutableStateFlow(null)
            on { transactionSheet } doReturn MutableStateFlow(NewTransactionSheetDetails.EMPTY)
        }
        val usdt = mock<UsdtViewModel> {
            on { wallet } doReturn MutableStateFlow(UsdtWalletState())
            on { state } doReturn MutableStateFlow(UsdtSendState())
        }
        val deposits = mock<UsdtDepositViewModel> { on { state } doReturn MutableStateFlow(DepositUiState()) }
        composeRule.setContent {
            CompositionLocalProvider(LocalAppViewModel provides app) {
                AppThemeSurface {
                    ReceiveQrScreen(
                        walletState = WalletState(),
                        lightningState = LightningState(nodeLifecycleState = NodeLifecycleState.Running),
                        onClickEditInvoice = {},
                        initialTab = ReceiveTab.USDT,
                        showPaymentRequestContacts = showPaymentRequestContacts,
                        onClickPaymentRequestContacts = onClickContacts,
                        usdtViewModel = usdt,
                        usdtDepositViewModel = deposits,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("UsdtReceiveNetwork").assertExists()
    }

    private fun setContent(canReceiveWithSpark: Boolean) {
        composeRule.setContent {
            AppThemeSurface {
                ReceiveQrScreen(
                    walletState = WalletState(),
                    lightningState = LightningState(nodeLifecycleState = NodeLifecycleState.Running),
                    onClickEditInvoice = {},
                    initialTab = ReceiveTab.SPENDING,
                    canReceiveWithSpark = canReceiveWithSpark,
                )
            }
        }
        composeRule.waitForIdle()
    }
}
