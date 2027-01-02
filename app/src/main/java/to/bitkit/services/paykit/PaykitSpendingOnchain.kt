package to.bitkit.services.paykit

import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.PaykitRoute
import com.synonym.bitkitcore.PubkySwapRoutePayment
import com.synonym.bitkitcore.PubkySwapRouteQuote
import kotlinx.serialization.Serializable
import to.bitkit.data.PaykitSwapHold
import to.bitkit.ext.debitSat
import to.bitkit.ext.isSameAddress
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.safe
import to.bitkit.repositories.OnchainSendInput
import to.bitkit.repositories.PaymentAbortedBeforeSend
import to.bitkit.repositories.PubkySwapFailedException
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkWithdrawalOutcome
import to.bitkit.services.SparkError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import java.util.UUID
import kotlin.time.Clock

/** What paying an address from spending costs, or why spending can't pay it. */
sealed interface PaykitSpendingQuote {
    /** The most it costs, and the public key of the provider when a Pubky Swap carries it. */
    data class Fee(val sats: ULong, val swapProvider: String?) : PaykitSpendingQuote

    /** Spending doesn't hold the amount and its fee. */
    data object BalanceShort : PaykitSpendingQuote

    /** Spark takes one withdrawal to a contact at a time, and an earlier one is still settling. */
    data object WithdrawalSettling : PaykitSpendingQuote

    /** Nothing carries the payment from spending to the address now. */
    data object NoRoute : PaykitSpendingQuote
}

/** The Lightning side a swap route needs: the spending balance, and its hold invoice paid. */
interface PaykitHoldPayer {
    fun lightningSpendableSats(): ULong

    fun paymentHash(bolt11: String): String?

    /** The amount a BOLT11 invoice asks, in millisats, read locally; null for none or a malformed invoice. */
    fun invoiceMsats(bolt11: String): ULong?

    /** Keeps what a swap's hold payment paid, so its row shows the payment rather than the provider's invoice. */
    suspend fun labelHold(paymentHash: String, hold: PaykitSwapHold)

    /**
     * Pays the hold invoice for at most [maxRoutingFeeSats] in routing fees, or the default limit when null, and sets
     * [tags] on its activity. [beforeSubmit] runs right before the payment leaves; when it throws, nothing is sent and
     * this throws the same. Throws [PaykitRailNotSent] only when nothing went out.
     */
    suspend fun payHold(
        bolt11: String,
        maxRoutingFeeSats: ULong?,
        tags: List<String> = emptyList(),
        beforeSubmit: () -> Unit,
    )
}

/**
 * An on-chain payment from the spending balance: a Spark withdrawal when Spark is ready and covers the amount, else a
 * Pubky Swaps route paying the address from the provider's lockup. [quote] picks the way the user reviews, and [send]
 * takes that way or none. Each attempt's route is saved before anything goes out, so its txid is found after a restart.
 */
