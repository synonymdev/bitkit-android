package to.bitkit.services.paykit

import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/** Where the receipt for a received payment stands, as its activity shows it. */
@Serializable
enum class PaykitReceiptStatus { SENDING, SENT, FAILED }

/**
 * The receipt Paykit signed for a received payment: its message ID and the payment's activity ID (the Lightning payment
 * hash, the on-chain txid or the USDT transfer ID, lowercase). A null status shows no line.
 */
@Serializable
data class PaykitReceipt(val activityId: String, val msgId: String, val status: PaykitReceiptStatus? = null)

/**
 * The receipts Paykit sent for payments this wallet received, in a file next to the Paykit store so they go with it.
 * Paykit signs and sends each receipt as it credits a payment; this keeps which payment it was for and follows its
 * delivery.
 */
@Singleton
class PaykitReceipts internal constructor(private val file: PaykitJsonFile<List<PaykitReceipt>>) {
    companion object {
        private const val TAG = "PaykitReceipts"
        const val FILE = "receipts.json"

        /** The verified payments kept for credits still to come; older ones are dropped. */
        private const val MAX_VERIFIED = 64

        fun status(delivery: MessageDelivery?): PaykitReceiptStatus? = when (delivery) {
            null -> null
            is MessageDelivery.Kept,
            is MessageDelivery.Queued,
            is MessageDelivery.WaitingForAdmission,
            is MessageDelivery.CertificateNotCurrent,
            MessageDelivery.Other,
            -> PaykitReceiptStatus.SENDING

            is MessageDelivery.Accepted -> PaykitReceiptStatus.SENT
            is MessageDelivery.Failed -> PaykitReceiptStatus.FAILED
        }
    }

    @Inject
    constructor(store: PaykitWalletStore) : this(
        PaykitJsonFile(store.file(FILE), ListSerializer(PaykitReceipt.serializer()), store = store) { emptyList() },
    )

    private val lock = Any()
    private val creditMutex = Mutex()

    // The payment each attempt's proof verified, newest last, so a credit finds its own by its attempt.
    private val verified = LinkedHashMap<String, String>()
    private val state by lazy { MutableStateFlow(runCatching { file.load() }.getOrDefault(emptyList())) }

    /** The receipt line of each received payment that has one, by activity ID. */
    val statuses: Flow<Map<String, PaykitReceiptStatus>> = flow {
        emitAll(state.map { list -> list.mapNotNull { r -> r.status?.let { r.activityId to it } }.toMap() })
    }

    /** The payment method verified the payment of [activityId] for the proof of [attemptId]. */
    fun noteVerified(attemptId: String, activityId: String) {
        synchronized(lock) {
            verified.remove(attemptId)
            verified[attemptId] = activityId.lowercase()
            if (verified.size > MAX_VERIFIED) verified.remove(verified.keys.first())
        }
    }

    /**
     * Credits a payment through [confirm], one credit at a time, which returns the receipt's message ID, and keeps it
     * for the payment verified for the credit's own attempt, which [attemptOf] reads once the credit is made. A credit
     * whose attempt verified nothing here, as a repeat for a credited record can, keeps nothing.
     */
    suspend fun credit(confirm: suspend () -> String?, attemptOf: suspend () -> String?): String? =
        creditMutex.withLock {
            val msgId = confirm() ?: return@withLock null
            val activityId = attemptOf()?.let { synchronized(lock) { verified.remove(it) } }
            if (activityId != null) {
                // The payment is credited already: a receipts file that can't be written only loses its line.
                runCatching {
                    write { list ->
                        list.filter { it.activityId != activityId } +
                            PaykitReceipt(activityId, msgId, PaykitReceiptStatus.SENDING)
                    }
                }.onFailure { Logger.warn("Failed to keep a Paykit receipt", it, context = TAG) }
            }
            msgId
        }

    /** Reads where each receipt still being sent stands. */
    suspend fun refresh(wallet: NativeWallet) {
        val sending = synchronized(lock) { file.load() }.filter { it.status == PaykitReceiptStatus.SENDING }
        if (sending.isEmpty()) return
        val read = sending.mapNotNull { receipt ->
            runSuspendCatching { wallet.messageDelivery(receipt.msgId) }
                .onFailure {
                    val reason = PaykitWalletService.describe(it)
                    Logger.warn("Failed to read a Paykit receipt's delivery: '$reason'", context = TAG)
                }
                .map { receipt.msgId to status(it) }
                .getOrNull()
        }.toMap()
        write { list -> list.map { if (it.msgId in read) it.copy(status = read[it.msgId]) else it } }
    }

    /**
     * Reads the file again once the store it lives in was deleted, so no other wallet's receipts stay on screen, and
     * forgets the payments its credits verified.
     */
    fun reload() = synchronized(lock) {
        verified.clear()
        state.update { runCatching { file.load() }.getOrDefault(emptyList()) }
    }

    private fun write(change: (List<PaykitReceipt>) -> List<PaykitReceipt>) = synchronized(lock) {
        val current = file.load()
        val changed = change(current)
        if (changed != current) file.save(changed)
        state.update { changed }
    }
}
