package to.bitkit.ui.sheets

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
import to.bitkit.ui.navigateTo
import to.bitkit.ui.screens.wallets.send.collectConfirmResets
import to.bitkit.viewmodels.SendUiState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendErrorNavigationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var navController: NavHostController
    private var isLoading = false
    private var swipe: () -> Unit = {}

    private fun setContent(startDestination: SendRoute = SendRoute.Confirm) {
        composeRule.setContent {
            navController = rememberNavController()
            NavHost(navController, startDestination) {
                composable<SendRoute.Recipient> {}
                composable<SendRoute.Amount> {}
                composable<SendRoute.Confirm> { entry ->
                    // Saved like the confirmation's own swipe state
                    var loading by rememberSaveable { mutableStateOf(false) }
                    LaunchedEffect(entry) { entry.savedStateHandle.collectConfirmResets { loading = false } }
                    isLoading = loading
                    swipe = { loading = true }
                }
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
                composable<SendRoute.UsdtReview> {}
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
    fun `a review opened over a swiped one takes a swipe`() {
        setContent()
        assertTrue(isLoading)

        composeRule.runOnUiThread { navController.navigateToSendConfirm() }
        composeRule.waitForIdle()

        assertFalse(isLoading)
        assertNull(navController.previousBackStackEntry)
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
    fun `back never returns to the PIN or signing of another send`() {
        setContent()
        val pending = SendRoute.Pending("", amount = 1L, walletId = "wallet")
        val approvals = listOf(
            SendRoute.Confirm to SendRoute.PinCheck,
            SendRoute.Confirm to SendRoute.HardwareSign(0L),
            pending to SendRoute.RecoveryPinCheck,
        )
        val opened = mapOf<String, NavHostController.() -> Unit>(
            "review" to { navigateToSendConfirm() },
            "amount" to { navigateToSendAmount(SendRoute.Recipient) },
            "quickpay" to { navigateOverSendApproval(SendRoute.QuickPay) },
            "withdraw" to { navigateOverSendApproval(SendRoute.WithdrawConfirm) },
            "usdt" to { navigateOverSendApproval(SendRoute.UsdtReview) },
        )
        for ((below, approval) in approvals) {
            for ((name, open) in opened) {
                composeRule.runOnUiThread {
                    navController.navigateTo(below) { popUpTo(navController.graph.id) { inclusive = true } }
                    navController.navigateTo(approval)
                }
                composeRule.waitForIdle()

                composeRule.runOnUiThread { navController.open() }
                composeRule.waitForIdle()

                val lower = navController.previousBackStackEntry?.destination
                assertFalse(lower?.hasRoute(approval::class) == true, "$name over $approval")
            }
        }
    }

    @Test
    fun `QuickPay, a withdrawal and a USDT review leave no earlier review behind`() {
        setContent(SendRoute.Recipient)
        val shown = listOf(
            listOf(SendRoute.Confirm),
            listOf(SendRoute.Confirm, SendRoute.PinCheck),
            listOf(SendRoute.Confirm, SendRoute.HardwareSign(0L)),
        )
        for (screens in shown) {
            for (route in listOf(SendRoute.QuickPay, SendRoute.WithdrawConfirm, SendRoute.UsdtReview)) {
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
            SendRoute.UsdtReview to { navigateOverSendApproval(SendRoute.UsdtReview) },
        )
        val shown = listOf(
            listOf(SendRoute.QuickPay),
            listOf(SendRoute.WithdrawConfirm),
            listOf(SendRoute.WithdrawConfirm, SendRoute.WithdrawError),
            listOf(SendRoute.Error()),
            listOf(SendRoute.Confirm, SendRoute.Error()),
            listOf(SendRoute.Confirm, SendRoute.HardwareSign(0L), SendRoute.Error()),
        )
        for (earlier in shown) {
            for ((payment, open) in payments) {
                // The USDT review below is that of a payment under way.
                for (start in listOf(null, SendRoute.Recipient, SendRoute.UsdtReview)) {
                    if (start == payment) continue
                    show(listOfNotNull(start) + earlier)

                    composeRule.runOnUiThread { navController.open() }
                    composeRule.waitForIdle()

                    val name = "$payment over $earlier and $start"
                    val lower = navController.previousBackStackEntry?.destination
                    assertTrue(navController.currentDestination?.hasRoute(payment::class) == true, name)
                    assertEquals(start != null, start != null && lower?.hasRoute(start::class) == true, name)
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
    fun `back returns to a USDT review only while its payment is under way`() {
        setContent(SendRoute.Recipient)
        val payments = mapOf<String, NavHostController.(Boolean) -> Unit>(
            "review" to { navigateToSendConfirm(isUsdtBusy = it) },
            "amount" to { navigateToSendAmount(SendRoute.Recipient, isUsdtBusy = it) },
            "quickpay" to { navigateOverSendApproval(SendRoute.QuickPay, isUsdtBusy = it) },
            "withdraw" to { navigateOverSendApproval(SendRoute.WithdrawConfirm, isUsdtBusy = it) },
        )
        for (isUsdtBusy in listOf(false, true)) {
            for ((payment, open) in payments) {
                show(listOf(SendRoute.Recipient, SendRoute.UsdtReview))

                composeRule.runOnUiThread { navController.open(isUsdtBusy) }
                composeRule.waitForIdle()

                val lower = navController.previousBackStackEntry?.destination
                val name = "$payment, $isUsdtBusy"
                assertEquals(isUsdtBusy, lower?.hasRoute<SendRoute.UsdtReview>() == true, name)
                assertEquals(!isUsdtBusy, lower?.hasRoute<SendRoute.Recipient>() == true, name)
            }
        }
    }

    @Test
    fun `no other payment closes the USDT review of a payment under way`() {
        setContent(SendRoute.Recipient)
        val stacks = listOf(
            listOf(SendRoute.Recipient, SendRoute.Amount, SendRoute.UsdtReview),
            listOf(SendRoute.UsdtReview),
            // Coins picked from a review stay below the next one.
            listOf(SendRoute.Recipient, SendRoute.Confirm, SendRoute.CoinSelection, SendRoute.UsdtReview),
        )
        for (screens in stacks) {
            val payments = mapOf<SendRoute, NavHostController.(Boolean) -> Unit>(
                SendRoute.Confirm to { navigateToSendConfirm(it) },
                SendRoute.Amount to { navigateToSendAmount(screens.first(), it) },
                SendRoute.QuickPay to { navigateOverSendApproval(SendRoute.QuickPay, it) },
                SendRoute.WithdrawConfirm to { navigateOverSendApproval(SendRoute.WithdrawConfirm, it) },
            )
            for ((payment, open) in payments) {
                for ((later, openLater) in payments) {
                    show(screens)
                    val review = navController.currentBackStackEntry?.id

                    composeRule.runOnUiThread { navController.open(true) }
                    composeRule.waitForIdle()

                    assertTrue(navController.currentDestination?.hasRoute(payment::class) == true, "$payment")
                    assertEquals(review, navController.previousBackStackEntry?.id, "$payment over $screens")

                    // The covered review doesn't tell any more that its payment is under way.
                    composeRule.runOnUiThread { navController.openLater(false) }
                    composeRule.waitForIdle()

                    val name = "$later over $payment and $screens"
                    assertTrue(navController.currentDestination?.hasRoute(later::class) == true, name)
                    assertEquals(review, navController.getBackStackEntry(SendRoute.UsdtReview).id, name)
                }
            }
        }
    }

    @Test
    fun `back from a review over a USDT payment under way leads to that payment`() {
        setContent(SendRoute.Recipient)
        val stacks = listOf(
            listOf(SendRoute.Recipient, SendRoute.Amount, SendRoute.UsdtReview),
            listOf(SendRoute.UsdtReview),
        )
        for (screens in stacks) {
            show(screens)
            val review = navController.currentBackStackEntry?.id
            composeRule.runOnUiThread { navController.navigateToSendConfirm(isUsdtBusy = true) }
            composeRule.waitForIdle()

            // The amount below is another send's, so tapping the amount leads nowhere.
            composeRule.runOnUiThread { assertFalse(navController.popToSendAmount(), "$screens") }
            composeRule.waitForIdle()
            assertTrue(navController.currentDestination?.hasRoute<SendRoute.Confirm>() == true, "$screens")

            composeRule.runOnUiThread { assertTrue(navController.leaveSendConfirm(), "$screens") }
            composeRule.waitForIdle()
            assertEquals(review, navController.currentBackStackEntry?.id, "$screens")
        }
    }

    @Test
    fun `back from a review leads to its own amount`() {
        setContent(SendRoute.Recipient)
        val stacks = listOf(
            listOf(SendRoute.Recipient, SendRoute.Amount, SendRoute.Confirm),
            listOf(SendRoute.Recipient, SendRoute.Amount, SendRoute.CoinSelection, SendRoute.Confirm),
            // The review of a USDT payment under way is below the amount.
            listOf(SendRoute.UsdtReview, SendRoute.Amount, SendRoute.Confirm),
            listOf(SendRoute.Amount, SendRoute.UsdtReview, SendRoute.Amount, SendRoute.Confirm),
            listOf(SendRoute.UsdtReview, SendRoute.Amount, SendRoute.CoinSelection, SendRoute.Confirm),
        )
        val ways = listOf<NavHostController.() -> Boolean>({ popToSendAmount() }, { leaveSendConfirm() })
        for (screens in stacks) {
            for (goBack in ways) {
                show(screens)

                composeRule.runOnUiThread { assertTrue(navController.goBack(), "$screens") }
                composeRule.waitForIdle()

                assertTrue(navController.currentDestination?.hasRoute<SendRoute.Amount>() == true, "$screens")
                val below = screens[screens.indexOfLast { it == SendRoute.Amount } - 1]
                val lower = navController.previousBackStackEntry?.destination
                assertTrue(lower?.hasRoute(below::class) == true, "$screens")
            }
        }
    }

    @Test
    fun `another payment leaves no review or coins over a USDT payment under way`() {
        setContent(SendRoute.Recipient)
        val payments = mapOf<SendRoute, NavHostController.() -> Unit>(
            SendRoute.Amount to { navigateToSendAmount(SendRoute.Recipient) },
            SendRoute.QuickPay to { navigateOverSendApproval(SendRoute.QuickPay) },
            SendRoute.WithdrawConfirm to { navigateOverSendApproval(SendRoute.WithdrawConfirm) },
        )
        for ((payment, open) in payments) {
            show(listOf(SendRoute.Recipient, SendRoute.UsdtReview))
            val review = navController.currentBackStackEntry?.id
            composeRule.runOnUiThread {
                navController.navigateTo(SendRoute.Confirm)
                navController.navigateToCoinSelection()
            }
            composeRule.waitForIdle()

            composeRule.runOnUiThread { navController.open() }
            composeRule.waitForIdle()

            assertTrue(navController.currentDestination?.hasRoute(payment::class) == true, "$payment")
            assertEquals(review, navController.previousBackStackEntry?.id, "$payment")
        }
    }

    @Test
    fun `a USDT payment opened later has its own review over the one under way`() {
        setContent(SendRoute.Recipient)
        val coverings = listOf(
            listOf(SendRoute.Confirm, SendRoute.CoinSelection),
            listOf(SendRoute.Confirm),
            listOf(SendRoute.Error()),
        )
        for (covering in coverings) {
            show(listOf(SendRoute.Recipient, SendRoute.UsdtReview))
            val review = navController.currentBackStackEntry?.id
            composeRule.runOnUiThread { covering.forEach { navController.navigateTo(it) } }
            composeRule.waitForIdle()

            // The second one takes the place of the first, which wasn't paid.
            repeat(2) {
                composeRule.runOnUiThread { navController.navigateOverSendApproval(SendRoute.UsdtReview) }
                composeRule.waitForIdle()

                assertTrue(navController.currentDestination?.hasRoute<SendRoute.UsdtReview>() == true, "$covering")
                assertNotEquals(review, navController.currentBackStackEntry?.id, "$covering")
                assertEquals(review, navController.previousBackStackEntry?.id, "$covering")
            }
        }
    }

    @Test
    fun `a USDT payment opened on the review of the one under way has its own review`() {
        setContent(SendRoute.Recipient)
        show(listOf(SendRoute.Recipient, SendRoute.UsdtReview))
        val review = navController.currentBackStackEntry?.id

        composeRule.runOnUiThread { navController.navigateOverSendApproval(SendRoute.UsdtReview, isUsdtBusy = true) }
        composeRule.waitForIdle()

        assertTrue(navController.currentDestination?.hasRoute<SendRoute.UsdtReview>() == true)
        assertNotEquals(review, navController.currentBackStackEntry?.id)
        assertEquals(review, navController.previousBackStackEntry?.id)
    }

    @Test
    fun `switching the asset of a payment leaves the USDT payment under way below it`() {
        setContent(SendRoute.Recipient)
        show(listOf(SendRoute.Recipient, SendRoute.UsdtReview))
        val review = navController.currentBackStackEntry?.id
        composeRule.runOnUiThread { navController.navigateToSendConfirm(isUsdtBusy = true) }
        composeRule.waitForIdle()

        for (route in listOf(SendRoute.UsdtReview, SendRoute.Confirm, SendRoute.UsdtReview)) {
            composeRule.runOnUiThread { navController.switchSendConfirmation(route) }
            composeRule.waitForIdle()

            assertTrue(navController.currentDestination?.hasRoute(route::class) == true, "$route")
            assertNotEquals(review, navController.currentBackStackEntry?.id, "$route")
            assertEquals(review, navController.previousBackStackEntry?.id, "$route")
        }
    }

    @Test
    fun `switching the asset on the amount of a payment leaves the USDT payment under way below it`() {
        setContent(SendRoute.Recipient)
        show(listOf(SendRoute.Recipient, SendRoute.UsdtReview))
        val review = navController.currentBackStackEntry?.id
        composeRule.runOnUiThread { navController.navigateToSendAmount(SendRoute.Recipient, isUsdtBusy = true) }
        composeRule.waitForIdle()

        composeRule.runOnUiThread { navController.switchSendConfirmation(SendRoute.Confirm) }
        composeRule.waitForIdle()

        assertTrue(navController.currentDestination?.hasRoute<SendRoute.Confirm>() == true)
        assertEquals(review, navController.getBackStackEntry(SendRoute.UsdtReview).id)
    }

    @Test
    fun `switching the asset of a payment opens nothing on the review of the one under way`() {
        setContent(SendRoute.Recipient)
        show(listOf(SendRoute.Recipient, SendRoute.UsdtReview))
        val review = navController.currentBackStackEntry?.id

        for (route in listOf(SendRoute.Confirm, SendRoute.UsdtReview)) {
            composeRule.runOnUiThread { navController.switchSendConfirmation(route, isUsdtBusy = true) }
            composeRule.waitForIdle()

            assertEquals(review, navController.currentBackStackEntry?.id, "$route")
        }
    }

    @Test
    fun `switching the asset of a payment replaces its review`() {
        setContent(SendRoute.Recipient)
        show(listOf(SendRoute.Recipient, SendRoute.Confirm))

        for (route in listOf(SendRoute.UsdtReview, SendRoute.Confirm)) {
            composeRule.runOnUiThread { navController.switchSendConfirmation(route) }
            composeRule.waitForIdle()

            assertTrue(navController.currentDestination?.hasRoute(route::class) == true, "$route")
            val lower = navController.previousBackStackEntry?.destination
            assertTrue(lower?.hasRoute<SendRoute.Recipient>() == true, "$route")
        }
    }

    @Test
    fun `the USDT review or withdrawal of another payment is a new one`() {
        setContent()
        for (route in listOf(SendRoute.UsdtReview, SendRoute.WithdrawConfirm)) {
            show(listOf(route))
            val earlier = navController.currentBackStackEntry?.id

            composeRule.runOnUiThread { navController.navigateOverSendApproval(route) }
            composeRule.waitForIdle()

            assertTrue(navController.currentDestination?.hasRoute(route::class) == true, "$route")
            assertNotEquals(earlier, navController.currentBackStackEntry?.id, "$route")
            assertNull(navController.previousBackStackEntry, "$route")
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
}
