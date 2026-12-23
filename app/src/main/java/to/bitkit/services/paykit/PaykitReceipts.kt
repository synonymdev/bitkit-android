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

/** How far the receipt for a received payment got: signed and on its way, taken by the payer's inbox, or stopped. */
enum class PaykitReceiptStatus {
    SENDING, SENT, FAILED;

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
                receipts.flatMap { receipt -> receipt.payments.map { it to receipt.status } }.toMap()
            }
        )
    }

    /** Keeps the receipt Paykit sent with [msgId] for the payment known by any of [payments]. */
    fun add(msgId: String, payments: List<String>) = change { receipts ->
        if (receipts.any { it.msgId == msgId }) return@change receipts
        receipts + PaykitReceipt(payments.map { it.lowercase() }, msgId)
    }

    /** Reads how far each receipt still on its way got; one Paykit no longer knows of goes, as nothing can be said. */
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
            receipts.mapNotNull { receipt ->
                if (receipt.msgId !in deliveries) return@mapNotNull receipt
                deliveries[receipt.msgId]?.let { receipt.copy(status = PaykitReceiptStatus.of(it)) }
            }
        }
    }

    /** The payments whose receipt was sent, for the wallet's backup; throws when they can't be read. */
    fun backup(): List<String> = sentPayments(synchronized(lock) { file.load() })

    /**
     * Adds a backup's [payments]. One this wallet has a receipt for keeps its own. The file goes next to the Paykit
     * store, so this throws until the wallet has been opened.
     */
    fun restore(payments: List<String>) = change { receipts ->
        val restored = payments.map { it.lowercase() } - receipts.flatMapTo(mutableSetOf()) { it.payments }
        if (restored.isEmpty()) return@change receipts
        receipts + PaykitReceipt(restored, status = PaykitReceiptStatus.SENT)
    }

    /** Reads the file again once the store it lives in was deleted, so no other wallet's receipts stay on screen. */
    fun reload() = synchronized(lock) { state.update { runCatching { file.load() }.getOrDefault(emptyList()) } }

    private fun change(change: (List<PaykitReceipt>) -> List<PaykitReceipt>) = synchronized(lock) {
        val current = file.load()
        val changed = change(current)
        if (changed != current) file.save(changed)
        state.update { changed }
        if (sentPayments(changed) != sentPayments(current)) onBackupChanged()
    }

    private fun sentPayments(receipts: List<PaykitReceipt>) =
        receipts.filter { it.status == PaykitReceiptStatus.SENT }.flatMap { it.payments }.distinct().sorted()
}
