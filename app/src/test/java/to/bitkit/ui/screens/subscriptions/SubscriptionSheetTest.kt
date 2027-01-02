package to.bitkit.ui.screens.subscriptions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.synonym.paykit.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.verifyBlocking
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitActionsUnderWay
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitFirstPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitRequestSender.Companion.ANSWER_WAIT
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSentRead
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitSubscriptionAcceptance
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.services.paykit.stubRecurringForLists
import to.bitkit.ui.components.SubscriptionRoute
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.theme.AppThemeSurface
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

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
    private val subject: Subject = Subject.Subscription(proposal.key)
    private val running = proposal.copy(isSubscribed = true)
    private val canceled = proposal.copy(status = PaykitIncomingRequest.Status.CANCELLED, acceptedAtMs = 1L)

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
        stubRecurringForLists()
        onBlocking { sentForLists() } doReturn PaykitSentRead(emptyList(), atMs = 0L)
        onBlocking { subscribe(any()) } doSuspendableAnswer {
            received = running
            PaykitSubscriptionAcceptance.Sent(PaykitFirstPayment(running))
        }
        onBlocking { endSubscription(any()) } doReturn false
    }
    private val actions = PaykitActionsUnderWay()
    private val pubkyRepo = mock<PubkyRepo> {
        on { namedContacts } doReturn MutableStateFlow(emptyList())
        onBlocking { isDeletingContact(any()) } doReturn false
    }

    private val lifecycleOwner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }
    private var isClosing by mutableStateOf(false)
    private val opened = mutableListOf<PaykitFirstPayment>()
    private var closed = 0
    private val toasts = mutableListOf<Toast>()
    private val collecting = CoroutineScope(Dispatchers.Unconfined)

    @Before
    fun setUp() {
        collecting.launch { ToastEventBus.events.collect { toasts += it } }
    }

    @After
    fun tearDown() = collecting.cancel()

    @Test
    fun `subscribing opens the payment due now, and the review doesn't close before its sheet is there`() {
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(listOf(PaykitFirstPayment(running)), opened)
        assertEquals(0, closed)
    }

    @Test
    fun `a payment due opens nothing in the place of a review that the user closes already`() {
        val answer = CompletableDeferred<Unit>()
        requests.stub {
            onBlocking { subscribe(any()) } doSuspendableAnswer {
                answer.await()
                received = running
                PaykitSubscriptionAcceptance.Sent(PaykitFirstPayment(running))
            }
        }
        show(SubscriptionRoute.Review(proposal.key))
        swipe()

        // Nothing is drawn again between the two.
        isClosing = true
        answer.complete(Unit)
        composeRule.waitForIdle()

        assertEquals(emptyList(), opened)
        assertEquals(1, closed)
    }

    @Test
    fun `the review closes without the screen of a new subscription when the list has that as ended already`() {
        stubSubscribe(listed = canceled, due = null)
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(1, closed)
        assertSubscribed(false)
    }

    @Test
    fun `the review closes without the payment due when the list has its subscription as ended already`() {
        stubSubscribe(listed = canceled, due = PaykitFirstPayment(running))
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(1, closed)
        assertEquals(emptyList(), opened)
    }

    @Test
    fun `the screen of a new subscription closes once the list has it as ended`() {
        showSubscribed()

        received = canceled
        requestChanges.tryEmit(Unit)
        composeRule.waitForIdle()

        assertEquals(1, closed)
    }

    @Test
    fun `the screen of a new subscription stays while the list doesn't tell that it ended`() {
        showSubscribed()
        val changes = mapOf(
            "missing" to { received = null },
            "unavailable" to { received = running.copy(status = PaykitIncomingRequest.Status.UNAVAILABLE) },
            "unreadable" to { readError = IOException() },
        )

        for ((name, change) in changes) {
            change()
            requestChanges.tryEmit(Unit)
            composeRule.waitForIdle()

            assertEquals(0, closed, name)
            assertSubscribed(true)
        }
    }

    @Test
    fun `the review of a proposal that ended closes also when the list can't be read again`() {
        endProposal { readError = IOException() }
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(1, closed)
    }

    @Test
    fun `the review of a proposal that expired closes once, also when the list has it no more`() {
        endProposal(PaykitRequestsError.Expired()) { received = null }
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(1, closed)
    }

    @Test
    fun `the review closes when Paykit keeps the acceptance, without the screen of a subscription that runs`() {
        requests.stub { onBlocking { subscribe(any()) } doReturn PaykitSubscriptionAcceptance.Kept }
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(1, closed)
        composeRule.onNodeWithTag("SubscriptionSubscribeSwipe").assertExists()
        assertEquals(emptyList(), opened)
        assertUnconfirmed()
    }

    @Test
    fun `its sheet closes and says so when Paykit keeps the cancel`() {
        received = running
        requests.stub { onBlocking { endSubscription(any()) } doReturn true }
        show(SubscriptionRoute.Cancel(running.key))

        swipe()

        assertEquals(1, closed)
        assertUnconfirmed()
    }

    @Test
    fun `nothing is said once the user closed the sheet, nor of an action that went through meanwhile`() {
        val answer = CompletableDeferred<Unit>()
        requests.stub {
            onBlocking { subscribe(any()) } doSuspendableAnswer {
                answer.await()
                PaykitSubscriptionAcceptance.Kept
            }
        }
        var presentation by mutableIntStateOf(0)
        val viewModel = createViewModel()
        composeRule.setContent {
            AppThemeSurface { key(presentation) { Sheet(SubscriptionRoute.Review(proposal.key), viewModel) } }
        }
        composeRule.waitForIdle()
        swipe()
        isClosing = true
        pass(ANSWER_WAIT)
        answer.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(1, closed)
        assertEquals(emptyList(), toasts)

        // It is under way until the lists show it.
        assertEquals(Action.ACCEPT, actions.actions.value[subject])
        isClosing = false
        presentation++
        composeRule.waitForIdle()
        pass(ANSWER_WAIT)
        assertEquals(2, closed)
        assertEquals(emptyList(), toasts)
    }

    @Test
    fun `an acceptance answered after the wait opens no payment, also while its sheet is still there`() {
        val answer = CompletableDeferred<Unit>()
        stubSlowSubscribe { answer.await() }
        val viewModel = createViewModel()
        composeRule.setContent { AppThemeSurface { Sheet(SubscriptionRoute.Review(proposal.key), viewModel) } }
        composeRule.waitForIdle()
        swipe()
        pass(ANSWER_WAIT)
        assertEquals(1, closed)
        assertUnconfirmed()
        toasts.clear()

        answer.complete(Unit)
        composeRule.waitForIdle()

        assertEquals(PaykitSubscription.State.ACTIVE, viewModel.uiState.value.subscriptions.single().state)
        assertEquals(emptyList(), opened)
        assertSubscribed(false)
        assertEquals(1, closed)
        assertEquals(emptyList(), toasts)
        verifyBlocking(requests) { subscribe(any()) }
    }

    @Test
    fun `the sheet says that the user subscribed when the payment due can't open, or not in time`() {
        val ends = mapOf<String, (SubscriptionsViewModel) -> Unit>(
            "in time" to { pass(1.seconds) },
            "at all" to { it.leaveFirstPayment() },
        )
        var viewModel by mutableStateOf(createViewModel())
        composeRule.setContent {
            AppThemeSurface { key(viewModel) { Sheet(SubscriptionRoute.Review(proposal.key), viewModel) } }
        }
        for ((name, end) in ends) {
            received = proposal
            opened.clear()
            viewModel = createViewModel()
            composeRule.waitForIdle()
            swipe()
            assertEquals(listOf(PaykitFirstPayment(running)), opened, name)
            pass(ANSWER_WAIT - 1.seconds)
            assertSubscribed(false)
            assertTrue(viewModel.isFirstPaymentWanted(), name)

            end(viewModel)
            composeRule.waitForIdle()

            assertSubscribed(true)
            assertFalse(viewModel.isFirstPaymentWanted(), "It opens no more, not $name")
            assertEquals(0, closed, name)
            assertEquals(emptyList(), toasts, name)
        }
    }

    @Test
    fun `a sheet drawn anew while the payment due opens says that the user subscribed, and gives it up`() {
        var drawn by mutableIntStateOf(0)
        val viewModel = createViewModel()
        composeRule.setContent {
            AppThemeSurface { key(drawn) { Sheet(SubscriptionRoute.Review(proposal.key), viewModel) } }
        }
        drawn++
        composeRule.waitForIdle()
        assertSubscribed(false)
        swipe()
        assertTrue(viewModel.isFirstPaymentWanted())

        drawn++
        composeRule.waitForIdle()

        assertSubscribed(true)
        assertFalse(viewModel.isFirstPaymentWanted(), "It opens from a sheet that is gone")
        pass(ANSWER_WAIT)
        assertSubscribed(true)
        assertEquals(listOf(PaykitFirstPayment(running)), opened)
        assertEquals(0, closed)
    }

    @Test
    fun `the sheet closes when the subscription ends or the user signs out while the payment due opens`() {
        var viewModel by mutableStateOf(createViewModel())
        var drawn by mutableIntStateOf(0)
        val changes = mapOf<String, () -> Unit>(
            "ends" to {
                received = canceled
                requestChanges.tryEmit(Unit)
            },
            "signs out" to { actions.reset() },
            "signs out, and the payment can't open" to {
                actions.reset()
                viewModel.leaveFirstPayment()
            },
            "signs out, and the sheet is drawn anew" to {
                actions.reset()
                drawn++
            },
        )
        composeRule.setContent {
            AppThemeSurface { key(viewModel, drawn) { Sheet(SubscriptionRoute.Review(proposal.key), viewModel) } }
        }
        for ((name, change) in changes) {
            received = proposal
            closed = 0
            viewModel = createViewModel()
            composeRule.waitForIdle()
            swipe()
            assertTrue(viewModel.isFirstPaymentWanted(), name)

            change()
            // Drawn first, as a phone does: the clock alone would run out for the sheet from before.
            composeRule.waitForIdle()
            pass(ANSWER_WAIT)

            assertEquals(1, closed, name)
            assertFalse(viewModel.isFirstPaymentWanted(), name)
            assertSubscribed(false)
            assertEquals(emptyList(), toasts, name)
        }
    }

    @Test
    fun `an acceptance whose steps take longer than the wait together pays its first payment once`() {
        val steps = List(4) { CompletableDeferred<Unit>() }
        requests.stub {
            onBlocking { subscribe(any()) } doSuspendableAnswer {
                for (step in steps.take(2)) {
                    step.await()
                    actions.onStep(subject)
                }
                steps[2].await()
                actions.onAnswered(subject)
                received = running
                steps[3].await()
                PaykitSubscriptionAcceptance.Sent(PaykitFirstPayment(running))
            }
        }
        show(SubscriptionRoute.Review(proposal.key))
        swipe()

        for (step in steps) {
            pass(ANSWER_WAIT - 1.seconds)
            assertEquals(emptyList(), opened)
            assertSubscribed(false)
            step.complete(Unit)
            composeRule.waitForIdle()
        }

        assertEquals(listOf(PaykitFirstPayment(running)), opened)
        assertEquals(0, closed)
        assertEquals(emptyList(), toasts)
        verifyBlocking(requests) { subscribe(any()) }
    }

    @Test
    fun `an acceptance that stops getting on closes its sheet as long after its last step`() {
        val step = CompletableDeferred<Unit>()
        stubSlowSubscribe {
            step.await()
            actions.onStep(subject)
            awaitCancellation()
        }
        show(SubscriptionRoute.Review(proposal.key))
        swipe()
        pass(ANSWER_WAIT - 1.seconds)
        step.complete(Unit)
        composeRule.waitForIdle()

        pass(ANSWER_WAIT - 1.seconds)
        assertEquals(0, closed)
        pass(1.seconds)
        assertEquals(1, closed)
        assertUnconfirmed()
        assertEquals(emptyList(), opened)
    }

    @Test
    fun `the wait goes on from the last step while the app is in the background`() {
        val answer = CompletableDeferred<Unit>()
        val read = CompletableDeferred<Unit>()
        stubSlowSubscribe(afterAnswer = { read.await() }) { answer.await() }
        show(SubscriptionRoute.Review(proposal.key))
        swipe()
        lifecycleOwner.lifecycle.currentState = Lifecycle.State.CREATED
        pass(1.seconds)
        answer.complete(Unit)
        composeRule.waitForIdle()
        pass(ANSWER_WAIT - 0.5.seconds)
        lifecycleOwner.lifecycle.currentState = Lifecycle.State.RESUMED
        composeRule.waitForIdle()
        assertSubscribed(false)

        lifecycleOwner.lifecycle.currentState = Lifecycle.State.CREATED
        pass(0.5.seconds)
        lifecycleOwner.lifecycle.currentState = Lifecycle.State.RESUMED
        composeRule.waitForIdle()
        assertSubscribed(true)

        read.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(emptyList(), opened)
        assertEquals(0, closed)
        assertEquals(emptyList(), toasts)
    }

    @Test
    fun `no payment opens after the wait when the sheet's own clock stood still, as while the phone sleeps`() {
        val read = CompletableDeferred<Unit>()
        stubSlowSubscribe(
            afterAnswer = {
                read.await()
                actions.onStep(subject)
            },
        )
        var viewModel by mutableStateOf(createViewModel())
        composeRule.setContent {
            AppThemeSurface { key(viewModel) { Sheet(SubscriptionRoute.Review(proposal.key), viewModel) } }
        }
        composeRule.waitForIdle()
        swipe()
        sleep(ANSWER_WAIT)
        read.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(emptyList(), opened, "Its sheet isn't asked for any more")
        assertSubscribed(true)
        assertEquals(0, closed)

        stubSlowSubscribe()
        received = proposal
        viewModel = createViewModel()
        composeRule.waitForIdle()
        swipe()
        assertEquals(listOf(PaykitFirstPayment(running)), opened, "Another swipe has its own time")
        assertTrue(viewModel.isFirstPaymentWanted())
        sleep(ANSWER_WAIT)
        assertFalse(viewModel.isFirstPaymentWanted(), "Its sheet is there too late")
    }

    @Test
    fun `the sheet says that the user subscribed when only the read of the first payment takes long`() {
        val read = CompletableDeferred<Unit>()
        stubSlowSubscribe(afterAnswer = { read.await() })

        assertSubscribedWithoutPayment(read)
    }

    @Test
    fun `the sheet says that the user subscribed when only the read of the list takes long`() {
        val read = CompletableDeferred<Unit>()
        stubSlowList(read)

        assertSubscribedWithoutPayment(read)
    }

    @Test
    fun `the sheet says so too when a read of the feed ended the acceptance before the list was read`() {
        val read = CompletableDeferred<Unit>()
        stubSlowList(read)

        assertSubscribedWithoutPayment(read) {
            actions.feedWasRead(actions.feedReadBegins())
            assertEquals(emptyMap(), actions.actions.value)
        }
    }

    @Test
    fun `the review closes when the subscription ended while the read of its first payment takes long`() {
        val read = CompletableDeferred<Unit>()
        stubSlowSubscribe(afterAnswer = { read.await() })
        show(SubscriptionRoute.Review(proposal.key))
        swipe()
        received = canceled
        requestChanges.tryEmit(Unit)
        composeRule.waitForIdle()
        assertEquals(0, closed)

        pass(ANSWER_WAIT)
        assertEquals(1, closed)
        assertSubscribed(false)

        read.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(1, closed)
        assertEquals(emptyList(), opened)
    }

    @Test
    fun `the review closes after a sign-out during its acceptance, and opens no payment, whenever that is answered`() {
        var viewModel by mutableStateOf(createViewModel())
        composeRule.setContent {
            AppThemeSurface { key(viewModel) { Sheet(SubscriptionRoute.Review(proposal.key), viewModel) } }
        }
        for (isLate in listOf(false, true)) {
            val answer = CompletableDeferred<Unit>()
            stubSlowSubscribe { answer.await() }
            received = proposal
            closed = 0
            viewModel = createViewModel()
            composeRule.waitForIdle()
            swipe()
            actions.reset()
            composeRule.waitForIdle()
            if (isLate) {
                pass(ANSWER_WAIT)
                assertEquals(1, closed)
            }

            answer.complete(Unit)
            composeRule.waitForIdle()

            assertEquals(1, closed, "$isLate")
            assertEquals(emptyList(), opened, "$isLate")
            assertSubscribed(false)
        }
    }

    @Test
    fun `the review of a proposal being ended never says that the user subscribed`() {
        val read = CompletableDeferred<Unit>()
        CoroutineScope(Dispatchers.Unconfined).launch {
            actions.run(Action.END, subject) {
                actions.onAnswered(subject)
                read.await()
            }
        }
        show(SubscriptionRoute.Review(proposal.key))

        pass(ANSWER_WAIT)

        assertEquals(1, closed)
        assertSubscribed(false)
        read.complete(Unit)
    }

    @Test
    fun `the review of a proposal that wasn't accepted stays`() {
        requests.stub { onBlocking { subscribe(any()) } doSuspendableAnswer { throw IOException() } }
        show(SubscriptionRoute.Review(proposal.key))

        swipe()

        assertEquals(0, closed)
    }

    @Test
    fun `a swipe that failed goes back, so a touch of it answers nothing`() {
        requests.stub {
            onBlocking { subscribe(any()) } doSuspendableAnswer { throw IOException() }
            onBlocking { endSubscription(any()) } doSuspendableAnswer { throw IOException() }
        }
        var shown by mutableStateOf<SubscriptionRoute>(SubscriptionRoute.Review(proposal.key))
        val viewModel = createViewModel()
        composeRule.setContent { AppThemeSurface { Sheet(shown, viewModel) } }
        composeRule.waitForIdle()

        swipe()
        swipe(moves = 3, step = 0.1f)
        verifyBlocking(requests) { subscribe(any()) }

        shown = SubscriptionRoute.Cancel(proposal.key)
        composeRule.waitForIdle()
        swipe()
        swipe(moves = 3, step = 0.1f)
        verifyBlocking(requests) { endSubscription(any()) }
        assertEquals(0, closed)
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
    }

    @Test
    fun `its sheet closes once the cancel went through`() {
        received = running
        val answer = CompletableDeferred<Unit>()
        requests.stub {
            onBlocking { endSubscription(any()) } doSuspendableAnswer {
                answer.await()
                false
            }
        }
        show(SubscriptionRoute.Cancel(running.key))

        swipe()
        assertEquals(0, closed)

        answer.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun `its sheet says nothing of the subscription being canceled being gone, and closes when the cancel ends`() {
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

        received = null
        requestChanges.tryEmit(Unit)
        composeRule.waitForIdle()

        composeRule.onNodeWithText(string(R.string.subscriptions__unavailable)).assertDoesNotExist()
        assertEquals(0, closed)

        answer.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun `a sheet opened again makes no second answer, and closes once the first went through`() {
        val routes = listOf(
            SubscriptionRoute.Review(proposal.key) to Action.ACCEPT,
            SubscriptionRoute.Cancel(proposal.key) to Action.END,
        )
        var shown by mutableStateOf<SubscriptionRoute>(routes.first().first)
        val viewModel = createViewModel()
        composeRule.setContent { AppThemeSurface { Sheet(shown, viewModel) } }
        for ((route, action) in routes) {
            shown = route
            closed = 0
            val answer = CompletableDeferred<Unit>()
            CoroutineScope(Dispatchers.Unconfined).launch {
                actions.run(action, Subject.Subscription(route.id)) { answer.await() }
            }
            composeRule.waitForIdle()

            swipe()
            verifyBlocking(requests, never()) { subscribe(any()) }
            verifyBlocking(requests, never()) { endSubscription(any()) }

            runBlocking { actions.run(action, Subject.Subscription("another")) {} }
            composeRule.waitForIdle()
            assertEquals(0, closed, "It is about something else")

            answer.complete(Unit)
            composeRule.waitForIdle()
            assertEquals(1, closed, "$route")
        }
    }

    @Test
    fun `a sheet closes when Paykit takes long to answer, also one opened again, and nothing is done twice`() {
        val cases = listOf(
            SubscriptionRoute.Review(proposal.key) to Action.ACCEPT,
            SubscriptionRoute.Cancel(proposal.key) to Action.END,
        )
        var shown by mutableStateOf<SubscriptionRoute>(cases.first().first)
        var presentation by mutableIntStateOf(0)
        val viewModel = createViewModel()
        composeRule.setContent { AppThemeSurface { key(presentation) { Sheet(shown, viewModel) } } }
        val open = { route: SubscriptionRoute ->
            shown = route
            presentation++
            composeRule.waitForIdle()
            closed = 0
        }
        for ((route, action) in cases) {
            val subject = Subject.Subscription(route.id)
            open(route)
            pass(ANSWER_WAIT)
            assertEquals(0, closed, "$action: nothing is under way yet")

            val answer = CompletableDeferred<Unit>()
            CoroutineScope(Dispatchers.Unconfined).launch { actions.run(action, subject) { answer.await() } }
            composeRule.waitForIdle()
            pass(ANSWER_WAIT - 1.seconds)
            assertEquals(0, closed, "$action")
            assertEquals(emptyList(), toasts, "$action")
            pass(1.seconds)
            assertEquals(1, closed, "$action")
            assertUnconfirmed()
            assertEquals(action, actions.actions.value[subject])

            open(route)
            pass(ANSWER_WAIT - 1.seconds)
            assertEquals(0, closed, "$action: it shows what is under way")
            pass(1.seconds)
            assertEquals(1, closed, "$action")

            answer.complete(Unit)
            composeRule.waitForIdle()
            assertEquals(1, closed, "$action: it closed already")
            assertUnconfirmed()
            toasts.clear()
        }
        verifyBlocking(requests, never()) { subscribe(any()) }
        verifyBlocking(requests, never()) { endSubscription(any()) }
    }

    @Test
    fun `the sheet to cancel a subscription doesn't wait longer for the steps of its acceptance`() {
        received = running
        val step = CompletableDeferred<Unit>()
        CoroutineScope(Dispatchers.Unconfined).launch {
            actions.run(Action.ACCEPT, subject) {
                step.await()
                actions.onStep(subject)
                awaitCancellation()
            }
        }
        show(SubscriptionRoute.Cancel(running.key))
        pass(ANSWER_WAIT - 1.seconds)
        step.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(0, closed)

        pass(1.seconds)
        assertEquals(1, closed)
    }

    @Test
    fun `an acceptance that ends late leaves the sheet to cancel the subscription open`() {
        received = running
        show(SubscriptionRoute.Cancel(running.key))

        for ((action, expected) in listOf(Action.ACCEPT to 0, Action.END to 1)) {
            runBlocking { actions.run(action, Subject.Subscription(running.key)) {} }
            composeRule.waitForIdle()
            assertEquals(expected, closed, "$action")
        }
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

    private fun swipe(moves: Int = 20, step: Float = 0.25f) {
        composeRule.onNodeWithTag("GRAB").performTouchInput {
            down(center)
            repeat(moves) { moveBy(Offset(x = width * step, y = 0f)) }
            up()
        }
        composeRule.waitForIdle()
    }

    private fun sleep(time: Duration) = ShadowSystemClock.advanceBy(time.toJavaDuration())

    private fun pass(time: Duration) {
        sleep(time)
        composeRule.mainClock.advanceTimeBy(time.inWholeMilliseconds)
        composeRule.waitForIdle()
    }

    private fun show(route: SubscriptionRoute) {
        val viewModel = createViewModel()
        composeRule.setContent { AppThemeSurface { Sheet(route, viewModel) } }
        composeRule.waitForIdle()
    }

    /** The acceptance goes out, and the list has the subscription as [listed] then. */
    private fun stubSubscribe(listed: PaykitIncomingRequest, due: PaykitFirstPayment?) = requests.stub {
        onBlocking { subscribe(any()) } doSuspendableAnswer {
            received = listed
            PaykitSubscriptionAcceptance.Sent(due)
        }
    }

    /** An acceptance that starts with a payment, and takes as long as [answer] and then [afterAnswer] do. */
    private fun stubSlowSubscribe(
        afterAnswer: suspend () -> Unit = {},
        answer: suspend () -> Unit = {},
    ) = requests.stub {
        onBlocking { subscribe(any()) } doSuspendableAnswer {
            answer()
            actions.onAnswered(subject)
            received = running
            afterAnswer()
            PaykitSubscriptionAcceptance.Sent(PaykitFirstPayment(running))
        }
    }

    /** An acceptance that starts with a payment, after which the list only comes with [read]. */
    private fun stubSlowList(read: CompletableDeferred<Unit>) {
        stubSlowSubscribe()
        requests.stub {
            onBlocking { recurringRequests() } doSuspendableAnswer {
                if (received == running) read.await()
                listOfNotNull(received)
            }
        }
    }

    /** Paykit accepted, and what is read after that only comes [late], once the sheet said so. */
    private fun assertSubscribedWithoutPayment(late: CompletableDeferred<Unit>, meanwhile: () -> Unit = {}) {
        show(SubscriptionRoute.Review(proposal.key))
        swipe()
        meanwhile()
        composeRule.waitForIdle()
        pass(ANSWER_WAIT - 1.seconds)
        assertSubscribed(false)
        pass(1.seconds)
        assertSubscribed(true)

        late.complete(Unit)
        composeRule.waitForIdle()

        assertSubscribed(true)
        assertEquals(emptyMap(), actions.actions.value)
        assertEquals(emptyList(), opened)
        assertEquals(emptyList(), toasts)
        assertEquals(0, closed)
        verifyBlocking(requests) { subscribe(any()) }
    }

    /** Shows the screen that says so once the user subscribed and nothing is due yet. */
    private fun showSubscribed() {
        stubSubscribe(listed = running, due = null)
        show(SubscriptionRoute.Review(proposal.key))
        swipe()
        assertSubscribed(true)
    }

    private fun createViewModel() =
        SubscriptionsViewModel(RuntimeEnvironment.getApplication(), requests, actions, pubkyRepo)

    private fun assertSubscribed(isShown: Boolean) {
        val title = composeRule.onNodeWithText(string(R.string.subscriptions__subscribed))
        if (isShown) title.assertExists() else title.assertDoesNotExist()
    }

    private fun assertUnconfirmed() = assertEquals(
        listOf(string(R.string.subscriptions__pending) to string(R.string.subscriptions__unanswered_description)),
        toasts.map { it.title to it.description },
    )

    @Composable
    private fun Sheet(route: SubscriptionRoute, viewModel: SubscriptionsViewModel) =
        CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
            SubscriptionSheet(
                viewModel = viewModel,
                initialRoute = route,
                onClose = { closed++ },
                onPay = { opened += it },
                isClosing = { isClosing },
                requestNotifications = {},
            )
        }

    private fun string(id: Int) = RuntimeEnvironment.getApplication().getString(id)
}
