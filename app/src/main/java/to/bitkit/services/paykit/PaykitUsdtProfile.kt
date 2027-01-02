package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.EndpointSupport
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.jcajce.provider.digest.Keccak
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitUsdt
import to.bitkit.models.PubkyPublicKeyFormat
import kotlin.time.Instant

/**
 * USDT on Arbitrum as Paykit v0.2 names it: the endpoint, the amount in atomic units (6 digits), and the proof, an
 * EIP-712 signature by the sending account over the payer's and the payee's identity.
 */
object PaykitUsdtProfile {
    const val ASSET = "usdt"

    /** The currency one USDT is worth about one of. */
    const val PEG = "usd"
    const val IDENTIFIER = "usdt-arbitrum-address"
    const val FRACTION_DIGITS = 6

    /** What a signature names as its app, request and reference, so none made for Paykit v0.1 counts here. */
    const val BINDING_VERSION = "paykit-v0.2"

    private const val HEX_RADIX = 16
    private const val CHECKSUM_UPPERCASE = 8
    private val ADDRESS = Regex("0x[0-9a-fA-F]{40}")

    /** The signature of a payment's proof ties the sending account to the payer, so each payment shows who made it. */
    val endpointSupport get() = EndpointSupport(IDENTIFIER, FRACTION_DIGITS.toUInt(), statesPayer = true)

    /** The Pubky ID that a signature names for [identity], the 32 bytes Paykit hands over; null for anything else. */
    fun pubkyId(identity: ByteArray): String? = PubkyPublicKeyFormat.fromBytes(identity)?.removePrefix("pubky")

    fun amount(units: ULong): Amount = Amount(ASSET, PaykitBitcoin.decimalString(units, FRACTION_DIGITS))

    /** The exact atomic units of a USDT [amount]; null for another asset, a fraction of a unit or a malformed value. */
    fun units(
        amount: Amount
    ): ULong? = amount.takeIf { it.asset == ASSET }?.let { PaykitBitcoin.units(it.value, FRACTION_DIGITS) }

    /**
     * The Arbitrum address an endpoint payload names, lowercased; null for anything but a bare address, whose letters
     * are all lower case, all upper case or cased by its checksum (EIP-55).
     */
    fun address(payload: String): String? {
        if (!ADDRESS.matches(payload)) return null
        val digits = payload.drop(2)
        val isCased = digits != digits.lowercase() && digits != digits.uppercase()
        if (isCased && digits != checksummed(digits.lowercase())) return null
        return payload.lowercase().takeIf { digits.any { it != '0' } }
    }

    private fun checksummed(digits: String): String {
        val hash = Keccak.Digest256().digest(digits.encodeToByteArray()).toHex()
        return digits.mapIndexed { index, digit ->
            if (hash[index].digitToInt(HEX_RADIX) >= CHECKSUM_UPPERCASE) digit.uppercaseChar() else digit
        }.joinToString("")
    }

