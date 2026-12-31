package to.bitkit.ui.sheets

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.test.core.app.ApplicationProvider
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.SparkState
import to.bitkit.ui.navigateTo
import to.bitkit.ui.screens.wallets.send.HwSendViewModel
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.SavingsWait
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.WalletViewModel
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendSheetNavigationTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val wallet = mock<WalletViewModel> {
        on { lightningState } doReturn MutableStateFlow(LightningState())
        on { sparkState } doReturn MutableStateFlow(SparkState())
        on { isRetryingLightningPayment } doReturn MutableStateFlow(false)
    }
    private val hardware = mock<HwSendViewModel> { on { results } doReturn emptyFlow() }

    private fun appViewModel(savingsWait: MutableStateFlow<SavingsWait> = MutableStateFlow(SavingsWait.NONE)) =
        mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
            on { sendUiState } doReturn MutableStateFlow(SendUiState())
            on { hasSavingsHistory } doReturn MutableStateFlow(true)
            on { isSendWaitingForNode } doReturn MutableStateFlow(false)
            on { this.savingsWait } doReturn savingsWait
            on { isSendSwipeRunning } doReturn MutableStateFlow(false)
            on { isRetryingInitialSubscriptionPayment } doReturn MutableStateFlow(false)
            on { pubkyContacts } doReturn MutableStateFlow(emptyList())
            on { resolvedHardwarePayments } doReturn MutableStateFlow(persistentMapOf())
            on { sendEffect } doReturn MutableSharedFlow()
        }

    @Test
    fun `back from a withdrawal with nothing before it closes the sheet`() {
        val app = appViewModel()
        composeRule.setContent {
            AppThemeSurface { SendSheet(app, wallet, hardware, startDestination = SendRoute.WithdrawConfirm) }
        }
        composeRule.waitForIdle()

        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag("NavigationBack").performClick()
        composeRule.waitForIdle()

        verify(app).hideSheet()
    }

    @Test
    fun `a link that waits for savings shows its wait over the result of an earlier payment`() {
        val savingsWait = MutableStateFlow(SavingsWait.NONE)
        val app = appViewModel(savingsWait)
        composeRule.setContent {
            AppThemeSurface { SendSheet(app, wallet, hardware, startDestination = SendRoute.Error()) }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("SavingsWait").assertDoesNotExist()

        // Its picture moves without an end
        composeRule.mainClock.autoAdvance = false
        savingsWait.value = SavingsWait.LONG
        composeRule.mainClock.advanceTimeBy(1_000)

        composeRule.onNodeWithTag("SavingsWait").assertIsDisplayed()
    }

    @Test
    fun `payment results stay visible after a stopped-node Spark payment reduces the balance`() {
        val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = SendRoute.Confirm) {
                composable<SendRoute.Confirm> {}
                composable<SendRoute.Pending> {}
                composable<SendRoute.Success> {}
                composable<SendRoute.Error> {}
            }
        }
        var spark = SparkState(isSupported = true, isReady = true, balanceSats = 100_000uL)
        fun waiting() = waitsForNode(
            isNodeRunning = false,
            hasAnyChannels = true,
            hasUsableChannels = false,
            sparkCanPay = sparkCanPayInvoice(SendMethod.LIGHTNING, 60_000uL, spark),
            destination = navController.currentDestination,
        )

        assertFalse(waiting())
        spark = spark.copy(balanceSats = 39_758uL)
        assertTrue(waiting())
        val results = listOf(
            SendRoute.Pending(paymentHash = "payment", amount = 60_000, walletId = "wallet0"),
            SendRoute.Success,
            SendRoute.Error(),
        )
        for (result in results) {
            navController.navigateTo(result)
            assertFalse(waiting())
            assertTrue(navController.popBackStack())
            assertTrue(waiting())
        }
    }

    @Test
    fun `recovery pin holds review only until returning to pending`() {
        val pending = SendRoute.Pending(paymentHash = "payment", amount = 1000, walletId = "wallet0")
        val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = pending) {
                composable<SendRoute.Pending> {}
                composable<SendRoute.Confirm> {}
                composable<SendRoute.PinCheck> {}
                composable<SendRoute.RecoveryPinCheck> {}
                composable<SendRoute.HardwareSign> {}
            }
        }
        val reviewRoutes = listOf(
            SendRoute.RecoveryPinCheck,
            SendRoute.Confirm,
            SendRoute.PinCheck,
            SendRoute.HardwareSign(0L),
        )
        for (route in reviewRoutes) {
            assertFalse(requireNotNull(navController.currentDestination).isPaymentReview())
            navController.navigateTo(route)
            assertTrue(requireNotNull(navController.currentDestination).isPaymentReview())
            assertTrue(navController.popBackStack())
            assertFalse(requireNotNull(navController.currentDestination).isPaymentReview())
        }
    }

    @Test
    fun `pending clears earlier send screens after prepared amount review`() {
        for (start in listOf(SendRoute.Confirm, SendRoute.ContactSelect, SendRoute.Amount)) {
            val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = start) {
                    composable<SendRoute.Confirm> {}
                    composable<SendRoute.ContactSelect> {}
                    composable<SendRoute.Amount> {}
                    composable<SendRoute.Pending> {}
                }
            }
            navController.navigateToSendAmount(start)
            navController.navigateTo(SendRoute.Confirm)
            navController.navigateToSendPending(
                SendRoute.Pending(paymentHash = "payment", amount = 1000, walletId = "wallet0")
            )
            assertNull(navController.previousBackStackEntry)
            navController.popBackStack()
            assertNull(navController.currentDestination)
        }
    }

    @Test
    fun `amount review discards confirmations while contact payments retain their previous screen`() {
        for (start in listOf(SendRoute.Confirm, SendRoute.Amount, SendRoute.ContactSelect)) {
            val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = start) {
                    composable<SendRoute.Confirm> {}
                    composable<SendRoute.ContactSelect> {}
                    composable<SendRoute.Amount> {}
                    composable<SendRoute.UsdtReview> {}
                }
            }
            navController.navigateToSendAmount(start)
            navController.navigateOverSendApproval(SendRoute.UsdtReview)
            assertTrue(navController.popBackStack())
            assertTrue(navController.currentDestination?.hasRoute<SendRoute.Amount>() == true)
            repeat(2) {
                navController.navigateTo(SendRoute.Confirm)
                navController.navigateToSendAmount(start)
                assertTrue(navController.currentDestination?.hasRoute<SendRoute.Amount>() == true)
            }
            navController.popBackStack()
            if (start == SendRoute.ContactSelect) {
                assertTrue(navController.currentDestination?.hasRoute<SendRoute.ContactSelect>() == true)
            } else {
                assertNull(navController.currentDestination)
            }
        }
    }

    @Test
    fun `amount fallback after a pay from switch clears the replacing confirmation`() {
        val switches = listOf(SendRoute.UsdtReview to SendRoute.Confirm, SendRoute.Confirm to SendRoute.UsdtReview)
        for ((start, switched) in switches) {
            val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = start) {
                    composable<SendRoute.Confirm> {}
                    composable<SendRoute.Amount> {}
                    composable<SendRoute.UsdtReview> {}
                }
            }
            navController.navigateTo(switched) { popUpTo(start) { inclusive = true } }
            navController.navigateToSendAmount(start)
            assertTrue(navController.currentDestination?.hasRoute<SendRoute.Amount>() == true)
            navController.popBackStack()
            assertNull(navController.currentDestination)
        }
    }
}
