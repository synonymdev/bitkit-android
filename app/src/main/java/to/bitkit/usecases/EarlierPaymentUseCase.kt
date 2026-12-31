package to.bitkit.usecases

import androidx.compose.runtime.Immutable
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.paykit.PaymentRequestLifecycleState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.ext.ellipsisMiddle
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainRebroadcastOutcome
import to.bitkit.onchain.redacted
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainOpenPayment
import to.bitkit.repositories.OnchainOpenPaymentConflict
import to.bitkit.repositories.OnchainOpenPaymentsRepo
import to.bitkit.repositories.OnchainPaymentEvidence
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.PaykitAllowanceRepo
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PaykitPaymentRequest
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.isAt
import to.bitkit.services.CoreService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

/**
 * A payment that is about to be made to a person.
 *
 * @property isFromSavings It is an on-chain payment from Savings, for which bitkit-core has its own rules.
 * @property recipientName The name of the contact on the review.
 */
data class NewPayment(
    val evidence: OnchainPaymentEvidence,
    val isFromSavings: Boolean,
    val recipientName: String? = null,
    val request: PaykitPaymentRequest? = null,
)

/**
 * What the user is asked before a payment to a person whom an earlier payment from Savings may still reach.
 *
 * @property txid The newest transaction of the earlier payment, one of [txids].
 * @property recipient A name, or a shortened address or key; null when nothing is known.
 * @property canPayAnyway False where bitkit-core refuses the new payment: from Savings to the same address, unless it
 * [isReplaced].
 * @property isReplaced The new payment spends the coins of the earlier one, so only one of the two can go through.
 */
@Immutable
data class EarlierPaymentQuestion(
    val txid: String,
    val txids: ImmutableList<String>,
    val isDropped: Boolean,
    val amountSats: ULong?,
    val recipient: String?,
    val wayOut: WayOut,
    val canPayAnyway: Boolean,
    val activityId: String? = null,
    val isReplaced: Boolean = false,
) {
    /** What the user can do about the earlier payment itself. */
    sealed interface WayOut {
        /** It closed and the network lost it. */
        data object SendAgain : WayOut

        /** Its send is still open, so it is retried on Payment Pending and nowhere else. */
        data class ViewPending(
            val txid: String,
            val amountSats: ULong,
            val requestId: PaykitPaymentRequestId?,
        ) : WayOut

        data object ViewActivity : WayOut
        data object None : WayOut
    }
}

/**
 * An earlier transfer to Spending that can still go through. It can only wait: Bitkit does not send it again.
 *
 * @property attempt Its send while that is open.
 */
@Immutable
data class EarlierTransfer(
    val txid: String,
    val amountSats: ULong,
    val activityId: String?,
    val attempt: OnchainSendAttempt?,
)

/** The earlier payment behind a request that waits for the user, sent at [timestamp] in seconds. */
@Immutable
data class HeldRequestNote(val amountSats: ULong, val timestamp: ULong)

/** The records of an earlier payment do not tell enough to send it again. */
class EarlierPaymentUnreadableError : AppError("The earlier payment cannot be read")

/** A payment that was to replace an earlier one spends none of its coins. Nothing was sent. */
class EarlierPaymentNotReplacedError : AppError("The payment does not replace the earlier one")

/** A dropped payment and the coins of its newest transaction, and of the ones before it where they are known. */
private data class ReplaceablePayment(
    val txids: List<String>,
    val coins: Set<OnchainOutpoint>,
    val earlierCoins: List<Set<OnchainOutpoint>?>,
) {
    /**
     * Whether no transaction of it can confirm beside one that spends [inputs]. The newest has every coin of the ones
     * before it, so all of its coins do for those too.
     */
    fun isReplacedBy(inputs: Set<OnchainOutpoint>): Boolean = inputs.containsAll(coins) ||
        (listOf(coins) + earlierCoins).all { version -> version != null && version.any { it in inputs } }
}

