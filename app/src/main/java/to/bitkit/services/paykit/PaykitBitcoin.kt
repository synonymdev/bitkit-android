package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.EndpointSupport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.lightningdevkit.ldknode.Network
import to.bitkit.env.Env
import to.bitkit.ext.fromHex
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest

/** Bitcoin amounts, endpoint identifiers and proofs as Paykit names them (Payment Endpoint Identifier table v1). */
object PaykitBitcoin {
    const val ASSET = "btc"
    const val LIGHTNING_BOLT11 = "btc-lightning-bolt11"
    const val LIGHTNING_LNURL = "btc-lightning-lnurl"
    const val LIGHTNING_FRACTION_DIGITS = 11
    const val ONCHAIN_FRACTION_DIGITS = 8

    private const val MSATS_PER_SAT = 1000uL
    private const val HEX_HASH_LENGTH = 64
    private const val ONCHAIN_SETTLEMENT_PREFIX: Byte = 0x01
    private val DECIMAL = Regex("^[0-9]+(\\.[0-9]+)?$")
    private val MAX_ULONG = BigInteger(ULong.MAX_VALUE.toString())

    /** The on-chain identifiers of [network], in the order the wallet prefers to pay them. */
    fun onchainIdentifiers(network: Network = Env.network): List<String> =
        listOf("p2wpkh", "p2tr", "p2sh", "p2pkh").map { "btc-${networkSegment(network)}-$it" }

    fun isOnchain(identifier: String, network: Network = Env.network): Boolean =
        identifier in onchainIdentifiers(network)

    fun isLightning(identifier: String): Boolean = identifier == LIGHTNING_BOLT11 || identifier == LIGHTNING_LNURL

    /** The identifier of an on-chain [address] of [network], read from its prefix; null for one Paykit doesn't name. */
    fun onchainIdentifier(address: String, network: Network = Env.network): String? {
        val lower = address.lowercase()
        val kind = when {
            listOf("bc1q", "tb1q", "bcrt1q").any { lower.startsWith(it) } -> "p2wpkh"
            listOf("bc1p", "tb1p", "bcrt1p").any { lower.startsWith(it) } -> "p2tr"
            address.startsWith("3") || address.startsWith("2") -> "p2sh"
            listOf("1", "m", "n").any { address.startsWith(it) } -> "p2pkh"
            else -> null
        }
        return kind?.let { "btc-${networkSegment(network)}-$it" }
    }

    /** Every endpoint the wallet pays, each with the fraction digits its rail carries. */
    fun endpointSupport(network: Network = Env.network): List<EndpointSupport> = listOf(
        EndpointSupport(LIGHTNING_BOLT11, LIGHTNING_FRACTION_DIGITS.toUInt()),
        EndpointSupport(LIGHTNING_LNURL, LIGHTNING_FRACTION_DIGITS.toUInt()),
    ) + onchainIdentifiers(network).map { EndpointSupport(it, ONCHAIN_FRACTION_DIGITS.toUInt()) }

    private fun networkSegment(network: Network): String = when (network) {
        Network.BITCOIN -> "bitcoin"
        Network.TESTNET -> "testnet"
        Network.SIGNET -> "signet"
        Network.REGTEST -> "regtest"
    }

    /** [sats] as a Paykit amount. */
    fun amount(sats: ULong): Amount = Amount(ASSET, decimalString(sats, ONCHAIN_FRACTION_DIGITS))

    /** The exact whole sats of a bitcoin [amount]; null for another asset, a fraction of a sat or a malformed value. */
    fun sats(amount: Amount): ULong? = msats(amount)?.takeIf { it % MSATS_PER_SAT == 0uL }?.div(MSATS_PER_SAT)

    /** The exact millisats of a bitcoin [amount]; null for another asset, a fraction of a millisat or a bad value. */
    fun msats(amount: Amount): ULong? = amount.takeIf {
        it.asset == ASSET
    }?.let { units(it.value, LIGHTNING_FRACTION_DIGITS) }

    /** The whole sats [amount] pays, rounded up, for a rail that pays only whole sats. */
    fun satsRoundedUp(amount: Amount): ULong? = msats(amount)?.let { satsRoundedUp(it) }

    /** The whole sats [msats] pays, rounded up, without overflowing near [ULong.MAX_VALUE]. */
    fun satsRoundedUp(msats: ULong): ULong = msats / MSATS_PER_SAT + if (msats % MSATS_PER_SAT == 0uL) 0uL else 1uL

    /** The count of 10^-[digits] units in a plain decimal; null when it has more fraction digits or overflows. */
    fun units(value: String, digits: Int): ULong? {
        if (!DECIMAL.matches(value)) return null
        val scaled = BigDecimal(value).movePointRight(digits)
        val whole = runCatching { scaled.toBigIntegerExact() }.getOrNull() ?: return null
        if (whole > MAX_ULONG) return null
        return whole.toString().toULong()
    }

    fun decimalString(units: ULong, digits: Int): String =
        BigDecimal(BigInteger(units.toString()), digits).stripTrailingZeros().toPlainString()

    /**
     * The proof a bitcoin payment carries in `paykit.payment_proof` (Paykit wire 4.11): its `type` names the profile,
     * and `data` holds the BOLT11 preimage or the transaction ID, lowercase hex.
     */
    data class Proof(val type: String, val data: String) {
        companion object {
            const val LIGHTNING_TYPE = "bitcoin-bolt11-preimage"
            const val ONCHAIN_TYPE = "bitcoin-onchain-txid"

            fun lightning(preimage: String) = Proof(LIGHTNING_TYPE, preimage.lowercase())

            fun onchain(txid: String) = Proof(ONCHAIN_TYPE, txid.lowercase())

            fun parse(json: ByteArray): Proof? = runCatching {
                val fields = Json.parseToJsonElement(json.decodeToString()).jsonObject
                val type = fields["type"]?.jsonPrimitive?.contentOrNull ?: return null
                val data = fields["data"]?.jsonPrimitive?.contentOrNull ?: return null
                val isHex = data.length == HEX_HASH_LENGTH &&
                    data.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }
                Proof(type, data).takeIf { isHex && type in listOf(LIGHTNING_TYPE, ONCHAIN_TYPE) }
            }.getOrNull()
        }

        /** The proof's JSON with its keys sorted, as the iOS twin writes it. */
        val json: ByteArray
            get() = JsonObject(mapOf("data" to JsonPrimitive(data), "type" to JsonPrimitive(type))).toString()
                .encodeToByteArray()

        /**
         * The settlement the proof names: the payment hash of a preimage, `0x01 || txid` of an on-chain payment. A
         * transaction is one settlement whatever its outputs, so every proof of it names the same ID.
         */
        val settlementId: ByteArray?
            get() {
                val bytes = runCatching { data.lowercase().fromHex() }.getOrNull() ?: return null
                return when (type) {
                    LIGHTNING_TYPE -> MessageDigest.getInstance("SHA-256").digest(bytes)
                    ONCHAIN_TYPE -> byteArrayOf(ONCHAIN_SETTLEMENT_PREFIX) + bytes
                    else -> null
                }
            }
    }
}
