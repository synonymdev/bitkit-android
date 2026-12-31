package to.bitkit.usecases

import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.ext.create
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainRebroadcastOutcome
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainOpenPayment
import to.bitkit.repositories.OnchainOpenPayment.State
import to.bitkit.repositories.OnchainOpenPaymentConflict
import to.bitkit.repositories.OnchainOpenPaymentRecipient
import to.bitkit.repositories.OnchainOpenPaymentsRepo
import to.bitkit.repositories.OnchainPaymentEvidence
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.PaykitAllowanceError
import to.bitkit.repositories.PaykitAllowanceRepo
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PaykitPaymentRequest
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.ActivityService
import to.bitkit.services.CoreService
import to.bitkit.test.BaseUnitTest
import to.bitkit.usecases.EarlierPaymentQuestion.WayOut
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EarlierPaymentUseCaseTest : BaseUnitTest() {
    private companion object {
        const val ADDRESS = "bcrt1qrecipientrecipientrecipient"
        const val OTHER_ADDRESS = "bcrt1qanother"
        val REQUEST_ID = PaykitPaymentRequestId("request", "payee")
    }

    private val open = MutableStateFlow(emptyList<OnchainOpenPayment>())
    private val openPayments = mock<OnchainOpenPaymentsRepo> { on { openPayments } doReturn open }
    private val activities = mutableMapOf<String, OnchainActivity>()
    private val activityService = mock<ActivityService>()
    private val coreService = mock<CoreService> { on { activity } doReturn activityService }
    private val lightningRepo = mock<LightningRepo>()
    private val pubkyRepo = mock<PubkyRepo> { on { contacts } doReturn MutableStateFlow(emptyList()) }
    private val proofRepo = mock<PaykitPaymentProofRepo>()
    private val allowanceRepo = mock<PaykitAllowanceRepo>()
    private val authorizeSendAgain = mock<AuthorizeSendAgainUseCase>()
    private val request = mock<PaykitPaymentRequest> { on { id } doReturn REQUEST_ID }
    private val sut = EarlierPaymentUseCase(
        openPayments,
        coreService,
        lightningRepo,
        pubkyRepo,
        proofRepo,
        allowanceRepo,
        authorizeSendAgain,
    )

    private val attempt = OnchainSendAttempt(
        walletId = "wallet0", attemptId = "attempt", requestId = REQUEST_ID, orderId = null,
        address = ADDRESS, amountSats = 700uL, isMaxAmount = false, feeRateSatsPerVByte = 1uL,
        isTransfer = false, channelId = null, tags = emptyList(), evidence = OnchainSendEvidence.Unknown,
        txid = "bb", candidateTxids = listOf("aa", "bb"),
    )

    @Before
    fun setUp() {
        whenever { activityService.onchainActivitiesByTxId(any(), anyOrNull()) }.doSuspendableAnswer {
            activities.filterKeys { key -> key in it.getArgument<Collection<String>>(0) }
        }
        whenever { openPayments.recipientOf(any()) }
            .thenReturn(OnchainOpenPaymentRecipient(emptyList(), listOf(ADDRESS), emptyList()))
        whenever { lightningRepo.hasLostCoin(any()) }.thenReturn(false)
        whenever { authorizeSendAgain(any()) }.thenReturn(Result.success(null))
        whenever { proofRepo.requestOfOnchainPayment(any()) }.thenReturn(Result.success(null))
        whenever { allowanceRepo.markManualOnly(any()) }.thenReturn(Result.success(Unit))
        whenever { lightningRepo.rebroadcastOnchain(any(), any()) }.doSuspendableAnswer { call ->
            runCatching {
                call.getArgument<suspend () -> Unit>(1)()
                OnchainRebroadcastOutcome.Accepted
            }
        }
    }

    private suspend fun open(
        state: State = State.DROPPED,
        attempt: OnchainSendAttempt? = null,
        isTransfer: Boolean = false,
    ) = OnchainOpenPayment("bb", listOf("aa", "bb"), state, attempt, isTransfer).also {
        open.value = listOf(it)
        whenever(openPayments.openPaymentConflict(any())).thenReturn(OnchainOpenPaymentConflict.Same(it))
        whenever(openPayments.openTransfer()).thenReturn(it.takeIf { isTransfer })
    }

    private fun activity(txid: String = "aa", isTransfer: Boolean = false) {
        activities[txid] = OnchainActivity.create(
            walletId = WalletScope.default, id = "id-$txid", txId = txid, txType = PaymentType.SENT, value = 1_000uL,
            fee = 141uL, address = ADDRESS, timestamp = 7uL, isTransfer = isTransfer,
        )
    }

    private fun new(address: String = OTHER_ADDRESS, isFromSavings: Boolean = true, name: String? = null) =
        NewPayment(OnchainPaymentEvidence(address), isFromSavings, name, request)

    @Test
    fun `only a payment to the same person is asked about`() = test {
        activity()
        val payment = open()
        assertNotNull(sut.questionBefore(new()))

        for (answer in listOf(
            OnchainOpenPaymentConflict.None,
            OnchainOpenPaymentConflict.Other,
            OnchainOpenPaymentConflict.Unknown(payment),
        )) {
            whenever(openPayments.openPaymentConflict(any())).thenReturn(answer)
            assertNull(sut.questionBefore(new()), answer.toString())
        }
    }

    @Test
    fun `a dropped payment is sent again, an unknown one is only looked at`() = test {
        activity()
        open(State.DROPPED)
        val dropped = requireNotNull(sut.questionBefore(new()))
        assertEquals(WayOut.SendAgain, dropped.wayOut)
        assertTrue(dropped.isDropped)
        assertEquals(1_000uL, dropped.amountSats)

        open(State.UNKNOWN)
        val unknown = requireNotNull(sut.questionBefore(new()))
        assertEquals(WayOut.ViewActivity, unknown.wayOut)
        assertEquals("id-aa", unknown.activityId)
        assertFalse(unknown.isDropped)
    }

    @Test
    fun `a payment without its activity has no way out and no amount`() = test {
        open()
        val question = requireNotNull(sut.questionBefore(new()))
        assertEquals(WayOut.None, question.wayOut)
        assertNull(question.amountSats)
    }

    @Test
    fun `an open send is only looked at, and stops another one from Savings by itself`() = test {
        activity()
        open(attempt = attempt)

        assertNull(sut.questionBefore(new()))
        val question = requireNotNull(sut.questionBefore(new(isFromSavings = false)))

        assertEquals(WayOut.ViewPending("bb", 700uL, REQUEST_ID), question.wayOut)
    }

    @Test
    fun `paying anyway is offered unless Savings would pay the same address`() = test {
        activity()
        open()
        assertFalse(requireNotNull(sut.questionBefore(new(ADDRESS))).canPayAnyway)
        assertTrue(requireNotNull(sut.questionBefore(new(ADDRESS, isFromSavings = false))).canPayAnyway)
        assertTrue(requireNotNull(sut.questionBefore(new(OTHER_ADDRESS))).canPayAnyway)
    }

    @Test
    fun `the recipient is the name of the new payment, else a short address`() = test {
        activity()
        open()
        assertEquals("Satoshi", sut.questionBefore(new(name = "Satoshi"))?.recipient)
        val short = requireNotNull(sut.questionBefore(new())?.recipient)
        assertTrue(short.length < ADDRESS.length && short.startsWith("bcrt1"), short)
    }

    @Test
    fun `a refusal asks without paying anyway, and not at all once a coin is gone`() = test {
        activity()
        open()
        val question = requireNotNull(sut.questionAfterRefusal("AA", new()))
        assertTrue(question.isRefusal && !question.canPayAnyway)
        assertEquals(WayOut.SendAgain, question.wayOut)

        whenever(lightningRepo.hasLostCoin("bb")).thenReturn(true)
        assertNull(sut.questionAfterRefusal("aa", new()))
        assertNull(sut.questionAfterRefusal("else", new()))

        // An unknown one is looked at, whatever became of its coins
        open(State.UNKNOWN)
        assertNotNull(sut.questionAfterRefusal("aa", new()))
    }

    @Test
    fun `sending again leaves the request to the user first and authorizes right before the broadcast`() = test {
        activity()
        open()
        val question = requireNotNull(sut.questionBefore(new()))
        whenever(proofRepo.requestOfOnchainPayment(listOf("aa", "bb")))
            .thenReturn(Result.success(REQUEST_ID to "payer"))

        assertEquals(OnchainRebroadcastOutcome.Accepted, sut.sendAgain(question, new()).getOrThrow())

        val order = inOrder(allowanceRepo, lightningRepo, authorizeSendAgain)
        order.verify(allowanceRepo).markManualOnly(request)
        order.verify(lightningRepo).rebroadcastOnchain(eq("bb"), any())
        val authorized = argumentCaptor<OnchainSendAgain>()
        order.verify(authorizeSendAgain)(authorized.capture())
        assertEquals(REQUEST_ID, authorized.firstValue.requestId)
        assertEquals("payer", authorized.firstValue.payerIdentity)
        assertEquals(1_000uL, authorized.firstValue.amountSats)
        assertEquals(listOf("aa", "bb"), authorized.firstValue.txids)
    }

    @Test
    fun `nothing is sent again when the request cannot be left to the user or a payment of it runs`() = test {
        activity()
        open()
        val question = requireNotNull(sut.questionBefore(new()))
        for (failure in listOf(IllegalStateException("disk"), PaykitAllowanceError.PaymentAlreadyRecorded)) {
            whenever(allowanceRepo.markManualOnly(any())).thenReturn(Result.failure(failure))
            assertSame(failure, sut.sendAgain(question, new()).exceptionOrNull())
        }
        verify(lightningRepo, never()).rebroadcastOnchain(any(), any())
    }

    @Test
    fun `a transfer, a refusal and unreadable records keep the earlier payment from being sent again`() = test {
        activity()
        open()
        val question = requireNotNull(sut.questionBefore(new()))
        val refusal = IllegalStateException("ended")
        whenever(authorizeSendAgain(any())).thenReturn(Result.failure(refusal))
        assertSame(refusal, sut.checkSendAgain(question).exceptionOrNull())
        assertSame(refusal, sut.sendAgain(question, new()).exceptionOrNull())

        whenever(authorizeSendAgain(any())).thenReturn(Result.success(null))
        whenever(proofRepo.requestOfOnchainPayment(any())).thenReturn(Result.failure(refusal))
        assertTrue(sut.checkSendAgain(question).isFailure)

        whenever(proofRepo.requestOfOnchainPayment(any())).thenReturn(Result.success(null))
        activity(isTransfer = true)
        assertIs<TransferUnavailableError>(sut.checkSendAgain(question).exceptionOrNull())
        activities.clear()
        assertIs<EarlierPaymentUnreadableError>(sut.checkSendAgain(question).exceptionOrNull())
    }

    @Test
    fun `paying anyway is noted at the earlier payment and the request, and stopped by neither`() = test {
        activity()
        open()
        val question = requireNotNull(sut.questionBefore(new()))
        whenever(openPayments.markPaidOtherwise(any())).doSuspendableAnswer { error("disk") }
        whenever(allowanceRepo.markManualOnly(any())).thenReturn(Result.failure(IllegalStateException("disk")))

        sut.onPayAnyway(question, new())

        verify(openPayments).markPaidOtherwise(listOf("aa", "bb"))
        verify(allowanceRepo).markManualOnly(request)
    }

    @Test
    fun `an earlier transfer is asked about with its amount, an open one from Savings is not`() = test {
        open(isTransfer = true)
        assertNull(sut.earlierTransfer(isFromSavings = true))

        activity(isTransfer = true)
        val transfer = requireNotNull(sut.earlierTransfer(isFromSavings = true))
        assertEquals(1_000uL to "id-aa", transfer.amountSats to transfer.activityId)

        open(attempt = attempt, isTransfer = true)
        assertNull(sut.earlierTransfer(isFromSavings = true))
        assertEquals(attempt, sut.earlierTransfer(isFromSavings = false)?.attempt)
    }

    @Test
    fun `a held request shows the payment that was open, and no note without it`() = test {
        activity()
        assertNull(sut.noteOnRequest(REQUEST_ID))
        whenever(openPayments.heldRequestTxid(REQUEST_ID)).thenReturn("aa")
        assertEquals(HeldRequestNote(1_000uL, 7uL), sut.noteOnRequest(REQUEST_ID))
    }
}
