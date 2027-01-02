package to.bitkit.ui.screens.wallets.receive

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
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
import org.robolectric.shadows.ShadowSystemClock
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
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class ReceiveQrScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val isUsdtEnabled = MutableStateFlow(true)
    private val app = mock<AppViewModel> {
        on { isUsdtEnabled } doReturn isUsdtEnabled
        on { currentSheet } doReturn MutableStateFlow(null)
        on { transactionSheet } doReturn MutableStateFlow(NewTransactionSheetDetails.EMPTY)
    }
    private val usdt = mock<UsdtViewModel> {
        on { wallet } doReturn MutableStateFlow(UsdtWalletState())
        on { state } doReturn MutableStateFlow(UsdtSendState())
    }
    private val deposits = mock<UsdtDepositViewModel> { on { state } doReturn MutableStateFlow(DepositUiState()) }

    private lateinit var nav: NavHostController
    private var canUseSpark by mutableStateOf(false)
    private var hardwareWallet by mutableStateOf<String?>(null)
    private val editedTabs = mutableListOf<ReceiveTab>()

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

    @Test
    fun `usdt stays picked over the contacts while spark gets ready`() {
        showInNavigation()
        pick(ReceiveTab.USDT)

        openContactsAndGoBack { canUseSpark = true }

        composeRule.onNodeWithTag("UsdtReceiveNetwork").assertExists()
    }

    @Test
    fun `a picked tab stays over the contacts while another one takes its place`() {
        canUseSpark = true
        showInNavigation()
        pick(ReceiveTab.SAVINGS)

        openContactsAndGoBack { hardwareWallet = "trezor" }

        click("SpecifyInvoiceButton")
        assertEquals(listOf(ReceiveTab.SAVINGS), editedTabs)
    }

    @Test
    fun `the hardware tab stays picked over the contacts without a way to receive over Lightning`() {
        hardwareWallet = "trezor"
        showInNavigation()
        pick(ReceiveTab.HARDWARE)
        assertHardwareTab()

        openContactsAndGoBack()

        assertHardwareTab()
    }

    @Test
    fun `a picked tab that is gone after the contacts gives way to the one the page was opened with`() {
        hardwareWallet = "trezor"
        showInNavigation(initialTab = ReceiveTab.HARDWARE)
        pick(ReceiveTab.USDT)
        composeRule.onNodeWithTag("UsdtReceiveNetwork").assertExists()

        openContactsAndGoBack { isUsdtEnabled.value = false }

        assertHardwareTab()
    }

    /** Only the hardware tab has no details to show until its address is loaded. */
    private fun assertHardwareTab() {
        composeRule.onNodeWithTag("ShowDetails").assertIsNotEnabled()
    }

    private fun pick(tab: ReceiveTab) = click("Tab-${tab.name.lowercase()}")

    private fun click(tag: String) {
        // Past the click debounce, which reads the system clock
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag(tag).performClick()
        composeRule.waitForIdle()
    }

    private fun openContactsAndGoBack(meanwhile: () -> Unit = {}) {
        composeRule.onNodeWithContentDescription(chooseRecipient()).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription(chooseRecipient()).assertDoesNotExist()
        composeRule.runOnUiThread(meanwhile)
        composeRule.waitForIdle()
        composeRule.runOnUiThread { nav.popBackStack() }
        composeRule.waitForIdle()
    }

    private fun showInNavigation(initialTab: ReceiveTab? = null) {
        composeRule.setContent {
            nav = rememberNavController()
            CompositionLocalProvider(LocalAppViewModel provides app) {
                AppThemeSurface {
                    NavHost(nav, startDestination = "receive") {
                        composable("receive") {
                            ReceiveQrScreen(
                                walletState = WalletState(),
                                lightningState = LightningState(nodeLifecycleState = NodeLifecycleState.Running),
                                onClickEditInvoice = { editedTabs += it },
                                initialTab = initialTab,
                                hardwareWalletId = hardwareWallet,
                                canReceiveWithSpark = canUseSpark,
                                showPaymentRequestContacts = true,
                                onClickPaymentRequestContacts = { nav.navigate("contacts") },
                                usdtViewModel = usdt,
                                usdtDepositViewModel = deposits,
                            )
                        }
                        composable("contacts") {}
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun chooseRecipient() = ApplicationProvider.getApplicationContext<Context>()
        .getString(R.string.wallet__payment_request_choose_recipient)

    private fun setUsdtContent(showPaymentRequestContacts: Boolean, onClickContacts: () -> Unit) {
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
