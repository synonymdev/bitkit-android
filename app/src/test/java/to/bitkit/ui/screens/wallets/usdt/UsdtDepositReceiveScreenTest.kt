package to.bitkit.ui.screens.wallets.usdt

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.synonym.bitkitcore.UsdtDepositAddress
import com.synonym.bitkitcore.UsdtDepositNetwork
import com.synonym.bitkitcore.usdtFormatAmount
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.repositories.UsdtDepositRepo
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.ui.screens.wallets.receive.ReceiveTab
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class UsdtDepositReceiveScreenTest {
    companion object {
        private const val AMOUNT = 5_000_000uL
        private const val RECEIVE_URI = "ethereum:0xusdt@42161/transfer?address=0xabc"
        private const val QR_WAIT_MS = 10_000L
    }

    @get:Rule
    val composeRule = createComposeRule()

    private val repo = mock<UsdtDepositRepo>()
    private val viewModel = mock<UsdtViewModel> {
        on { wallet } doReturn MutableStateFlow(UsdtWalletState(address = "0xabc", receiveUri = RECEIVE_URI))
        on { state } doReturn MutableStateFlow(UsdtSendState())
    }

    @Test
    fun `the amount of the receive page stays when the user comes back to it`() = show { tester, _ ->
        click("SpecifyInvoiceButton")
        click("N5")
        click("UsdtDepositCreate")
        awaitQr("$RECEIVE_URI&uint256=$AMOUNT")

        tester.emulateSavedInstanceStateRestore()

        awaitQr("$RECEIVE_URI&uint256=$AMOUNT")
    }

    @Test
    fun `the fees of a deposit address open once, and again for the next one`() = show { tester, deposits ->
        deposits.prepareAddress()
        click("UsdtReceiveFeesContinue")
        composeRule.onNodeWithTag("UsdtReceiveFeesContinue").assertDoesNotExist()

        tester.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("UsdtReceiveFeesContinue").assertDoesNotExist()
        composeRule.onNodeWithTag("UsdtReceiveNetwork").assertIsDisplayed()

        deposits.prepareAddress()
        composeRule.onNodeWithTag("UsdtReceiveFeesContinue").assertIsDisplayed()
    }

    private fun click(tag: String) {
        // Past the click debounce, which reads the system clock
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag(tag).performClick()
        composeRule.waitForIdle()
    }

    private fun UsdtDepositViewModel.prepareAddress() {
        composeRule.runOnUiThread { selectNetwork(UsdtDepositNetwork.POLYGON) }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { prepare("5") }
        composeRule.waitForIdle()
    }

    private fun awaitQr(uri: String) = composeRule.waitUntil(QR_WAIT_MS) {
        composeRule.onAllNodesWithContentDescription(uri, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun show(block: (StateRestorationTester, UsdtDepositViewModel) -> Unit) {
        val address = UsdtDepositAddress(
            network = UsdtDepositNetwork.POLYGON,
            address = "0xdeposit",
            recipient = "0xabc",
            amount = AMOUNT,
            estimatedReceived = AMOUNT,
            minUsdCents = "100",
            maxUsdCents = "1000000",
            slippageBps = 50u,
            uri = "ethereum:0xdeposit",
        )
        whenever { repo.depositNetworks() }
            .thenReturn(Result.success(persistentListOf(UsdtDepositNetwork.POLYGON)))
        whenever { repo.prepareDeposit(any(), any()) }.thenReturn(Result.success(address))
        mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<String> { usdtFormatAmount(AMOUNT) }.thenReturn("5.00")
            // Kept over the contacts as the page's entry keeps it.
            val deposits = UsdtDepositViewModel(repo)
            val tester = StateRestorationTester(composeRule)
            tester.setContent {
                AppThemeSurface {
                    Column {
                        UsdtDepositReceiveScreen(
                            viewModel = viewModel,
                            tabs = persistentListOf(ReceiveTab.USDT),
                            onSelectTab = {},
                            onBack = {},
                            onBlockingChange = {},
                            deposits = deposits,
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            block(tester, deposits)
        }
    }
}
