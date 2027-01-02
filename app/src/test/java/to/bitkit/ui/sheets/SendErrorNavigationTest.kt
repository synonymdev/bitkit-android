package to.bitkit.ui.sheets

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.R
import to.bitkit.services.paykit.PaykitPaymentFailure
import to.bitkit.ui.navigateTo
import to.bitkit.ui.screens.wallets.send.SendErrorScreen
import to.bitkit.ui.screens.wallets.send.collectConfirmResets
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendErrorNavigationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var navController: NavHostController
    private var isLoading = false
    private var swipe: () -> Unit = {}
    private var isOpeningReset: Boolean? = null

    private fun setContent(startDestination: SendRoute = SendRoute.Confirm) {
        composeRule.setContent {
            navController = rememberNavController()
            NavHost(navController, startDestination) {
                composable<SendRoute.Recipient> {}
                composable<SendRoute.Amount> {}
                composable<SendRoute.Confirm> { entry ->
                    // Saved like the confirmation's own swipe state
                    var loading by rememberSaveable { mutableStateOf(false) }
                    LaunchedEffect(entry) {
                        entry.savedStateHandle.collectConfirmResets {
                            isOpeningReset = it
                            loading = false
                        }
                    }
                    isLoading = loading
                    swipe = { loading = true }
                }
                composable<SendRoute.UsdtReview> {}
                composable<SendRoute.Pending> {}
                composable<SendRoute.Error> {}
                composable<SendRoute.PinCheck> {}
                composable<SendRoute.RecoveryPinCheck> {}
                composable<SendRoute.HardwareSign> {}
                composable<SendRoute.QuickPay> {}
                composable<SendRoute.WithdrawConfirm> {}
                composable<SendRoute.WithdrawError> {}
                composable<SendRoute.FeeRate> {}
                composable<SendRoute.FeeCustom> {}
                composable<SendRoute.AddTag> {}
                composable<SendRoute.CoinSelection> {}
            }
        }
        if (startDestination != SendRoute.Confirm) {
            composeRule.runOnUiThread { navController.navigateTo(SendRoute.Confirm) }
            composeRule.waitForIdle()
        }
        composeRule.runOnUiThread { swipe() }
        composeRule.waitForIdle()
    }

    @Test
    fun `back from a failed swipe returns to a confirmation that takes a swipe`() {
        setContent()
        assertTrue(isLoading)

        composeRule.runOnUiThread { navController.navigateToSendError(SendRoute.Error()) }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { navController.popBackStack() }
        composeRule.waitForIdle()

        assertFalse(isLoading)
    }

    @Test
    fun `the error of a pending payment takes its place`() {
        setContent()
        val pending = SendRoute.Pending("", amount = 1L, walletId = "wallet")
        composeRule.runOnUiThread { navController.navigateToSendPending(pending) }
        composeRule.waitForIdle()

        composeRule.runOnUiThread { navController.navigateToSendError(SendRoute.Error()) }
        composeRule.waitForIdle()

        assertTrue(navController.currentDestination?.hasRoute<SendRoute.Error>() == true)
        assertNull(navController.previousBackStackEntry)
    }

    @Test
    fun `trying again after a failed swipe puts no second confirmation over the error`() {
        listOf(SendRoute.Confirm, SendRoute.UsdtReview, SendRoute.Confirm).forEach { route ->
            if (!::navController.isInitialized) setContent()
            composeRule.runOnUiThread { navController.navigateToSendError(SendRoute.Error()) }
            composeRule.waitForIdle()

            composeRule.runOnUiThread { navController.replaceSendConfirmation(route) }
            composeRule.waitForIdle()

            assertFalse(isLoading)
            assertTrue(navController.currentDestination?.hasRoute(route::class) == true)
            assertNull(navController.previousBackStackEntry)
        }
    }

    @Test
    fun `a review opened over a swiped one takes a swipe`() {
        setContent()
        assertTrue(isLoading)

        composeRule.runOnUiThread { navController.navigateToSendConfirm() }
        composeRule.waitForIdle()

        assertFalse(isLoading)
        assertNull(navController.previousBackStackEntry)
    }

    @Test
    fun `only the opening of a send marks its reset as one`() {
        setContent()

        composeRule.runOnUiThread { navController.navigateToSendConfirm() }
        composeRule.waitForIdle()
        assertEquals(true, isOpeningReset)

        composeRule.runOnUiThread { navController.returnToSendConfirm() }
        composeRule.waitForIdle()
        assertEquals(false, isOpeningReset)
    }

    @Test
    fun `the PIN of a swipe that paid nothing returns to a review that takes a swipe`() {
        setContent()
        composeRule.runOnUiThread { navController.navigateTo(SendRoute.PinCheck) }
        composeRule.waitForIdle()

        composeRule.runOnUiThread { navController.returnToSendConfirm() }
        composeRule.waitForIdle()

        assertTrue(navController.currentDestination?.hasRoute<SendRoute.Confirm>() == true)
        assertFalse(isLoading)
    }

    @Test
    fun `a review opened over the PIN or signing of another send is the only one`() {
        setContent()
        for (route in listOf(SendRoute.PinCheck, SendRoute.HardwareSign(0L))) {
            composeRule.runOnUiThread { swipe() }
            composeRule.runOnUiThread { navController.navigateTo(route) }
            composeRule.waitForIdle()

            composeRule.runOnUiThread { navController.navigateToSendConfirm() }
            composeRule.waitForIdle()

            assertTrue(navController.currentDestination?.hasRoute<SendRoute.Confirm>() == true, "$route")
            assertNull(navController.previousBackStackEntry, "$route")
            assertFalse(isLoading, "$route")
        }
    }

    @Test
    fun `back from an amount opened over the signing of another send never returns there`() {
        setContent(SendRoute.Recipient)
        composeRule.runOnUiThread { navController.navigateTo(SendRoute.HardwareSign(0L)) }
        composeRule.waitForIdle()

        composeRule.runOnUiThread { navController.navigateToSendAmount(SendRoute.Recipient) }
        composeRule.waitForIdle()
        assertTrue(navController.currentDestination?.hasRoute<SendRoute.Amount>() == true)
        composeRule.runOnUiThread { navController.popBackStack() }
        composeRule.waitForIdle()

        assertTrue(navController.currentDestination?.hasRoute<SendRoute.Recipient>() == true)
    }

    @Test
    fun `back from an amount opened over the review of another send never returns there`() {
        setContent(SendRoute.Recipient)

        composeRule.runOnUiThread { navController.navigateToSendAmount(SendRoute.Recipient) }
        composeRule.waitForIdle()
        assertTrue(navController.currentDestination?.hasRoute<SendRoute.Amount>() == true)
        composeRule.runOnUiThread { navController.popBackStack() }
        composeRule.waitForIdle()

        assertTrue(navController.currentDestination?.hasRoute<SendRoute.Recipient>() == true)
    }

    @Test
    fun `back from a payment link never returns to the PIN or signing of another send`() {
        setContent()
        val pending = SendRoute.Pending("", amount = 1L, walletId = "wallet")
        val approvals = listOf(
            SendRoute.Confirm to SendRoute.PinCheck,
            SendRoute.Confirm to SendRoute.HardwareSign(0L),
            pending to SendRoute.RecoveryPinCheck,
        )
        val links = mapOf<String, NavHostController.() -> Unit>(
            "review" to { navigateToSendConfirm() },
            "amount" to { navigateToSendAmount(SendRoute.Recipient) },
            "quickpay" to { navigateOverSendApproval(SendRoute.QuickPay) },
            "withdraw" to { navigateOverSendApproval(SendRoute.WithdrawConfirm) },
        )
        for ((below, approval) in approvals) {
            for ((link, open) in links) {
                composeRule.runOnUiThread {
                    navController.navigateTo(below) { popUpTo(navController.graph.id) { inclusive = true } }
                    navController.navigateTo(approval)
                }
                composeRule.waitForIdle()

                composeRule.runOnUiThread { navController.open() }
                composeRule.waitForIdle()

                val lower = navController.previousBackStackEntry?.destination
                assertFalse(lower?.hasRoute(approval::class) == true, "$link over $approval")
            }
        }
    }

    @Test
    fun `QuickPay and a withdrawal leave no earlier review behind`() {
        setContent(SendRoute.Recipient)
        val shown = listOf(
            listOf(SendRoute.Confirm),
            listOf(SendRoute.Confirm, SendRoute.PinCheck),
            listOf(SendRoute.Confirm, SendRoute.HardwareSign(0L)),
            listOf(SendRoute.UsdtReview),
        )
        for (screens in shown) {
            for (route in listOf(SendRoute.QuickPay, SendRoute.WithdrawConfirm)) {
                for (isOnlyReview in listOf(true, false)) {
                    show(listOfNotNull(SendRoute.Recipient.takeUnless { isOnlyReview }) + screens)

                    composeRule.runOnUiThread { navController.navigateOverSendApproval(route) }
                    composeRule.waitForIdle()

                    val name = "$route over $screens"
                    val lower = navController.previousBackStackEntry?.destination
                    assertTrue(navController.currentDestination?.hasRoute(route::class) == true, name)
                    assertEquals(isOnlyReview, lower == null, name)
                    assertEquals(!isOnlyReview, lower?.hasRoute<SendRoute.Recipient>() == true, name)
                }
            }
        }
    }

    @Test
    fun `a USDT review opened in place of another one is its own`() {
        setContent(SendRoute.Recipient)
        show(listOf(SendRoute.Recipient, SendRoute.UsdtReview))
        val earlier = navController.currentBackStackEntry?.id

        composeRule.runOnUiThread { navController.replaceSendConfirmation(SendRoute.UsdtReview) }
        composeRule.waitForIdle()

        assertTrue(navController.currentDestination?.hasRoute<SendRoute.UsdtReview>() == true)
        assertNotEquals(earlier, navController.currentBackStackEntry?.id)
        assertTrue(navController.previousBackStackEntry?.destination?.hasRoute<SendRoute.Recipient>() == true)
    }

    @Test
    fun `switching the asset of a payment leaves one confirmation, also when that one is shown already`() {
        setContent(SendRoute.Recipient)
        val confirmations = listOf(SendRoute.Confirm, SendRoute.UsdtReview)
        for (shown in confirmations) {
            for (route in confirmations) {
                show(listOf(SendRoute.Recipient, shown))

                composeRule.runOnUiThread { navController.replaceSendConfirmation(route) }
                composeRule.waitForIdle()

                val lower = navController.previousBackStackEntry?.destination
                assertTrue(navController.currentDestination?.hasRoute(route::class) == true, "$shown, $route")
                assertTrue(lower?.hasRoute<SendRoute.Recipient>() == true, "$shown, $route")
            }
        }
    }

    @Test
    fun `back from a withdrawal leads to its own amount alone`() {
        setContent(SendRoute.Recipient)
        val shown = listOf(
            listOf(SendRoute.Amount),
            listOf(SendRoute.Amount, SendRoute.WithdrawConfirm),
            listOf(SendRoute.Amount, SendRoute.WithdrawConfirm, SendRoute.WithdrawError),
            listOf(SendRoute.Amount, SendRoute.Confirm, SendRoute.PinCheck),
        )
        for (screens in shown) {
            for (isFixed in listOf(true, false)) {
                for (isOnlySend in listOf(true, false)) {
                    show(listOfNotNull(SendRoute.Recipient.takeUnless { isOnlySend }) + screens)

                    composeRule.runOnUiThread {
                        navController.navigateOverSendApproval(SendRoute.WithdrawConfirm, leavesAmount = isFixed)
                    }
                    composeRule.waitForIdle()

                    val name = "fixed '$isFixed' over $screens, only send '$isOnlySend'"
                    val lower = navController.previousBackStackEntry?.destination
                    assertTrue(navController.currentDestination?.hasRoute<SendRoute.WithdrawConfirm>() == true, name)
                    assertEquals(!isFixed, lower?.hasRoute<SendRoute.Amount>() == true, name)
                    assertEquals(isFixed && !isOnlySend, lower?.hasRoute<SendRoute.Recipient>() == true, name)
                }
            }
        }
    }

    @Test
    fun `another payment leaves no earlier QuickPay, withdrawal or error behind`() {
        setContent(SendRoute.Recipient)
        val payments = mapOf<SendRoute, NavHostController.() -> Unit>(
            SendRoute.Confirm to { navigateToSendConfirm() },
            SendRoute.Amount to { navigateToSendAmount(SendRoute.Recipient) },
            SendRoute.QuickPay to { navigateOverSendApproval(SendRoute.QuickPay) },
            SendRoute.WithdrawConfirm to { navigateOverSendApproval(SendRoute.WithdrawConfirm) },
        )
        val shown = listOf(
            listOf(SendRoute.QuickPay),
            listOf(SendRoute.WithdrawConfirm),
            listOf(SendRoute.WithdrawConfirm, SendRoute.WithdrawError),
            listOf(SendRoute.Error()),
            listOf(SendRoute.Confirm, SendRoute.Error()),
            listOf(SendRoute.UsdtReview, SendRoute.Error()),
            listOf(SendRoute.Confirm, SendRoute.HardwareSign(0L), SendRoute.Error()),
        )
        for (earlier in shown) {
            for ((payment, open) in payments) {
                for (start in listOf(null, SendRoute.Recipient)) {
                    show(listOfNotNull(start) + earlier)

                    composeRule.runOnUiThread { navController.open() }
                    composeRule.waitForIdle()

                    val name = "$payment over $earlier and $start"
                    val lower = navController.previousBackStackEntry?.destination
                    assertTrue(navController.currentDestination?.hasRoute(payment::class) == true, name)
                    assertEquals(start != null, lower?.hasRoute<SendRoute.Recipient>() == true, name)
                    assertEquals(start == null, lower == null, name)
                }
            }
        }
    }

    @Test
    fun `back never returns to the fee, the tags or the coins of another send`() {
        setContent(SendRoute.Recipient)
        val payments = mapOf<String, NavHostController.() -> Unit>(
            "review" to { navigateToSendConfirm() },
            "amount" to { navigateToSendAmount(SendRoute.Recipient) },
            "quickpay" to { navigateOverSendApproval(SendRoute.QuickPay) },
            "withdraw" to { navigateOverSendApproval(SendRoute.WithdrawConfirm) },
        )
        val screens = mapOf(
            SendRoute.FeeRate to payments,
            SendRoute.FeeCustom to payments,
            SendRoute.AddTag to payments,
            // The coins picked over a review lead to the review of the same send.
            SendRoute.CoinSelection to payments - "review",
        )
        for ((screen, opened) in screens) {
            for ((payment, open) in opened) {
                show(listOf(SendRoute.Recipient, SendRoute.Confirm, screen))

                composeRule.runOnUiThread { navController.open() }
                composeRule.waitForIdle()

                val lower = navController.previousBackStackEntry?.destination
                assertTrue(lower?.hasRoute<SendRoute.Recipient>() == true, "$payment over $screen")
            }
        }
    }

    @Test
    fun `QuickPay leaves no screen behind that can pay`() {
        setContent()
        val failure = SendRoute.Error(retryRoute = SendRetryRoute.QuickPay)
        val shown = listOf(
            listOf(SendRoute.Amount),
            listOf(SendRoute.Amount, SendRoute.Confirm),
            listOf(failure),
            listOf(failure, SendRoute.Amount, SendRoute.Confirm, SendRoute.Amount, SendRoute.Confirm),
        )
        for (screens in shown) {
            for (start in listOf(null, SendRoute.Recipient)) {
                show(listOfNotNull(start) + screens)

                composeRule.runOnUiThread { navController.navigateOverSendApproval(SendRoute.QuickPay) }
                composeRule.waitForIdle()

                val lower = navController.previousBackStackEntry?.destination
                assertTrue(navController.currentDestination?.hasRoute<SendRoute.QuickPay>() == true, "$screens")
                assertEquals(start != null, lower?.hasRoute<SendRoute.Recipient>() == true, "$screens")
                assertEquals(start == null, lower == null, "$screens")
            }
        }
    }

    @Test
    fun `QuickPay that is shown takes the next payment itself`() {
        setContent()
        show(listOf(SendRoute.QuickPay))
        val shown = navController.currentBackStackEntry?.id

        composeRule.runOnUiThread { navController.navigateOverSendApproval(SendRoute.QuickPay) }
        composeRule.waitForIdle()

        assertEquals(shown, navController.currentBackStackEntry?.id)
        assertNull(navController.previousBackStackEntry)
    }

    @Test
    fun `another withdrawal opens on a screen of its own`() {
        setContent()
        show(listOf(SendRoute.WithdrawConfirm))
        val earlier = navController.currentBackStackEntry?.id

        composeRule.runOnUiThread { navController.navigateOverSendApproval(SendRoute.WithdrawConfirm) }
        composeRule.waitForIdle()

        assertTrue(navController.currentDestination?.hasRoute<SendRoute.WithdrawConfirm>() == true)
        assertNotEquals(earlier, navController.currentBackStackEntry?.id)
        assertNull(navController.previousBackStackEntry)
    }

    /** Leaves only [screens] open, the last one on top. */
    private fun show(screens: List<SendRoute>) {
        composeRule.runOnUiThread {
            screens.forEachIndexed { index, route ->
                navController.navigateTo(route) {
                    if (index == 0) popUpTo(navController.graph.id) { inclusive = true }
                }
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `the review that QuickPay falls back to takes a swipe and is the only one`() {
        for (hasReview in listOf(true, false)) {
            if (!::navController.isInitialized) setContent()
            composeRule.runOnUiThread {
                navController.navigateTo(SendRoute.QuickPay) {
                    if (!hasReview) popUpTo(navController.graph.id) { inclusive = true }
                }
            }
            composeRule.waitForIdle()

            composeRule.runOnUiThread { navController.replaceSendConfirmation(SendRoute.Confirm) }
            composeRule.waitForIdle()

            assertFalse(isLoading)
            assertTrue(navController.currentDestination?.hasRoute<SendRoute.Confirm>() == true)
            assertNull(navController.previousBackStackEntry)
        }
    }

    @Test
    fun `another send's screen stays open when the swipe before it is refused`() {
        setContent()
        composeRule.runOnUiThread { navController.navigateTo(SendRoute.WithdrawConfirm) }
        composeRule.waitForIdle()

        composeRule.runOnUiThread { navController.returnToSendConfirm() }
        composeRule.waitForIdle()

        assertTrue(navController.currentDestination?.hasRoute<SendRoute.WithdrawConfirm>() == true)
    }

    @Test
    fun `the signing screen signs only the send it was opened for`() {
        val send = SendUiState(session = 1L, hardwareWalletId = "hardware-wallet")

        assertEquals("hardware-wallet", SendRoute.HardwareSign(1L).walletId(send))
        assertNull(SendRoute.HardwareSign(0L).walletId(send))
    }

    @Test
    fun `the error of a usdt payment isn't named after the wallet picked for bitcoin before`() {
        val bitcoin = SendUiState(payMethod = SendMethod.LIGHTNING)
        val usdt = bitcoin.copy(paykitUsesUsdt = true)
        val error = SendRoute.Error()

        assertEquals(R.string.wallet__send_instant_failed, error.failureTitle(bitcoin))
        assertEquals("lightning", error.supportPaymentMethod(bitcoin))
        assertEquals(R.string.wallet__send_error_tx_failed, error.failureTitle(usdt))
        assertEquals("usdt", error.supportPaymentMethod(usdt))
    }

    @Test
    fun `an error for an invoice whose earlier payment is pending says so and never that a payment failed`() {
        val pending = SendRoute.Error(failureType = PaykitPaymentFailure.INVOICE_PENDING.name)
        val failed = SendRoute.Error(failureType = PaykitPaymentFailure.ROUTE_NOT_FOUND.name)
        val single = SendUiState(payMethod = SendMethod.LIGHTNING)
        val first = single.copy(isInitialSubscriptionPayment = true)

        assertEquals(R.string.hardware__send_payment_pending_title, pending.failureTitle(single))
        assertEquals(R.string.hardware__send_payment_pending_title, pending.failureTitle(first))
        assertFalse(pending.isFirstPaymentFailure(first))
        assertEquals(R.string.wallet__send_instant_failed, failed.failureTitle(single))
        assertEquals(R.string.subscriptions__first_payment_failed, failed.failureTitle(first))
        assertTrue(failed.isFirstPaymentFailure(first))
        assertTrue(pending.isInvoicePending)
        assertFalse(failed.isInvoicePending)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun `an error there is nothing to try again for can only be closed`() {
        var closed = 0
        var onClose by mutableStateOf<(() -> Unit)?>(null)
        composeRule.setContent {
            AppThemeSurface {
                SendErrorScreen(
                    title = "title",
                    message = "message",
                    isRetrying = false,
                    onRetry = {},
                    onContactSupport = {},
                    onClose = onClose,
                )
            }
        }
        composeRule.onNodeWithTag("Retry").assertExists()
        composeRule.onNodeWithTag("Close").assertDoesNotExist()

        composeRule.runOnUiThread { onClose = { closed++ } }

        composeRule.onNodeWithTag("Retry").assertDoesNotExist()
        composeRule.onNodeWithTag("Support").assertDoesNotExist()
        // Robolectric's clock starts inside the click debounce window.
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.onNodeWithTag("Close").performClick()
        composeRule.runOnIdle { assertEquals(1, closed) }
    }
}
