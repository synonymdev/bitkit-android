package to.bitkit.services.paykit

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendEvidence
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Lets the user send a Paykit payment from savings again after the network refused or dropped it. A retry spends the
 * same coins to the same address, so whichever of its transactions confirms is the payment's only one.
 */
@Singleton
class PaykitSavingsRetry @Inject constructor(
    private val requests: PaykitWalletRequests,
    private val rails: PaykitLivePaymentRails,
    private val lightningRepo: LightningRepo,
    private val clock: Clock,
) {
    companion object {
        /** How long a wallet that is still opening, or waits for keys, has to list the payment's request. */
        private val REQUEST_WAIT = 10.seconds
        private val REQUEST_READ_INTERVAL = 1.seconds
    }

    fun isPaykitSend(attempt: OnchainSendAttempt): Boolean = attempt.paykitAttemptId != null

    /** Whether to offer it: a transaction that may be out is only waited for. */
    suspend fun isOffered(attempt: OnchainSendAttempt): Boolean = when {
        !attempt.isUnresolved || !isOpen(attempt) -> false
        attempt.evidence == OnchainSendEvidence.Rejected -> true
        else -> runSuspendCatching { lightningRepo.onchainCandidatesNeverReachedNetwork(attempt) }.getOrDefault(false)
    }

    /**
     * Whether to offer to cancel it: always, except while it can be sent again and the wallet lists its request as open
     * until a deadline, where it ends as on Bitkit 3.2. Any other payment could block the savings for good, also one
     * whose request can't be read. A cancel spends the payment's own coins, so nothing is paid twice.
     */
    suspend fun isCancelOffered(attempt: OnchainSendAttempt): Boolean {
        val paysFor = undecidedPayment(attempt)?.paysFor ?: return true
        val request = listedRequest(paysFor) ?: return true
        return request.expiresAtMs == null || !isOpen(request)
    }

    /**
     * Runs right before [attempt] goes out again, and throws when it no longer may. Keeps the new transaction with the
     * payment, so Paykit learns of it whichever one confirms.
     */
    suspend fun authorize(attempt: OnchainSendAttempt) {
        val attemptId = attempt.paykitAttemptId ?: return
        if (!isOpen(attempt)) throw OnchainSendBlockedError(attempt)
        rails.noteSavingsRetried(attemptId, attempt.candidateTxids)
    }

    /**
     * The last check of a retry of [attempt], which runs right before the broadcast as the first send's does: the
     * request can end, or the wallet be paused, while the transaction waits for the node. Throws when the request can't
     * be read.
     */
    suspend fun submissionCheck(attempt: OnchainSendAttempt): suspend () -> Unit {
        val attemptId = attempt.paykitAttemptId ?: return {}
        val payment = requests.journal.attempt(attemptId) ?: throw OnchainSendBlockedError(attempt)
        val reviewed = payment.paysFor?.let {
            val request = runSuspendCatching { request(it) }.getOrNull() ?: throw OnchainSendBlockedError(attempt)
            requests.review(request)
        }
        return { if (requests.isWalletPaused || reviewed?.refusal != null) throw OnchainSendBlockedError(attempt) }
    }

    /** Keeps that [attempt] was canceled, so its request is payable again once it can't confirm. */
    fun noteReleased(attempt: OnchainSendAttempt) {
        val attemptId = attempt.paykitAttemptId ?: return
        rails.noteSavingsReleased(attemptId, attempt.releaseTxid, attempt.originalInputs.orEmpty())
    }

    /**
     * Whether the payment is undecided, not being released, and its request can still be paid. Never while the wallet
     * is paused: the node sends a retry without asking Paykit, and the phone that goes on with the wallet may pay too.
     */
    private suspend fun isOpen(attempt: OnchainSendAttempt): Boolean {
        val payment = undecidedPayment(attempt) ?: return false
        val paysFor = payment.paysFor ?: return true
        val request = runSuspendCatching { request(paysFor) }.getOrNull()
        return request != null && isOpen(request)
    }

    private fun isOpen(request: PaykitIncomingRequest): Boolean =
        !request.isOver && request.expiresAtMs?.let { it <= nowMillis(clock) } != true

    private fun undecidedPayment(attempt: OnchainSendAttempt): PaykitMethodAttempt? {
        if (attempt.releaseApproved || requests.isWalletPaused) return null
        return attempt.paykitAttemptId?.let { runCatching { requests.journal.attempt(it) }.getOrNull() }
            ?.takeIf { it.state == PaykitMethodAttempt.State.SUBMITTING }
    }

    /** The request once the wallet lists it, null when it doesn't have it or still can't tell after [REQUEST_WAIT]. */
    private suspend fun listedRequest(paysFor: String): PaykitIncomingRequest? = withTimeoutOrNull(REQUEST_WAIT) {
        var listed: PaykitIncomingRequest? = null
        var isTold = false
        while (!isTold) {
            // Asked first: the requests don't tell when some are left out, as while their keys are awaited.
            val isWhole = runSuspendCatching { requests.listedKeys() }.getOrNull() != null
            runSuspendCatching { request(paysFor) }.onSuccess {
                listed = it
                isTold = it != null || isWhole
            }
            if (!isTold) delay(REQUEST_READ_INTERVAL)
        }
        listed
    }

    /**
     * The request, or the due Billing Period of one, that [paysFor] names, unless Paykit pays nothing of it: its record
     * contradicts itself or its payee is blocked. The lists keep those a payment may have gone out for.
     */
    private suspend fun request(paysFor: String): PaykitIncomingRequest? {
        val isPeriod = PaykitIncomingRequest.isPeriod(paysFor)
        val listed = if (isPeriod) requests.duePayments() else requests.incomingRequests()
        return listed.firstOrNull { it.key == paysFor && !it.isContradictory }
            ?.takeUnless { requests.isPayeeBlocked(it) }
    }
}
