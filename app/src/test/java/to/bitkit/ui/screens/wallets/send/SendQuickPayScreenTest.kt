package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.QuickPayRepo
import to.bitkit.repositories.QuickPaySession
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.QuickPayData
import to.bitkit.viewmodels.QuickPayViewModel
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SendQuickPayScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a screen that opens again asks for the same payment`() {
        val quickPayRepo = mock<QuickPayRepo> { on { attach(any()) } doReturn MutableSharedFlow() }
        val lightningRepo = mock<LightningRepo> {
            on { lightningState } doReturn
                MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        }
        val viewModel = QuickPayViewModel(mock(), lightningRepo, quickPayRepo)
        val tester = StateRestorationTester(composeRule)
        tester.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                AppThemeSurface {
                    SendQuickPayScreen(
                        requestId = "request",
                        quickPayData = QuickPayData.Bolt11(sats = 500u, bolt11 = "lnbcrt1quickpay"),
                        isRequestActive = true,
                        canPayWithoutNode = false,
                        onPaymentComplete = { _, _ -> },
                        onPaymentPending = { _, _, _ -> },
                        onFallBackToConfirm = {},
                        onShowError = {},
                        viewModel = viewModel,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        tester.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        val sessions = argumentCaptor<QuickPaySession>()
        verify(quickPayRepo, times(2)).pay(sessions.capture(), any(), any())
        assertEquals(listOf("request"), sessions.allValues.map { it.requestId }.distinct())
    }
}
