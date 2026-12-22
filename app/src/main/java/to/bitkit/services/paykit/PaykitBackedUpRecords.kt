package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import dagger.Lazy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/** A sent request as the wallet backup keeps it. Paykit tells the rest again, by the request's hash. */
@Serializable
data class PaykitBackedUpRequest(
    val payer: String,
    val sats: ULong,
    val usdCents: ULong? = null,
    /** What it takes in USDT: its price when it is neither in bitcoin nor in dollars. */
    val usdtUnits: ULong? = null,
    val note: String,
    /** This and the times below are in Unix milliseconds. */
    val createdAt: Long,
    val expiresAt: Long? = null,
    val invoice: String? = null,
    val address: String? = null,
    val requestHash: String? = null,
    val status: Status,
    val paidAt: Long? = null,
    val usdtReceived: UsdtReceived? = null,
) {
    companion object {
        /** Null while its send may still turn out to have failed, which takes the request out of the list again. */
        fun of(order: PaykitSentRequest): PaykitBackedUpRequest? {
            if (order.requestHash == null && order.status == PaykitSentRequest.Status.SENDING) return null
            return PaykitBackedUpRequest(
                payer = order.payer,
                sats = order.sats,
                usdCents = order.usdCents,
                usdtUnits = order.usdtUnits,
                note = order.note,
                createdAt = order.createdAtMs,
                expiresAt = order.expiresAtMs,
                invoice = order.invoice,
                address = order.address,
                requestHash = order.requestHash,
                status = Status.valueOf(order.status.name),
                paidAt = order.paidAtMs,
                usdtReceived = order.usdtReceived?.let { UsdtReceived(it.transfer, it.units, it.receivedAtMs) },
            )
        }
    }

    @Serializable
    enum class Status {
        @SerialName("sending")
        SENDING,

        @SerialName("requested")
        REQUESTED,

        @SerialName("accepted")
        ACCEPTED,

        @SerialName("declined")
        DECLINED,

        @SerialName("cancelled")
        CANCELLED,

        @SerialName("proofReceived")
        PROOF_RECEIVED,

        @SerialName("paid")
        PAID,

        @SerialName("failed")
        FAILED,
    }

    @Serializable
    data class UsdtReceived(val transfer: String, val units: ULong, val receivedAt: Long)

    /** Null for a request priced in something this version can't show. */
    fun toOrder(id: String): PaykitSentRequest? {
        if (sats == 0uL && usdCents == null) return null
        return PaykitSentRequest(
            id = id,
            payer = payer,
            sats = sats,
            note = note,
            createdAtMs = createdAt,
            expiresAtMs = expiresAt,
            invoice = invoice,
            address = address,
            requestHash = requestHash,
            // The iOS app keeps a payment without a proof beside the status.
            status = PaykitSentRequest.Status.valueOf((if (paidAt != null) Status.PAID else status).name),
            usdCents = usdCents,
            paidAtMs = paidAt,
            usdtUnits = usdtUnits,
            usdtReceived = usdtReceived?.let { PaykitUsdtReceived(it.transfer, it.units, it.receivedAt) },
        )
    }
}

/**
 * The records this device keeps next to its Paykit store that the wallet backup carries: whom USDT transfers went to
 * and came from, the payments whose receipt was sent, and the sent requests. Paykit's own restore brings none back.
 */
@Singleton
class PaykitBackedUpRecords @Inject constructor(
    private val saved: PaykitWalletBackupStore,
    private val usdtContacts: Lazy<PaykitUsdtContacts>,
    private val receipts: Lazy<PaykitReceipts>,
    private val requests: Lazy<PaykitWalletRequests>,
    keychain: Keychain,
    json: Json,
) {
    companion object {
        private const val TAG = "PaykitBackedUpRecords"
        private val requestJson = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
    }

    private val enrollment = KeychainPaykitEnrollmentStateStore(keychain, json)

    /**
     * What the next wallet backup carries: the records as they are now, with what an earlier or another device's
     * backup has beyond them. Throws when they can't be read, so an upload never takes that for none.
     */
    fun snapshot(): PaykitWalletBackup = own() + saved.load()

    /** Keeps what another device's backup has and this device lacks. */
    suspend fun add(stored: PaykitWalletBackup) {
        val current = snapshot()
        if (current + stored != current) saved.update { it + stored }
    }

    /** Keeps the records for the wallet backup before the store they are next to is deleted. */
    suspend fun keep() {
        val own = own()
        saved.update { own + it }
    }

    /** Adds what the wallet backup brought to the records of the opened [wallet]; what is there already stays. */
    fun restore(wallet: NativeWallet) {
        val backup = saved.load()
        usdtContacts.get().restore(backup.usdtContacts)
        receipts.get().restore(backup.receipts)
        val sent = identity()?.let(backup::sentRequests).orEmpty().mapNotNull { (id, request) -> order(id, request) }
        requests.get().restore(sent, wallet)
    }

    private fun own() = PaykitWalletBackup.of(
        usdtContacts = usdtContacts.get().backup(),
        receipts = receipts.get().backup(),
        sentRequests = requests.get().backup().mapValues { requestJson.encodeToJsonElement(it.value) },
        identity = identity(),
    )

    // Whose requests the store holds: they belong to the identity enrolled here, not to the one signed in.
    private fun identity(): ByteArray? = enrollment.load()?.identity?.let(PubkyPublicKeyFormat::toBytes)

    private fun order(id: String, request: JsonElement): PaykitSentRequest? =
        runCatching { requestJson.decodeFromJsonElement<PaykitBackedUpRequest>(request).toOrder(id) }
            .onFailure { Logger.warn("Failed to read a backed up Paykit request '$id'", it, context = TAG) }
            .getOrNull()
}
