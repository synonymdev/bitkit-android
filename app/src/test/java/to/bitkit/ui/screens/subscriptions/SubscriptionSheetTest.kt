package to.bitkit.ui.screens.subscriptions

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import com.synonym.paykit.RequestId
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitFirstPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.ui.components.SubscriptionRoute
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SubscriptionSheetTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val proposal = PaykitIncomingRequest(
        id = RequestId(ByteArray(32) { 1 }, ByteArray(32) { 2 }),
        payee = "payee",
        amount = PaykitBitcoin.amount(1_000uL),
        note = "Coffee",
        createdAtMs = 0L,
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
        recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L),
    )
    private val running = proposal.copy(isSubscribed = true)

    private var received = proposal
    private val requests = mock<PaykitWalletRequests> {
        on { changes } doReturn MutableSharedFlow()
        onBlocking { recurringRequests() } doSuspendableAnswer { listOf(received) }
        onBlocking { sentRequests() } doReturn emptyList()
        onBlocking { subscribe(any()) } doSuspendableAnswer {
            received = running
            PaykitFirstPayment(running)
        }
    }
    private val pubkyRepo = mock<PubkyRepo> { on { contacts } doReturn MutableStateFlow(emptyList()) }

    private val opened = mutableListOf<PaykitFirstPayment>()
    private var closed = 0
    private var isLocked = false

    @Test
    fun `subscribing opens the payment due now, and the review doesn't close before its sheet is there`() {
        showReview()

        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(20) { moveBy(Offset(x = width * 0.25f, y = 0f)) }
            up()
        }
        composeRule.waitForIdle()

        assertEquals(listOf(PaykitFirstPayment(running)), opened)
        assertEquals(0, closed)
        assertFalse(isLocked)
    }

    private fun showReview() {
        val viewModel = SubscriptionsViewModel(requests, pubkyRepo)
        composeRule.setContent {
            AppThemeSurface {
                SubscriptionSheet(
                    viewModel = viewModel,
                    initialRoute = SubscriptionRoute.Review(proposal.key),
                    onClose = { closed++ },
                    onPay = { opened += it },
                    onLockChange = { isLocked = it },
                    requestNotifications = {},
                )
            }
        }
        composeRule.waitForIdle()
    }
}
