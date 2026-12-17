package to.bitkit.services.paykit

import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.PaykitRoute
import com.synonym.bitkitcore.PubkySwapRoutePayment
import kotlinx.serialization.Serializable
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.PaymentAbortedBeforeSend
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
            is SparkError.WithdrawalOverBalance, is SparkError.WithdrawalTooSmall, is SparkError.NotConnected,
            is ServiceError.PaymentStoppedAtSubmission, is PaymentAbortedBeforeSend,
            -> true

            else -> false
        }
    }

    /** Sends [sats] to [address] and returns the txid. Throws [PaykitRailNotSent] only when nothing went out. */
    suspend fun send(address: String, sats: ULong, attemptId: String, onTxid: suspend (String) -> Unit): String {
        if (sparkRepo.state.value.canSend(sats)) {
            runSuspendCatching { sendThroughSpark(address, sats, attemptId, onTxid) }
                .onSuccess { return it }
                // Only a withdrawal Spark never sent falls back to a swap, so the payee is never paid twice.
                .onFailure { if (it !is PaykitRailNotSent || !swaps.isEnabled) throw it }
        }
        return sendThroughSwap(address, sats, attemptId, onTxid)
    }

    private suspend fun sendThroughSpark(
        address: String,
        sats: ULong,
        attemptId: String,
        onTxid: suspend (String) -> Unit,
    ): String {
        val earlierTxids = runSuspendCatching { sparkRepo.withdrawalTxidsTo(address) }.getOrElse {
            throw PaykitRailNotSent("spark withdrawals unreadable")
        }
        persist(attemptId, PaykitRailOnchainSend(PaykitRailOnchainSend.Route.SPARK, address, sats, now(), earlierTxids))
        val sent = sparkRepo.withdraw(address, sats, contact = null).getOrElse {
            if (isWithdrawalUnsent(it)) {
                sends.remove(attemptId)
                throw PaykitRailNotSent("spark withdrawal refused")
            }
            when (val outcome = sparkRepo.withdrawalOutcome(address, sats, earlierTxids)) {
                is SparkWithdrawalOutcome.Sent -> outcome.txid
                SparkWithdrawalOutcome.Unsent -> {
                    sends.remove(attemptId)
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

    private suspend fun sendThroughSwap(
        address: String,
        sats: ULong,
        attemptId: String,
        onTxid: suspend (String) -> Unit,
    ): String {
        val identifier = PaykitBitcoin.onchainIdentifier(address)
        if (!swaps.isEnabled || identifier == null) throw PaykitRailNotSent("no spending route")
        val payment = commitSwap(PaykitEndpoint(identifier, address), sats)
        val holdHash = holds.paymentHash(payment.invoice)
        val matches = payment.deliveredSat == sats && payment.destinationAddress == address && holdHash != null
        val record = PaykitRailOnchainSend(
            route = PaykitRailOnchainSend.Route.SWAP,
            address = address,
            sats = sats,
            startedAtMs = now(),
            swapId = payment.swapId,
        )
        if (!matches || runCatching { sends.save(attemptId, record) }.isFailure) {
            swaps.dropFailedSwap(payment.swapId)
            throw PaykitRailNotSent("swap pays another amount or address")
        }
        swaps.watchHold(payment.swapId, requireNotNull(holdHash))
        // A hold payment left pending or unanswered may still settle once the provider claims, so only a refused one
        // ends the swap.
        runSuspendCatching { holds.payHold(payment.invoice) }.onFailure {
            if (it !is PaykitRailNotSent) return@onFailure
            swaps.dropFailedSwap(payment.swapId)
            sends.remove(attemptId)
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

    private suspend fun commitSwap(endpoint: PaykitEndpoint, sats: ULong): PubkySwapRoutePayment {
        val route = swaps.route(sats, listOf(endpoint), holds.lightningSpendableSats(), 0uL).getOrNull()
        val quote = (route as? PaykitRoute.Swap)?.quote
            ?.takeIf { it.deliveredSat == sats && it.endpoint.value == endpoint.value }
            ?: throw PaykitRailNotSent("no swap route")
        return swaps.commit(quote.quoteId).getOrElse {
            Logger.warn("Failed to commit Pubky Swaps route for a Paykit payment", it, context = TAG)
            throw PaykitRailNotSent("no swap route")
        }
    }

    /** The txid paying the payee of a send saved under [attemptId], null while there is none. */
    suspend fun txid(attemptId: String): String? {
        val send = sends.send(attemptId) ?: return null
        send.txid?.let { return it }
        val txid = when (send.route) {
            PaykitRailOnchainSend.Route.SPARK -> {
                val outcome = sparkRepo.withdrawalOutcome(send.address, send.sats, send.earlierTxids)
                (outcome as? SparkWithdrawalOutcome.Sent)?.txid
            }

            PaykitRailOnchainSend.Route.SWAP -> send.swapId?.let { swaps.claimTxid(it).getOrNull() }
        } ?: return null
        sends.update(attemptId) { it.copy(txid = txid) }
        return txid
    }

    /** Whether [txid] is a Spark withdrawal or swap claim saved for an attempt, which the wallet itself never holds. */
    fun isSent(txid: String): Boolean = sends.hasTxid(txid)

    private fun persist(attemptId: String, send: PaykitRailOnchainSend) {
        runCatching { sends.save(attemptId, send) }.onFailure { throw PaykitRailNotSent("send record unavailable") }
    }

    private fun now(): Long = clock.now().toEpochMilliseconds()
}

/**
 * How an on-chain send from spending for a Paykit attempt went out, kept so its txid is found after a restart:
 * neither Spark's withdrawal journal nor a swap is keyed by the attempt.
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
    val txid: String? = null,
) {
    @Serializable
    enum class Route { SPARK, SWAP }
}

/** The attempts' on-chain sends from spending, by attempt ID. Every write reaches the file before it returns. */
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

    fun remove(attemptId: String) = synchronized(lock) {
        runCatching { file.save(file.load() - attemptId) }
            .onFailure { Logger.warn("Failed to remove Paykit on-chain send '$attemptId'", it, context = TAG) }
    }
}
