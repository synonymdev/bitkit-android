package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.EndpointSupport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.lightningdevkit.ldknode.Network
import to.bitkit.env.Env
import to.bitkit.ext.fromHex
import to.bitkit.ext.toHex
import to.bitkit.models.safe
import to.bitkit.repositories.AddressScript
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

    /** The share of its amount an automatic payment may pay in fees: 1 %. */
    private const val AUTOMATIC_FEE_MSATS_PER_SAT = 10uL

    /** What an automatic payment may pay in fees when that share is less: 5 sats. */
    private const val AUTOMATIC_FEE_FLOOR_MSATS = 5_000uL

    private const val P2WPKH_SCRIPT_BYTES = 22
    private const val P2TR_SCRIPT_BYTES = 34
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
        val hrp = when (network) {
            Network.BITCOIN -> "bc"
            Network.TESTNET, Network.SIGNET -> "tb"
            Network.REGTEST -> "bcrt"
        }
        val isMainnet = network == Network.BITCOIN
        val kind = when {
            address.startsWith("${hrp}1q", ignoreCase = true) -> "p2wpkh"
            address.startsWith("${hrp}1p", ignoreCase = true) -> "p2tr"
            address.startsWith(if (isMainnet) "3" else "2") -> "p2sh"
            (if (isMainnet) listOf("1") else listOf("m", "n")).any { address.startsWith(it) } -> "p2pkh"
            else -> null
        }
        return kind?.let { "btc-${networkSegment(network)}-$it" }
    }

    /** The output script of an on-chain [address] of [network], lowercase hex; null for one Paykit doesn't name. */
    fun script(address: String, network: Network = Env.network): String? = onchainIdentifier(address, network)?.let {
        runCatching { AddressScript.of(address).toHex() }.getOrNull()
    }

    /**
     * Whether [payload] is an address of the kind [identifier] names. Its prefix alone doesn't tell: one with a longer
     * witness program starts the same, and the proof of a payment to it counts for nobody.
     */
    fun isAddress(identifier: String, payload: String, network: Network = Env.network): Boolean {
        val script = script(payload, network)?.takeIf { onchainIdentifier(payload, network) == identifier }
        return when (identifier.substringAfterLast('-')) {
            "p2wpkh" -> script?.length == P2WPKH_SCRIPT_BYTES * 2
            "p2tr" -> script?.length == P2TR_SCRIPT_BYTES * 2
            else -> script != null
        }
    }

    /**
     * Every endpoint the wallet pays, each with the fraction digits its rail carries. A bitcoin payment doesn't show
     * who made it.
     */
    fun endpointSupport(network: Network = Env.network): List<EndpointSupport> = listOf(
        EndpointSupport(LIGHTNING_BOLT11, LIGHTNING_FRACTION_DIGITS.toUInt(), statesPayer = false),
        EndpointSupport(LIGHTNING_LNURL, LIGHTNING_FRACTION_DIGITS.toUInt(), statesPayer = false),
    ) + onchainIdentifiers(network).map {
        EndpointSupport(it, ONCHAIN_FRACTION_DIGITS.toUInt(), statesPayer = false)
    }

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

    /** The most an automatic payment of [sats] may pay in fees: 1 % of its amount or 5 sats, whichever is higher. */
    fun automaticFeeCapMsats(sats: ULong): ULong =
        maxOf(sats.safe() * AUTOMATIC_FEE_MSATS_PER_SAT.safe(), AUTOMATIC_FEE_FLOOR_MSATS)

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
     * The proof a bitcoin payment carries in `paykit.payment_proof` (Paykit wire 4.11), its `type` naming the profile
     * and all its hex lowercase. Its settlement ID names the settlement it proves, the same for every proof of it.
     */
    sealed interface Proof {
        companion object {
            private const val LIGHTNING_TYPE = "bitcoin-bolt11-preimage"
            private const val ONCHAIN_TYPE = "bitcoin-onchain-script"
            private const val ONCHAIN_SETTLEMENT_PREFIX: Byte = 0x01
            private val PREIMAGE = Regex("^[0-9a-f]{64}$")
            private val SCRIPT = Regex("^(?:[0-9a-f]{2})+$")
            private val SCRIPT_FORMS = mapOf(
                "p2wpkh" to Regex("^0014[0-9a-f]{40}$"),
                "p2tr" to Regex("^5120[0-9a-f]{64}$"),
                "p2sh" to Regex("^a914[0-9a-f]{40}87$"),
                "p2pkh" to Regex("^76a914[0-9a-f]{40}88ac$"),
            )

            fun parse(json: ByteArray): Proof? = runCatching {
                val fields = Json.parseToJsonElement(json.decodeToString()).jsonObject
                val string = { name: String -> fields[name]?.jsonPrimitive?.takeIf { it.isString }?.content }
                when (string("type")) {
                    LIGHTNING_TYPE -> string("data")?.takeIf(PREIMAGE::matches)?.let(::Lightning)
                    // Its txid is a hint that no check reads, so an odd one refuses no proof.
                    ONCHAIN_TYPE -> string("script")?.takeIf(SCRIPT::matches)?.let { Onchain(it) }
                    else -> null
                }
            }.getOrNull()

            private fun encode(vararg fields: Pair<String, String?>): ByteArray =
                JsonObject(fields.mapNotNull { (name, value) -> value?.let { name to JsonPrimitive(it) } }.toMap())
                    .toString().encodeToByteArray()
        }

        /** The proof's JSON with its keys sorted, as the iOS twin writes it. */
        val json: ByteArray
        val settlementId: ByteArray

        /**
         * Whether the proof is of the form [identifier] names: a preimage, or the script of an address of that kind on
         * any network. One for another endpoint names no settlement.
         */
        fun isForEndpoint(identifier: String): Boolean

        /** A payment of the invoice whose hash [preimage] opens, which is the settlement's ID. */
        data class Lightning(val preimage: String) : Proof {
            override val json: ByteArray
                get() = encode("data" to preimage.lowercase(), "type" to LIGHTNING_TYPE)
            override val settlementId: ByteArray
                get() = MessageDigest.getInstance("SHA-256").digest(preimage.lowercase().fromHex())

            override fun isForEndpoint(identifier: String) = isLightning(identifier)
        }

        /**
         * The payments to the address of [script]. Each address goes to one payer for one payment, so the script names
         * the settlement whatever transaction paid it. [txid] is a hint that may be out of date; it is never read.
         */
        data class Onchain(val script: String, val txid: String? = null) : Proof {
            override val json: ByteArray
                get() = encode("script" to script, "txid" to txid?.lowercase(), "type" to ONCHAIN_TYPE)
            override val settlementId: ByteArray
                get() = byteArrayOf(ONCHAIN_SETTLEMENT_PREFIX) + script.fromHex()

            override fun isForEndpoint(identifier: String) = Network.entries.any { isOnchain(identifier, it) } &&
                SCRIPT_FORMS[identifier.substringAfterLast('-')]?.matches(script) == true
        }
    }
}