class PaykitSpendingOnchain(
    private val sparkRepo: SparkRepo,
    private val swaps: PubkySwapsRouteRepo,
    private val holds: PaykitHoldPayer,
    private val sends: PaykitRailOnchainSends,
    private val clock: Clock = Clock.System,
) {
    companion object {
        private const val TAG = "PaykitSpendingOnchain"
        private const val UNAVAILABLE = "send record unavailable"
        private const val TXID_LENGTH = 64
        private const val HOLD_ROUTING_FEE_DIVISOR = 100uL
        private const val HOLD_ROUTING_FEE_BASE_SATS = 50uL
        private const val MSATS_PER_SAT = 1000uL

        /** The most a swap's hold payment may pay in routing fees: 1% of what it debits, plus 50 sats. */
        internal fun holdRoutingAllowanceSats(debitSats: ULong): ULong =
            debitSats / HOLD_ROUTING_FEE_DIVISOR + HOLD_ROUTING_FEE_BASE_SATS

        fun isTxid(value: String): Boolean =
            value.length == TXID_LENGTH && value.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }

        private fun isWithdrawalUnsent(error: Throwable): Boolean = when (error) {
            is SparkError.WithdrawalNotSent, is SparkError.SendRefused, is SparkError.WithdrawalPending,
            is SparkError.WithdrawalOverBalance, is SparkError.WithdrawalFeeChanged, is SparkError.WithdrawalTooSmall,
            is SparkError.NotConnected,
            is ServiceError.PaymentStoppedAtSubmission, is PaymentAbortedBeforeSend,
            -> true

            else -> false
        }
    }

    /**
     * What an on-chain payment of [sats] to [address] of [contact] from spending costs now, or why it can't: Spark's
     * withdrawal fee when Spark covers the amount and that fee, else the Pubky Swap's own fee plus the most its
     * Lightning funding may pay in routing fees, unless not [allowsSwap]. Only asks for quotes: it reserves and commits
     * nothing.
     */
    suspend fun quote(
        address: String,
        sats: ULong,
        contact: String? = null,
        allowsSwap: Boolean = true,
    ): PaykitSpendingQuote {
        val identifier = PaykitBitcoin.onchainIdentifier(address) ?: return PaykitSpendingQuote.NoRoute
        val endpoint = PaykitEndpoint(identifier, address)
        val withdrawal = sparkRepo.withdrawalRouteLeg(endpoint, sats)
            .onFailure { Logger.warn("Failed to quote a Spark withdrawal for Paykit", it, context = TAG) }
        withdrawal.getOrNull()?.let {
            return PaykitSpendingQuote.Fee(it.debitSat.safe() - sats.safe(), swapProvider = null)
        }
        val error = withdrawal.exceptionOrNull()
        val asksSwap = allowsSwap && swaps.isEnabled && !isSettlingHere(address, contact)
        val swap = if (asksSwap) swapQuote(endpoint, sats) else null
        swap?.let { return PaykitSpendingQuote.Fee(reviewedFeeSats(it, sats), it.providerPubky) }
        val isShort = error is SparkError.WithdrawalOverBalance ||
            sats > holds.lightningSpendableSats() && !sparkRepo.canWithdraw(sats)
        return when {
            isShort -> PaykitSpendingQuote.BalanceShort
            error is SparkError.WithdrawalPending -> PaykitSpendingQuote.WithdrawalSettling
            else -> PaykitSpendingQuote.NoRoute
        }
    }

    // While an earlier withdrawal to the payee may still arrive, a swap could pay them a second time.
    private suspend fun isSettlingHere(address: String, contact: String?): Boolean =
        sparkRepo.isWithdrawalSettling(address, contact)

    // The swap's own fee plus the most its hold payment may pay in routing fees.
    private fun reviewedFeeSats(quote: PubkySwapRouteQuote, sats: ULong): ULong =
        (quote.debitSat.safe() - sats.safe()).safe() + holdRoutingAllowanceSats(quote.debitSat).safe()

    /**
     * Sends [sats] to [address] for at most [maxFeeSats] in fees and returns the txid: by a swap of [swapProvider], or
     * by a Spark withdrawal without one, as the user reviewed it and never another way. [note] is what a swap's row
     * shows, [tags] are those of the activity and [contact] is whom it pays. No swap goes out while an earlier
     * withdrawal to them may still arrive, and nothing does once [isWalletOpen] is false as the send starts.
     * [onBegun] runs once the send is saved, before Spark or a provider is asked for it, and [beforeSubmit] right
     * before money leaves; when either throws, nothing is sent and this throws the same. Throws [PaykitRailNotSent]
     * only when nothing went out.
     */
    @Suppress("LongParameterList")
    suspend fun send(
        address: String,
        sats: ULong,
        maxFeeSats: ULong?,
        attemptId: String,
        note: String,
        tags: List<String> = emptyList(),
        contact: String? = null,
        swapProvider: String? = null,
        isWalletOpen: () -> Boolean,
        onBegun: () -> Unit,
        beforeSubmit: () -> Unit,
        onTxid: suspend (String) -> Unit,
    ): String {
        if (swapProvider == null) {
            if (!sparkRepo.canWithdraw(sats)) {
                throw PaykitRailNotSent("no spark route", PaykitPaymentFailure.ROUTE_CHANGED)
            }
            // A fee above the reviewed one is refused, so the most the payment may debit is the amount plus that fee.
            val maxDebitSats = maxFeeSats?.let { sats.safe() + it.safe() }
            return sendThroughSpark(
                address = address,
                sats = sats,
                maxDebitSats = maxDebitSats,
                attemptId = attemptId,
                tags = tags,
                contact = contact,
                isWalletOpen = isWalletOpen,
                onBegun = onBegun,
                beforeSubmit = beforeSubmit,
                onTxid = onTxid,
            )
        }
        if (isSettlingHere(address, contact)) {
            throw PaykitRailNotSent("spark withdrawal settling", PaykitPaymentFailure.WITHDRAWAL_SETTLING)
        }
        return sendThroughSwap(
            address = address,
            sats = sats,
            provider = swapProvider,
            maxFeeSats = maxFeeSats,
            attemptId = attemptId,
            note = note,
            tags = tags,
            isWalletOpen = isWalletOpen,
            onBegun = onBegun,
            beforeSubmit = beforeSubmit,
            onTxid = onTxid,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun sendThroughSpark(
        address: String,
        sats: ULong,
        maxDebitSats: ULong?,
        attemptId: String,
        tags: List<String>,
        contact: String?,
        isWalletOpen: () -> Boolean,
        onBegun: () -> Unit,
        beforeSubmit: () -> Unit,
        onTxid: suspend (String) -> Unit,
    ): String {
        val earlierTxids = runSuspendCatching { sparkRepo.withdrawalTxidsTo(address) }.getOrElse {
            throw PaykitRailNotSent("spark withdrawals unreadable")
        }
        // Saved with the record, so only the withdrawal made under it ever counts as this payment's.
        val paymentId = UUID.randomUUID().toString()
        val record = PaykitRailOnchainSend(
            route = PaykitRailOnchainSend.Route.SPARK,
            address = address,
            sats = sats,
            startedAtMs = now(),
            earlierTxids = earlierTxids,
            paymentId = paymentId,
        )
        begin(attemptId, record, isWalletOpen, onBegun)
        var refusal: Throwable? = null
        val sent = sparkRepo.withdraw(
            address = address,
            amountSats = sats,
            contact = contact,
            maxDebitSats = maxDebitSats,
            tags = tags,
            recheckBeforeSend = {
                refusal = runCatching(beforeSubmit).exceptionOrNull()
                refusal == null
            },
            paymentId = paymentId,
        ).getOrElse {
            if (isWithdrawalUnsent(it)) {
                noteNotSent(attemptId)
                throw refusal ?: PaykitRailNotSent("spark withdrawal refused", PaykitPaymentFailure.of(it))
            }
            when (val outcome = withdrawalOutcome(attemptId, record)) {
                is SparkWithdrawalOutcome.Sent -> outcome.txid
                SparkWithdrawalOutcome.Unsent -> {
                    noteNotSent(attemptId)
                    throw PaykitRailNotSent("spark withdrawal not sent")
                }

                SparkWithdrawalOutcome.Unknown -> throw PaykitRailInDoubt()
            }
        }
        // Spark returns its payment id while it gives no txid yet; a later look-up finds the txid.
        if (!isTxid(sent)) throw PaykitRailInDoubt()
        val txid = sent.lowercase()
        sends.update(attemptId) { it.copy(txid = txid) }
        onTxid(txid)
        return txid
    }

    // A withdrawal another attempt is known to have made is never this one's.
    private suspend fun withdrawalOutcome(attemptId: String, send: PaykitRailOnchainSend): SparkWithdrawalOutcome =
        sparkRepo.withdrawalOutcome(
            address = send.address,
            amountSats = send.sats,
            earlierTxids = send.earlierTxids + sends.txidsOfOthers(attemptId),
            paymentId = send.paymentId,
        )

    @Suppress("LongParameterList")
    private suspend fun sendThroughSwap(
        address: String,
        sats: ULong,
        provider: String,
        maxFeeSats: ULong?,
        attemptId: String,
        note: String,
        tags: List<String>,
        isWalletOpen: () -> Boolean,
        onBegun: () -> Unit,
        beforeSubmit: () -> Unit,
        onTxid: suspend (String) -> Unit,
    ): String {
        val identifier = PaykitBitcoin.onchainIdentifier(address)
        if (!swaps.isEnabled || identifier == null) {
            throw PaykitRailNotSent("no swap route", PaykitPaymentFailure.ROUTE_CHANGED)
        }
        // Saved before a provider is asked, and given its swap right before the hold invoice is paid. Only that payment
        // makes the provider fund the swap, so a send stopped before it, also after the commit, sent nothing.
        val record = PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SWAP, address, sats, now())
        begin(attemptId, record, isWalletOpen, onBegun)
        val (payment, swapFeeSats) = runSuspendCatching {
            commitSwap(PaykitEndpoint(identifier, address), sats, provider, maxFeeSats, beforeSubmit)
        }.getOrElse {
            noteNotSent(attemptId)
            throw it
        }
        val holdHash = holds.paymentHash(payment.invoice)
        val matches = payment.deliveredSat == sats && payment.destinationAddress.isSameAddress(address) &&
            holdHash != null
        if (!matches) {
            swaps.dropFailedSwap(payment.swapId)
            noteNotSent(attemptId)
            throw PaykitRailNotSent("swap pays another amount or address")
        }
        swaps.watchHold(payment.swapId, requireNotNull(holdHash))
        // Kept before the hold goes out, so its row never shows the provider's invoice text or the swap fee as paid.
        runSuspendCatching { holds.labelHold(holdHash, PaykitSwapHold(deliveredSats = sats, note = note)) }.onFailure {
            Logger.warn("Failed to keep the hold of Pubky Swaps route '${payment.swapId}'", it, context = TAG)
        }
        // A hold payment left pending or unanswered may still settle once the provider claims, so only a refused one
        // ends the swap.
        // The hold's routing fee gets what the reviewed fee leaves after the swap's own.
        val maxRoutingFeeSats = maxFeeSats?.let { it.safe() - swapFeeSats.safe() }
        runSuspendCatching {
            holds.payHold(payment.invoice, maxRoutingFeeSats, tags) {
                beforeSubmit()
                replace(attemptId) { it.copy(swapId = payment.swapId, holdHash = holdHash) }
            }
        }.onFailure {
            if (it !is PaykitRailNotSent) return@onFailure
            swaps.dropFailedSwap(payment.swapId)
            noteNotSent(attemptId)
            throw PaykitRailNotSent("swap hold invoice refused", it.failure)
        }
        // The claim can take minutes, so the payment answers in doubt and a later look-up reads the claim's txid.
        swaps.claimInBackground(payment.swapId) { txid ->
            sends.update(attemptId) { it.copy(txid = txid) }
            runSuspendCatching { onTxid(txid) }.onFailure {
                Logger.warn("Failed to save the claim of Pubky Swaps route '${payment.swapId}'", it, context = TAG)
            }
        }
        throw PaykitRailInDoubt()
    }

    private suspend fun swapQuote(
        endpoint: PaykitEndpoint,
        sats: ULong,
        provider: String? = null,
    ): PubkySwapRouteQuote? {
        val route = swaps.route(sats, listOf(endpoint), holds.lightningSpendableSats(), 0uL, provider).getOrElse {
            Logger.warn("No Pubky Swaps route for a Paykit on-chain payment", it, context = TAG)
            return null
        }
        val quote = (route as? PaykitRoute.Swap)?.quote
        if (quote == null) {
            Logger.warn("Pubky Swaps answered '${route::class.simpleName}', not a swap route", context = TAG)
            return null
        }
        val paysEndpoint = quote.endpoint.value.isSameAddress(endpoint.value)
        if (quote.deliveredSat != sats || !paysEndpoint || quote.debitSat < sats) {
            Logger.warn("Pubky Swaps quote does not match the payment, dropped", context = TAG)
            return null
        }
        return quote
    }

    // Returns the committed swap and its own fee.
    private suspend fun commitSwap(
        endpoint: PaykitEndpoint,
        sats: ULong,
        provider: String,
        maxFeeSats: ULong?,
        beforeSubmit: () -> Unit,
    ): Pair<PubkySwapRoutePayment, ULong> {
        val quote = swapQuote(endpoint, sats, provider)
            ?: throw PaykitRailNotSent("no swap route", PaykitPaymentFailure.ROUTE_CHANGED)
        // A swap whose fee and funding allowance would cost more than the fee the user reviewed is refused.
        if (maxFeeSats != null && reviewedFeeSats(quote, sats) > maxFeeSats) {
            throw PaykitRailNotSent("swap fee above the reviewed fee", PaykitPaymentFailure.FEE_CHANGED)
        }
        // Asked here too, so no provider commits a swap for a payment that can't be made any more.
        beforeSubmit()
        val payment = swaps.commit(quote.quoteId).getOrElse {
            Logger.warn("Failed to commit Pubky Swaps route for a Paykit payment", it, context = TAG)
            throw PaykitRailNotSent("no swap route")
        }
        // The swap and its hold invoice debit at most what was quoted, so the payment stays within the reviewed fee.
        val invoiceMsats = holds.invoiceMsats(payment.invoice)
        val isQuotedDebit = payment.debitSat <= quote.debitSat &&
            invoiceMsats == payment.debitSat.safe() * MSATS_PER_SAT.safe()
        if (!isQuotedDebit) {
            swaps.dropFailedSwap(payment.swapId)
            throw PaykitRailNotSent("swap debits more than quoted")
        }
        return payment to quote.debitSat.safe() - sats.safe()
    }

    /** What is kept of the send saved under [attemptId], null for none or an unreadable one. */
    fun record(attemptId: String): PaykitRailOnchainSend? = runCatching { sends.send(attemptId) }
        .onFailure { Logger.warn("Failed to read Paykit on-chain send '$attemptId'", it, context = TAG) }
        .getOrNull()

    /**
     * Where a send saved under [attemptId] stands: its txid once known, never sent once its record says the rail
     * refused it before anything went out or that it never got to paying the swap, failed while the rail reads it as
     * ended unpaid (Spark sent nothing, the swap or its hold failed), else pending, as one whose record can't be read.
     * A missing record says nothing of the send: a restore onto a fresh store loses those of sends that went out.
     * One transaction pays for one attempt. A hardware wallet can sign the same one for two, and an attempt is only
     * ever broadcast with the one it was made with, so it failed once that paid for another: nothing else can go out
     * for it.
     * [other] reads a send that didn't go out from spending. It saves only a txid it found: only the send itself marks
     * a send never sent.
     */
    suspend fun status(
        attemptId: String,
        other: suspend (PaykitRailOnchainSend) -> PaykitRailOnchainStatus = { PaykitRailOnchainStatus.Pending },
    ): PaykitRailOnchainStatus {
        val send = runCatching { sends.send(attemptId) }
            .onFailure { Logger.warn("Failed to read Paykit on-chain send '$attemptId'", it, context = TAG) }
            .getOrElse { return PaykitRailOnchainStatus.Pending } ?: return PaykitRailOnchainStatus.NoRecord
        send.txid?.let { return PaykitRailOnchainStatus.Sent(it) }
        if (send.notSent) return PaykitRailOnchainStatus.NeverSent
        if (send.route == PaykitRailOnchainSend.Route.SIGNED && isPaidForAnother(attemptId, send.candidateTxid)) {
            return PaykitRailOnchainStatus.Failed
        }
        val status = when (send.route) {
            PaykitRailOnchainSend.Route.SPARK -> {
                when (val outcome = withdrawalOutcome(attemptId, send)) {
                    is SparkWithdrawalOutcome.Sent -> PaykitRailOnchainStatus.Sent(outcome.txid)
                    SparkWithdrawalOutcome.Unsent -> PaykitRailOnchainStatus.Failed
                    SparkWithdrawalOutcome.Unknown -> PaykitRailOnchainStatus.Pending
                }
            }

            PaykitRailOnchainSend.Route.SWAP -> swapStatus(send)
            PaykitRailOnchainSend.Route.SAVINGS, PaykitRailOnchainSend.Route.SIGNED -> other(send)
        }
        if (status !is PaykitRailOnchainStatus.Sent) return status
        // A withdrawal's own id is proof enough.
        if (send.paymentId != null) {
            noteSent(attemptId, status.txid)
            return status
        }
        return if (claimSent(attemptId, status.txid)) status else PaykitRailOnchainStatus.Pending
    }

    private fun isPaidForAnother(attemptId: String, txid: String?): Boolean =
        txid != null && runCatching { sends.isPaidForAnother(attemptId, txid) }.getOrDefault(false)

    // A swap bitkit-core failed ends it, and so does one whose hold payment failed: the provider never funds it, so it
    // ends now rather than at the swap's lockup timeout, and its background claim stops. An error reading either leaves
    // it pending.
    private suspend fun swapStatus(send: PaykitRailOnchainSend): PaykitRailOnchainStatus {
        val swapId = send.swapId ?: return PaykitRailOnchainStatus.NeverSent
        val txid = swaps.claimTxid(swapId).getOrElse {
            return when (it) {
                is PubkySwapFailedException -> PaykitRailOnchainStatus.Failed
                else -> PaykitRailOnchainStatus.Pending
            }
        }
        if (txid != null) return PaykitRailOnchainStatus.Sent(txid)
        val holdHash = send.holdHash ?: return PaykitRailOnchainStatus.Pending
        if (!swaps.isHoldPaymentFailed(holdHash)) return PaykitRailOnchainStatus.Pending
        swaps.dropFailedSwap(swapId)
        return PaykitRailOnchainStatus.Failed
    }

    /**
     * Saves a savings send before it goes out, so a restart finds it, and then runs [onBegun]; when that throws, the
     * send ends as never sent and this throws the same. Throws [PaykitRailNotSent] when it can't save, as once
     * [isWalletOpen] is false.
     */
    fun beginSavingsSend(
        attemptId: String,
        address: String,
        sats: ULong,
        isWalletOpen: () -> Boolean,
        onBegun: () -> Unit,
    ) = begin(
        attemptId,
        PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SAVINGS, address, sats, now()),
        isWalletOpen,
        onBegun,
    )

    /**
     * Saves the send of the transaction [txid] a hardware wallet signed, before it goes out, and runs [onBegun] as
     * [beginSavingsSend] does, also when the attempt has an earlier send. Returns whether that transaction may have
     * gone out for the attempt already. Throws [PaykitRailInDoubt] when the attempt was made with another one, as it is
     * only ever made with one, and when [onBegun] throws while an earlier send may be out. It throws the same, without
     * [onBegun], when the sends can't be read: [status] tells once they can. Throws [PaykitRailNotSent] when it can't
     * save, as once [isWalletOpen] is false.
     */
    fun beginSignedSend(
        attemptId: String,
        address: String,
        sats: ULong,
        txid: String,
        isWalletOpen: () -> Boolean,
        onBegun: () -> Unit,
    ): Boolean {
        val earlier = runCatching { sends.send(attemptId) }.getOrElse { throw PaykitRailInDoubt() }
        if (earlier == null) {
            val record = PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SIGNED, address, sats, now())
            begin(attemptId, record, isWalletOpen, onBegun)
            return false
        }
        val candidate = earlier.candidateTxid ?: txid
        val isSameSend = earlier.route == PaykitRailOnchainSend.Route.SIGNED &&
            candidate.equals(txid, ignoreCase = true)
        val mayBeOut = earlier.candidateTxid != null && !earlier.notSent
        // The earlier send's record stays as it is when this throws.
        runCatching(onBegun).onFailure { throw if (isSameSend && !mayBeOut) it else PaykitRailInDoubt() }
        if (!isSameSend) throw PaykitRailInDoubt()
        return mayBeOut
    }

    /**
     * Saves the txid of the transaction a send from savings or a hardware wallet prepared, before it goes out, so a
     * restart finds it. Throws [PaykitRailNotSent] when it can't, and the send stops unsent.
     */
    fun notePrepared(attemptId: String, txid: String) =
        replace(attemptId) { it.copy(candidateTxid = txid, notSent = false) }

    /** Notes the transaction a savings send broadcast. */
    fun noteSavingsBroadcast(attemptId: String, txid: String) =
        sends.update(attemptId) { it.copy(candidateTxid = txid) }

    /** Notes the transaction a send went out with. */
    fun noteSent(attemptId: String, txid: String) = sends.update(attemptId) { it.copy(txid = txid) }

    /**
     * Notes that [txid] paid for [attemptId] unless it paid for another attempt, in one step, as the look-up of one can
     * find it while the other still broadcasts it. False when it did, or when that can't be read or saved.
     */
    fun claimSent(attemptId: String, txid: String): Boolean = runCatching { sends.claim(attemptId, txid) }
        .onFailure { Logger.warn("Failed to claim a Paykit on-chain send for '$attemptId'", it, context = TAG) }
        .getOrDefault(false)

    /** Notes that the rail refused a send before anything went out. */
    fun noteNotSent(attemptId: String) = sends.update(attemptId) { it.copy(notSent = true) }

    /**
     * Saves that the transaction of a hardware wallet's send never went out. Its txid goes, as the next payment can be
     * the very same transaction. Throws [PaykitRailInDoubt] when it can't save, and the send stays open.
     */
    fun noteSignedNotSent(attemptId: String) {
        val isSaved = runCatching {
            sends.replace(attemptId) { it.copy(candidateTxid = null, notSent = true) }
        }.getOrDefault(false)
        if (!isSaved) throw PaykitRailInDoubt()
    }

    /** Whether the transaction [txid] may have gone out for another attempt than [attemptId]. */
    fun mayBeOutForAnother(attemptId: String, txid: String): Boolean =
        runCatching { sends.mayHaveSent(txid, except = attemptId) }.getOrDefault(true)

    /** Notes the [candidateTxid] of a savings send in doubt, so a later look-up tells whether it paid. */
    fun noteSavingsInDoubt(attemptId: String, candidateTxid: String) =
        sends.update(attemptId) { it.copy(candidateTxid = candidateTxid, notSent = false) }

    /** Saves every transaction of a savings send before it goes out again, or throws and it must not. */
    fun noteRetried(attemptId: String, txids: List<String>) = replace(attemptId) { it.copy(retriedTxids = txids) }

    /**
     * Saves that a savings send's [inputs] go back to the wallet by [releaseTxid], or throws and they stay held. After
     * a restore the wallet's own send is all there is, so there is nothing to save then.
     */
    fun noteReleased(attemptId: String, releaseTxid: String?, inputs: List<OnchainSendInput>) {
        val releasedInputs = inputs.map { it.copy(txid = it.txid.lowercase()) }
        runCatching {
            sends.replace(attemptId) {
                it.copy(released = true, releaseTxid = releaseTxid, releasedInputs = releasedInputs)
            }
        }.onFailure { throw PaykitRailNotSent(UNAVAILABLE) }
    }

    /** Whether [txid] is a Spark withdrawal or swap claim saved for an attempt, which the wallet itself never holds. */
    fun isSent(txid: String): Boolean = runCatching { sends.hasTxid(txid) }
        .onFailure { Logger.warn("Failed to read Paykit on-chain sends", it, context = TAG) }
        .getOrDefault(false)

    private fun begin(
        attemptId: String,
        send: PaykitRailOnchainSend,
        isWalletOpen: () -> Boolean,
        onBegun: () -> Unit,
    ) {
        runCatching { sends.begin(attemptId, send, isWalletOpen) }.onFailure { throw PaykitRailNotSent(UNAVAILABLE) }
        runCatching(onBegun).onFailure {
            noteNotSent(attemptId)
            throw it
        }
    }

    // Throws also when nothing is kept of the send any more, so it stops.
    private fun replace(attemptId: String, change: (PaykitRailOnchainSend) -> PaykitRailOnchainSend) {
        val isSaved = runCatching { sends.replace(attemptId, change) }.getOrDefault(false)
        if (!isSaved) throw PaykitRailNotSent(UNAVAILABLE)
    }

    private fun now(): Long = clock.now().toEpochMilliseconds()
}

