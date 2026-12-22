package to.bitkit.repositories

import org.lightningdevkit.ldknode.Bolt11Invoice
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitSentRequest

/** Who was given which savings address and which invoice with a payment request this wallet sent. */
@ConsistentCopyVisibility
internal data class PaykitReceivedPaymentContacts private constructor(
    private val addresses: Map<String, Set<String>>,
    private val paymentHashes: Map<String, Set<String>>,
) {
    companion object {
        val Empty = PaykitReceivedPaymentContacts(emptyMap(), emptyMap())

        /** A request counts whatever became of it: only its payer ever got its address and invoice. */
        fun from(
            requests: List<PaykitSentRequest>,
            parseInvoice: (String) -> Bolt11Invoice = Bolt11Invoice::fromStr,
        ): PaykitReceivedPaymentContacts {
            val addresses = mutableMapOf<String, MutableSet<String>>()
            val hashes = mutableMapOf<String, MutableSet<String>>()
            for (request in requests) {
                val contact = PubkyPublicKeyFormat.normalized(request.payer) ?: continue
                request.address?.let { addresses.getOrPut(it) { mutableSetOf() }.add(contact) }
                request.invoice?.let { runCatching { parseInvoice(it).paymentHash().lowercase() }.getOrNull() }
                    ?.let { hashes.getOrPut(it) { mutableSetOf() }.add(contact) }
            }
            return PaykitReceivedPaymentContacts(addresses, hashes)
        }
    }

    fun contactsForAddresses(values: Collection<String>): Set<String> =
        values.flatMapTo(mutableSetOf()) { addresses[it].orEmpty() }

    fun contactsForPaymentHash(value: String): Set<String> = paymentHashes[value.lowercase()].orEmpty()
}
