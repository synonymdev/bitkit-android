package to.bitkit.services.paykit

import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.PaykitRoute
import com.synonym.bitkitcore.PubkySwapRoutePayment
import com.synonym.bitkitcore.PubkySwapRouteQuote
import kotlinx.serialization.Serializable
import to.bitkit.data.PaykitSwapHold
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.safe
import to.bitkit.repositories.PaymentAbortedBeforeSend
import to.bitkit.repositories.PubkySwapFailedException
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkWithdrawalOutcome
import to.bitkit.services.SparkError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import kotlin.time.Clock

/** The Lightning side a swap route needs: the spending balance, and its hold invoice paid. */
interface PaykitHoldPayer {
    fun lightningSpendableSats(): ULong

    fun paymentHash(bolt11: String): String?

    /** Keeps what a swap's hold payment paid, so its row shows the payment rather than the provider's invoice. */
    suspend fun labelHold(paymentHash: String, hold: PaykitSwapHold)

    /** Pays the hold invoice. Throws [PaykitRailNotSent] only when nothing went out. */
    suspend fun payHold(bolt11: String)
}

/**
 * An on-chain payment from the spending balance: a Spark withdrawal when Spark is ready and covers the amount, else a
 * Pubky Swaps route paying the address from the provider's lockup. Each attempt's route is saved before anything goes
 * out, so its txid is found after a restart.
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
        private const val TXID_LENGTH = 64

        fun isTxid(value: String): Boolean = value.length == TXID_LENGTH && value.all { it.isDigit() || it in 'a'..'f' }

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
     * The fee an on-chain payment of [sats] from spending costs now, quoted to [address] (the wallet's own, since the
     * payee's is known only once Paykit picks the endpoint): Spark's withdrawal fee when Spark covers the amount and
     * that fee, else the Pubky Swap's own fee, funded over Lightning; null when neither quotes it.
     */
    suspend fun quoteFee(address: String, sats: ULong): ULong? {
        if (sparkRepo.state.value.canSend(sats)) {
            sparkRepo.withdrawalFeeSats(address, sats)
                .onSuccess { fee -> if (sparkRepo.canWithdraw(sats.safe() + fee.safe())) return fee }
                .onFailure { Logger.warn("Failed to quote a Spark withdrawal for Paykit", it, context = TAG) }
        }
        val identifier = PaykitBitcoin.onchainIdentifier(address) ?: return null
        if (!swaps.isEnabled) return null
        val quote = swapQuote(PaykitEndpoint(identifier, address), sats) ?: return null
        return quote.debitSat.safe() - sats.safe()
    }

    /**
     * Sends [sats] to [address] for at most [maxFeeSats] in fees and returns the txid; [note] is what a swap's row
     * shows. Throws [PaykitRailNotSent] only when nothing went out.
     */
    @Suppress("LongParameterList")
    suspend fun send(
        address: String,
        sats: ULong,
        maxFeeSats: ULong?,
        attemptId: String,
        note: String,
        onTxid: suspend (String) -> Unit,
    ): String {
        // A fee above the reviewed one is refused, so the most the payment may debit is the amount plus that fee.
        val maxDebitSats = maxFeeSats?.let { sats.safe() + it.safe() }
        if (sparkRepo.state.value.canSend(sats)) {
            runSuspendCatching { sendThroughSpark(address, sats, maxDebitSats, attemptId, onTxid) }
                .onSuccess { return it }
                // Only a withdrawal Spark never sent falls back to a swap, so the payee is never paid twice.
                .onFailure { if (it !is PaykitRailNotSent || !swaps.isEnabled) throw it }
        }
        return sendThroughSwap(address, sats, maxDebitSats, attemptId, note, onTxid)
    }

    private suspend fun sendThroughSpark(
        address: String,
        sats: ULong,
        maxDebitSats: ULong?,
        attemptId: String,
        onTxid: suspend (String) -> Unit,
    ): String {
        val earlierTxids = runSuspendCatching { sparkRepo.withdrawalTxidsTo(address) }.getOrElse {
            throw PaykitRailNotSent("spark withdrawals unreadable")
        }
        persist(attemptId, PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SPARK, address, sats, now(), earlierTxids))
        val sent = sparkRepo.withdraw(address, sats, contact = null, maxDebitSats = maxDebitSats).getOrElse {
            if (isWithdrawalUnsent(it)) {
                noteNotSent(attemptId)
                throw PaykitRailNotSent("spark withdrawal refused")
            }
            when (val outcome = sparkRepo.withdrawalOutcome(address, sats, earlierTxids)) {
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
        sends.update(attemptId) { it.copy(txid = sent) }
        onTxid(sent)
        return sent
    }

    @Suppress("LongParameterList")
    private suspend fun sendThroughSwap(
        address: String,
        sats: ULong,
        maxDebitSats: ULong?,
        attemptId: String,
        note: String,
        onTxid: suspend (String) -> Unit,
    ): String {
        val identifier = PaykitBitcoin.onchainIdentifier(address)
        if (!swaps.isEnabled || identifier == null) throw PaykitRailNotSent("no spending route")
        val payment = commitSwap(PaykitEndpoint(identifier, address), sats, maxDebitSats)
        val holdHash = holds.paymentHash(payment.invoice)
        val matches = payment.deliveredSat == sats && payment.destinationAddress == address && holdHash != null
        val record = PaykitRailOnchainSend(
            route = PaykitRailOnchainSend.Route.SWAP,
            address = address,
            sats = sats,
            startedAtMs = now(),
            swapId = payment.swapId,
            holdHash = holdHash,
        )
        if (!matches || runCatching { sends.save(attemptId, record) }.isFailure) {
            swaps.dropFailedSwap(payment.swapId)
            throw PaykitRailNotSent("swap pays another amount or address")
        }
        swaps.watchHold(payment.swapId, requireNotNull(holdHash))
        // Kept before the hold goes out, so its row never shows the provider's invoice text or the swap fee as paid.
        runSuspendCatching { holds.labelHold(holdHash, PaykitSwapHold(deliveredSats = sats, note = note)) }.onFailure {
            Logger.warn("Failed to keep the hold of Pubky Swaps route '${payment.swapId}'", it, context = TAG)
        }
        // A hold payment left pending or unanswered may still settle once the provider claims, so only a refused one
        // ends the swap.
        runSuspendCatching { holds.payHold(payment.invoice) }.onFailure {
            if (it !is PaykitRailNotSent) return@onFailure
            swaps.dropFailedSwap(payment.swapId)
            noteNotSent(attemptId)
            throw PaykitRailNotSent("swap hold invoice refused")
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

    private suspend fun swapQuote(endpoint: PaykitEndpoint, sats: ULong): PubkySwapRouteQuote? {
        val route = swaps.route(sats, listOf(endpoint), holds.lightningSpendableSats(), 0uL).getOrElse {
            Logger.warn("No Pubky Swaps route for a Paykit on-chain payment", it, context = TAG)
            return null
        }
        val quote = (route as? PaykitRoute.Swap)?.quote
        if (quote == null) {
            Logger.warn("Pubky Swaps answered '${route::class.simpleName}', not a swap route", context = TAG)
            return null
        }
        if (quote.deliveredSat != sats || quote.endpoint.value != endpoint.value || quote.debitSat < sats) {
            Logger.warn("Pubky Swaps quote does not match the payment, dropped", context = TAG)
            return null
        }
        return quote
    }

    private suspend fun commitSwap(endpoint: PaykitEndpoint, sats: ULong, maxDebitSats: ULong?): PubkySwapRoutePayment {
        // A swap that would cost more than the fee the user reviewed is refused.
        val quote = swapQuote(endpoint, sats)
            ?.takeIf { maxDebitSats == null || it.debitSat <= maxDebitSats }
            ?: throw PaykitRailNotSent("no swap route")
        return swaps.commit(quote.quoteId).getOrElse {
            Logger.warn("Failed to commit Pubky Swaps route for a Paykit payment", it, context = TAG)
            throw PaykitRailNotSent("no swap route")
        }
    }

    /** The hold invoice hash of a swap saved under [attemptId], whose Lightning payment is its activity. */
    fun holdHash(attemptId: String): String? = sends.send(attemptId)?.holdHash

    /**
     * Where a send saved under [attemptId] stands: its txid once known, never sent once its record says the rail
     * refused it before anything went out, failed once it ended unpaid (Spark sent nothing, the swap failed), else
     * pending. A missing or unreadable record is pending too: a restore onto a fresh store loses records of sends
     * that went out, and only a positive mark proves one never did. [savings] reads a send from savings.
     */
    suspend fun status(
        attemptId: String,
        savings: suspend (PaykitRailOnchainSend) -> PaykitRailOnchainStatus = { PaykitRailOnchainStatus.Pending },
    ): PaykitRailOnchainStatus {
        val send = runCatching { sends.send(attemptId) }
            .onFailure { Logger.warn("Failed to read Paykit on-chain send '$attemptId'", it, context = TAG) }
            .getOrNull() ?: return PaykitRailOnchainStatus.Pending
        send.txid?.let { return PaykitRailOnchainStatus.Sent(it) }
        if (send.notSent) return PaykitRailOnchainStatus.NeverSent
        if (send.failed) return PaykitRailOnchainStatus.Failed
        val status = when (send.route) {
            PaykitRailOnchainSend.Route.SPARK -> {
                when (val outcome = sparkRepo.withdrawalOutcome(send.address, send.sats, send.earlierTxids)) {
                    is SparkWithdrawalOutcome.Sent -> PaykitRailOnchainStatus.Sent(outcome.txid)
                    SparkWithdrawalOutcome.Unsent -> PaykitRailOnchainStatus.Failed
                    SparkWithdrawalOutcome.Unknown -> PaykitRailOnchainStatus.Pending
                }
            }

            PaykitRailOnchainSend.Route.SWAP -> send.swapId?.let { swapStatus(it) } ?: PaykitRailOnchainStatus.Pending
            PaykitRailOnchainSend.Route.SAVINGS -> savings(send)
        }
        when (status) {
            is PaykitRailOnchainStatus.Sent -> sends.update(attemptId) { it.copy(txid = status.txid) }
            PaykitRailOnchainStatus.Failed -> sends.update(attemptId) { it.copy(failed = true) }
            PaykitRailOnchainStatus.Pending, PaykitRailOnchainStatus.NeverSent -> Unit
        }
        return status
    }

    // Only a swap bitkit-core failed ends it; an error reading it leaves it pending.
    private suspend fun swapStatus(swapId: String): PaykitRailOnchainStatus = swaps.claimTxid(swapId).fold(
        onSuccess = { txid -> txid?.let { PaykitRailOnchainStatus.Sent(it) } ?: PaykitRailOnchainStatus.Pending },
        onFailure = {
            if (it is PubkySwapFailedException) PaykitRailOnchainStatus.Failed else PaykitRailOnchainStatus.Pending
        },
    )

    /** Saves a savings send before it goes out, so a restart finds it. Throws [PaykitRailNotSent] when it can't. */
    fun beginSavingsSend(attemptId: String, address: String, sats: ULong) = persist(
        attemptId,
        PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SAVINGS, address, sats, now()),
    )

    /**
     * Saves the txid of the transaction a savings send prepared, before it goes out, so a restart finds it. Throws
     * [PaykitRailNotSent] when it can't, and the send stops unsent.
     */
    fun noteSavingsPrepared(attemptId: String, txid: String) {
        val send = runCatching { sends.send(attemptId) }.getOrNull()
            ?: throw PaykitRailNotSent("send record unavailable")
        persist(attemptId, send.copy(candidateTxid = txid))
    }

    /** Notes the transaction a savings send broadcast. */
    fun noteSavingsBroadcast(attemptId: String, txid: String) =
        sends.update(attemptId) { it.copy(candidateTxid = txid) }

    /** Notes that the rail refused a send before anything went out. */
    fun noteNotSent(attemptId: String) = sends.update(attemptId) { it.copy(notSent = true) }

    /** Saves a savings send in doubt with its [candidateTxid], so a later look-up tells whether it paid. */
    fun saveSavingsInDoubt(attemptId: String, address: String, sats: ULong, candidateTxid: String?) {
        val send = PaykitRailOnchainSend(
            route = PaykitRailOnchainSend.Route.SAVINGS,
            address = address,
            sats = sats,
            startedAtMs = now(),
            candidateTxid = candidateTxid,
        )
        runCatching { sends.save(attemptId, send) }
            .onFailure { Logger.warn("Failed to save Paykit savings send '$attemptId'", it, context = TAG) }
    }

    /** Whether [txid] is a Spark withdrawal or swap claim saved for an attempt, which the wallet itself never holds. */
    fun isSent(txid: String): Boolean = runCatching { sends.hasTxid(txid) }
        .onFailure { Logger.warn("Failed to read Paykit on-chain sends", it, context = TAG) }
        .getOrDefault(false)

    private fun persist(attemptId: String, send: PaykitRailOnchainSend) {
        runCatching { sends.save(attemptId, send) }.onFailure { throw PaykitRailNotSent("send record unavailable") }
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
    val swapId: String? = null,
    /** A swap's hold invoice hash: the Lightning payment the wallet's activity shows for it. */
    val holdHash: String? = null,
    val txid: String? = null,
    /** A savings transaction once broadcast, or whose broadcast outcome was unknown or refused. */
    val candidateTxid: String? = null,
    /** Ended without paying the payee. */
    val failed: Boolean = false,
    /** Refused by the rail before anything went out: the one proof that the send never happened. */
    val notSent: Boolean = false,
) {
    @Serializable
    enum class Route { SPARK, SWAP, SAVINGS }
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

    fun save(attemptId: String, send: PaykitRailOnchainSend) = synchronized(lock) {
        file.save(file.load() + (attemptId to send))
    }

    fun update(attemptId: String, change: (PaykitRailOnchainSend) -> PaykitRailOnchainSend) = synchronized(lock) {
        runCatching {
            val sends = file.load()
            val send = sends[attemptId] ?: return@runCatching
            file.save(sends + (attemptId to change(send)))
        }.onFailure { Logger.warn("Failed to update Paykit on-chain send '$attemptId'", it, context = TAG) }
    }
}
