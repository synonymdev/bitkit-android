package to.bitkit.services.paykit

import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendEvidence
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock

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
    fun isPaykitSend(attempt: OnchainSendAttempt): Boolean = attempt.paykitAttemptId != null

    /** Whether to offer it: a transaction that may be out is only waited for. */
    suspend fun isOffered(attempt: OnchainSendAttempt): Boolean = when {
        !attempt.isUnresolved || !mayGoOutAgain(attempt) -> false
        attempt.evidence == OnchainSendEvidence.Rejected -> true
        else -> runSuspendCatching { lightningRepo.onchainCandidatesNeverReachedNetwork(attempt) }.getOrDefault(false)
    }

    /**
     * Whether to offer to cancel it: only once it can't go out again, as on Bitkit 3.2, where its request had to be
     * over. The approval of a cancel already ends the retry. A request that can't be read isn't over, unless no wallet
     * opens to read it.
     */
    suspend fun isCancelOffered(attempt: OnchainSendAttempt): Boolean =
        runSuspendCatching { !isOpen(attempt) }
            .getOrElse { it is PaykitWalletClosedError && !requests.isWalletExpected() }

    /**
     * Runs right before [attempt] goes out again, and throws when it no longer may. Keeps the new transaction with the
     * payment, so Paykit learns of it whichever one confirms.
     */
    suspend fun authorize(attempt: OnchainSendAttempt) {
        val attemptId = attempt.paykitAttemptId ?: return
        if (!mayGoOutAgain(attempt)) throw OnchainSendBlockedError(attempt)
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

    private suspend fun mayGoOutAgain(attempt: OnchainSendAttempt): Boolean =
        runSuspendCatching { isOpen(attempt) }.getOrDefault(false)

    /**
     * Whether the payment is undecided, not being released, and its request can still be paid. Never while the wallet
     * is paused: the node sends a retry without asking Paykit, and the phone that goes on with the wallet may pay too.
     * Throws when its request can't be read.
     */
    private suspend fun isOpen(attempt: OnchainSendAttempt): Boolean {
        if (attempt.releaseApproved || requests.isWalletPaused) return false
        val payment = attempt.paykitAttemptId?.let { runCatching { requests.journal.attempt(it) }.getOrNull() }
        if (payment?.state != PaykitMethodAttempt.State.SUBMITTING) return false
        val paysFor = payment.paysFor ?: return true
        val request = request(paysFor)
        return request != null && !request.isOver && request.expiresAtMs?.let { it <= nowMillis(clock) } != true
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
