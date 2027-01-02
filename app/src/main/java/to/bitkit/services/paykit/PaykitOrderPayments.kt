package to.bitkit.services.paykit

import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.safe
import to.bitkit.utils.Logger
import java.util.concurrent.ConcurrentHashMap

/** The bitcoin payment of a sent request: where it arrived, and when all of its amount had. */
data class PaykitOrderPayment(val rail: PaykitMethodAttempt.Rail, val paidAtMs: Long)

/** What a search brought: the [payments] not known before, by order id, and the ids of the orders [searched] fully. */
data class PaykitPaymentSearch(val payments: Map<String, PaykitOrderPayment>, val searched: Set<String>)

/**
 * Finds the bitcoin payments of sent requests by the address and invoice only their payer was given, so a payment
 * counts with the payer's proof or without one, as from another wallet or an exchange.
 */
class PaykitOrderPayments(
    private val rails: () -> PaykitPaymentRails,
    /**
     * Changes with every payment the wallet takes in. In between nothing is searched for twice, but for the requests
     * of [keepLooking].
     */
    private val paymentsVersion: () -> Long,
) {
    companion object {
        private const val TAG = "PaykitOrderPayments"
        private const val MSATS_PER_SAT = 1000uL
    }

    /** The payments version of the last complete search, and the requests as they were in it. */
    @Volatile
    private var searched: Pair<Long, Set<PaykitSentRequest>>? = null

    private val lookedUpAlways: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The payments of [orders] that weren't known yet, by order id. */
    suspend fun find(orders: List<PaykitSentRequest>): Map<String, PaykitOrderPayment> = search(orders).payments

    /** As [find], and tells which of [orders] were looked for now without a rail that couldn't answer. */
    suspend fun search(orders: List<PaykitSentRequest>): PaykitPaymentSearch {
        val version = paymentsVersion()
        val known = searched?.takeIf { it.first == version }?.second.orEmpty()
        val results = orders
            .filter { it.paidWith == null && !it.isPaidInUsdt && (it !in known || it.id in lookedUpAlways) }
            .map { it.id to runSuspendCatching { payment(it) } }
        val errors = results.mapNotNull { (_, result) -> result.exceptionOrNull() }
        if (errors.isEmpty()) {
            searched = version to orders.toSet()
        } else {
            Logger.warn("Failed to look for payments of '${errors.size}' sent requests", errors.first(), context = TAG)
        }
        return PaykitPaymentSearch(
            payments = results.mapNotNull { (id, result) -> result.getOrNull()?.let { id to it } }.toMap(),
            searched = results.filter { (_, result) -> result.isSuccess }.mapTo(mutableSetOf()) { (id, _) -> id },
        )
    }

    /**
     * Has every later search look up the orders with these [ids] until they say they were paid, as for a payment that
     * was found and may not get saved: a look that finds none doesn't end that.
     */
    fun keepLooking(ids: Set<String>) {
        lookedUpAlways += ids
    }

    private suspend fun payment(order: PaykitSentRequest): PaykitOrderPayment? {
        // One rail that can't tell keeps no payment on the other from being found.
        val lightning = runSuspendCatching { receivedLightning(order) }
        lightning.getOrNull()?.let { return PaykitOrderPayment(PaykitMethodAttempt.Rail.LIGHTNING, it) }
        receivedOnchain(order)?.let { return PaykitOrderPayment(PaykitMethodAttempt.Rail.ONCHAIN, it) }
        lightning.getOrThrow()
        return null
    }

    private suspend fun receivedLightning(order: PaykitSentRequest): Long? {
        if (order.sats == 0uL) return null
        val hash = order.invoice?.let { rails().paymentHash(it) } ?: return null
        return rails().receivedLightning(hash, order.sats.safe() * MSATS_PER_SAT.safe())
            ?.takeUnless { order.isPastDeadline(it) }
    }

    private suspend fun receivedOnchain(order: PaykitSentRequest): Long? {
        if (order.sats == 0uL) return null
        val script = order.address?.let { PaykitBitcoin.script(it) } ?: return null
        return rails().receivedOnchain(script, order.sats)
            ?.confirmedAtMs
            ?.takeUnless { order.isPastDeadline(it) }
    }
}