/**
 * How an on-chain send for a Paykit attempt went out, kept so its txid is found after a restart: neither Spark's
 * withdrawal journal, a swap nor a savings send in doubt is keyed by the attempt.
 */
@Serializable
data class PaykitRailOnchainSend(
    val route: Route,
    val address: String,
    val sats: ULong,
    val startedAtMs: Long,
    /** The withdrawals to [address] Spark knew before this one, so its own is told apart. */
    val earlierTxids: Set<String> = emptySet(),
    /** The id Spark keeps its withdrawal under, which no other payment has. One saved by an older version has none. */
    val paymentId: String? = null,
    /** The swap whose hold invoice was handed to the wallet to pay; null while nothing was. */
    val swapId: String? = null,
    /** A swap's hold invoice hash: the Lightning payment the wallet's activity shows for it. */
    val holdHash: String? = null,
    val txid: String? = null,
    /** A savings or signed transaction once broadcast, or whose broadcast outcome was unknown or refused. */
    val candidateTxid: String? = null,
    /** Every transaction of a savings send the user sent again. They spend the same coins, so one at most confirms. */
    val retriedTxids: List<String> = emptyList(),
    /** Refused by the rail before anything went out: the one proof that the send never happened. */
    val notSent: Boolean = false,
    /** The user canceled a savings send that never reached the network, and its coins go back to the wallet. */
    val released: Boolean = false,
    /** The transaction that takes them back; null when another one had spent one of them already. */
    val releaseTxid: String? = null,
    /** The coins of a canceled savings send: once one is spent by another confirmed transaction, no try can confirm. */
    val releasedInputs: List<OnchainSendInput> = emptyList(),
) {
    @Serializable
    enum class Route { SPARK, SWAP, SAVINGS, SIGNED }
}

