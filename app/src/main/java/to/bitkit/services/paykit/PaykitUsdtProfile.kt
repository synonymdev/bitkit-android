package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.EndpointSupport
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import to.bitkit.models.PaykitUsdt
import kotlin.time.Instant

/**
 * USDT on Arbitrum as Paykit v0.2 names it: the endpoint, the amount in atomic units (6 digits), and Bitkit's proof
 * profile, an EIP-712 signature by the sending account over a binding both sides rebuild from their method calls.
 */
object PaykitUsdtProfile {
    const val ASSET = "usdt"

    /** The currency one USDT is worth about one of. */
    const val PEG = "usd"
    const val IDENTIFIER = "usdt-arbitrum-address"
    const val FRACTION_DIGITS = 6

    /** Binding fields no method call carries to both sides, so both sides use these constants. */
    const val BINDING_PAYER = "paykit"
    const val BINDING_APP_ID = "bitkit"
    const val BINDING_REFERENCE = "paykit"

    private const val ADDRESS_LENGTH = 42

    val endpointSupport get() = EndpointSupport(IDENTIFIER, FRACTION_DIGITS.toUInt())

    fun amount(units: ULong): Amount = Amount(ASSET, PaykitBitcoin.decimalString(units, FRACTION_DIGITS))

    /** The exact atomic units of a USDT [amount]; null for another asset, a fraction of a unit or a malformed value. */
    fun units(
        amount: Amount
    ): ULong? = amount.takeIf { it.asset == ASSET }?.let { PaykitBitcoin.units(it.value, FRACTION_DIGITS) }

    /**
     * The Arbitrum address an endpoint payload names, lowercased; null for a malformed one. Accepts the bare address
     * and v0.1's `{"chain_id","token","value"}` object.
     */
    fun address(payload: String): String? {
        val value = payload.trim()
        if (value.startsWith("{")) return PaykitUsdt.address(value)?.lowercase()
        val isAddress = value.length == ADDRESS_LENGTH && value.startsWith("0x") &&
            value.drop(2).all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }
        return value.lowercase().takeIf { isAddress }
    }

    /** The proof a USDT payment carries in `paykit.payment_proof`, encoded with sorted keys. */
    data class Proof(
        val chainId: String,
        val transactionHash: String,
        val receiptLogIndex: String,
        val signature: String,
    ) {
        companion object {
            const val TYPE = "erc20-transfer-eip712"
            private const val HASH_LENGTH = 66

            fun parse(json: ByteArray): Proof? = runCatching {
                val fields = Json.parseToJsonElement(json.decodeToString()).jsonObject
                fun field(name: String) = fields[name]?.jsonPrimitive?.contentOrNull
                if (field("type") != TYPE) return null
                val proof = Proof(
                    chainId = field("chain_id") ?: return null,
                    transactionHash = field("transaction_hash") ?: return null,
                    receiptLogIndex = field("receipt_log_index") ?: return null,
                    signature = field("signature") ?: return null,
                )
                val hash = proof.transactionHash
                val isHash = hash.length == HASH_LENGTH && hash.startsWith("0x") &&
                    hash.drop(2).all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }
                proof.takeIf {
                    it.chainId == PaykitUsdt.CHAIN_ID && isHash && it.logIndex != null && it.signature.isNotEmpty()
                }
            }.getOrNull()
        }

        private val logIndex: ULong? get() = receiptLogIndex.takeIf { s -> s.all { it in '0'..'9' } }?.toULongOrNull()

        val json: ByteArray
            get() = JsonObject(
                sortedMapOf(
                    "chain_id" to JsonPrimitive(chainId),
                    "receipt_log_index" to JsonPrimitive(receiptLogIndex),
                    "signature" to JsonPrimitive(signature),
                    "transaction_hash" to JsonPrimitive(transactionHash.lowercase()),
                    "type" to JsonPrimitive(TYPE),
                ),
            ).toString().encodeToByteArray()

        /**
         * The transfer's log in its receipt, as core names a verified payment: UTF-8 of
         * `42161:0x<lowercase hash>:<decimal log index>`. One log is one settlement, whoever's attempt reports it.
         */
        val settlementId: ByteArray?
            get() = logIndex?.let { "$chainId:${transactionHash.lowercase()}:$it".encodeToByteArray() }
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

    suspend fun proof(transferId: String, payee: String, attemptId: String): PaykitUsdtProfile.Proof?

    /**
     * The transfer [proof] names, signed for this payment; null for a wrong proof or a transfer not on the chain yet.
     * Throws when the chain can't tell.
     */
    suspend fun verify(payee: String, attemptId: String, proof: PaykitUsdtProfile.Proof): PaykitUsdtVerified?
}
