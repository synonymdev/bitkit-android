package to.bitkit.ui.screens.wallets.send

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.NodeLifecycleState
import to.bitkit.ui.sheets.awaitPopped
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.previewAmountInputViewModel
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SendAmountBackTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `amount leaves back to the navigation host`() {
        composeRule.setContent {
            AppThemeSurface {
                SendAmountScreen(
                    uiState = SendUiState(payMethod = SendMethod.ONCHAIN, hardwareWalletId = "jade:test"),
                    nodeLifecycleState = NodeLifecycleState.Running,
                    canGoBack = true,
                    onBack = {},
                    onEvent = {},
                    amountInputViewModel = previewAmountInputViewModel(),
                )
            }
        }
        composeRule.waitForIdle()

        // A handler here would take the predictive Back gesture from the navigation host and lose its preview.
        assertFalse(composeRule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
    }

    @Test
    fun `awaiting a pop ends on back, not on forward navigation`() {
        lateinit var nav: NavHostController
        composeRule.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = "address") {
                composable("address") {}
                composable("amount") {}
                composable("confirm") {}
            }
        }
        composeRule.runOnUiThread { nav.navigate("amount") }
        composeRule.waitForIdle()
        val amountId = nav.currentBackStackEntry!!.id
        var popped = false
        val job = CoroutineScope(Dispatchers.Main).launch {
            nav.awaitPopped(amountId)
            popped = true
        }

        composeRule.runOnUiThread { nav.navigate("confirm") }
        composeRule.waitForIdle()
        assertFalse(popped)

        composeRule.runOnUiThread { nav.popBackStack() }
        composeRule.waitForIdle()
        assertFalse(popped)

        composeRule.runOnUiThread { nav.popBackStack() }
        composeRule.waitForIdle()
        assertTrue(popped)
        job.cancel()
    }
}
