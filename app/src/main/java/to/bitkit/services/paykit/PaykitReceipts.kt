package to.bitkit.services.paykit

import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How far the receipt for a received payment got: signed and on its way, taken by the payer's inbox, or stopped. It is
 * unknown once Paykit keeps nothing of its delivery, so whether it was sent can't be told any more; it shows no line.
 */
enum class PaykitReceiptStatus {
    SENDING, SENT, FAILED, UNKNOWN;

    companion object {
        fun of(delivery: MessageDelivery): PaykitReceiptStatus = when (delivery) {
            is MessageDelivery.Accepted -> SENT
            is MessageDelivery.Failed -> FAILED
            else -> SENDING
        }
    }
}

/** The receipt sent for a received payment. */
@Serializable
data class PaykitReceipt(
    /** What the payment is known by: its Lightning payment hash, transaction IDs or USDT transfer ID, lowercase. */
    val payments: List<String>,
    /** The message that carries the receipt, null for one sent before a restore. */
    val msgId: String? = null,
    val status: PaykitReceiptStatus = PaykitReceiptStatus.SENDING,
)

/**
 * The receipts for payments this wallet received, in a file next to the Paykit store, so they go with it. Paykit signs
 * and sends each one as it credits a payment; this keeps which payment it was for and follows its delivery.
 */
@Singleton
class PaykitReceipts internal constructor(
    private val file: PaykitJsonFile<List<PaykitReceipt>>,
    private val onBackupChanged: () -> Unit = {},
) {
    companion object {
        private const val TAG = "PaykitReceipts"
        private const val FILE = "receipts.json"
    }

    @Inject
    constructor(store: PaykitWalletStore, walletBackup: PaykitWalletBackupStore) : this(
        PaykitJsonFile(store.file(FILE), ListSerializer(PaykitReceipt.serializer()), store = store) { emptyList() },
        walletBackup::onRecordsChanged,
    )

    private val lock = Any()
    private val state by lazy { MutableStateFlow(runCatching { file.load() }.getOrDefault(emptyList())) }

    /** How far each payment's receipt got, by payment hash, transaction ID or USDT transfer ID, lowercase. */
    val statuses: Flow<Map<String, PaykitReceiptStatus>> = flow {
        emitAll(
            state.map { receipts ->
                val statuses = mutableMapOf<String, PaykitReceiptStatus>()
                for (receipt in receipts.filter { it.status != PaykitReceiptStatus.UNKNOWN }) {
                    for (payment in receipt.payments) {
                        // One that was sent stays so, whatever a receipt that also names it says.
                        if (statuses[payment] != PaykitReceiptStatus.SENT) statuses[payment] = receipt.status
                    }
                }
                statuses.toMap()
            }
        )
    }

    /** What each receipt's payment is known by, by the receipt's message; none when the receipts can't be read. */
    fun paymentsByMessage(): Map<String, List<String>> = synchronized(lock) {
        runCatching { file.load() }.getOrDefault(emptyList())
            .mapNotNull { receipt -> receipt.msgId?.let { it to receipt.payments } }
            .toMap()
    }

    /** Keeps the receipt Paykit sent with [msgId] for the payment known by any of [payments]. */
    fun add(msgId: String, payments: List<String>) = change { receipts ->
        if (receipts.any { it.msgId == msgId }) return@change receipts
        val known = payments.map { it.lowercase() }
        // One a backup says was sent stays so: Paykit knows of no delivery from before the restore.
        // It has to list every payment, as one of them can also have paid another receipt.
        val listed = receipts.filter { it.msgId == null }.flatMapTo(mutableSetOf()) { it.payments }
        val wasSent = known.isNotEmpty() && listed.containsAll(known)
        receipts + PaykitReceipt(known, msgId, if (wasSent) PaykitReceiptStatus.SENT else PaykitReceiptStatus.SENDING)
    }

    /** Reads how far each receipt still on its way got; one Paykit no longer knows of becomes unknown. */
    suspend fun refresh(wallet: NativeWallet) {
        val sending = synchronized(lock) { file.load() }.filter { it.status == PaykitReceiptStatus.SENDING }
        val deliveries = sending.mapNotNull { it.msgId }.mapNotNull { msgId ->
            runSuspendCatching { msgId to wallet.messageDelivery(msgId) }.onFailure {
                Logger.warn(
                    "Failed to read a Paykit receipt's delivery: '${PaykitWalletService.describe(it)}'",
                    context = TAG,
                )
            }.getOrNull()
        }.toMap()
        if (deliveries.isEmpty()) return
        change { receipts ->
            receipts.map { receipt ->
                // Another refresh can have settled it meanwhile.
                if (receipt.msgId !in deliveries || receipt.status != PaykitReceiptStatus.SENDING) return@map receipt
                val status = deliveries[receipt.msgId]?.let(PaykitReceiptStatus::of) ?: PaykitReceiptStatus.UNKNOWN
                receipt.copy(status = status)
            }
        }
    }

    /** The receipts the payer has or may have, for the wallet's backup; throws when they can't be read. */
    fun sent(): List<PaykitReceipt> = sent(synchronized(lock) { file.load() })

    /**
     * Adds a backup's [payments], and the [receipts] its requests came with. A receipt or payment this wallet has
     * already keeps its own, except that an unknown one is sent once a backup knows its message
     * or all of its payments as sent.
     * The file goes next to the Paykit store, so this throws until the wallet has been opened.
     */
    fun restore(payments: List<String>, receipts: List<PaykitReceipt> = emptyList()) = change { here ->
        val known = here.mapNotNullTo(mutableSetOf()) { it.msgId }
        val restored = payments.map { it.lowercase() }
        val sentMessages = receipts.filter { it.status == PaykitReceiptStatus.SENT }.mapNotNullTo(mutableSetOf()) {
            it.msgId
        }
        val all = (here + receipts.filter { it.msgId !in known }).map { receipt ->
            val wasSent = receipt.msgId in sentMessages ||
                receipt.payments.isNotEmpty() && restored.containsAll(receipt.payments)
            if (receipt.status != PaykitReceiptStatus.UNKNOWN || !wasSent) return@map receipt
            receipt.copy(status = PaykitReceiptStatus.SENT)
        }
        // A payment listed as sent stays so beside a receipt that it paid in part and that isn't known as sent.
        val shown = all.filter {
            it.status == PaykitReceiptStatus.SENT ||
                it.status != PaykitReceiptStatus.UNKNOWN && restored.containsAll(it.payments)
        }
        val rest = restored - shown.flatMapTo(mutableSetOf()) { it.payments }
        if (rest.isEmpty()) all else all + PaykitReceipt(rest, status = PaykitReceiptStatus.SENT)
    }

    /** Reads the file again once the store it lives in was deleted, so no other wallet's receipts stay on screen. */
    fun reload() = synchronized(lock) { state.update { runCatching { file.load() }.getOrDefault(emptyList()) } }

    private fun change(change: (List<PaykitReceipt>) -> List<PaykitReceipt>) = synchronized(lock) {
        var sentBefore = emptyList<PaykitReceipt>()
        val changed = file.update { receipts -> change(receipts).also { sentBefore = sent(receipts) } }
        state.update { changed }
        if (sent(changed) != sentBefore) onBackupChanged()
    }

    private fun sent(receipts: List<PaykitReceipt>) =
        receipts.filter { it.status == PaykitReceiptStatus.SENT || it.status == PaykitReceiptStatus.UNKNOWN }
}
