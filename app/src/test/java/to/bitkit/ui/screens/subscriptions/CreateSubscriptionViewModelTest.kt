package to.bitkit.ui.screens.subscriptions

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.cash.turbine.test
import com.synonym.bitkitcore.PubkyException
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.Toast
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.repositories.PaykitReceivingMethodsRepo
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.paykit.PaykitRequestSender
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSendWatch
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitSubscriptionDraft
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.services.paykit.pausedWalletError
import to.bitkit.services.paykit.toSubscription
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import java.io.OutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class CreateSubscriptionViewModelTest : BaseUnitTest() {
    companion object {
        private const val PAYER = "payer"
        private const val QUEUED = "queued"
    }

    private val methods = MutableStateFlow(listOf(MethodId.Bolt11.rawValue))
    private val context = mock<Context> {
        on { getString(any()) } doReturn ""
        on { getString(R.string.subscriptions__proposal_queued_description) } doReturn QUEUED
    }
    private val changes = MutableSharedFlow<Unit>()
    private val requests = mock<PaykitWalletRequests> { on { changes } doReturn changes }
    private val signIn = MutableStateFlow<PubkySignIn?>(PubkySignIn("alice", generation = 1L))
    private val pubkyRepo = mock<PubkyRepo> {
        on { contacts } doReturn MutableStateFlow(emptyList())
        on { signIn } doReturn signIn
    }
    private val eligible = PaykitPaymentRequestTargets(
        targets = listOf(PaykitPaymentRequestTarget(PAYER)),
        status = PaykitPaymentRequestTargetsStatus.Loaded,
    )
    private val targetsRepo = mock<PaykitRequestTargetsRepo> {
        on { targets } doReturn flowOf(eligible)
    }
    private val receivingMethodsRepo = mock<PaykitReceivingMethodsRepo> {
        on { paykitReceivingMethods } doReturn methods
    }

    private val draft = PaykitSubscriptionDraft(
        amount = PaykitAmount(PaykitAsset.BTC, 1_000uL),
        name = " Gym ",
        description = " Every month ",
        frequency = SubscriptionFrequency.MONTHLY,
        expiresIn = 7.days,
        acceptedEndpointIdentifiers = listOf(MethodId.Bolt11.rawValue),
    )
    private val sent = PaykitSentRequest(
        id = "sent",
        payer = PAYER,
        sats = 1_000uL,
        note = "Gym",
        createdAtMs = 0L,
        frequency = SubscriptionFrequency.MONTHLY,
    )

    /** [sent] once Paykit has it. */
    private val queued = sent.copy(msgId = "message")

    private val online = MutableStateFlow(ConnectivityState.CONNECTED)
    private val connectivityRepo = mock<ConnectivityRepo> { on { isOnline } doReturn online }

    private fun createSut() = CreateSubscriptionViewModel(
        context = context,
        ioDispatcher = testDispatcher,
        requests = requests,
        sender = PaykitRequestSender(connectivityRepo, testDispatcher),
        pubkyRepo = pubkyRepo,
        targetsRepo = targetsRepo,
        receivingMethodsRepo = receivingMethodsRepo,
    )

    /** The model of a sheet, gone once the sheet's store is cleared. */
    private fun ViewModelStore.sut() = ViewModelProvider.create(
        this,
        viewModelFactory { initializer { createSut() } },
    )[CreateSubscriptionViewModel::class]

    /** The wallet keeps the order of the proposal, as it still may. */
    private fun PaykitSendWatch.keep() {
        assertTrue(mayKeep())
        onKept(sent)
    }

    /** The wallet keeps the order of each proposal, and then waits for Paykit's answer, one of [paykit] each. */
    private suspend fun keepsThenAwaits(vararg paykit: CompletableDeferred<PaykitSentRequest>) {
        val answers = ArrayDeque(paykit.toList())
        whenever(requests.sendSubscription(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<PaykitSendWatch>(2).keep()
            answers.removeFirst().await()
        }
    }

    /** Android's decoder gives a bitmap that compresses to one byte. */
    private inline fun withIcon(block: () -> Unit) {
        val bitmap = mock<Bitmap> {
            on { compress(any(), any(), any()) } doAnswer {
                it.getArgument<OutputStream>(2).write(1)
                true
            }
        }
        val source = mock<ImageDecoder.Source>()
        mockStatic(ImageDecoder::class.java) { if (it.method.name == "decodeBitmap") bitmap else source }
            .use { block() }
    }

    @Test
    fun `the ways to be paid follow the wallet`() = test {
        val sut = createSut()
        assertEquals(listOf(MethodId.Bolt11.rawValue), sut.uiState.value.receivingMethods)

        methods.value = listOf(MethodId.UsdtArbitrum.rawValue)

        assertEquals(listOf(MethodId.UsdtArbitrum.rawValue), sut.uiState.value.receivingMethods)
    }

    @Test
    fun `only contacts that can receive payment requests can be chosen`() = test {
        val sut = createSut()
        backgroundScope.launch { sut.targets.collect {} }
        runCurrent()

        assertEquals(eligible, sut.targets.value)

        sut.loadContactsIfNeeded()

        verify(targetsRepo).loadContactsIfNeeded()
    }

    @Test
    fun `a subscription is proposed once with its texts trimmed`() = test {
        val gate = CompletableDeferred<Unit>()
        whenever(requests.sendSubscription(any(), any(), any(), any())).doSuspendableAnswer {
            gate.await()
            sent
        }
        val sut = createSut()

        repeat(2) { sut.create(draft, PAYER) }
        assertTrue(sut.uiState.value.isCreating)
        gate.complete(Unit)
        advanceUntilIdle()

        verify(requests, times(1))
            .sendSubscription(eq(PAYER), eq(draft.copy(name = "Gym", description = "Every month")), any(), any())
        verify(pubkyRepo, never()).uploadAvatar(any(), anyOrNull(), anyOrNull())
        assertEquals("sent", sut.uiState.value.created?.id)
        assertFalse(sut.uiState.value.isCreating)
    }

    @Test
    fun `a proposal still goes out after its sheet closed, and a notice says so`() = test {
        val gate = CompletableDeferred<Unit>()
        whenever(requests.sendSubscription(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<PaykitSendWatch>(2).keep()
            gate.await()
            queued
        }
        val store = ViewModelStore()
        store.sut().create(draft, PAYER)

        ToastEventBus.events.test {
            store.clear()
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(QUEUED, awaitItem().description)
        }
    }

    @Test
    fun `a proposal Paykit doesn't answer is shown after five seconds, and then as it is listed`() = test {
        val gate = CompletableDeferred<Unit>()
        whenever(requests.sendSubscription(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<PaykitSendWatch>(2).keep()
            gate.await()
            throw WalletException.NotJoined()
        }
        val failed = sent.copy(status = PaykitSentRequest.Status.FAILED)
        whenever(requests.sentRequests()).thenReturn(listOf(failed))
        val sut = createSut()

        ToastEventBus.events.test {
            sut.create(draft, PAYER)
            advanceTimeBy(4.seconds)
            runCurrent()
            assertTrue(sut.uiState.value.isCreating)
            assertNull(sut.uiState.value.created)
            advanceTimeBy(2.seconds)
            assertFalse(sut.uiState.value.isCreating)
            assertEquals(sent.toSubscription(), sut.uiState.value.created)
            expectNoEvents()

            // The wallet told of the refused order before the screen had one to look for.
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(Toast.ToastType.ERROR, awaitItem().type)
        }
        assertEquals(true, sut.uiState.value.created?.hasFailed)
        verify(requests, times(1)).sendSubscription(any(), any(), any(), any())
    }

    @Test
    fun `a proposal is told as queued once, and only when Paykit has it, also after its sheet showed it`() = test {
        for (isShownFirst in listOf(false, true)) {
            val paykit = CompletableDeferred<PaykitSentRequest>()
            keepsThenAwaits(paykit)
            val store = ViewModelStore()
            val sut = store.sut()
            sut.create(draft, PAYER)

            ToastEventBus.events.test {
                if (!isShownFirst) store.clear()
                advanceTimeBy(6.seconds)
                assertEquals(sent.toSubscription(), sut.uiState.value.created)
                store.clear()
                expectNoEvents()

                paykit.complete(queued)
                advanceUntilIdle()

                assertEquals(QUEUED, awaitItem().description)
                expectNoEvents()
            }
        }
    }

    @Test
    fun `a proposal that is delivered already isn't told as queued after its sheet closed`() = test {
        for (isShownFirst in listOf(true, false)) {
            val paykit = CompletableDeferred<PaykitSentRequest>()
            keepsThenAwaits(paykit)
            val store = ViewModelStore()
            store.sut().create(draft, PAYER)

            ToastEventBus.events.test {
                if (isShownFirst) advanceTimeBy(6.seconds)
                store.clear()

                paykit.complete(queued.copy(status = PaykitSentRequest.Status.REQUESTED))
                advanceUntilIdle()

                expectNoEvents()
            }
        }
    }

    @Test
    fun `a proposal shown without Paykit's answer goes on to queued once that comes`() = test {
        val paykit = CompletableDeferred<PaykitSentRequest>()
        keepsThenAwaits(paykit)
        val sut = createSut()
        sut.create(draft, PAYER)
        advanceTimeBy(6.seconds)
        assertEquals(sent.toSubscription(), sut.uiState.value.created)

        paykit.complete(queued)
        advanceUntilIdle()

        assertEquals(queued.toSubscription(), sut.uiState.value.created)
        assertNotEquals(sent.toSubscription(), queued.toSubscription())
    }

    @Test
    fun `an earlier proposal that ends late changes nothing of the one being sent`() = test {
        val ends = listOf<(CompletableDeferred<PaykitSentRequest>) -> Unit>(
            { it.complete(sent.copy(status = PaykitSentRequest.Status.REQUESTED)) },
            { it.completeExceptionally(WalletException.NotJoined()) },
        )
        for (end in ends) {
            clearInvocations(requests)
            val first = CompletableDeferred<PaykitSentRequest>()
            val second = CompletableDeferred<PaykitSentRequest>()
            keepsThenAwaits(first, second)
            val sut = createSut()
            sut.create(draft, PAYER)
            advanceTimeBy(6.seconds)
            assertEquals(sent.toSubscription(), sut.uiState.value.created)
            sut.create(draft, PAYER)

            end(first)
            runCurrent()

            assertTrue(sut.uiState.value.isCreating)
            sut.create(draft, PAYER)
            verify(requests, times(2)).sendSubscription(any(), any(), any(), any())
            val next = sent.copy(id = "next")
            second.complete(next)
            advanceUntilIdle()
            assertEquals(next.toSubscription(), sut.uiState.value.created)
            assertFalse(sut.uiState.value.isCreating)
        }
    }

    @Test
    fun `a proposal Paykit could not send after its sheet closed is never told as queued`() = test {
        val refused = CompletableDeferred<PaykitSentRequest>()
        val undelivered = CompletableDeferred<PaykitSentRequest>()
        keepsThenAwaits(refused, undelivered)
        repeat(2) {
            val store = ViewModelStore()
            store.sut().create(draft, PAYER)
            store.clear()
        }

        ToastEventBus.events.test {
            refused.completeExceptionally(WalletException.NotJoined())
            undelivered.complete(sent.copy(status = PaykitSentRequest.Status.FAILED))
            advanceUntilIdle()

            repeat(2) { assertEquals(Toast.ToastType.ERROR, awaitItem().type) }
            expectNoEvents()
        }
    }

    @Test
    fun `a proposal whose wallet closed during the send is shown, so it isn't proposed twice`() = test {
        val paykit = CompletableDeferred<PaykitSentRequest>()
        keepsThenAwaits(paykit)
        val sut = createSut()

        ToastEventBus.events.test {
            sut.create(draft, PAYER)
            advanceTimeBy(1.seconds)
            paykit.completeExceptionally(WalletException.Closed())
            runCurrent()

            expectNoEvents()
        }
        assertEquals(sent.toSubscription(), sut.uiState.value.created)
        assertFalse(sut.uiState.value.isCreating)

        val found = sent.copy(status = PaykitSentRequest.Status.REQUESTED)
        whenever(requests.sentRequests()).thenReturn(listOf(found))
        changes.emit(Unit)
        advanceUntilIdle()
        assertEquals(found.toSubscription(), sut.uiState.value.created)
    }

    @Test
    fun `a sign-out or another sign-in is told nothing of a proposal sent before it`() = test {
        val signOut = CompletableDeferred<PaykitSentRequest>()
        val another = CompletableDeferred<PaykitSentRequest>()
        keepsThenAwaits(signOut, another)
        for ((refused, next) in listOf(signOut to null, another to PubkySignIn("bob", generation = 2L))) {
            signIn.value = PubkySignIn("alice", generation = 1L)
            val store = ViewModelStore()
            store.sut().create(draft, PAYER)

            ToastEventBus.events.test {
                store.clear()
                signIn.value = next
                // Past the wait for Paykit's answer.
                advanceTimeBy(6.seconds)
                refused.completeExceptionally(WalletException.NotJoined())
                advanceUntilIdle()

                expectNoEvents()
            }
        }
    }

    @Test
    fun `another sign-in is never shown a proposal sent before it, whether it is queued or sent by then`() = test {
        for (isQueuedFirst in listOf(false, true)) {
            signIn.value = PubkySignIn("alice", generation = 1L)
            val paykit = CompletableDeferred<PaykitSentRequest>()
            keepsThenAwaits(paykit)
            val sut = createSut()
            sut.create(draft, PAYER)
            advanceTimeBy(1.seconds)

            signIn.value = PubkySignIn("bob", generation = 2L)
            if (isQueuedFirst) advanceTimeBy(6.seconds)
            assertNull(sut.uiState.value.created)
            paykit.complete(sent)
            advanceUntilIdle()

            assertNull(sut.uiState.value.created)
            assertFalse(sut.uiState.value.isCreating)
        }
    }

    @Test
    fun `a proposal being sent keeps the icon it is sent with`() = test {
        whenever(context.contentResolver).thenReturn(mock())
        whenever(requests.sendSubscription(any(), any(), any(), any())).doSuspendableAnswer { awaitCancellation() }
        val sut = createSut()
        sut.create(draft, PAYER)

        withIcon { sut.loadIcon(mock()) }

        assertNull(sut.uiState.value.iconUri)
        assertFalse(sut.uiState.value.isLoadingIcon)
        sut.leaveProposal()
    }

    @Test
    fun `a proposal isn't begun without a network, and says so at once`() = test {
        whenever(context.getString(R.string.hardware__send_broadcast_failed_text)).thenReturn("offline")
        online.value = ConnectivityState.DISCONNECTED
        val sut = createSut()

        ToastEventBus.events.test {
            sut.create(draft, PAYER)

            assertFalse(sut.uiState.value.isCreating)
            assertEquals("offline", awaitItem().description)
        }
        verify(requests, never()).sendSubscription(any(), any(), any(), any())
    }

    @Test
    fun `a proposal that ends while its icon is uploaded is never sent`() = test {
        whenever(context.contentResolver).thenReturn(mock())
        whenever(context.getString(R.string.hardware__send_broadcast_failed_text)).thenReturn("offline")
        val ending = mapOf<String?, (CreateSubscriptionViewModel, ViewModelStore) -> Unit>(
            null to { sut, _ -> sut.leaveProposal() },
            "" to { _, store -> store.clear() },
            "offline" to { _, _ -> online.value = ConnectivityState.DISCONNECTED },
        )
        for ((told, end) in ending) {
            online.value = ConnectivityState.CONNECTED
            val icon = CompletableDeferred<Result<String>>()
            whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), anyOrNull()))
                .doSuspendableAnswer { withContext(NonCancellable) { icon.await() } }
            val store = ViewModelStore()
            val sut = store.sut()
            withIcon { sut.loadIcon(mock()) }

            ToastEventBus.events.test {
                sut.create(draft, PAYER)
                assertTrue(sut.uiState.value.isCreating)
                end(sut, store)
                runCurrent()

                if (told == "offline") assertEquals(told, awaitItem().description)
                if (told != "") assertFalse(sut.uiState.value.isCreating)
                icon.complete(Result.success("pubky://icon"))
                advanceUntilIdle()
                expectNoEvents()
            }
        }
        // One that still reaches the wallet may not keep its order there, so it isn't sent.
        val watches = argumentCaptor<PaykitSendWatch>()
        verify(requests, atLeast(0)).sendSubscription(any(), any(), watches.capture(), any())
        assertTrue(watches.allValues.none { it.mayKeep() })
    }

    @Test
    fun `a proposal left for its details once its order is kept goes on, and can't be sent twice`() = test {
        val gate = CompletableDeferred<Unit>()
        whenever(requests.sendSubscription(any(), any(), any(), any())).doSuspendableAnswer {
            it.getArgument<PaykitSendWatch>(2).keep()
            gate.await()
            sent
        }
        val sut = createSut()
        sut.create(draft, PAYER)

        sut.leaveProposal()
        assertTrue(sut.uiState.value.isCreating)
        sut.create(draft, PAYER)
        gate.complete(Unit)
        advanceUntilIdle()

        verify(requests, times(1)).sendSubscription(any(), any(), any(), any())
        assertEquals("sent", sut.uiState.value.created?.id)
    }

    @Test
    fun `a proposal to a contact that can't receive one says why`() = test {
        whenever(context.getString(R.string.wallet__payment_request_recipient_unavailable)).thenReturn("unavailable")
        whenever(requests.sendSubscription(any(), any(), any(), any()))
            .thenAnswer { throw PaykitRequestsError.RecipientUnavailable() }
        val sut = createSut()

        ToastEventBus.events.test {
            sut.create(draft, PAYER)
            advanceUntilIdle()

            assertEquals("unavailable", awaitItem().description)
        }
    }

    @Test
    fun `a proposal too long to send asks to shorten it`() = test {
        whenever(context.getString(R.string.subscriptions__content_too_long)).thenReturn("shorten")
        whenever(requests.sendSubscription(any(), any(), any(), any()))
            .thenAnswer { throw PaykitRequestsError.SubscriptionTooLong() }
        val sut = createSut()

        ToastEventBus.events.test {
            sut.create(draft, PAYER)
            advanceUntilIdle()

            assertEquals("shorten", awaitItem().description)
        }
        assertFalse(sut.uiState.value.isCreating)
    }

    @Test
    fun `a proposal goes out only in the sign-in it was begun in, and ends quietly after it`() = test {
        val answers = mutableListOf<Boolean>()
        whenever(requests.sendSubscription(any(), any(), any(), any())).doSuspendableAnswer {
            val isCurrent = it.getArgument<() -> Boolean>(3)
            answers += isCurrent()
            signIn.value = PubkySignIn("bob", generation = 2L)
            answers += isCurrent()
            throw PubkyContactError.SignInChanged
        }
        val sut = createSut()

        ToastEventBus.events.test {
            sut.create(draft, PAYER)
            advanceUntilIdle()

            expectNoEvents()
        }
        assertEquals(listOf(true, false), answers)
        assertFalse(sut.uiState.value.isCreating)
    }

    @Test
    fun `an icon is uploaded only in the sign-in its proposal was begun in, which else ends quietly`() = test {
        whenever(context.contentResolver).thenReturn(mock())
        val begunIn = PubkySignIn("alice", generation = 1L)
        whenever(pubkyRepo.signIn).thenReturn(MutableStateFlow(begunIn))
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(begunIn)))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val sut = createSut()
        withIcon { sut.loadIcon(mock()) }

        ToastEventBus.events.test {
            sut.create(draft, PAYER)
            advanceUntilIdle()

            expectNoEvents()
        }
        verify(pubkyRepo).uploadAvatar(any(), anyOrNull(), eq(begunIn))
        verify(requests, never()).sendSubscription(any(), any(), any(), any())
    }

    @Test
    fun `an icon that can't be uploaded shows a retry hint, never the server's own text`() = test {
        whenever(context.getString(R.string.other__try_again)).thenReturn("Please try again.")
        whenever(context.getString(R.string.common__error)).thenReturn("Oops")
        whenever(context.contentResolver).thenReturn(mock())
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), anyOrNull()))
            .thenReturn(Result.failure(PubkyException.WriteFailed("error sending request for url")))
        val sut = createSut()
        withIcon { sut.loadIcon(mock()) }

        ToastEventBus.events.test {
            sut.create(draft, PAYER)
            advanceUntilIdle()

            assertEquals("Oops" to "Please try again.", awaitItem().let { it.title to it.description })
        }
        verify(requests, never()).sendSubscription(any(), any(), any(), any())
    }

    @Test
    fun `a paused phone's proposal is refused before its icon is uploaded`() = test {
        whenever(context.contentResolver).thenReturn(mock())
        whenever(context.getString(R.string.subscriptions__phone_paused_title)).thenReturn("Paused")
        whenever(context.getString(R.string.subscriptions__phone_paused_description)).thenReturn("Another phone")
        whenever(requests.isWalletPaused).thenReturn(true)
        val paused = pausedWalletError()
        whenever(requests.sendSubscription(any(), any(), any(), any())).thenAnswer { throw paused }
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), anyOrNull())).thenReturn(Result.success("pubky://icon"))
        val sut = createSut()
        withIcon { sut.loadIcon(mock()) }

        ToastEventBus.events.test {
            sut.create(draft, PAYER)
            advanceUntilIdle()

            assertEquals("Paused" to "Another phone", awaitItem().let { it.title to it.description })
        }
        verify(pubkyRepo, never()).uploadAvatar(any(), anyOrNull(), anyOrNull())
        assertFalse(sut.uiState.value.isCreating)
    }

    @Test
    fun `a proposal that fails says so and can be tried again`() = test {
        whenever(requests.sendSubscription(any(), any(), any(), any())).thenAnswer { throw PaykitWalletClosedError() }
        val sut = createSut()

        ToastEventBus.events.test {
            sut.create(draft, PAYER)
            advanceUntilIdle()

            assertEquals(Toast.ToastType.ERROR, awaitItem().type)
        }
        assertNull(sut.uiState.value.created)
        assertFalse(sut.uiState.value.isCreating)
    }

    @Test
    fun `a proposal refused as another phone goes on with the wallet says so`() = test {
        whenever(context.getString(R.string.subscriptions__phone_paused_title)).thenReturn("Paused")
        whenever(context.getString(R.string.subscriptions__phone_paused_description)).thenReturn("Another phone")
        val paused = pausedWalletError()
        whenever(requests.sendSubscription(any(), any(), any(), any())).thenAnswer { throw paused }
        val sut = createSut()

        ToastEventBus.events.test {
            sut.create(draft, PAYER)
            advanceUntilIdle()

            assertEquals("Paused" to "Another phone", awaitItem().let { it.title to it.description })
        }
        assertFalse(sut.uiState.value.isCreating)
    }
}
