package to.bitkit.usecases

import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import com.synonym.paykit.PaymentRequestLifecycleState
import kotlinx.coroutines.awaitCancellation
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
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.ext.create
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainRebroadcastOutcome
import to.bitkit.onchain.OnchainStoredTransaction
import to.bitkit.onchain.OnchainUtxo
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
import kotlin.test.assertFailsWith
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
    private val stored = mutableMapOf<String, OnchainStoredTransaction>()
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
        whenever { activityService.storedOnchainTransaction(any(), anyOrNull()) }.doSuspendableAnswer {
            stored[it.getArgument<String>(0)]
        }
        whenever { openPayments.droppedToSame(any()) }.doSuspendableAnswer {
            open.value.filter { it.state == State.DROPPED && it.attempt == null }
        }
        whenever { openPayments.recipientOf(any()) }
            .thenReturn(OnchainOpenPaymentRecipient(emptyList(), listOf(ADDRESS), emptyList()))
        whenever { lightningRepo.hasLostCoin(any()) }.thenReturn(false)
        whenever { authorizeSendAgain(any()) }.thenReturn(Result.success(null))
        whenever { proofRepo.requestOfOnchainPayment(any()) }.thenReturn(Result.success(null))
        whenever { allowanceRepo.markManualOnly(any()) }.thenReturn(Result.success(Unit))
        whenever { openPayments.isUnmarkedRequest(any()) }.thenReturn(false)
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
    fun `paying anyway beside the earlier payment is offered unless Savings would pay the same address`() = test {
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
        assertFalse(question.canPayAnyway)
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
    fun `a note goes again when nothing is sent, unless it was there before`() = test {
        activity()
        open()
        val question = requireNotNull(sut.questionBefore(new()))
        sut.sendAgain(question, new()).getOrThrow()
        verify(openPayments, never()).forgetUnmarkedRequest(any())

        whenever(allowanceRepo.markManualOnly(any())).thenReturn(Result.failure(IllegalStateException("disk")))
        whenever(openPayments.isUnmarkedRequest(any())).thenReturn(true)
        assertTrue(sut.sendAgain(question, new()).isFailure)
        whenever(openPayments.isUnmarkedRequest(any())).doSuspendableAnswer { error("unreadable") }
        assertTrue(sut.sendAgain(question, new()).isFailure)
        // Paid by hand all the same
        whenever(openPayments.isUnmarkedRequest(any())).thenReturn(false)
        whenever(openPayments.markPaidOtherwise(any(), any())).thenReturn(true)
        sut.onPayAnyway(question, new())
        verify(openPayments, never()).forgetUnmarkedRequest(any())

        assertTrue(sut.sendAgain(question, new()).isFailure)
        verify(openPayments).forgetUnmarkedRequest(REQUEST_ID)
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
        whenever(openPayments.markPaidOtherwise(any(), any())).doSuspendableAnswer { error("disk") }
        whenever(allowanceRepo.markManualOnly(any())).thenReturn(Result.failure(IllegalStateException("disk")))

        assertFalse(sut.onPayAnyway(question, new()))

        verify(openPayments).markPaidOtherwise(listOf("aa", "bb"), true)
        verify(allowanceRepo).markManualOnly(request)
    }

    @Test
    fun `the note of a payment that was not made goes again, and its request stays with the user`() = test {
        activity()
        open()
        val question = requireNotNull(sut.questionBefore(new()))
        whenever(allowanceRepo.markManualOnly(any())).thenReturn(Result.success(Unit))
        for (isNew in listOf(true, false)) {
            whenever(openPayments.markPaidOtherwise(any(), any())).thenReturn(isNew)
            assertEquals(isNew, sut.onPayAnyway(question, new()))
        }

        sut.takeBackPayAnyway(question)
        verify(openPayments).markPaidOtherwise(listOf("aa", "bb"), false)
        verify(allowanceRepo, times(2)).markManualOnly(request)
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

    @Test
    fun `a request has ended once its history says so and nothing pays it`() = test {
        fun of(name: String, state: PaymentRequestLifecycleState, isInFlight: Boolean = false) =
            mock<PaykitPaymentRequest> {
                on { id } doReturn PaykitPaymentRequestId(name, "payee")
                on { lifecycleState } doReturn state
                on { isPaymentInFlight } doReturn isInFlight
            }
        val pending = of("pending", PaymentRequestLifecycleState.PROPOSED)
        val paid = of("paid", PaymentRequestLifecycleState.PROOF_SUBMITTED)
        val rejected = of("rejected", PaymentRequestLifecycleState.REJECTED)
        val accepted = of("accepted", PaymentRequestLifecycleState.ACCEPTED)
        val inFlight = of("in-flight", PaymentRequestLifecycleState.PROOF_SUBMITTED, isInFlight = true)

        sut.keepNotesOf(listOf(pending), listOf(paid, rejected, accepted, inFlight, pending))

        verify(openPayments).keepHeldRequests(setOf(pending.id), setOf(paid.id, rejected.id))
    }

    // region a payment that replaces a dropped one

    private fun coin(txid: String) = OnchainOutpoint(txid, 0u)

    private suspend fun spendable(vararg coins: String) {
        val utxos = coins.map { OnchainUtxo(coin(it), 1_000uL, isConfirmed = true) }
        whenever(lightningRepo.listSpendableOutputs()).thenReturn(Result.success(utxos))
    }

    /** The dropped payment "bb" raised the fee of "aa" with one more coin. */
    private suspend fun bumped() = open().also {
        stored["aa"] = OnchainStoredTransaction(listOf(coin("11")), emptyList())
        stored["bb"] = OnchainStoredTransaction(listOf(coin("11"), coin("22")), emptyList())
    }

    private fun receipt(vararg coins: String) =
        OnchainPreparedReceipt("CC", coins.map(::coin), OTHER_ADDRESS, amountSats = 1_000uL)

    @Test
    fun `every spendable coin of the dropped payment is named, also one a fee bump added`() = test {
        bumped()
        spendable("11", "22", "33")
        assertEquals(listOf(coin("11"), coin("22")), sut.coinsToReplace(new()))

        // One is held: the other one still stops every version
        spendable("11", "33")
        assertEquals(listOf(coin("11")), sut.coinsToReplace(new()))
    }

    @Test
    fun `no coin is named when a version could still go through beside the new payment`() = test {
        bumped()
        // The added coin alone leaves the first version free
        spendable("22", "33")
        assertEquals(emptyList(), sut.coinsToReplace(new()))
        spendable("33")
        assertEquals(emptyList(), sut.coinsToReplace(new()))

        spendable("11", "22")
        whenever(lightningRepo.listSpendableOutputs()).thenReturn(Result.failure(IllegalStateException("closed")))
        assertEquals(emptyList(), sut.coinsToReplace(new()))
        spendable("11", "22")
        stored.remove("bb")
        assertEquals(emptyList(), sut.coinsToReplace(new()))
    }

    @Test
    fun `an earlier version that cannot be read is stopped by all coins of the newest`() = test {
        bumped()
        stored.remove("aa")
        spendable("11", "22")
        assertEquals(listOf(coin("11"), coin("22")), sut.coinsToReplace(new()))
        spendable("11")
        assertEquals(emptyList(), sut.coinsToReplace(new()))
    }

    @Test
    fun `only Savings replaces, for the same person, a dropped payment that closed`() = test {
        bumped()
        spendable("11", "22")
        assertEquals(emptyList(), sut.coinsToReplace(new(isFromSavings = false)))

        whenever(openPayments.openPaymentConflict(any())).thenReturn(OnchainOpenPaymentConflict.Other)
        assertEquals(emptyList(), sut.coinsToReplace(new()))
        open(State.UNKNOWN)
        assertEquals(emptyList(), sut.coinsToReplace(new()))
        open(attempt = attempt)
        assertEquals(emptyList(), sut.coinsToReplace(new()))
    }

    @Test
    fun `the question says replace only when the payment has the coins, whoever picked them`() = test {
        bumped()
        assertTrue(requireNotNull(sut.questionBefore(new(), listOf(coin("11"), coin("33")))).isReplaced)

        for (coins in listOf(emptyList(), listOf(coin("33")), listOf(coin("22")))) {
            val question = requireNotNull(sut.questionBefore(new(), coins))
            assertFalse(question.isReplaced, "$coins")
            assertTrue(question.canPayAnyway)
        }
        assertFalse(requireNotNull(sut.questionBefore(new(isFromSavings = false), listOf(coin("11")))).isReplaced)
    }

    @Test
    fun `Savings can pay the same address again only in the place of the dropped payment`() = test {
        activity()
        bumped()
        spendable("11", "22", "33")
        assertEquals(listOf(coin("11"), coin("22")), sut.coinsToReplace(new(ADDRESS)))

        val question = requireNotNull(sut.questionBefore(new(ADDRESS), listOf(coin("11"), coin("22"))))
        assertTrue(question.isReplaced)
        assertTrue(question.canPayAnyway)
        assertEquals(WayOut.SendAgain, question.wayOut)
        // No coin is shared, or not one of every version, so both could go through
        for (coins in listOf(emptyList(), listOf(coin("33")), listOf(coin("22"), coin("33")))) {
            val other = requireNotNull(sut.questionBefore(new(ADDRESS), coins))
            assertFalse(other.isReplaced, "$coins")
            assertFalse(other.canPayAnyway, "$coins")
        }

        assertFailsWith<EarlierPaymentNotReplacedError> { sut.onPrepared(question, new(ADDRESS), receipt("33")) }
        verify(openPayments, never()).markReplaced(any(), any())
        sut.onPrepared(question, new(ADDRESS), receipt("11", "22"))
        verify(openPayments).markReplaced(listOf("aa", "bb"), "CC")

        // Its send is open, or its coins are gone
        open(State.UNKNOWN)
        assertFalse(requireNotNull(sut.questionBefore(new(ADDRESS), listOf(coin("11")))).canPayAnyway)
        bumped()
        spendable("33")
        assertEquals(emptyList(), sut.coinsToReplace(new(ADDRESS)))
    }

    @Test
    fun `a prepared payment without the coins it was to replace is refused, another one is noted`() = test {
        bumped()
        val question = requireNotNull(sut.questionBefore(new(), listOf(coin("11"))))

        assertFailsWith<EarlierPaymentNotReplacedError> { sut.onPrepared(question, new(), receipt("33")) }
        assertFailsWith<EarlierPaymentNotReplacedError> { sut.onPrepared(question, new(), receipt("22")) }
        verify(openPayments, never()).markReplaced(any(), any())

        sut.onPrepared(question, new(), receipt("11", "33"))
        verify(openPayments).markReplaced(listOf("aa", "bb"), "CC")

        // Found by a server while the user approved
        open(State.UNKNOWN)
        assertFailsWith<EarlierPaymentNotReplacedError> { sut.onPrepared(question, new(), receipt("11")) }
    }

    @Test
    fun `a payment that was not to replace is never stopped, and noted when it does`() = test {
        bumped()
        val question = requireNotNull(sut.questionBefore(new()))
        sut.onPrepared(question, new(), receipt("33"))
        sut.onPrepared(null, new(), receipt("33"))
        verify(openPayments, never()).markReplaced(any(), any())

        sut.onPrepared(question, new(), receipt("11"))
        verify(openPayments).markReplaced(listOf("aa", "bb"), "CC")
    }

    @Test
    fun `the request of the replaced payment is noted, and a slow or failed answer stops nothing`() = test {
        bumped()
        val txids = listOf("aa", "bb")
        whenever(proofRepo.requestOfOnchainPayment(txids)).thenReturn(Result.success(REQUEST_ID to "payer"))
        sut.onPrepared(null, new(), receipt("11"))
        verify(openPayments).noteReplacedRequest(REQUEST_ID, txids, "CC")

        whenever(proofRepo.requestOfOnchainPayment(txids)).thenReturn(Result.failure(IllegalStateException("sdk")))
        sut.onPrepared(null, new(), receipt("11"))
        whenever(proofRepo.requestOfOnchainPayment(txids)).doSuspendableAnswer { awaitCancellation() }
        sut.onPrepared(null, new(), receipt("11"))
        verify(openPayments, times(3)).markReplaced(txids, "CC")
        verify(openPayments, times(1)).noteReplacedRequest(any(), any(), any())
    }

    @Test
    fun `replacing is not noted as a second payment, but the request is left to the user`() = test {
        bumped()
        val question = requireNotNull(sut.questionBefore(new(), listOf(coin("11"))))
        sut.onPayAnyway(question, new())
        verify(openPayments, never()).markPaidOtherwise(any(), any())
        verify(allowanceRepo).markManualOnly(request)
    }
    // endregion
}