/** The attempts' on-chain sends, by attempt ID. Every write reaches the file before it returns. */
class PaykitRailOnchainSends(private val file: PaykitJsonFile<Map<String, PaykitRailOnchainSend>>) {
    private companion object {
        const val TAG = "PaykitRailOnchainSends"
    }

    private val lock = Any()

    fun send(attemptId: String): PaykitRailOnchainSend? = synchronized(lock) { file.load()[attemptId] }

    fun hasTxid(txid: String): Boolean =
        synchronized(lock) { file.load().values.any { it.txid.equals(txid, ignoreCase = true) } }

    /** The transactions known to have paid for another attempt than [attemptId]. */
    fun txidsOfOthers(attemptId: String): Set<String> = synchronized(lock) {
        file.load().filterKeys { it != attemptId }.values.mapNotNull { it.txid }.toSet()
    }

    fun isPaidForAnother(attemptId: String, txid: String): Boolean =
        txidsOfOthers(attemptId).any { it.equals(txid, ignoreCase = true) }

    /**
     * Saves that [txid] paid for [attemptId]. False, with nothing saved, when it paid for another attempt or none is
     * kept of this one. Throws when it can't be read or saved.
     */
    fun claim(attemptId: String, txid: String): Boolean = synchronized(lock) {
        file.withFile { !isPaidForAnother(attemptId, txid) && replace(attemptId) { it.copy(txid = txid) } }
    }

