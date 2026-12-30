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
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.inOrder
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
import kotlin.test.assertNull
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

/**
 * Each check before [send] goes out again, made while its request is still open, as the app does: the last one is made
 * first, then the retry is authorized, and only then its transaction waits for the node.
 */
internal fun PaykitSavingsRetry.lastChecks(send: OnchainSendAttempt): Map<String, suspend () -> suspend () -> Unit> =
    mapOf(
        "authorize" to { { authorize(send) } },
        "submissionCheck" to { submissionCheck(send).also { authorize(send) } },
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
    private var isWalletOpen = true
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
        doReturn({ isWalletOpen }).whenever(requests).walletCheck()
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
    fun `only a payment that names a request says which one it pays`() = test {
        val refused = send(OnchainSendEvidence.Rejected)

        assertEquals(request().key, sut.paysFor(refused))
        assertNull(sut.paysFor(refused.copy(paykitAttemptId = null)))
        assertNull(sut.paysFor(refused.copy(paykitAttemptId = "unknown")))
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

        recheck()
        nowMs = NOW_MS + 1
        assertFailsWith<OnchainSendBlockedError> { recheck() }
    }

    @Test
    fun `a request or period that ends after it was authorized stops the retry, also when it can't be read`() = test {
        val due = request(PaykitIncomingRequest.Status.BEING_PAID)
            .copy(isSubscribed = true, period = BillingPeriod(0uL, 1uL))
        journal.begin(payment(paysFor = due.key).copy(attemptId = "period"))
        var read = { emptyList<PaykitIncomingRequest>() }
        whenever { requests.incomingRequests() }.thenAnswer { read() }
        whenever { requests.duePayments() }.thenAnswer { read() }
        val ends = mapOf<String, (PaykitIncomingRequest) -> List<PaykitIncomingRequest>>(
            "canceled" to { listOf(it.copy(status = PaykitIncomingRequest.Status.CANCELLED)) },
            "paid elsewhere" to { listOf(it.copy(status = PaykitIncomingRequest.Status.PAID)) },
            "not listed anymore" to { emptyList() },
            "expired" to { listOf(it.copy(expiresAtMs = NOW_MS)) },
            "not readable" to { error("no read") },
        )
        for ((attemptId, open) in mapOf(ATTEMPT to request(), "period" to due)) {
            val sent = send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = attemptId)
            for ((name, end) in ends) {
                // The order the app has: the check is made, then the retry authorized, then it waits for the node.
                read = { listOf(open) }
                val recheck = sut.submissionCheck(sent)
                sut.authorize(sent)
                recheck()

                read = { end(open) }

                assertFailsWith<OnchainSendBlockedError>("$attemptId $name") { recheck() }
            }
        }
    }

    @Test
    fun `a payment decided while its transaction waits for the node stops the retry`() = test {
        val sent = send(OnchainSendEvidence.Rejected)
        val recheck = sut.submissionCheck(sent)
        sut.authorize(sent)

        journal.update(ATTEMPT) { it.copy(state = PaykitMethodAttempt.State.PAID) }

        assertFailsWith<OnchainSendBlockedError> { recheck() }
    }

    @Test
    fun `a payment decided during the last read of its request stops the retry`() = test {
        val sent = send(OnchainSendEvidence.Rejected)
        val recheck = sut.submissionCheck(sent)
        whenever { requests.isPayeeBlocked(any()) }.thenAnswer {
            journal.update(ATTEMPT) { it.copy(state = PaykitMethodAttempt.State.PAID) }
            false
        }

        assertFailsWith<OnchainSendBlockedError> { recheck() }
    }

    @Test
    fun `a request or period that ends between two calls of its last read stops the retry`() = test {
        val due = request(PaykitIncomingRequest.Status.BEING_PAID)
            .copy(isSubscribed = true, period = BillingPeriod(0uL, 1uL))
        journal.begin(payment(paysFor = due.key).copy(attemptId = "period"))
        var news = 0L
        var listed = emptyList<PaykitIncomingRequest>()
        var betweenCalls = {}
        whenever(requests.timesExpired).thenAnswer { news }
        doAnswer {
            news++
            Unit
        }.whenever(requests).expireReads()
        whenever { requests.incomingRequests() }.thenAnswer { listed }
        whenever { requests.duePayments() }.thenAnswer { listed }
        whenever { requests.isPayeeBlocked(any()) }.thenAnswer {
            betweenCalls.also { betweenCalls = {} }()
            false
        }
        for ((attemptId, open) in mapOf(ATTEMPT to request(), "period" to due)) {
            val sent = send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = attemptId)
            for (checked in sut.lastChecks(sent)) {
                listed = listOf(open)
                val check = checked.value()

                // What the feed brings doesn't touch it.
                betweenCalls = { news++ }
                check()

                betweenCalls = {
                    listed = listOf(open.copy(status = PaykitIncomingRequest.Status.CANCELLED))
                    news++
                }
                assertFailsWith<OnchainSendBlockedError>("$attemptId ${checked.key}") { check() }
            }
        }
    }

    @Test
    fun `a request or period whose last read is out of date three times stops the retry, and not before`() = test {
        val due = request(PaykitIncomingRequest.Status.BEING_PAID)
            .copy(isSubscribed = true, period = BillingPeriod(0uL, 1uL))
        journal.begin(payment(paysFor = due.key).copy(attemptId = "period"))
        var news = 0L
        var reads = 0
        var outdatedReads = 0
        whenever(requests.timesExpired).thenAnswer { news }
        doAnswer {
            news++
            Unit
        }.whenever(requests).expireReads()
        whenever { requests.isPayeeBlocked(any()) }.thenAnswer {
            if (++reads <= outdatedReads) news++
            false
        }
        whenever { requests.incomingRequests() }.thenReturn(listOf(request()))
        whenever { requests.duePayments() }.thenReturn(listOf(due))
        for (attemptId in listOf(ATTEMPT, "period")) {
            val sent = send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = attemptId)
            for (checked in sut.lastChecks(sent)) {
                outdatedReads = 0
                val check = checked.value()

                reads = 0
                outdatedReads = 2
                check()
                assertEquals(3, reads, "$attemptId ${checked.key}")

                // It would settle later, so that a check without a limit ends too, and goes out.
                reads = 0
                outdatedReads = 10
                assertFailsWith<OnchainSendBlockedError>("$attemptId ${checked.key}") { check() }
                assertEquals(3, reads, "$attemptId ${checked.key}")
            }
            // The user can start it again: nothing of the check is left behind.
            outdatedReads = 0
            assertEquals(listOf(true, true, true), sut.answers(sent), attemptId)
        }
    }

    @Test
    fun `a wallet that closes during the last read of the request stops the retry`() = test {
        val recheck = sut.submissionCheck(send(OnchainSendEvidence.Rejected))
        whenever { requests.incomingRequests() }.thenAnswer {
            isWalletOpen = false
            listOf(request())
        }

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
    fun `a wallet closed while a payment waits for the node stops the retry of a request's payment only`() = test {
        journal.begin(payment(paysFor = null).copy(attemptId = "contact"))
        val rechecks = listOf(ATTEMPT, "contact").map {
            sut.submissionCheck(send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = it))
        }
        rechecks.forEach { it() }

        isWalletOpen = false

        assertEquals(listOf(false, true), rechecks.map { runCatching { it() }.isSuccess })
    }

    @Test
    fun `a payment goes out again only by what its request says now`() = test {
        whenever { requests.incomingRequests() }.thenReturn(listOf(request().copy(isUnread = true)))

        assertEquals(listOf(false, false, false), sut.answers(send(OnchainSendEvidence.Rejected)))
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
    fun `the lists are read anew before a payment goes out again, but not to offer it`() = test {
        val sent = send(OnchainSendEvidence.Rejected)
        assertTrue(sut.isOffered(sent))
        verify(requests, never()).expireReads()

        sut.authorize(sent)
        sut.submissionCheck(sent).invoke()

        val order = inOrder(requests)
        repeat(3) {
            order.verify(requests).expireReads()
            order.verify(requests).incomingRequests()
        }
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
    fun `a payment to a contact without a request may go out again, also after a sign-out`() = test {
        journal.begin(payment(paysFor = null).copy(attemptId = "contact"))
        val send = send(OnchainSendEvidence.Rejected).copy(paykitAttemptId = "contact")
        var read = { emptyList<PaykitIncomingRequest>() }
        whenever { requests.incomingRequests() }.thenAnswer { read() }

        assertTrue(sut.isOffered(send))
        sut.submissionCheck(send).invoke()

        read = { throw PaykitWalletClosedError() }
        assertTrue(sut.isOffered(send))
        sut.submissionCheck(send).invoke()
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
