package to.bitkit.models

import com.synonym.bitkitcore.Scanner
import to.bitkit.async.ServiceQueue
import to.bitkit.ext.toHex
import to.bitkit.nearby.BOLT11_NETWORKS
import to.bitkit.nearby.isBolt11Invoice
import com.synonym.bitkitcore.decode as decodeWithCore

/** The signed payment hash, exact amount and network of a BOLT11 invoice. [amountMsat] is null when it names none. */
data class Bolt11(
    val paymentHash: String,
    val amountMsat: ULong?,
    val network: Network,
) {
    companion object {
        /**
         * Reads [invoice] with bitkit-core, which checks its signature, and takes the exact amount from its prefix, as
         * core rounds up to whole sats. Throws when [invoice] is not a bare, correctly signed BOLT11 invoice in one
         * letter case, or when the two amounts differ. An expired one is accepted. Works offline and without a wallet.
         */
        suspend fun parse(
            invoice: String,
            decode: suspend (String) -> Scanner = { ServiceQueue.CORE.background { decodeWithCore(it) } },
        ): Bolt11 {
            // First of all, as core also reads URIs, LNURLs and Lightning addresses, and asks the network for some
            val lowercase = invoice.lowercase()
            val isOneCase = invoice == lowercase || invoice == invoice.uppercase()
            // Lower-casing makes a plain letter of some others, such as the Kelvin sign
            val isAscii = invoice.all { it.code < ASCII_SIZE }
            require(isAscii && isOneCase && isBolt11Invoice(invoice)) { "Not a bare BOLT11 invoice" }
            val decoded = requireNotNull((decode(lowercase) as? Scanner.Lightning)?.invoice) { "Not a BOLT11 invoice" }
            val amountMsat = bolt11AmountMsat(lowercase)
            val roundedSats = amountMsat?.let { msatCeilOf(it) } ?: 0uL
            check(roundedSats == decoded.amountSatoshis && (amountMsat == null) == (roundedSats == 0uL)) {
                "The invoice's amount differs from the decoded one"
            }
            return Bolt11(
                paymentHash = decoded.paymentHash.toHex(),
                amountMsat = amountMsat,
                network = decoded.networkType.toNetwork(),
            )
        }
    }
}

/**
 * The exact amount in the prefix of [lowercaseInvoice], null when it names none. Throws when the amount is not a
 * number with at most one unit, not a whole number of millisatoshis, or too large.
 */
internal fun bolt11AmountMsat(lowercaseInvoice: String): ULong? {
    val prefix = lowercaseInvoice.substringBeforeLast('1')
    val network = requireNotNull(BOLT11_NETWORKS.firstOrNull { prefix.startsWith(it) }) { "Unknown network" }
    val amount = prefix.removePrefix(network)
    if (amount.isEmpty()) return null
    val unit = amount.last().takeIf { it !in '0'..'9' }
    val digits = if (unit == null) amount else amount.dropLast(1)
    require(digits.isNotEmpty() && digits.all { it in '0'..'9' }) { "Unreadable amount" }
    val number = requireNotNull(digits.toULongOrNull()) { "Amount too large" }
    if (unit == 'p') {
        require(number % PICO_BITCOIN_PER_MSAT == 0uL) { "Not a whole millisatoshi" }
        return number / PICO_BITCOIN_PER_MSAT
    }
    val msatPerUnit = requireNotNull(MSATS_PER_BOLT11_UNIT[unit]) { "Unknown unit" }
    require(number <= ULong.MAX_VALUE / msatPerUnit) { "Amount too large" }
    return number * msatPerUnit
}

private const val ASCII_SIZE = 128
private const val PICO_BITCOIN_PER_MSAT = 10uL
private val MSATS_PER_BOLT11_UNIT = mapOf(
    null to 100_000_000_000uL,
    'm' to 100_000_000uL,
    'u' to 100_000uL,
    'n' to 100uL,
)
