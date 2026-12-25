package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.RequestId
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.OnchainSendInput
import to.bitkit.test.BaseUnitTest
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** What the wallet keeps of the Paykit payment [attemptId] from savings, which the network refused. */
internal fun refusedPaykitSend(attemptId: String) = OnchainSendAttempt(
    walletId = "wallet",
    attemptId = "send",
    requestId = null,
    orderId = null,
    address = "address",
    amountSats = 1_000uL,
    isMaxAmount = false,
    feeRateSatsPerVByte = 1uL,
    isTransfer = false,
    channelId = null,
    tags = emptyList(),
    evidence = OnchainSendEvidence.Rejected,
    txid = "ab".repeat(32),
    originalInputs = listOf(OnchainSendInput("ee".repeat(32), 0u)),
    candidateTxids = listOf("ab".repeat(32)),
    paykitAttemptId = attemptId,
)

/** Whether [send] is offered again, may go out again, and passes the check right before it does. */
internal suspend fun PaykitSavingsRetry.answers(send: OnchainSendAttempt): List<Boolean> = listOf(
    isOffered(send),
    runCatching { authorize(send) }.isSuccess,
    runCatching { submissionCheck(send).invoke() }.isSuccess,
)

class PaykitSavingsRetryTest : BaseUnitTest() {
    companion object {
        private const val ATTEMPT = "attempt"
        private const val NOW_MS = 1_000_000L
        private val FIRST = "ab".repeat(32)
        private val SECOND = "cd".repeat(32)
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val lightningRepo = mock<LightningRepo>()
    private val rails = mock<PaykitLivePaymentRails>()
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(nowMs)
    }
    private var nowMs = NOW_MS
    private lateinit var journal: PaykitMethodJournal
    private lateinit var requests: PaykitWalletRequests
    private lateinit var sut: PaykitSavingsRetry

    @Before
    fun setUp() {
        journal = PaykitMethodJournal(
            PaykitJsonFile(File(folder.root, "journal.json"), ListSerializer(PaykitMethodAttempt.serializer())) {
                emptyList()
            },
        )
        requests = mock()
        whenever(requests.journal).thenReturn(journal)
        whenever { requests.incomingRequests() }.thenReturn(listOf(request()))
        whenever(requests.review(any())).thenAnswer {
            val request = it.getArgument<PaykitIncomingRequest>(0)
            PaykitReviewedRequest(request.key, request.expiresAtMs, clock)
        }
        whenever { requests.isPayeeBlocked(any()) }.thenReturn(false)
        whenever { lightningRepo.onchainCandidatesNeverReachedNetwork(any()) }.thenReturn(true)
        journal.begin(payment(paysFor = request().key))
        sut = PaykitSavingsRetry(requests, rails, lightningRepo, clock)
    }

    @Test
    fun `a refused payment may go out again, an unanswered one only once a sync shows it never arrived`() = test {
        assertTrue(sut.isOffered(send(OnchainSendEvidence.Rejected)))
        assertTrue(sut.isOffered(send(OnchainSendEvidence.Unknown)))

        whenever { lightningRepo.onchainCandidatesNeverReachedNetwork(any()) }.thenReturn(false)
        assertFalse(sut.isOffered(send(OnchainSendEvidence.Unknown)))
        whenever { lightningRepo.onchainCandidatesNeverReachedNetwork(any()) }.thenAnswer { error("no sync") }
        assertFalse(sut.isOffered(send(OnchainSendEvidence.Unknown)))
        assertFalse(sut.isOffered(send(OnchainSendEvidence.Accepted)))
    }

    @Test
    fun `a request's payment goes out again only while the request can still be paid`() = test {
        val sent = send(OnchainSendEvidence.Rejected, txids = listOf(FIRST, SECOND))
        val open = listOf(
            PaykitIncomingRequest.Status.PAYABLE,
            PaykitIncomingRequest.Status.HELD,
            PaykitIncomingRequest.Status.BEING_PAID,
            PaykitIncomingRequest.Status.MAY_BE_PAID,
        )
        for (status in PaykitIncomingRequest.Status.entries) {
            whenever { requests.incomingRequests() }.thenReturn(listOf(request(status)))

            assertEquals(status in open, sut.isOffered(sent), "$status")
            assertEquals(status in open, runCatching { sut.authorize(sent) }.isSuccess, "$status")
        }
        val ended = listOf(emptyList(), listOf(request(PaykitIncomingRequest.Status.MAY_BE_PAID, expiresAtMs = NOW_MS)))
        for (incoming in ended) {
            whenever { requests.incomingRequests() }.thenReturn(incoming)

            assertFalse(sut.isOffered(sent))
            assertFailsWith<OnchainSendBlockedError> { sut.authorize(sent) }
        }
    }

