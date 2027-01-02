package to.bitkit.ui.screens.wallets.receive

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.repositories.SparkState
import to.bitkit.repositories.WalletState
import to.bitkit.ui.LocalWalletViewModel
import to.bitkit.ui.components.SheetHost
import to.bitkit.ui.screens.paymentrequests.CreatePaymentRequestUiState
import to.bitkit.ui.screens.paymentrequests.CreatePaymentRequestViewModel
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AmountInputViewModel
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.WalletViewModel
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@OptIn(ExperimentalMaterial3Api::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@RunWith(RobolectricTestRunner::class)
class ReceiveSheetSendingTest {
    private companion object {
        const val PAYER = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val request = CreatePaymentRequestUiState(
        payer = PAYER,
        amount = PaykitAmount(PaykitAsset.BTC, 25_000uL),
        receivingMethods = persistentListOf(MethodId.Bolt11.rawValue),
    )
    private val requestState = MutableStateFlow(request.copy(isSending = true))
    private val createRequest = mock<CreatePaymentRequestViewModel> {
        on { uiState } doReturn requestState
        on { contacts } doReturn MutableStateFlow(emptyList())
        on { targets } doReturn MutableStateFlow(
            PaykitPaymentRequestTargets(emptyList(), PaykitPaymentRequestTargetsStatus.Loading),
        )
    }
    private val hardware = mock<HwReceiveViewModel> {
        on { wallets } doReturn MutableStateFlow(persistentListOf())
        on { uiState } doReturn MutableStateFlow(HwReceiveUiState())
    }
    private val wallet = mock<WalletViewModel> {
        on { lightningState } doReturn MutableStateFlow(LightningState())
        on { sparkState } doReturn MutableStateFlow(SparkState())
    }
    private val amountInput = mock<AmountInputViewModel>()
    private val app = mock<AppViewModel>()

    private var isOffline by mutableStateOf(false)
    private var isBlocking by mutableStateOf(false)
    private var isClosing by mutableStateOf(false)
    private var dismissCount = 0

    @Test
    fun `the back button leaves a request being sent`() = verifyLeaves {
        composeRule.onNodeWithTag("NavigationBack").performClick()
    }

    @Test
    fun `the system's Back leaves a request being sent`() = verifyLeaves {
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
    }

    // Once, as the sheet has no screen left after it.
    private fun verifyLeaves(goBack: () -> Unit) {
        val order = inOrder(createRequest, app)
        showDetails()

        goBack()
        composeRule.waitForIdle()

        order.verify(createRequest).leaveSend()
        order.verify(app).hideSheet()
    }

    @Test
    fun `the sheet of a request being sent can be swiped away, which leaves it as Back does`() {
        showDetails()
        verify(createRequest, never()).leaveSend()

        composeRule.onNodeWithTag("PaymentRequestDetails").performTouchInput { swipeDown() }
        composeRule.waitForIdle()

        verify(createRequest).leaveSend()
        assertEquals(1, dismissCount)
    }

    @Test
    fun `the offline view takes the taps instead of the request behind it`() {
        requestState.value = request
        isOffline = true
        showDetails()

        composeRule.onNodeWithTag("PaymentRequestSend").performClick()
        composeRule.waitForIdle()
        verify(createRequest, never()).send(any())

        composeRule.runOnIdle { isOffline = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("PaymentRequestSend").performClick()
        composeRule.waitForIdle()
        verify(createRequest).send(requestState.value.selectedMethods)
    }

    @Test
    fun `the sheet of a request being sent can be swiped away with the offline view over it too`() {
        isOffline = true
        showDetails()

        composeRule.onNodeWithTag("ConnectionIssueView").performTouchInput { swipeDown() }
        composeRule.waitForIdle()

        assertEquals(1, dismissCount)
    }

    private fun showDetails() {
        composeRule.setContent {
            CompositionLocalProvider(LocalWalletViewModel provides wallet) {
                AppThemeSurface {
                    SheetHost(
                        shouldExpand = true,
                        onDismiss = { dismissCount++ },
                        dismissEnabled = !isBlocking,
                        onClosingChange = { isClosing = it },
                        sheets = {
                            ReceiveSheet(
                                appViewModel = app,
                                walletState = WalletState(),
                                isOffline = isOffline,
                                presentationId = "receive",
                                startRoute = ReceiveRoute.PaymentRequestDetails,
                                onBlockingChange = { isBlocking = it },
                                editInvoiceAmountViewModel = amountInput,
                                hwReceiveViewModel = hardware,
                                createRequestViewModel = createRequest,
                                isClosing = isClosing,
                            )
                        },
                        content = { Box(Modifier.fillMaxSize()) },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        // Past the click debounce, which reads the system clock
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
    }
}
