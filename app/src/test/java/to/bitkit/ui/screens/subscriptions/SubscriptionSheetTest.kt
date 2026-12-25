package to.bitkit.ui.screens.subscriptions

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import com.synonym.paykit.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitFirstPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSubscriptionAcceptance
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.ui.components.SubscriptionRoute
import to.bitkit.ui.theme.AppThemeSurface
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    private var received: PaykitIncomingRequest? = proposal
    private var readError: Exception? = null
    private val requestChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val requests = mock<PaykitWalletRequests> {
        on { changes } doReturn requestChanges
        on { storeVersion } doReturn MutableStateFlow(0L)
        onBlocking { recurringRequests() } doSuspendableAnswer {
            readError?.let { throw it }
            listOfNotNull(received)
        }
        onBlocking { sentRequests() } doReturn emptyList()
        onBlocking { subscribe(any()) } doSuspendableAnswer {
            received = running
            PaykitSubscriptionAcceptance.Sent(PaykitFirstPayment(running))
        }
    }
    private val pubkyRepo = mock<PubkyRepo> { on { namedContacts } doReturn MutableStateFlow(emptyList()) }

    private val opened = mutableListOf<PaykitFirstPayment>()
    private var closed = 0
    private var isLocked = false

    @Test
    fun `subscribing opens the payment due now, and the review doesn't close before its sheet is there`() {
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(listOf(PaykitFirstPayment(running)), opened)
        assertEquals(0, closed)
        assertFalse(isLocked)
    }

    @Test
    fun `the review of a proposal that ended closes also when the list can't be read again`() {
        endProposal { readError = IOException() }
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(1, closed)
        assertFalse(isLocked)
    }

    @Test
    fun `the review of a proposal that expired closes once, also when the list has it no more`() {
        endProposal(PaykitRequestsError.Expired()) { received = null }
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(1, closed)
        assertFalse(isLocked)
    }

    @Test
    fun `the review closes when Paykit keeps the acceptance, without the screen of a subscription that runs`() {
        requests.stub { onBlocking { subscribe(any()) } doReturn PaykitSubscriptionAcceptance.Kept }
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(1, closed)
        assertFalse(isLocked)
        composeRule.onNodeWithTag("SubscriptionSubscribeSwipe").assertExists()
        assertEquals(emptyList(), opened)
    }

    @Test
    fun `the review of a proposal that wasn't accepted stays`() {
        requests.stub { onBlocking { subscribe(any()) } doSuspendableAnswer { throw IOException() } }
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(0, closed)
        assertFalse(isLocked)
    }

    @Test
    fun `its sheet closes when the subscription to cancel had ended, and stays when the cancel failed`() {
        received = running
        var error: Exception = IOException()
        requests.stub { onBlocking { endSubscription(any()) } doSuspendableAnswer { throw error } }
        show(SubscriptionRoute.Cancel(running.key))

        swipe()
        assertEquals(0, closed)

        error = PaykitRequestsError.Unavailable()
        swipe()
        assertEquals(1, closed)
        assertFalse(isLocked)
    }

    @Test
    fun `its sheet stays while a subscription is being canceled`() {
        received = running
        val answer = CompletableDeferred<Unit>()
        requests.stub { onBlocking { endSubscription(any()) } doSuspendableAnswer { answer.await() } }
        show(SubscriptionRoute.Cancel(running.key))

        swipe()
        assertTrue(isLocked)
        assertEquals(0, closed)

        answer.complete(Unit)
        composeRule.waitForIdle()
        assertFalse(isLocked)
        assertEquals(1, closed)
    }

    @Test
    fun `its sheet can be closed once the subscription being canceled is gone, and closes when the cancel ends`() {
        received = running
        val answer = CompletableDeferred<Unit>()
        requests.stub {
            onBlocking { endSubscription(any()) } doSuspendableAnswer {
                answer.await()
                throw PaykitRequestsError.Unavailable()
            }
        }
        show(SubscriptionRoute.Cancel(running.key))
        swipe()
        assertTrue(isLocked)

        received = null
        requestChanges.tryEmit(Unit)
        composeRule.waitForIdle()

        assertFalse(isLocked)
        assertEquals(0, closed)

        answer.complete(Unit)
        composeRule.waitForIdle()
        assertFalse(isLocked)
        assertEquals(1, closed)
    }

    /** Paykit answers that the proposal has ended, and [reload] sets what the lists give then. */
    private fun endProposal(
        error: PaykitRequestsError = PaykitRequestsError.Unavailable(),
        reload: () -> Unit,
    ) = requests.stub {
        onBlocking { subscribe(any()) } doSuspendableAnswer {
            reload()
            throw error
        }
    }

    private fun swipe() {
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(20) { moveBy(Offset(x = width * 0.25f, y = 0f)) }
            up()
        }
        composeRule.waitForIdle()
    }

    private fun show(route: SubscriptionRoute) {
        val context = mock<Context> { on { getString(any()) } doReturn "" }
        val viewModel = SubscriptionsViewModel(context, requests, pubkyRepo)
        composeRule.setContent {
            AppThemeSurface {
                SubscriptionSheet(
                    viewModel = viewModel,
                    initialRoute = route,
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