    @Test
    fun `a subscription's payment never goes out again once Paykit pays nothing of it`() = test {
        val due = request(PaykitIncomingRequest.Status.BEING_PAID)
            .copy(isSubscribed = true, period = BillingPeriod(0uL, 1uL))
        journal.begin(payment(paysFor = due.key).copy(attemptId = "period"))
        val sent = send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = "period")
        whenever { requests.duePayments() }.thenReturn(listOf(due))
        assertTrue(sut.isOffered(sent))
        sut.authorize(sent)
        sut.submissionCheck(sent).invoke()

        whenever { requests.duePayments() }.thenReturn(listOf(due.copy(isContradictory = true)))

        assertFalse(sut.isOffered(sent))
        assertFailsWith<OnchainSendBlockedError> { sut.authorize(sent) }
        assertFailsWith<OnchainSendBlockedError> { sut.submissionCheck(sent) }
    }

    @Test
    fun `a request that expires while its transaction waits for the node stops the retry`() = test {
        val recheck = sut.submissionCheck(send(OnchainSendEvidence.Rejected))

        nowMs = NOW_MS + 1
        recheck()
        nowMs = NOW_MS + 2
        assertFailsWith<OnchainSendBlockedError> { recheck() }
    }

    @Test
    fun `a request that is canceled while its transaction waits for the node stops the retry`() = test {
        val reviewed = PaykitReviewedRequest(request().key, null)
        whenever(requests.review(any())).thenReturn(reviewed)
        val recheck = sut.submissionCheck(send(OnchainSendEvidence.Rejected))

        recheck()
        reviewed.close()
        assertFailsWith<OnchainSendBlockedError> { recheck() }
    }

    @Test
    fun `a payment isn't offered again while the wallet is paused, and is once it goes on here`() = test {
        whenever(requests.isWalletPaused).thenReturn(true)
        assertFalse(sut.isOffered(send(OnchainSendEvidence.Rejected)))

        whenever(requests.isWalletPaused).thenReturn(false)
        assertTrue(sut.isOffered(send(OnchainSendEvidence.Rejected)))
    }

    @Test
    fun `a payment offered before the wallet was paused doesn't go out again`() = test {
        whenever(requests.isWalletPaused).thenReturn(true)

        assertFailsWith<OnchainSendBlockedError> { sut.authorize(send(OnchainSendEvidence.Rejected)) }

        verify(rails, never()).noteSavingsRetried(any(), any())
    }

    @Test
    fun `a wallet paused while a payment waits for the node stops the retry`() = test {
        journal.begin(payment(paysFor = null).copy(attemptId = "contact"))
        for (attemptId in listOf(ATTEMPT, "contact")) {
            whenever(requests.isWalletPaused).thenReturn(false)
            val recheck = sut.submissionCheck(send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = attemptId))
            recheck()

            whenever(requests.isWalletPaused).thenReturn(true)

            assertFailsWith<OnchainSendBlockedError>(attemptId) { recheck() }
        }
    }

    @Test
    fun `a payment whose request can't be read does not go out again`() = test {
        whenever { requests.incomingRequests() }.thenReturn(emptyList())
        assertFailsWith<OnchainSendBlockedError> { sut.submissionCheck(send(OnchainSendEvidence.Rejected)) }

        val unknown = send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = "unknown")
        assertFailsWith<OnchainSendBlockedError> { sut.submissionCheck(unknown) }
    }

    @Test
    fun `every transaction of a payment is kept before it goes out again`() = test {
        sut.authorize(send(OnchainSendEvidence.Rejected, txids = listOf(FIRST, SECOND)))

        verify(rails).noteSavingsRetried(ATTEMPT, listOf(FIRST, SECOND))
    }

    @Test
    fun `a payment that ended or is being canceled never goes out again`() = test {
        val canceled = send(OnchainSendEvidence.Rejected).copy(releaseApproved = true)
        assertFalse(sut.isOffered(canceled))
        assertFailsWith<OnchainSendBlockedError> { sut.authorize(canceled) }

        for (state in listOf(PaykitMethodAttempt.State.PAID, PaykitMethodAttempt.State.FAILED)) {
            journal.update(ATTEMPT) { it.copy(state = state) }
            assertFalse(sut.isOffered(send(OnchainSendEvidence.Rejected)), "$state")
            assertFailsWith<OnchainSendBlockedError> { sut.authorize(send(OnchainSendEvidence.Rejected)) }
        }
        verify(rails, never()).noteSavingsRetried(any(), any())
    }

    @Test
    fun `a payment to a contact without a request may go out again`() = test {
        journal.begin(payment(paysFor = null).copy(attemptId = "contact"))
        val send = send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = "contact")
        whenever { requests.incomingRequests() }.thenReturn(emptyList())

        assertTrue(sut.isOffered(send))
        sut.submissionCheck(send).invoke()
    }

    /** As on Bitkit 3.2, where it could only be sent again. Nothing of it needs the identity that signed out. */
    @Test
    fun `a payment without a request can be sent again or canceled also after a sign-out`() = test {
        journal.begin(payment(paysFor = null).copy(attemptId = "contact"))
        val send = send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = "contact")
        assertTrue(sut.isCancelOffered(send))

        whenever { requests.incomingRequests() }.thenAnswer { throw PaykitWalletClosedError() }

        assertTrue(sut.isOffered(send))
        assertTrue(sut.isCancelOffered(send))
    }

    @Test
    fun `a cancel is offered unless the payment's request is open until a deadline`() = test {
        val sent = send(OnchainSendEvidence.Rejected)
        var read = { listOf(request()) }
        whenever { requests.incomingRequests() }.thenAnswer { read() }
        var listed: Set<String>? = emptySet()
        whenever { requests.listedKeys() }.thenAnswer { listed }
        assertFalse(sut.isCancelOffered(sent), "it expires")
        assertTrue(sut.isCancelOffered(sent.copy(releaseApproved = true)), "an approved cancel can be finished")
        assertTrue(sut.isCancelOffered(sent.copy(paykitAttemptId = "restored")), "a restore brings no payment to send")

        read = { listOf(request(expiresAtMs = null)) }
        assertTrue(sut.isCancelOffered(sent), "it never expires")
        read = { listOf(request(expiresAtMs = NOW_MS)) }
        assertTrue(sut.isCancelOffered(sent), "it expired")
        read = { listOf(request(PaykitIncomingRequest.Status.CANCELLED)) }
        assertTrue(sut.isCancelOffered(sent), "it was canceled")

        read = { emptyList() }
        assertTrue(sut.isCancelOffered(sent), "the wallet has no such request")
        listed = null
        assertTrue(sut.isCancelOffered(sent), "its key never comes")
        read = { throw PaykitWalletClosedError() }
        assertTrue(sut.isCancelOffered(sent), "the wallet stays closed, as after a sign-out")
    }

    @Test
    fun `a cancel waits a while for the request to be listed`() = test {
        val reads = mutableListOf(emptyList(), listOf(request()))
        whenever { requests.incomingRequests() }.thenAnswer { reads.removeAt(0) }
        whenever { requests.listedKeys() }.thenReturn(null)

        assertFalse(sut.isCancelOffered(send(OnchainSendEvidence.Rejected)), "its key came right after the first read")
    }

    @Test
    fun `a canceled payment keeps which coins it was to spend`() = test {
        val canceled = send(OnchainSendEvidence.Rejected)

        sut.noteReleased(canceled)

        verify(rails).noteSavingsReleased(ATTEMPT, null, checkNotNull(canceled.originalInputs))
    }

    @Test
    fun `an ordinary send is none of Paykit's`() = test {
        val ordinary = send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = null)

        assertFalse(sut.isPaykitSend(ordinary))
        sut.authorize(ordinary)
        sut.submissionCheck(ordinary).invoke()
        sut.noteReleased(ordinary)

        verify(rails, never()).noteSavingsRetried(any(), any())
        verify(rails, never()).noteSavingsReleased(any(), anyOrNull(), any())
    }

    private fun payment(paysFor: String?) = PaykitMethodAttempt(
        attemptId = ATTEMPT,
        endpoint = "endpoint",
        payload = "payload",
        amountValue = "0.00001",
        rail = PaykitMethodAttempt.Rail.ONCHAIN,
        createdAtMs = 0L,
        paysFor = paysFor,
    )

    private fun request(
        status: PaykitIncomingRequest.Status = PaykitIncomingRequest.Status.MAY_BE_PAID,
        expiresAtMs: Long? = NOW_MS + 1,
    ) = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32)),
        payee = "pubky",
        amount = Amount("btc", "0.00001"),
        note = "",
        createdAtMs = 0L,
        expiresAtMs = expiresAtMs,
        status = status,
        manualOnly = false,
    )

    private fun send(evidence: OnchainSendEvidence, txids: List<String> = listOf(FIRST)) =
        refusedPaykitSend(ATTEMPT).copy(evidence = evidence, txid = txids.last(), candidateTxids = txids)
}
