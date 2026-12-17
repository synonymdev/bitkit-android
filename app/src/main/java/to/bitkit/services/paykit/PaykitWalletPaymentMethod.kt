package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.EndpointCandidate
import com.synonym.paykit.EndpointFailure
import com.synonym.paykit.EndpointSupport
import com.synonym.paykit.MethodDeclaration
import com.synonym.paykit.MethodException
import com.synonym.paykit.MethodHandoff
import com.synonym.paykit.MethodOutcome
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.MethodProof
import com.synonym.paykit.MethodTransfer
import com.synonym.paykit.PaymentMethod
import com.synonym.paykit.SelectedEndpoints
import kotlinx.coroutines.delay
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.safe
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The wallet's rails as the Paykit payment method uses them. The non-suspend reads answer from local state only. */
interface PaykitPaymentRails {
    /** What each rail can send now, read from a cache with no network. */
    fun spendableSats(): PaykitSpendable

    /** The choice the user made for the payment Paykit is about to make, if one is staged. */
    fun stagedPlan(): PaykitPaymentPlan?

    /** The payment hash of a BOLT11 invoice, lowercase hex, read locally; null for a malformed one. */
    fun paymentHash(bolt11: String): String?

    /** The invoice an LNURL-pay endpoint gives for [amountMsats], after checking the amount fits its limits. */
    suspend fun invoice(lnurl: String, amountMsats: ULong): String

    /** Submits the invoice. Throws [PaykitRailNotSent] only when nothing went out. */
    suspend fun payLightning(bolt11: String, amountMsats: ULong)

    /** The latest outbound attempt of [paymentHash] on any Lightning rail, null when none is known. */
    suspend fun lightningPayment(paymentHash: String): PaykitRailPayment?

    /**
     * Sends on-chain under the attempt's key and returns the txid: from savings at [satsPerVbyte], or with
     * [viaSpending] from the spending balance (a Spark withdrawal, else a Pubky Swaps route) for at most [maxFeeSats]
     * in fees. [note] is the payment's note, empty for none. [onTxid] runs with the txid as soon as it is known.
     * Throws [PaykitRailNotSent] only when nothing went out.
     */
    @Suppress("LongParameterList")
    suspend fun sendOnchain(
        address: String,
        sats: ULong,
        satsPerVbyte: UInt,
        viaSpending: Boolean,
        maxFeeSats: ULong?,
        attemptId: String,
        note: String,
        onTxid: suspend (String) -> Unit,
    ): String

    /** Whether [txid] went out: the wallet sees it in the mempool or a block, or it is a spending send's own. */
    suspend fun isOnchainSent(txid: String): Boolean

    /** Where an on-chain send made under [attemptId] without a txid at hand stands. */
    suspend fun onchainSend(attemptId: String): PaykitRailOnchainStatus

    /**
     * When this wallet received [paymentHash] over Lightning for at least [msats], in epoch milliseconds; null while
     * not settled here or for less.
     */
    suspend fun receivedLightning(paymentHash: String, msats: ULong): Long?

    /**
     * When [txid] paying at least [sats] to [address] confirmed, in epoch milliseconds; null before it confirms.
     * With no [address], what [txid] paid to addresses handed out as endpoints counts.
     */
    suspend fun receivedOnchain(txid: String, address: String?, sats: ULong): Long?
}

data class PaykitSpendable(val lightning: ULong, val onchain: ULong)

data class PaykitRailPayment(val status: Status, val preimage: String?, val timestampMs: Long?) {
    enum class Status { PENDING, SUCCEEDED, FAILED }
}

sealed interface PaykitRailOnchainStatus {
    /** Not settled yet, or not known here. */
    data object Pending : PaykitRailOnchainStatus
    data class Sent(val txid: String) : PaykitRailOnchainStatus

    /** Ended without paying the payee: nothing went out, or what went out came back. */
    data object Failed : PaykitRailOnchainStatus

    /** The rail marked its send refused before anything went out: unsent once its `pay` call is over. */
    data object NeverSent : PaykitRailOnchainStatus
}

