package to.bitkit.ui.screens.wallets.receive

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.NodeLifecycleState
import to.bitkit.onchain.OnchainAddressWait
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.WalletState
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals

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
    fun `savings without an address say what they wait for and offer a retry when it failed`() {
        var wait by mutableStateOf(OnchainAddressWait.LOADING)
        var retries = 0
        composeRule.mainClock.autoAdvance = false
        setContent(false, ReceiveTab.SAVINGS, WalletState(), { wait }, { retries++ })
        composeRule.mainClock.advanceTimeBy(500)

        // The pager draws the page beside it too
        composeRule.onAllNodesWithTag("ReceiveOnchainLoading")[1].assertExists()
        composeRule.onNodeWithTag("ShowDetails").assertIsNotEnabled()
        composeRule.onAllNodesWithTag("ReceiveInvoiceRetry").assertCountEquals(0)

        wait = OnchainAddressWait.FAILED
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.onAllNodesWithTag("ReceiveOnchainLoading").assertCountEquals(0)
        composeRule.onAllNodesWithTag("ReceiveInvoiceRetry")[1].performClick()
        composeRule.mainClock.advanceTimeBy(500)
        assertEquals(1, retries)
    }

    @Test
    fun `the address is reported for as long as it is on the screen`() {
        val shown = mutableListOf<String>()
        var address by mutableStateOf("")
        composeRule.setContent {
            AppThemeSurface {
                ReceiveQrScreen(
                    walletState = WalletState(onchainAddress = address),
                    lightningState = LightningState(),
                    onClickEditInvoice = {},
                    onShowOnchainAddress = { shown += it },
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(emptyList(), shown)

        address = "bc1qshown"
        composeRule.waitForIdle()
        assertEquals(listOf("bc1qshown"), shown)
    }

    private fun setContent(
        canReceiveWithSpark: Boolean,
        tab: ReceiveTab = ReceiveTab.SPENDING,
        walletState: WalletState = WalletState(),
        addressWait: () -> OnchainAddressWait = { OnchainAddressWait.NONE },
        onRetry: () -> Unit = {},
    ) {
        composeRule.setContent {
            AppThemeSurface {
                ReceiveQrScreen(
                    walletState = walletState,
                    lightningState = LightningState(nodeLifecycleState = NodeLifecycleState.Running),
                    onClickEditInvoice = {},
                    initialTab = tab,
                    canReceiveWithSpark = canReceiveWithSpark,
                    addressWait = addressWait(),
                    onRetryOnchainAddress = onRetry,
                )
            }
        }
        if (composeRule.mainClock.autoAdvance) composeRule.waitForIdle()
    }
}
