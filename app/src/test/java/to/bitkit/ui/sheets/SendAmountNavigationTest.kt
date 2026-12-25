package to.bitkit.ui.sheets

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.BalanceState
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.AmountInputHandler
import to.bitkit.repositories.CurrencyState
import to.bitkit.ui.navigateTo
import to.bitkit.ui.screens.wallets.send.SendAmountScreen
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AmountInputViewModel
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendUiState
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendAmountNavigationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var navController: NavHostController
    private var send by mutableStateOf(SendUiState())

    private val input: AmountInputViewModel
        get() {
            val amount = requireNotNull(navController.currentBackStackEntry)
            return ViewModelProvider(amount)[AmountInputViewModel::class.java]
        }

    @Test
    fun `another payment opens the amount with its own or none`() {
        setContent()
        for (isReviewed in listOf(false, true)) {
            for (ownSats in listOf(0L, 5_000L)) {
                enterAmount()
                if (isReviewed) onUiThread { navigateTo(SendRoute.Confirm) }

                onUiThread { send = SendUiState(session = send.session + 1) }
                onUiThread { send = send.copy(amount = ownSats.toULong()) }
                onUiThread { navigateToSendAmount(SendRoute.Recipient) }

                assertAmount(ownSats, "reviewed: $isReviewed, own amount: $ownSats")
            }
        }
    }

    @Test
    fun `another payment replaces the amount that Send was opened on`() {
        setContent(start = SendRoute.Amount)
        onUiThread { input.setSats(2_000L, CurrencyState()) }
        assertAmount(2_000L, "entered", isStart = true)

        onUiThread { send = SendUiState(session = send.session + 1) }
        onUiThread { navigateToSendAmount(SendRoute.Amount) }

        assertAmount(0L, "another payment", isStart = true)
    }

    @Test
    fun `going back to the amount of the same payment keeps it`() {
        setContent()
        enterAmount()

        onUiThread { navigateTo(SendRoute.Confirm) }
        onUiThread { popBackStack() }
        assertAmount(2_000L, "back")

        onUiThread { navigateTo(SendRoute.Confirm) }
        onUiThread { returnToSendAmount(SendRoute.Recipient) }
        assertAmount(2_000L, "another amount needed")
    }

    private fun setContent(start: SendRoute = SendRoute.Recipient) {
        composeRule.setContent {
            AppThemeSurface {
                navController = rememberNavController()
                NavHost(navController, start) {
                    composable<SendRoute.Recipient> {}
                    composable<SendRoute.Amount> {
                        SendAmountScreen(
                            uiState = send,
                            nodeLifecycleState = NodeLifecycleState.Running,
                            canGoBack = true,
                            onBack = {},
                            onEvent = { if (it is SendEvent.AmountChange) send = send.copy(amount = it.amount) },
                            balances = BalanceState(maxSendOnchainSats = 100_000u),
                            amountInputViewModel = viewModel { AmountInputViewModel(AmountInputHandler.stub()) },
                        )
                    }
                    composable<SendRoute.Confirm> {}
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun enterAmount() {
        onUiThread { navigateToSendAmount(SendRoute.Recipient) }
        onUiThread { input.setSats(2_000L, CurrencyState()) }
        assertAmount(2_000L, "entered")
    }

    private fun onUiThread(action: NavHostController.() -> Unit) {
        composeRule.runOnUiThread { navController.action() }
        composeRule.waitForIdle()
    }

    private fun assertAmount(sats: Long, message: String, isStart: Boolean = false) {
        assertTrue(navController.currentDestination?.hasRoute<SendRoute.Amount>() == true, message)
        assertEquals(sats.toULong(), send.amount, message)
        assertEquals(sats, input.uiState.value.sats, message)
        val lower = navController.previousBackStackEntry?.destination
        assertEquals(!isStart, lower?.hasRoute<SendRoute.Recipient>() == true, message)
    }
}
