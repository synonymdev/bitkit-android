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
    companion object {
        /** How many times a last check reads the request: no other send can start, nor the user cancel, meanwhile. */
        private const val MAX_READS = 3
    }

    fun isPaykitSend(attempt: OnchainSendAttempt): Boolean = attempt.paykitAttemptId != null

    /** The key of the request or period that [attempt] pays, null for another send or one that can't be read. */
    suspend fun paysFor(attempt: OnchainSendAttempt): String? = runSuspendCatching {
        attempt.paykitAttemptId?.let { requests.journal.attempt(it)?.paysFor }
    }.getOrNull()

    /** Whether to offer it: a transaction that may be out is only waited for. */
    suspend fun isOffered(attempt: OnchainSendAttempt): Boolean = when {
        !attempt.isUnresolved || !isOpen(attempt, isLastCheck = false) -> false
        attempt.evidence == OnchainSendEvidence.Rejected -> true
        else -> runSuspendCatching { lightningRepo.onchainCandidatesNeverReachedNetwork(attempt) }.getOrDefault(false)
    }

    /**
     * Runs right before [attempt] goes out again, and throws when it no longer may. Keeps the new transaction with the
     * payment, so Paykit learns of it whichever one confirms.
     */
    suspend fun authorize(attempt: OnchainSendAttempt) {
        val attemptId = attempt.paykitAttemptId ?: return
        if (!isOpen(attempt, isLastCheck = true)) throw OnchainSendBlockedError(attempt)
        rails.noteSavingsRetried(attemptId, attempt.candidateTxids)
    }

    /**
     * The last check of a retry of [attempt], which runs right before the broadcast as the first send's does: the
     * request can end, or the wallet be paused or closed, while the transaction waits for the node. It reads the
     * request anew, as a feed read still under way ends the reviewed one only later. Throws when it can't be read.
     */
    suspend fun submissionCheck(attempt: OnchainSendAttempt): suspend () -> Unit {
        val attemptId = attempt.paykitAttemptId ?: return {}
        // First, so a wallet that closes while the payment and its request are read counts too.
        val isWalletOpen = requests.walletCheck()
        val payment = requests.journal.attempt(attemptId) ?: throw OnchainSendBlockedError(attempt)
        val reviewed = payment.paysFor?.let {
            requests.review(request(it, isLastCheck = true) ?: throw OnchainSendBlockedError(attempt))
        }
        return {
            val isOpen = isOpen(attempt, isLastCheck = true)
            // Last, as the wallet can close or pause, or the request end, during that read.
            val hasEnded = reviewed != null && (reviewed.refusal != null || !isWalletOpen())
            if (!isOpen || requests.isWalletPaused || hasEnded) throw OnchainSendBlockedError(attempt)
        }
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
    private suspend fun isOpen(attempt: OnchainSendAttempt, isLastCheck: Boolean): Boolean {
        if (attempt.releaseApproved || requests.isWalletPaused) return false
        val payment = undecided(attempt) ?: return false
        val paysFor = payment.paysFor ?: return true
        val request = request(paysFor, isLastCheck) ?: return false
        // Again, as it can be decided during that read.
        return request.expiresAtMs?.let { it <= nowMillis(clock) } != true && undecided(attempt) != null
    }

    private fun undecided(attempt: OnchainSendAttempt): PaykitMethodAttempt? =
        attempt.paykitAttemptId?.let { runCatching { requests.journal.attempt(it) }.getOrNull() }
            ?.takeIf { it.state == PaykitMethodAttempt.State.SUBMITTING }

    /**
     * The request, or the due Billing Period of one, that [paysFor] names, unless Paykit pays nothing of it: it is
     * over, its record contradicts itself or can't be read now, or its payee is blocked. The lists keep those a payment
     * may have gone out for. They are read anew for the [isLastCheck] before it goes out: a read of the feed still
     * under way can have brought its end since the last time, and brings it between two calls of this read as well. One
     * that is out of date each time counts as not read. The offer, checked again and again, goes by what was read last.
     */
    private suspend fun request(paysFor: String, isLastCheck: Boolean): PaykitIncomingRequest? = runSuspendCatching {
        if (!isLastCheck) return@runSuspendCatching listed(paysFor)
        repeat(MAX_READS) {
            requests.expireReads()
            val asked = requests.timesExpired
            val request = listed(paysFor)
            if (requests.timesExpired == asked) return@runSuspendCatching request
        }
        null
    }.getOrNull()

    private suspend fun listed(paysFor: String): PaykitIncomingRequest? {
        val isPeriod = PaykitIncomingRequest.isPeriod(paysFor)
        val listed = if (isPeriod) requests.duePayments() else requests.incomingRequests()
        return listed.firstOrNull { it.key == paysFor && !it.isOver && !it.isContradictory && !it.isUnread }
            ?.takeUnless { requests.isPayeeBlocked(it) }
    }
}