    /** The proof a USDT payment carries in `paykit.payment_proof`, encoded with sorted keys. It names one transfer. */
    data class Proof(
        val chainId: String,
        val transactionHash: String,
        val receiptLogIndex: String,
        val signature: String,
    ) {
        companion object {
            const val TYPE = "erc20-transfer-eip712"
            private val HASH = Regex("0x[0-9a-f]{64}")
            private val LOG_INDEX = Regex("0|[1-9][0-9]*")
            private val SIGNATURE = Regex("0x[0-9a-f]{130}")

            /** Null unless every member is spelled in the one way the profile allows, so one transfer has one name. */
            fun parse(json: ByteArray): Proof? = runCatching {
                val fields = Json.parseToJsonElement(json.decodeToString()).jsonObject
                fun field(name: String) = fields.getValue(name).jsonPrimitive.also { require(it.isString) }.content
                require(field("type") == TYPE)
                Proof(
                    chainId = field("chain_id"),
                    transactionHash = field("transaction_hash"),
                    receiptLogIndex = field("receipt_log_index"),
                    signature = field("signature"),
                ).takeIf {
                    it.chainId == PaykitUsdt.CHAIN_ID && HASH.matches(it.transactionHash) &&
                        LOG_INDEX.matches(it.receiptLogIndex) && it.receiptLogIndex.toUIntOrNull() != null &&
                        SIGNATURE.matches(it.signature)
                }
            }.getOrNull()
        }

        val json: ByteArray
            get() = JsonObject(
                sortedMapOf(
                    "chain_id" to JsonPrimitive(chainId),
                    "receipt_log_index" to JsonPrimitive(receiptLogIndex),
                    "signature" to JsonPrimitive(signature),
                    "transaction_hash" to JsonPrimitive(transactionHash),
                    "type" to JsonPrimitive(TYPE),
                ),
            ).toString().encodeToByteArray()

        /**
         * The transfer's log in its receipt, as core names a verified payment: UTF-8 of
         * `42161:0x<hash>:<log index>`. One log is one settlement, whoever's attempt reports it.
         */
        val settlementId: ByteArray get() = "$chainId:$transactionHash:$receiptLogIndex".encodeToByteArray()
    }
}

/** A USDT quote as the method checks it before sending. */
data class PaykitUsdtQuote(
    val id: String,
    val units: ULong,
    val maximumFee: ULong,
    val recipient: String,
    val isArbitrum: Boolean,
    val expiresAtSeconds: Long,
)

/** A stored USDT transfer's state, as the method reads it. */
data class PaykitUsdtTransfer(val status: Status, val timestampSeconds: Long) {
    enum class Status { PENDING, CONFIRMED, FAILED }
}

/** A payment core verified against a binding. [transferId] is the transfer's ID in the wallet's history. */
data class PaykitUsdtVerified(
    val transferId: String,
    val recipient: String,
    val units: ULong,
    val timestampSeconds: Long,
)

/** A USDT transfer this wallet received for a Paykit attempt. */
@Serializable
data class PaykitUsdtReceived(
    /** Its ID in the wallet's history: the transaction's hash and the transfer's log index, in lower case. */
    val transfer: String,
    val units: ULong,
    val receivedAtMs: Long,
)

/** The USDT wallet as the Paykit payment method uses it. */
interface PaykitUsdtRail {
    /** The spendable balance in atomic units, read from a cache with no network; null when unknown. */
    fun spendableUnits(): ULong?

    /** This wallet's Arbitrum address. */
    suspend fun ownAddress(): String

    suspend fun quote(recipient: String, units: ULong): PaykitUsdtQuote

    /** The quote the wallet gave under [quoteId] since the app started, or null for one it doesn't know. */
    suspend fun quoted(quoteId: String): PaykitUsdtQuote?

    /**
     * Sends the quoted transfer, whose ID is the quote's. [beforeSubmit] runs right before it leaves; when it throws,
     * nothing is sent and this throws the same. It is never submitted after [deadline], also not when the wallet tries
     * a stored one again. Throws [PaykitRailNotSent] only when nothing went out.
     */
    suspend fun send(quoteId: String, deadline: Instant, beforeSubmit: () -> Unit)

    /** The transfer stored under [id], after checking its execution; null when the wallet never stored it. */
    suspend fun transfer(id: String): PaykitUsdtTransfer?

    /** The proof that [payer] made the transfer to [payee], both Pubky IDs; null until the transfer is on the chain. */
    suspend fun proof(transferId: String, payer: String, payee: String): PaykitUsdtProfile.Proof?

    /**
     * The transfer [proof] names, signed by its sender as [payer]'s to [payee], both Pubky IDs; null for a wrong proof
     * or a transfer not on the chain yet. Throws when the chain can't tell.
     */
    suspend fun verify(payer: String, payee: String, proof: PaykitUsdtProfile.Proof): PaykitUsdtVerified?
}
