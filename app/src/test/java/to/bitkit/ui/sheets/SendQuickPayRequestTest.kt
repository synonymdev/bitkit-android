package to.bitkit.ui.sheets

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
import to.bitkit.viewmodels.QuickPayData
import to.bitkit.viewmodels.QuickPayRequest
import kotlin.test.assertEquals

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendQuickPayRequestTest {
    companion object {
        private const val FRAMES_MS = 100L
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var navController: NavHostController
    private var request by mutableStateOf<QuickPayRequest?>(request("first"))

    /** The requests that each QuickPay entry showed. */
    private val shown = mutableMapOf<String, MutableSet<String>>()

    private fun setContent(): StateRestorationTester {
        val tester = StateRestorationTester(composeRule)
        tester.setContent {
            navController = rememberNavController()
            NavHost(navController, SendRoute.QuickPay) {
                composable<SendRoute.QuickPay> { entry ->
                    val shownRequest = navController.shownQuickPayRequest(entry, request)
                    shownRequest?.let { shown.getOrPut(entry.id) { mutableSetOf() } += it.id }
                }
                composable<SendRoute.Amount> {}
                composable<SendRoute.Confirm> {}
                composable<SendRoute.UsdtReview> {}
                composable<SendRoute.Error> {}
                composable<SendRoute.Pending> {}
            }
        }
        composeRule.waitForIdle()
        return tester
    }

    @Test
    fun `a QuickPay that leaves keeps its request when it is tried again`() {
        setContent()
        whileLeavingFor(SendRoute.Error()) {
            request = request("second")
            navController.navigateTo(SendRoute.QuickPay) { popUpTo(navController.graph.id) { inclusive = true } }
        }

        assertEquals(listOf(setOf("first"), setOf("second")), shown.values.toList())
    }

    @Test
    fun `a QuickPay that leaves keeps its request when another one is scanned`() {
        setContent()
        val pending = SendRoute.Pending("hash", amount = 1L, walletId = "wallet")
        for ((route, id) in listOf(SendRoute.Error() to "second", pending to "third")) {
            whileLeavingFor(route) {
                request = request(id)
                composeRule.mainClock.advanceTimeBy(FRAMES_MS)
                navController.navigateOverSendApproval(SendRoute.QuickPay)
            }
        }

        assertEquals(listOf(setOf("first"), setOf("second"), setOf("third")), shown.values.toList())
    }

    @Test
    fun `a QuickPay that is shown takes the next request, also after its screen is built anew`() {
        val tester = setContent()
        for (id in listOf("second", "third")) {
            composeRule.runOnUiThread {
                request = request(id)
                navController.navigateOverSendApproval(SendRoute.QuickPay)
            }
            composeRule.waitForIdle()
            shown.clear()
            tester.emulateSavedInstanceStateRestore()
            composeRule.waitForIdle()
            assertEquals(listOf(setOf(id)), shown.values.toList())
        }

        composeRule.runOnUiThread { request = null }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { request = request("fourth") }
        composeRule.waitForIdle()
        assertEquals(listOf(setOf("third", "fourth")), shown.values.toList())
    }

    /** Opens [route] in place of the QuickPay that is shown, and runs [action] before that one is gone. */
    private fun whileLeavingFor(route: SendRoute, action: () -> Unit) {
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread {
            navController.navigateTo(route) { popUpTo(navController.graph.id) { inclusive = true } }
        }
        composeRule.mainClock.advanceTimeBy(FRAMES_MS)
        composeRule.runOnUiThread { action() }
        composeRule.mainClock.advanceTimeBy(FRAMES_MS)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
    }

    private fun request(id: String) =
        QuickPayRequest(QuickPayData.Bolt11(sats = 500u, bolt11 = "lnbcrt1quickpay"), lockGeneration = 0L, id = id)
}