/** The question before a payment to a person whom an earlier payment from Savings may still reach, and its answers. */
class EarlierPaymentUseCase @Inject constructor(
    private val openPayments: OnchainOpenPaymentsRepo,
    private val coreService: CoreService,
    private val lightningRepo: LightningRepo,
    private val pubkyRepo: PubkyRepo,
    private val paykitPaymentProofRepo: PaykitPaymentProofRepo,
    private val paykitAllowanceRepo: PaykitAllowanceRepo,
    private val authorizeSendAgain: AuthorizeSendAgainUseCase,
) {
    companion object {
        private const val TAG = "EarlierPaymentUseCase"
        private val ENDED_STATES = setOf(
            PaymentRequestLifecycleState.PROOF_SUBMITTED,
            PaymentRequestLifecycleState.PROPOSAL_EXPIRED,
            PaymentRequestLifecycleState.REJECTED,
            PaymentRequestLifecycleState.CANCELED,
        )
        private const val SHORT_LENGTH = 17
        private val REQUEST_TIMEOUT = 3.seconds
    }

    /**
     * What to ask before [new], null for nothing: only a payment to the same person is asked about. It asks no server
     * and waits for no wallet. [coins] are those the payment is about to spend.
     */
    suspend fun questionBefore(
        new: NewPayment,
        coins: List<OnchainOutpoint> = emptyList(),
    ): EarlierPaymentQuestion? {
        val conflict = runSuspendCatching { openPayments.openPaymentConflict(new.evidence) }
            .onFailure { Logger.warn("Failed to look for an earlier payment: ${redacted(it)}", context = TAG) }
            .getOrNull()
        val earlier = (conflict as? OnchainOpenPaymentConflict.Same)?.payment ?: return null
        // The open send stops this one and leads to Payment Pending
        if (earlier.attempt != null && new.isFromSavings) return null
        val isSameAddress = openPayments.recipientOf(earlier).isAt(new.evidence.address)
        val isReplaced = replaceable(new).any { earlier.txid in it.txids && it.isReplacedBy(coins.toSet()) }
        return question(earlier, new, canPayAnyway = isReplaced || !(new.isFromSavings && isSameAddress))
            .copy(isReplaced = isReplaced)
    }

    /**
     * The coins an automatic selection starts with, so that [new] and the dropped payments to the same person cannot
     * all go through. Empty when the payment that is asked about cannot be replaced.
     */
    suspend fun coinsToReplace(new: NewPayment): List<OnchainOutpoint> {
        val payments = replaceable(new).ifEmpty { return emptyList() }
        val spendable = lightningRepo.listSpendableOutputs()
            .onFailure { Logger.warn("Failed to read the spendable coins: ${redacted(it)}", context = TAG) }
            .getOrDefault(emptyList()).map { it.outpoint }.toSet()
        if (!payments.first().isReplacedBy(spendable)) return emptyList()
        return payments.filter { it.isReplacedBy(spendable) }.flatMap { it.coins }.distinct().filter { it in spendable }
    }

    /**
     * To be called with the prepared transaction of [new], right before it is handed over. Notes it at each payment it
     * replaces. Throws when the user agreed to replace the one of [question] and it does not.
     */
    suspend fun onPrepared(question: EarlierPaymentQuestion?, new: NewPayment, receipt: OnchainPreparedReceipt) {
        val replaced = replaceable(new).filter { it.isReplacedBy(receipt.inputs.toSet()) }
        if (question?.isReplaced == true) {
            if (replaced.none { question.txid in it.txids }) throw EarlierPaymentNotReplacedError()
            Logger.info("Replaced an earlier payment on purpose", context = TAG)
        }
        for (payment in replaced) {
            runSuspendCatching {
                openPayments.markReplaced(payment.txids, receipt.txid)
                // The prepared payment waits for this, so Paykit gets a moment and no more
                val request = withTimeoutOrNull(REQUEST_TIMEOUT) {
                    paykitPaymentProofRepo.requestOfOnchainPayment(payment.txids).getOrThrow()
                }?.first
                request?.let { openPayments.noteReplacedRequest(it, payment.txids, receipt.txid) }
            }.onFailure { Logger.warn("Failed to note a replacing payment: ${redacted(it)}", context = TAG) }
        }
    }

    // The payment that is asked about comes first. For the same address bitkit-core asks for a coin of it too
    private suspend fun replaceable(new: NewPayment): List<ReplaceablePayment> = runSuspendCatching {
        val asked = (openPayments.openPaymentConflict(new.evidence) as? OnchainOpenPaymentConflict.Same)?.payment
        if (asked == null || !new.isFromSavings) return@runSuspendCatching emptyList()
        openPayments.droppedToSame(new.evidence)
            .mapNotNull { payment ->
                coinsOf(payment.txid)?.let { coins ->
                    ReplaceablePayment(payment.txids, coins, (payment.txids - payment.txid).map { coinsOf(it) })
                }
            }
            .takeIf { asked.txid in it.firstOrNull()?.txids.orEmpty() }
            .orEmpty()
    }.onFailure {
        Logger.warn("Failed to read the coins of an earlier payment: ${redacted(it)}", context = TAG)
    }.getOrDefault(emptyList())

    private suspend fun coinsOf(txid: String): Set<OnchainOutpoint>? =
        coreService.activity.storedOnchainTransaction(txid)?.inputs?.toSet()?.takeIf { it.isNotEmpty() }

    /** Whether an earlier payment to [address] can still go through. It asks no server and waits for no wallet. */
    suspend fun isOpenTo(address: String): Boolean =
        questionBefore(NewPayment(OnchainPaymentEvidence(address = address), isFromSavings = false)) != null

    /**
     * What to ask after bitkit-core refused [new] because of the payment [txid]. Null when it is not open any more, or
     * when a coin of it is gone and it cannot be sent again before the payment that took the coin is settled.
     */
    suspend fun questionAfterRefusal(txid: String, new: NewPayment): EarlierPaymentQuestion? {
        runSuspendCatching { openPayments.refresh() }
            .onFailure { Logger.warn("Failed to read the open payments: ${redacted(it)}", context = TAG) }
        val earlier = openPayments.openPayments.value
            .find { payment -> payment.txids.any { it.equals(txid, ignoreCase = true) } } ?: return null
        val isDropped = earlier.state == OnchainOpenPayment.State.DROPPED
        if (isDropped && earlier.attempt == null && lightningRepo.hasLostCoin(earlier.txid)) return null
        return question(earlier, new, canPayAnyway = false)
    }

    /** The earlier transfer to ask about before another one. An open send stops one from Savings by itself. */
    suspend fun earlierTransfer(isFromSavings: Boolean): EarlierTransfer? {
        val earlier = runSuspendCatching { openPayments.openTransfer() }
            .onFailure { Logger.warn("Failed to look for an earlier transfer: ${redacted(it)}", context = TAG) }
            .getOrNull() ?: return null
        if (earlier.attempt != null && isFromSavings) return null
        val activity = runSuspendCatching { activityOf(earlier.txids) }.getOrNull()
        val amountSats = activity?.value ?: earlier.attempt?.amountSats ?: return null
        return EarlierTransfer(earlier.txid, amountSats, activity?.id, earlier.attempt)
    }

    private suspend fun question(
        earlier: OnchainOpenPayment,
        new: NewPayment,
        canPayAnyway: Boolean,
    ): EarlierPaymentQuestion {
        val activity = runSuspendCatching { activityOf(earlier.txids) }.getOrNull()
        val attempt = earlier.attempt
        val isDropped = earlier.state == OnchainOpenPayment.State.DROPPED
        return EarlierPaymentQuestion(
            txid = earlier.txid,
            txids = earlier.txids.toImmutableList(),
            isDropped = isDropped,
            amountSats = activity?.value ?: attempt?.amountSats,
            recipient = recipientOf(earlier, new),
            wayOut = when {
                attempt != null -> EarlierPaymentQuestion.WayOut.ViewPending(
                    txid = attempt.txid ?: earlier.txid,
                    amountSats = attempt.amountSats,
                    requestId = attempt.requestId,
                )

                activity == null -> EarlierPaymentQuestion.WayOut.None
                isDropped && !activity.isTransfer -> EarlierPaymentQuestion.WayOut.SendAgain
                else -> EarlierPaymentQuestion.WayOut.ViewActivity
            },
            canPayAnyway = canPayAnyway,
            activityId = activity?.id,
        )
    }

    private suspend fun recipientOf(earlier: OnchainOpenPayment, new: NewPayment): String? {
        val known = openPayments.recipientOf(earlier)
        val contact = pubkyRepo.contacts.value.find { profile ->
            known.contacts.any { PubkyPublicKeyFormat.matches(it, profile.publicKey) }
        }
        return contact?.name?.takeIf { it.isNotBlank() }
            ?: new.recipientName?.takeIf { it.isNotBlank() }
            ?: (known.addresses.lastOrNull { it.isNotBlank() } ?: known.contacts.lastOrNull())
                ?.ellipsisMiddle(SHORT_LENGTH)
    }

    /** Whether the earlier payment may be sent again, asked before the user approves it. */
    suspend fun checkSendAgain(question: EarlierPaymentQuestion): Result<Unit> = runSuspendCatching {
        authorizeSendAgain(closedPayment(question)).getOrThrow()
    }

    /**
     * Sends the earlier payment again in the place of [new], after the user approved it. The request of [new] is left
     * to the user for good first: when that fails, or a payment of the request runs or is done, nothing is sent, and
     * the request is not left to the user by this either.
     */
    suspend fun sendAgain(question: EarlierPaymentQuestion, new: NewPayment): Result<OnchainRebroadcastOutcome> {
        new.request?.let { request ->
            // One that cannot be read counts as noted: it is not ours to take back
            val wasNoted = runSuspendCatching { openPayments.isUnmarkedRequest(request.id) }.getOrDefault(true)
            paykitAllowanceRepo.markManualOnly(request).onFailure {
                if (!wasNoted) forgetUnmarked(request)
                return Result.failure(it)
            }
        }
        return lightningRepo.rebroadcastOnchain(question.txid) {
            authorizeSendAgain(closedPayment(question)).getOrThrow()
        }
    }

    private suspend fun forgetUnmarked(request: PaykitPaymentRequest) = withContext(NonCancellable) {
        runSuspendCatching { openPayments.forgetUnmarkedRequest(request.id) }
            .onFailure { Logger.warn("Failed to take back the note of a request: ${redacted(it)}", context = TAG) }
    }

    /**
     * To be called once the user approved [new] instead, right before it is handed over. Nothing here stops it. True
     * when the note at the earlier payment is new: [takeBackPayAnyway] removes it when nothing was handed over.
     */
    suspend fun onPayAnyway(question: EarlierPaymentQuestion, new: NewPayment): Boolean {
        // A payment that replaces the earlier one is noted once it is prepared, see [onPrepared]
        val isNoted = !question.isReplaced && runSuspendCatching {
            Logger.info("Paying although an earlier payment can still go through", context = TAG)
            openPayments.markPaidOtherwise(question.txids)
        }.onFailure {
            Logger.warn("Failed to note another payment: ${redacted(it)}", context = TAG)
        }.getOrDefault(false)
        new.request?.let { request ->
            paykitAllowanceRepo.markManualOnly(request)
                .onFailure { Logger.warn("Failed to leave a request to the user: ${redacted(it)}", context = TAG) }
        }
        return isNoted
    }

    /** Removes the note of [onPayAnyway], as the other payment was not made. Its request stays with the user. */
    suspend fun takeBackPayAnyway(question: EarlierPaymentQuestion) {
        runSuspendCatching { openPayments.markPaidOtherwise(question.txids, isPaidOtherwise = false) }
            .onFailure { Logger.warn("Failed to take back a note: ${redacted(it)}", context = TAG) }
    }

    /** The activity of the payment [txid], null when there is none. */
    suspend fun activityIdOf(txid: String): String? =
        runSuspendCatching { activityOf(listOf(txid)) }.getOrNull()?.id

    /** What the review of a request says when an allowance left it to the user because of an earlier payment. */
    suspend fun noteOnRequest(id: PaykitPaymentRequestId): HeldRequestNote? = runSuspendCatching {
        val activity = openPayments.heldRequestTxid(id)?.let { activityOf(listOf(it)) }
        activity?.let { HeldRequestNote(it.value, it.timestamp) }
    }.getOrNull()

    /** Forgets the notes of requests that are not [pending] any more, by their [history] paid, expired or rejected. */
    suspend fun keepNotesOf(pending: List<PaykitPaymentRequest>, history: List<PaykitPaymentRequest>) {
        val open = pending.map { it.id }.toSet()
        val ended = history.filter { it.id !in open && it.isEnded() }.map { it.id }.toSet()
        runSuspendCatching { openPayments.keepHeldRequests(open, ended) }
            .onFailure { Logger.warn("Failed to forget the notes of ended requests: ${redacted(it)}", context = TAG) }
    }

    // A period is in the history once it is paid or over
    private fun PaykitPaymentRequest.isEnded() =
        !isPaymentInFlight && (billingPeriod != null || lifecycleState in ENDED_STATES)

    // A check that cannot be read refuses
    private suspend fun closedPayment(question: EarlierPaymentQuestion): OnchainSendAgain {
        val activity = activityOf(question.txids) ?: throw EarlierPaymentUnreadableError()
        // The order behind a transfer is not known any more, and Blocktank no longer sells channels
        if (activity.isTransfer) throw TransferUnavailableError()
        val paidBy = paykitPaymentProofRepo.requestOfOnchainPayment(question.txids).getOrThrow()
        return OnchainSendAgain(
            address = activity.address,
            amountSats = activity.value,
            txids = question.txids,
            requestId = paidBy?.first,
            payerIdentity = paidBy?.second,
        )
    }

    // The newest version that has one
    private suspend fun activityOf(txids: List<String>): OnchainActivity? {
        val activities = coreService.activity.onchainActivitiesByTxId(txids)
        return txids.lastOrNull { it in activities }?.let(activities::get)
    }
}