/** Nothing went out, and nothing will for this call. */
class PaykitRailNotSent(val reason: String) : AppError(reason)

/** The user's choice for the next payment Paykit makes: which rail, for on-chain the fee rate, for USDT the fee cap. */
data class PaykitPaymentPlan(
    val rail: PaykitMethodAttempt.Rail,
    val amountSats: ULong = 0uL,
    val satsPerVbyte: UInt? = null,
    /**
     * An on-chain endpoint paid from the spending balance. With [rail] Lightning, the spending balance pays either kind
     * of endpoint: Lightning first, an on-chain one within [spendingFeeCapSats].
     */
    val viaSpending: Boolean = false,
    /** The most an on-chain payment from spending may pay in fees, as the user reviewed it. */
    val spendingFeeCapSats: ULong? = null,
    /** The USDT amount in atomic units. */
    val usdtUnits: ULong? = null,
    /** The most the USDT payment may pay in fees, in atomic units: the reviewed quote's maximum fee. */
    val usdtFeeCap: ULong? = null,
) {
    companion object {
        /** Spending as the source: any Lightning endpoint, or an on-chain one within [onchainFeeCapSats]. */
        fun spending(sats: ULong, onchainFeeCapSats: ULong?) = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            amountSats = sats,
            viaSpending = true,
            spendingFeeCapSats = onchainFeeCapSats,
        )
    }

    /** Whether the plan pays an endpoint on [rail]. */
    fun covers(rail: PaykitMethodAttempt.Rail): Boolean = this.rail == rail ||
        this.rail == PaykitMethodAttempt.Rail.LIGHTNING && viaSpending && rail == PaykitMethodAttempt.Rail.ONCHAIN &&
        spendingFeeCapSats != null
}

/**
 * The wallet's payment method: Lightning (BOLT11 and LNURL), on-chain bitcoin and USDT, journaled per Paykit attempt
 * ID so a payment is never submitted twice and its lookup survives a restart. Paykit calls it off the main thread.
 */
