package to.bitkit.services.paykit

import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.safe
import to.bitkit.utils.Logger

/** How a sent request was paid, and when all of its amount had arrived; null when only the payer's proof tells. */
data class PaykitOrderPayment(val rail: PaykitMethodAttempt.Rail, val paidAtMs: Long?)

/**
 * Finds the payments of sent requests by the address and invoice only their payer was given, so a payment counts with
 * the payer's proof or without one, as from another wallet or an exchange.
 */
class PaykitOrderPayments(
    private val rails: () -> PaykitPaymentRails,
    /** Changes with every payment the wallet takes in, so that nothing is searched for twice in between. */
    private val paymentsVersion: () -> Long,
) {
    companion object {
        private const val TAG = "PaykitOrderPayments"
        private const val MSATS_PER_SAT = 1000uL
    }

    @Volatile
    private var searchedVersion: Long? = null

    /** What a payment of [order] in bitcoin is known by: its invoice's payment hash and its on-chain address. */
    fun keys(order: PaykitSentRequest): List<String> = listOfNotNull(paymentHash(order), order.address)

    /** The payments of [orders] that weren't known yet, by order id. */
    suspend fun find(orders: List<PaykitSentRequest>): Map<String, PaykitOrderPayment> {
        val version = paymentsVersion()
        val isSearched = version == searchedVersion
        val open = orders.filter { it.paidWith == null && (!isSearched || it.status == PaykitSentRequest.Status.PAID) }
        val results = open.map { it.id to runSuspendCatching { payment(it) } }
        val errors = results.mapNotNull { (_, result) -> result.exceptionOrNull() }
        if (errors.isEmpty()) {
            searchedVersion = version
        } else {
            Logger.warn("Failed to look for payments of '${errors.size}' sent requests", errors.first(), context = TAG)
        }
        return results.mapNotNull { (id, result) -> result.getOrNull()?.let { id to it } }.toMap()
    }

    private suspend fun payment(order: PaykitSentRequest): PaykitOrderPayment? {
        // One rail that can't tell keeps no payment on the other from being found.
        val lightning = runSuspendCatching { receivedLightning(order) }
        lightning.getOrNull()?.let { return PaykitOrderPayment(PaykitMethodAttempt.Rail.LIGHTNING, it) }
        receivedOnchain(order)?.let { return PaykitOrderPayment(PaykitMethodAttempt.Rail.ONCHAIN, it) }
        lightning.getOrThrow()
        // Paid by its proof, and with no bitcoin of this wallet.
        return PaykitOrderPayment(PaykitMethodAttempt.Rail.USDT, paidAtMs = null)
            .takeIf { order.status == PaykitSentRequest.Status.PAID }
    }

    private suspend fun receivedLightning(order: PaykitSentRequest): Long? {
        if (order.sats == 0uL) return null
        val hash = paymentHash(order) ?: return null
        return rails().receivedLightning(hash, order.sats.safe() * MSATS_PER_SAT.safe())
    }

    private fun paymentHash(order: PaykitSentRequest): String? = order.invoice?.let { rails().paymentHash(it) }

    private suspend fun receivedOnchain(order: PaykitSentRequest): Long? {
        if (order.sats == 0uL) return null
        val script = order.address?.let { PaykitBitcoin.script(it) } ?: return null
        return rails().receivedOnchain(script, order.sats)
    }
}
