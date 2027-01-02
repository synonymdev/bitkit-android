package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import dagger.Lazy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.WalletBackupSnapshotChanged
import to.bitkit.services.paykit.PaykitWalletService.Companion.describe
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
    val paidWith: Rail? = null,
    val usdtReceived: UsdtReceived? = null,
    /** The receipt for its payment, once the payer has it or may have it. */
    val receipt: Receipt? = null,
) {
    companion object {
        /**
         * Null while its send may still turn out to have failed, which takes the request out of the list again, and for
         * a subscription, which is listed again from Paykit's own record.
         */
        fun of(order: PaykitSentRequest, receipt: PaykitReceipt? = null): PaykitBackedUpRequest? {
            if (order.frequency != null) return null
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
                paidWith = order.paidWith?.let { Rail.valueOf(it.name) },
                usdtReceived = order.usdtReceived?.let { UsdtReceived(it.transfer, it.units, it.receivedAtMs) },
                receipt = receipt?.msgId?.let {
                    Receipt(it, receipt.payments, deliveryUnknown = receipt.status == PaykitReceiptStatus.UNKNOWN)
                },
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
    enum class Rail {
        @SerialName("lightning")
        LIGHTNING,

        @SerialName("onchain")
        ONCHAIN,

        @SerialName("usdt")
        USDT,
    }

    @Serializable
    data class UsdtReceived(val transfer: String, val units: ULong, val receivedAt: Long)

    /** The message that carries the receipt, and what its payment is known by, as [PaykitReceipt] has them. */
    @Serializable
    data class Receipt(
        val msgId: String,
        val payments: List<String>,
        /** True once Paykit kept nothing of its delivery, so nobody can tell whether it was sent. */
        val deliveryUnknown: Boolean = false,
    ) {
        fun toReceipt() = PaykitReceipt(
            payments.map { it.lowercase() },
            msgId,
            if (deliveryUnknown) PaykitReceiptStatus.UNKNOWN else PaykitReceiptStatus.SENT,
        )
    }

    /**
     * Null for a request priced in something this version can't show. Where the backups of two phones were merged, the
     * receipt can come from another one than the status and the USDT transfer. It says that the request is paid, and by
     * which payment.
     */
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
            status = PaykitSentRequest.Status.valueOf(
                (if (paidAt != null || receipt != null) Status.PAID else status).name
            ),
            usdCents = usdCents,
            paidAtMs = paidAt,
            paidWith = paidWith?.let { PaykitMethodAttempt.Rail.valueOf(it.name) },
            usdtUnits = usdtUnits,
            usdtReceived = usdtReceived?.takeIf { receipt == null || it.transfer in receipt.payments }
                ?.let { PaykitUsdtReceived(it.transfer, it.units, it.receivedAt) },
            receiptMsgId = receipt?.msgId,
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
    private val _signerIdMerges = MutableStateFlow(0)

    /** Moves on when another device's backup brought a signer ID, for want of which the wallet may not have opened. */
    val signerIdMerges: StateFlow<Int> = _signerIdMerges.asStateFlow()

    /**
     * What the next wallet backup carries: the records as they are now, with what an earlier or another device's
     * backup has beyond them. Throws when they can't be read now, so an upload never takes that for none.
     */
    fun snapshot(): PaykitWalletBackup = own() + saved.load()

    /** Keeps what another device's backup has and this device lacks. */
    suspend fun add(stored: PaykitWalletBackup) {
        val current = snapshot()
        if (current + stored == current) return
        saved.update { it + stored }
        if (!(current + stored).hasSignerIdsOf(current)) _signerIdMerges.update { it + 1 }
    }

    /**
     * Keeps the records for the wallet backup before the store they are next to is deleted. [leftIdentity] is whose
     * they are once its enrollment went.
     */
    suspend fun keep(leftIdentity: ByteArray? = null) {
        val own = own(leftIdentity)
        saved.update { own + it }
    }

    /** Adds what the wallet backup brought to the records of the opened [wallet]; what is there already stays. */
    fun restore(wallet: NativeWallet) {
        val backup = saved.load()
        val sent = identity()?.let(backup::sentRequests).orEmpty()
            .mapNotNull { (id, request) -> request(request)?.let { id to it } }
        decoded("USDT contacts") { usdtContacts.get().restore(backup.usdtContacts) }
        decoded("receipts") {
            receipts.get().restore(backup.receipts, sent.mapNotNull { (_, request) -> request.receipt?.toReceipt() })
        }
        requests.get().restore(
            sent.mapNotNull { (id, request) -> request.toOrder(id) },
            wallet,
            transfers = sent.mapNotNull { (_, request) ->
                request.usdtReceived?.let { PaykitUsdtReceived(it.transfer, it.units, it.receivedAt) }
            },
        )
    }

    // Throws, and the backup is made again, when another identity took the store over meanwhile: nothing tells then
    // whose requests were read.
    private fun own(leftIdentity: ByteArray? = null): PaykitWalletBackup {
        val identity = leftIdentity ?: identity()
        val sentReceipts = decoded("receipts") { receipts.get().sent() }.orEmpty()
        val own = PaykitWalletBackup.of(
            usdtContacts = decoded("USDT contacts") { usdtContacts.get().backup() }.orEmpty(),
            // This list says that a receipt was sent.
            receipts = sentReceipts.filter { it.status == PaykitReceiptStatus.SENT }
                .flatMap { it.payments }
                .distinct()
                .sorted(),
            sentRequests = decoded("sent requests") { requests.get().backup(sentReceipts) }.orEmpty()
                .mapValues { requestJson.encodeToJsonElement(it.value) },
            identity = identity,
        )
        if (leftIdentity == null && !identity.contentEquals(identity())) throw WalletBackupSnapshotChanged()
        return own
    }

    // Whose requests the store holds: they belong to the identity enrolled here, not to the one signed in.
    private fun identity(): ByteArray? =
        decoded("enrollment") { enrollment.load() }?.identity?.let(PubkyPublicKeyFormat::toBytes)

    // Null when what [read] found can't be decoded, which no later try changes: a backup or a restore goes without
    // that part alone. Any other error is thrown, as the next try may read it.
    private fun <T> decoded(part: String, read: () -> T): T? = try {
        read()
    } catch (e: SerializationException) {
        Logger.warn("Failed to decode the Paykit $part for the wallet backup: '${describe(e)}'", context = TAG)
        null
    }

    private fun request(request: JsonElement): PaykitBackedUpRequest? =
        runCatching { requestJson.decodeFromJsonElement<PaykitBackedUpRequest>(request) }
            .onFailure { Logger.warn("Failed to read a backed up Paykit request: '${describe(it)}'", context = TAG) }
            .getOrNull()
}
