package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PayeeStatus
import dagger.Lazy
import kotlinx.coroutines.channels.Channel
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.hasPendingWalletRestore
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * Saves the readers who paid for the user's locked posts as private contacts. A connected Locks service sends the
 * requests, and its receipts and this wallet's own payments tell which ones were paid. Each reader is looked at once
 * for good, whether or not they were saved, so one the user deletes or unblocks never comes back with an old or a later
 * purchase.
 */
@Singleton
class PaykitLocksReaders internal constructor(
    private val orderPayments: () -> PaykitOrderPayments,
    private val backup: PaykitWalletBackupStore,
    /** Saves a reader of a seller as a contact, or decides not to; false, or an error, while that can't be told. */
    private val importReader: suspend (seller: String, reader: String) -> Boolean,
    /** Until the wallet backup is restored, nothing tells which readers were handled. */
    private val isRestorePending: () -> Boolean,
    private val clock: Clock = Clock.System,
) {
    companion object {
        private const val TAG = "PaykitLocksReaders"

        /** What a Locks service's Payment References start with; a shop's never do. */
        const val REFERENCE_PREFIX = "locks-"

        /** How long a reader whose profile couldn't be read waits for the next try. */
        val RETRY_PAUSE = 10.minutes
    }

    @Inject
    constructor(
        rails: Lazy<PaykitLivePaymentRails>,
        activityRepo: Lazy<ActivityRepo>,
        pubkyRepo: Lazy<PubkyRepo>,
        walletBackup: PaykitWalletBackupStore,
        keychain: Keychain,
    ) : this(
        orderPayments = {
            PaykitOrderPayments(
                rails = { rails.get() },
                paymentsVersion = { activityRepo.get().activitiesChanged.value },
            )
        },
        backup = walletBackup,
        importReader = { seller, reader -> pubkyRepo.get().importLocksReader(seller, reader) },
        isRestorePending = { keychain.hasPendingWalletRestore() },
    )

    private class Check(val records: List<PayeeRequest>, val wallet: NativeWallet)

    // Conflated: a check asked for while one runs follows it, with the newest records.
    private val checks = Channel<Check>(Channel.CONFLATED)

    /** What counts for one open wallet only: the next may be another pubky's or a restored one. */
    private class Session(val payments: PaykitOrderPayments) {
        /** When each paid request was paid, by request hash: its payment is searched for only once. */
        val paidAtMs = mutableMapOf<String, Long>()

        /** When a reader's profile couldn't be read, by public key. */
        val failedAtMs = mutableMapOf<String, Long>()
    }

    /**
     * Has [run] look for new paying readers in what the connected services sold, and returns at once. Without a Locks
     * request nothing happens.
     */
    fun check(records: List<PayeeRequest>, wallet: NativeWallet) {
        val requests = records.filter {
            it.label != null && !it.recurring && it.paymentReference?.startsWith(REFERENCE_PREFIX) == true
        }
        if (requests.isNotEmpty()) checks.trySend(Check(requests, wallet))
    }

    /** Runs the checks of the open [wallet], whose close cancels this and waits for it. */
    suspend fun run(wallet: NativeWallet) {
        val session = Session(orderPayments())
        for (check in checks) {
            if (check.wallet !== wallet) continue
            runSuspendCatching { session.saveNewReaders(check.records, wallet) }.onFailure {
                Logger.warn("Failed to check the Locks readers: '${PaykitWalletService.describe(it)}'", context = TAG)
            }
        }
    }

    private suspend fun Session.saveNewReaders(records: List<PayeeRequest>, wallet: NativeWallet) {
        if (isRestorePending()) return
        val seller = wallet.identity()
        val handled = backup.load().locksReaders(seller)
        val paid = paidReaders(records.filter { it.payer.toHex().let { key -> key !in handled && !isWaiting(key) } })
        for (reader in paid) {
            runSuspendCatching {
                val isDecided = !isNew(reader, seller, wallet) || importReader(publicKey(seller), publicKey(reader))
                if (isDecided) backup.update { it.withLocksReader(seller, reader) }
            }.onFailure {
                Logger.warn("Failed to save a Locks reader: '${PaykitWalletService.describe(it)}'", context = TAG)
                if (it != PubkyContactError.SignInChanged) failedAtMs[reader.toHex()] = clock.nowMs()
            }
        }
    }

    private fun Session.isWaiting(reader: String): Boolean {
        val failedAt = failedAtMs[reader] ?: return false
        return clock.nowMs() - failedAt in 0 until RETRY_PAUSE.inWholeMilliseconds
    }

    // Whose request the service sent a receipt for, which it does only for a full payment in time, whatever it was paid
    // in, or whose request this wallet received in full at its own address, in a block no later than its deadline.
    private suspend fun Session.paidReaders(records: List<PayeeRequest>): List<ByteArray> {
        val (credited, others) = records.partition { it.status == PayeeStatus.RECEIPTED }
        paidAtMs += payments.find(others.mapNotNull { PaykitSentRequest.ofService(it) }).mapValues { it.value.paidAtMs }
        val received = others.filter { record ->
            val paidAt = paidAtMs[record.requestHash?.toHex()] ?: return@filter false
            paidAt.toULong() <= (record.paymentDeadlineMs ?: ULong.MAX_VALUE)
        }
        return (credited + received).map { it.payer }.distinctBy { it.toHex() }
    }

    // Neither the user, a contact already nor blocked.
    private suspend fun isNew(reader: ByteArray, seller: ByteArray, wallet: NativeWallet): Boolean {
        if (reader.contentEquals(seller)) return false
        val list = wallet.allowList()
        return list.deny.none { it.contentEquals(reader) } &&
            list.peers.none { it.kept && it.pubky.contentEquals(reader) }
    }

    private fun publicKey(bytes: ByteArray): String =
        requireNotNull(PubkyPublicKeyFormat.fromBytes(bytes)) { "Invalid Pubky public key" }
}