    fun mayHaveSent(txid: String, except: String): Boolean = synchronized(lock) {
        file.load().any { (attemptId, send) ->
            attemptId != except && !send.notSent && send.candidateTxid.equals(txid, ignoreCase = true)
        }
    }

    /**
     * Saves [send] as the attempt [attemptId] begins it, or throws once its wallet isn't open any more, as
     * [isWalletOpen] says. Nothing later adds one: a send can outlast its wallet, and the file be the next one's by
     * then.
     */
    fun begin(attemptId: String, send: PaykitRailOnchainSend, isWalletOpen: () -> Boolean) {
        synchronized(lock) { file.update(isWalletOpen) { it + (attemptId to send) } }
    }

    /** Saves what [change] makes of the send of [attemptId]. False, with nothing saved, when none is kept. */
    fun replace(attemptId: String, change: (PaykitRailOnchainSend) -> PaykitRailOnchainSend): Boolean =
        synchronized(lock) {
            file.withFile {
                val sends = file.load()
                val send = sends[attemptId] ?: return@withFile false
                // Also when it stays the same, as only a write shows that the send may go on.
                file.save(sends + (attemptId to change(send)))
                true
            }
        }

    /** As [replace], for what may be lost. */
    fun update(attemptId: String, change: (PaykitRailOnchainSend) -> PaykitRailOnchainSend) {
        runCatching { replace(attemptId, change) }
            .onFailure { Logger.warn("Failed to update Paykit on-chain send '$attemptId'", it, context = TAG) }
    }
}
