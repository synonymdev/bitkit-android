package to.bitkit.ui.screens.subscriptions

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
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
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.repositories.PaykitReceivingMethodsRepo
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitSubscriptionDraft
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import java.io.OutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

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
    private val signIn = MutableStateFlow<PubkySignIn?>(null)
    private val requests = mock<PaykitWalletRequests>()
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

    private fun createSut() = CreateSubscriptionViewModel(
        context = context,
        ioDispatcher = testDispatcher,
        requests = requests,
        pubkyRepo = pubkyRepo,
        targetsRepo = targetsRepo,
        receivingMethodsRepo = receivingMethodsRepo,
    )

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
        whenever(requests.sendSubscription(any(), any(), anyOrNull())).doSuspendableAnswer {
            gate.await()
            sent
        }
        val sut = createSut()
        val created = mutableListOf<PaykitSubscription>()

        repeat(2) { sut.create(draft, PAYER) { created += it } }
        assertTrue(sut.uiState.value.isCreating)
        gate.complete(Unit)
        advanceUntilIdle()

        verify(requests, times(1))
            .sendSubscription(PAYER, draft.copy(name = "Gym", description = "Every month"), uploadIcon = null)
        verify(pubkyRepo, never()).uploadAvatar(any(), anyOrNull(), anyOrNull())
        assertEquals(listOf("sent"), created.map { it.id })
        assertFalse(sut.uiState.value.isCreating)
    }

    @Test
    fun `an icon is uploaded only by the identity whose wallet sends the proposal`() = test {
        whenever(context.contentResolver).thenReturn(mock())
        val identity = checkNotNull(PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 6 }))
        val other = checkNotNull(PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 7 }))
        val own = PubkySignIn(identity, generation = 1L)
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(own))).thenReturn(Result.success("pubky://icon"))
        // The sign-in changes before the upload, or during it.
        val changed = PubkySignIn(identity, generation = 3L)
        whenever(pubkyRepo.uploadAvatar(any(), anyOrNull(), eq(changed)))
            .thenReturn(Result.failure(PubkyContactError.SignInChanged))
        val uploaded = mutableListOf<Result<String>>()
        whenever(requests.sendSubscription(any(), any(), any())).doSuspendableAnswer { call ->
            val upload = call.getArgument<suspend (String) -> String>(2)
            uploaded += runSuspendCatching { upload(identity) }
            sent
        }

        for (signedIn in listOf(own, null, PubkySignIn(other, generation = 2L), changed)) {
            signIn.value = signedIn
            val sut = createSut()
            withIcon { sut.loadIcon(mock()) }
            sut.create(draft, PAYER) {}
            advanceUntilIdle()
        }

        assertEquals("pubky://icon", uploaded.first().getOrThrow())
        assertEquals(4, uploaded.size)
        uploaded.drop(1).forEach { assertIs<PaykitWalletClosedError>(it.exceptionOrNull()) }
        verify(pubkyRepo, never()).uploadAvatar(any(), anyOrNull(), eq(PubkySignIn(other, generation = 2L)))
    }

    @Test
    fun `a proposal still goes out after its sheet closed, and a notice says so`() = test {
        val gate = CompletableDeferred<Unit>()
        whenever(requests.sendSubscription(any(), any(), anyOrNull())).doSuspendableAnswer {
            gate.await()
            sent
        }
        val sut = createSut()
        val created = mutableListOf<PaykitSubscription>()
        sut.create(draft, PAYER) { created += it }

        ToastEventBus.events.test {
            sut.viewModelScope.cancel()
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(QUEUED, awaitItem().description)
        }
        assertTrue(created.isEmpty())
    }

    @Test
    fun `a proposal Paykit could not send after its sheet closed is never told as queued`() = test {
        val gate = CompletableDeferred<Unit>()
        whenever(requests.sendSubscription(any(), any(), anyOrNull())).doSuspendableAnswer {
            gate.await()
            sent.copy(status = PaykitSentRequest.Status.FAILED)
        }
        val sut = createSut()
        sut.create(draft, PAYER) {}

        ToastEventBus.events.test {
            sut.viewModelScope.cancel()
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(Toast.ToastType.ERROR, awaitItem().type)
        }
    }

    @Test
    fun `a proposal to a contact that can't receive one says why`() = test {
        whenever(context.getString(R.string.wallet__payment_request_recipient_unavailable)).thenReturn("unavailable")
        whenever(requests.sendSubscription(any(), any(), anyOrNull()))
            .thenAnswer { throw PaykitRequestsError.RecipientUnavailable() }
        val sut = createSut()

        ToastEventBus.events.test {
            sut.create(draft, PAYER) {}
            advanceUntilIdle()

            assertEquals("unavailable", awaitItem().description)
        }
    }

    @Test
    fun `a proposal too long to send asks to shorten it`() = test {
        whenever(context.getString(R.string.subscriptions__content_too_long)).thenReturn("shorten")
        whenever(requests.sendSubscription(any(), any(), anyOrNull()))
            .thenAnswer { throw PaykitRequestsError.SubscriptionTooLong() }
        val sut = createSut()

        ToastEventBus.events.test {
            sut.create(draft, PAYER) {}
            advanceUntilIdle()

            assertEquals("shorten", awaitItem().description)
        }
        assertFalse(sut.uiState.value.isCreating)
    }

    @Test
    fun `a proposal that fails says so and can be tried again`() = test {
        whenever(requests.sendSubscription(any(), any(), anyOrNull())).thenAnswer { throw PaykitWalletClosedError() }
        val sut = createSut()
        val created = mutableListOf<PaykitSubscription>()

        ToastEventBus.events.test {
            sut.create(draft, PAYER) { created += it }
            advanceUntilIdle()

            assertEquals(Toast.ToastType.ERROR, awaitItem().type)
        }
        assertTrue(created.isEmpty())
        assertFalse(sut.uiState.value.isCreating)
    }
}
