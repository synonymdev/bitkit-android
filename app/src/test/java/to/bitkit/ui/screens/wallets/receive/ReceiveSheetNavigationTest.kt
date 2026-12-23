package to.bitkit.ui.screens.wallets.receive

import android.content.Context
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.ui.navigateTo
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class ReceiveSheetNavigationTest {
    @Test
    fun `back from editing a new request's amount returns to its details`() {
        for (isPrefilled in listOf(false, true)) {
            val navController = detailsOfNewRequest(isPrefilled)

            navController.editPaymentRequestAmount()
            assertTrue(navController.isAt<ReceiveRoute.PaymentRequestAmount>())
            navController.popBackStack()

            assertTrue(navController.isAt<ReceiveRoute.PaymentRequestDetails>(), "$isPrefilled")
        }
    }

    @Test
    fun `an edited amount leads back to the same details, and from there to the step before`() {
        val navController = detailsOfNewRequest(isPrefilled = false)

        navController.editPaymentRequestAmount()
        navController.showPaymentRequestDetails()

        assertTrue(navController.isAt<ReceiveRoute.PaymentRequestDetails>())
        navController.popBackStack()
        assertTrue(navController.isAt<ReceiveRoute.PaymentRequestAmount>())
        navController.popBackStack()
        assertTrue(navController.isAt<ReceiveRoute.PaymentRequestRecipient>())
    }

    private fun detailsOfNewRequest(isPrefilled: Boolean) =
        NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = ReceiveRoute.PaymentRequestRecipient) {
                composable<ReceiveRoute.PaymentRequestRecipient> {}
                composable<ReceiveRoute.PaymentRequestAmount> {}
                composable<ReceiveRoute.PaymentRequestDetails> {}
            }
            if (!isPrefilled) navigateTo(ReceiveRoute.PaymentRequestAmount())
            showPaymentRequestDetails()
        }

    private inline fun <reified T : ReceiveRoute> NavHostController.isAt() = currentDestination?.hasRoute<T>() == true
}