@Suppress("TooManyFunctions")
class PaykitWalletPaymentMethod(
    private val rails: PaykitPaymentRails,
    private val usdt: PaykitUsdtRail?,
    private val journal: PaykitMethodJournal,
    private val clock: Clock = Clock.System,
    private val lightningWait: Duration = LIGHTNING_WAIT,
    private val lightningPoll: Duration = LIGHTNING_POLL,
) : PaymentMethod {
    companion object {
        private const val TAG = "PaykitPaymentMethod"
        private const val MSATS_PER_SAT = 1000uL
        private const val MS_PER_SECOND = 1000L

        /** How long `pay` waits for a Lightning payment to settle before answering `Pending`. */
        val LIGHTNING_WAIT = 60.seconds
        val LIGHTNING_POLL = 1.seconds

        /**
         * Idempotent under the attempt's key through the journal, and the journal is the history; it lives on this
         * device only.
         */
        val declaration = MethodDeclaration(
            idempotent = true,
            idempotencyRetentionMs = null,
            history = true,
            historyRetentionMs = null,
            historySurvivesRestore = false,
            longestCompletionMs = 1.days.inWholeMilliseconds.toULong(),
            paymentTimeToleranceMs = 2.hours.inWholeMilliseconds.toULong(),
        )

        fun endpoints(isUsdtEnabled: Boolean): List<EndpointSupport> =
            PaykitBitcoin.endpointSupport() + listOfNotNull(PaykitUsdtProfile.endpointSupport.takeIf { isUsdtEnabled })

        fun rail(identifier: String): PaykitMethodAttempt.Rail? = when {
            PaykitBitcoin.isLightning(identifier) -> PaykitMethodAttempt.Rail.LIGHTNING
            PaykitBitcoin.isOnchain(identifier) -> PaykitMethodAttempt.Rail.ONCHAIN
            identifier == PaykitUsdtProfile.IDENTIFIER -> PaykitMethodAttempt.Rail.USDT
            else -> null
        }

        /** USDT and BOLT11 first, then LNURL, then on-chain in the wallet's order. */
        private fun rank(identifier: String): Int = when (identifier) {
            PaykitUsdtProfile.IDENTIFIER, PaykitBitcoin.LIGHTNING_BOLT11 -> 0
            PaykitBitcoin.LIGHTNING_LNURL -> 1
            else -> 2 + PaykitBitcoin.onchainIdentifiers().indexOf(identifier).let { if (it < 0) 9 else it }
        }

        fun paidOutcome(attempt: PaykitMethodAttempt): MethodOutcome {
            val paidAt = attempt.paidAtMs?.toULong()
            attempt.usdtProofJson?.let { return MethodOutcome.Paid(it.encodeToByteArray(), paidAt) }
            attempt.preimage?.let { return MethodOutcome.Paid(PaykitBitcoin.Proof.lightning(it).json, paidAt) }
            attempt.txid?.let { return MethodOutcome.Paid(PaykitBitcoin.Proof.onchain(it).json, paidAt) }
            return MethodOutcome.Pending
        }
    }

    // Attempts whose `pay` is still running in this process, counted per call.
    private val paying = mutableMapOf<String, Int>()

    // region Selection

    override fun selectEndpoints(candidates: List<EndpointCandidate>, amount: Amount?): SelectedEndpoints {
        val sats = amount?.let(PaykitBitcoin::satsRoundedUp)
        val balances = rails.spendableSats()
        val plan = rails.stagedPlan()
        val payable = mutableListOf<Pair<UInt, Int>>()
        val failures = mutableListOf<EndpointFailure>()
        for (candidate in candidates) {
            val failure = when (val rail = rail(candidate.identifier)) {
                null -> "unsupported endpoint"
                PaykitMethodAttempt.Rail.USDT -> usdtFailure(candidate, amount, plan)
                else -> bitcoinFailure(rail, sats, plan, balances)
            }
            if (failure == null) {
                payable += candidate.id to rank(candidate.identifier)
            } else {
                failures += EndpointFailure(candidate.id, MethodException.NotSubmitted(failure))
            }
        }
        return SelectedEndpoints(payable.sortedBy { it.second }.map { it.first }, failures)
    }

    private fun bitcoinFailure(
        rail: PaykitMethodAttempt.Rail,
        sats: ULong?,
        plan: PaykitPaymentPlan?,
        balances: PaykitSpendable,
    ): String? {
        if (sats == null) return "unsupported endpoint"
        if (plan != null && !plan.covers(rail)) return "not the rail chosen"
        val isSpending = rail == PaykitMethodAttempt.Rail.LIGHTNING || plan?.viaSpending == true
        val fee = plan?.spendingFeeCapSats?.takeIf { rail == PaykitMethodAttempt.Rail.ONCHAIN && isSpending } ?: 0uL
        val needed = sats.safe() + fee.safe()
        val available = if (isSpending) balances.lightning else balances.onchain
        return if (needed < ULong.MAX_VALUE && available >= needed) null else "balance too low"
    }

    private fun usdtFailure(candidate: EndpointCandidate, amount: Amount?, plan: PaykitPaymentPlan?): String? {
        val units = amount?.let(PaykitUsdtProfile::units)
        if (usdt == null || units == null || PaykitUsdtProfile.address(candidate.payload) == null) {
            return "unsupported endpoint"
        }
        val feeCap = plan?.usdtFeeCap?.takeIf { plan.rail == PaykitMethodAttempt.Rail.USDT }
            ?: return "not the rail chosen"
        val needed = units + feeCap
        val balance = usdt.spendableUnits()
        return if (needed >= units && balance != null && balance >= needed) null else "balance too low"
    }

    override fun transfer(endpoint: String, payload: String, amount: Amount): MethodTransfer {
        val isSupported = when (rail(endpoint)) {
            null -> false
            PaykitMethodAttempt.Rail.USDT -> PaykitUsdtProfile.units(amount) != null
            else -> PaykitBitcoin.msats(amount) != null
        }
        if (!isSupported) throw MethodException.NotSubmitted("unsupported amount")
        return MethodTransfer(amount)
    }

    // endregion

    // region Paying

    override suspend fun pay(payment: MethodPayment): MethodOutcome {
        val rail = rail(payment.endpoint) ?: throw MethodException.NotSubmitted("unsupported endpoint")
        if (rail == PaykitMethodAttempt.Rail.USDT) return payUsdt(payment)
        val msats = PaykitBitcoin.msats(payment.amount) ?: throw MethodException.NotSubmitted("unsupported endpoint")
        // The reviewed choice holds only for the rails it covers.
        val plan = rails.stagedPlan()?.takeIf { it.covers(rail) }
        val fresh = PaykitMethodAttempt(
            attemptId = payment.attemptId,
            endpoint = payment.endpoint,
            payload = payment.payload,
            amountValue = payment.amount.value,
            rail = rail,
            createdAtMs = clock.nowMs(),
            satsPerVbyte = plan?.satsPerVbyte,
            viaSpending = rail == PaykitMethodAttempt.Rail.ONCHAIN && plan?.viaSpending == true,
            spendingFeeCapSats = plan?.spendingFeeCapSats,
        )
        return payOnce(fresh) { attempt ->
            when (rail) {
                PaykitMethodAttempt.Rail.LIGHTNING -> payLightning(attempt, msats)
                else -> payOnchain(attempt, msats, PaykitPaymentReference.note(payment.paymentReference.orEmpty()))
            }
        }
    }

    private suspend fun payOnce(
        fresh: PaykitMethodAttempt,
        send: suspend (PaykitMethodAttempt) -> MethodOutcome,
    ): MethodOutcome {
        // Marked before the journal is read, so no lookup finds a live send unsent. A retry answers from what was saved
        // and drops its own mark first, so only a call still sending keeps the attempt pending, and a duplicate call
        // never ends the mark of one still sending.
        markPaying(fresh.attemptId)
        var isMarked = true
        try {
            val (attempt, isNew) = begin(fresh)
            if (isNew) return send(attempt)
            unmarkPaying(fresh.attemptId)
            isMarked = false
            return outcome(attempt)
        } finally {
            if (isMarked) unmarkPaying(fresh.attemptId)
        }
    }

    private fun markPaying(attemptId: String) {
        synchronized(paying) { paying[attemptId] = (paying[attemptId] ?: 0) + 1 }
    }

    private fun unmarkPaying(attemptId: String) {
        synchronized(paying) {
            val count = (paying[attemptId] ?: 0) - 1
            if (count > 0) paying[attemptId] = count else paying.remove(attemptId)
        }
    }

    private fun begin(attempt: PaykitMethodAttempt): Pair<PaykitMethodAttempt, Boolean> =
        runCatching { journal.begin(attempt) }.getOrElse { throw MethodException.NotSubmitted("journal unavailable") }

    private suspend fun payLightning(attempt: PaykitMethodAttempt, msats: ULong): MethodOutcome {
        val bolt11 = if (attempt.endpoint == PaykitBitcoin.LIGHTNING_LNURL) {
            runSuspendCatching { rails.invoice(attempt.payload, msats) }.getOrElse {
                return markFailed(attempt, "invoice unavailable")
            }
        } else {
            attempt.payload
        }
        val paymentHash = rails.paymentHash(bolt11) ?: return markFailed(attempt, "invalid invoice")
        save(attempt.attemptId) { it.copy(bolt11 = bolt11, paymentHash = paymentHash) }
        runSuspendCatching { rails.payLightning(bolt11, msats) }.onFailure {
            if (it is PaykitRailNotSent) return markFailed(attempt, it.reason)
            throw MethodException.Unknown("lightning send unanswered")
        }
        val deadline = TimeSource.Monotonic.markNow() + lightningWait
        while (deadline.hasNotPassedNow()) {
            val saved = runCatching { journal.attempt(attempt.attemptId) }.getOrNull()
            if (saved != null) {
                val outcome = outcome(saved)
                if (outcome != MethodOutcome.Pending) return outcome
            }
            delay(lightningPoll)
        }
        return MethodOutcome.Pending
    }

    private suspend fun payOnchain(attempt: PaykitMethodAttempt, msats: ULong, note: String): MethodOutcome {
        if (msats % MSATS_PER_SAT != 0uL) return markFailed(attempt, "fraction of a sat")
        // Only the user picks an on-chain fee, so an on-chain payment nobody reviewed is not made.
        val isReviewed = attempt.satsPerVbyte != null || attempt.viaSpending && attempt.spendingFeeCapSats != null
        if (!isReviewed) return markFailed(attempt, "needs the user")
        val txid = runSuspendCatching {
            rails.sendOnchain(
                address = attempt.payload,
                sats = msats / MSATS_PER_SAT,
                satsPerVbyte = attempt.satsPerVbyte ?: 0u,
                viaSpending = attempt.viaSpending,
                maxFeeSats = attempt.spendingFeeCapSats,
                attemptId = attempt.attemptId,
                note = note,
            ) { txid -> save(attempt.attemptId) { it.copy(txid = txid) } }
        }.getOrElse {
            if (it is PaykitRailNotSent) return markFailed(attempt, it.reason)
            throw MethodException.Unknown("on-chain send unanswered")
        }
        return save(attempt.attemptId) { it.copy(txid = txid, state = PaykitMethodAttempt.State.PAID) }
            ?.let(::paidOutcome) ?: MethodOutcome.Pending
    }

    private suspend fun payUsdt(payment: MethodPayment): MethodOutcome {
        val usdt = usdt ?: throw MethodException.NotSubmitted("unsupported endpoint")
        val units = PaykitUsdtProfile.units(payment.amount) ?: throw MethodException.NotSubmitted("unsupported amount")
        val plan = rails.stagedPlan()
        val fresh = PaykitMethodAttempt(
            attemptId = payment.attemptId,
            endpoint = payment.endpoint,
            payload = payment.payload,
            amountValue = payment.amount.value,
            rail = PaykitMethodAttempt.Rail.USDT,
            createdAtMs = clock.nowMs(),
            usdtFeeCap = plan?.usdtFeeCap?.takeIf { plan.rail == PaykitMethodAttempt.Rail.USDT },
        )
        return payOnce(fresh) { sendUsdt(usdt, it, units, plan) }
    }

    private suspend fun sendUsdt(
        usdt: PaykitUsdtRail,
        attempt: PaykitMethodAttempt,
        units: ULong,
        plan: PaykitPaymentPlan?,
    ): MethodOutcome {
        // Only the user approves a USDT fee, so a payment nobody reviewed is not made.
        val feeCap = attempt.usdtFeeCap?.takeIf { plan?.usdtUnits == units }
            ?: return markFailed(attempt, "needs the user")
        val address = PaykitUsdtProfile.address(attempt.payload) ?: return markFailed(attempt, "invalid address")
        val quote = runSuspendCatching { usdt.quote(address, units) }.getOrElse {
            return markFailed(attempt, "quote unavailable")
        }
        if (quote.maximumFee > feeCap) return markFailed(attempt, "fee above the approved cap")
        val nowSeconds = clock.nowMs() / MS_PER_SECOND
        val matches = quote.units == units && quote.isArbitrum && quote.recipient.lowercase() == address &&
            quote.expiresAtSeconds > nowSeconds
        if (!matches) return markFailed(attempt, "quote does not match")
        save(attempt.attemptId) { it.copy(usdtTransferId = quote.id) }
        runSuspendCatching { usdt.send(quote.id) }.onFailure {
            if (it is PaykitRailNotSent) return markFailed(attempt, it.reason)
            throw MethodException.Unknown("usdt send unanswered")
        }
        return MethodOutcome.Pending
    }

    override suspend fun payment(attemptId: String): MethodOutcome? {
        val attempt = runCatching { journal.attempt(attemptId) }.getOrElse {
            throw MethodException.Unknown("journal unavailable")
        } ?: return null
        return outcome(attempt)
    }

    /** The attempt's outcome from the journal, refreshed from its rail while it is open. */
    private suspend fun outcome(attempt: PaykitMethodAttempt): MethodOutcome = when (attempt.state) {
        PaykitMethodAttempt.State.PAID -> paidOutcome(attempt)
        PaykitMethodAttempt.State.FAILED -> MethodOutcome.Failed
        PaykitMethodAttempt.State.SUBMITTING -> when (attempt.rail) {
            PaykitMethodAttempt.Rail.LIGHTNING -> lightningOutcome(attempt)
            PaykitMethodAttempt.Rail.ONCHAIN -> onchainOutcome(attempt)
            PaykitMethodAttempt.Rail.USDT -> usdtOutcome(attempt)
        }
    }

    private suspend fun lightningOutcome(attempt: PaykitMethodAttempt): MethodOutcome {
        // Nothing is sent before the payment hash is saved, so once `pay` stopped without one nothing went out.
        val paymentHash = attempt.paymentHash ?: return neverSent(attempt)
        val payment = runSuspendCatching { rails.lightningPayment(paymentHash) }.getOrNull()
            ?: return MethodOutcome.Pending
        return when (payment.status) {
            PaykitRailPayment.Status.PENDING -> MethodOutcome.Pending
            // A failed attempt can be retried by the rail under the same hash, so only the rail's last word counts.
            PaykitRailPayment.Status.FAILED -> markFailed(attempt, "lightning payment failed")
            PaykitRailPayment.Status.SUCCEEDED -> {
                val preimage = payment.preimage ?: return MethodOutcome.Pending
                save(attempt.attemptId) {
                    it.copy(preimage = preimage, paidAtMs = payment.timestampMs, state = PaykitMethodAttempt.State.PAID)
                }?.let(::paidOutcome) ?: MethodOutcome.Pending
            }
        }
    }

    private suspend fun onchainOutcome(attempt: PaykitMethodAttempt): MethodOutcome {
        val txid = attempt.txid
        // A send in doubt, a Spark withdrawal or a swap claim gets its txid after `pay` answered, so the rail's record
        // has it, or says the send ended unsent.
        val sent = if (txid == null) {
            when (val status = runSuspendCatching { rails.onchainSend(attempt.attemptId) }.getOrNull()) {
                is PaykitRailOnchainStatus.Sent -> status.txid
                PaykitRailOnchainStatus.Failed -> return markFailed(attempt, "on-chain send failed")
                // Only the rail's own refusal mark says so: a send without a record, as after a restore, stays pending.
                PaykitRailOnchainStatus.NeverSent -> return neverSent(attempt)
                PaykitRailOnchainStatus.Pending, null -> null
            }
        } else {
            txid.takeIf { runSuspendCatching { rails.isOnchainSent(it) }.getOrDefault(false) }
        } ?: return MethodOutcome.Pending
        return save(attempt.attemptId) { it.copy(txid = sent, state = PaykitMethodAttempt.State.PAID) }
            ?.let(::paidOutcome) ?: MethodOutcome.Pending
    }

    private suspend fun usdtOutcome(attempt: PaykitMethodAttempt): MethodOutcome {
        val usdt = usdt ?: return MethodOutcome.Pending
        // Nothing is sent before the transfer ID is saved, so once `pay` stopped without one nothing went out.
        val transferId = attempt.usdtTransferId ?: return neverSent(attempt)
        val transfer = runSuspendCatching { usdt.transfer(transferId) }.getOrElse { return MethodOutcome.Pending }
            ?: return neverSent(attempt)
        return when (transfer.status) {
            PaykitUsdtTransfer.Status.FAILED -> markFailed(attempt, "usdt transfer failed")
            PaykitUsdtTransfer.Status.PENDING -> MethodOutcome.Pending
            PaykitUsdtTransfer.Status.CONFIRMED -> {
                val address = PaykitUsdtProfile.address(attempt.payload) ?: return MethodOutcome.Pending
                val proof = runSuspendCatching { usdt.proof(transferId, address, attempt.attemptId) }.getOrNull()
                    ?: return MethodOutcome.Pending
                save(attempt.attemptId) {
                    it.copy(
                        usdtProofJson = proof.json.decodeToString(),
                        paidAtMs = transfer.timestampSeconds * MS_PER_SECOND,
                        state = PaykitMethodAttempt.State.PAID,
                    )
                }?.let(::paidOutcome) ?: MethodOutcome.Pending
            }
        }
    }

    private fun neverSent(attempt: PaykitMethodAttempt): MethodOutcome {
        if (synchronized(paying) { attempt.attemptId in paying }) return MethodOutcome.Pending
        return markFailed(attempt, "never sent")
    }

    // The journal covers this device only, never the whole account.
    override suspend fun allowanceHistory(payer: ByteArray): List<MethodHandoff>? = null

    // endregion

    // region Payee side

    override suspend fun verify(proof: MethodProof): ULong? {
        if (proof.endpoint == PaykitUsdtProfile.IDENTIFIER) return verifyUsdt(proof)
        val parsed = PaykitBitcoin.Proof.parse(proof.proofJson) ?: return null
        val receivedAt = when (rail(proof.endpoint)) {
            PaykitMethodAttempt.Rail.LIGHTNING if parsed.type == PaykitBitcoin.Proof.LIGHTNING_TYPE -> {
                // The preimage proves a payment of the hash, not its amount, which the received payment must cover.
                val hash = parsed.settlementId?.toHex() ?: return null
                val msats = PaykitBitcoin.msats(proof.amount) ?: return null
                val invoice = proof.payload
                if (invoice != null && proof.endpoint == PaykitBitcoin.LIGHTNING_BOLT11 &&
                    rails.paymentHash(invoice)?.lowercase() != hash
                ) {
                    return null
                }
                runSuspendCatching { rails.receivedLightning(hash, msats) }.getOrNull()
            }

            PaykitMethodAttempt.Rail.ONCHAIN if parsed.type == PaykitBitcoin.Proof.ONCHAIN_TYPE -> {
                // No payload when the payee named no destination and the payer used its public endpoints.
                val address = proof.payload
                val sats = PaykitBitcoin.satsRoundedUp(proof.amount) ?: return null
                runSuspendCatching { rails.receivedOnchain(parsed.data, address, sats) }.getOrNull()
            }

            else -> null
        }
        return receivedAt?.toULong()
    }

    private suspend fun verifyUsdt(proof: MethodProof): ULong? {
        val usdt = usdt ?: return null
        val parsed = PaykitUsdtProfile.Proof.parse(proof.proofJson) ?: return null
        val units = PaykitUsdtProfile.units(proof.amount) ?: return null
        val own = runSuspendCatching { usdt.ownAddress().lowercase() }.getOrNull() ?: return null
        val payload = proof.payload
        if (payload != null && PaykitUsdtProfile.address(payload) != own) return null
        val verified = runSuspendCatching { usdt.verify(own, proof.attemptId, parsed) }.getOrNull() ?: return null
        if (verified.recipient.lowercase() != own || verified.units < units) return null
        return (verified.timestampSeconds * MS_PER_SECOND).toULong()
    }

    override fun settlementId(endpoint: String, proofJson: ByteArray): ByteArray? =
        PaykitBitcoin.Proof.parse(proofJson)?.settlementId ?: PaykitUsdtProfile.Proof.parse(proofJson)?.settlementId

    // endregion

    private fun markFailed(attempt: PaykitMethodAttempt, reason: String): MethodOutcome {
        save(attempt.attemptId) { it.copy(state = PaykitMethodAttempt.State.FAILED) }
        Logger.info("Failed Paykit method attempt before sending: '$reason'", context = TAG)
        return MethodOutcome.Failed
    }

    private fun save(attemptId: String, change: (PaykitMethodAttempt) -> PaykitMethodAttempt): PaykitMethodAttempt? =
        runCatching { journal.update(attemptId, change) }.getOrElse {
            throw MethodException.Unknown("journal unavailable")
        }
}
