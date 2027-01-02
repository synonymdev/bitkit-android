package to.bitkit.services.paykit

import android.content.Context
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.paykit.Amount
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOutcome
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.Bolt11InvoiceDescription
import to.bitkit.R
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.ext.create
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds
import com.synonym.bitkitcore.Activity as WalletActivity

/**
 * What a payment outcome does in the app: a paid one puts the payee on the payment's activity, one that may already
 * have paid is kept as a check the request list and the activity show, and the user hears how a payment ended.
 */
@Singleton
class PaykitAppOutcomeEffects internal constructor(
    private val checks: PaykitPaymentChecks,
    private val linkContact: suspend (publicKey: String, activity: Activity) -> Unit,
    private val notify: suspend (Notice, Ended) -> Unit,
    private val onchainSend: (attemptId: String) -> PaykitRailOnchainSend? = { null },
    private val requestNote: suspend (PaymentEntry) -> String = { "" },
    private val showNote: suspend (paymentHash: String, note: String) -> Unit = { _, _ -> },
    private val isToldByApp: suspend (attemptId: String, isPaid: Boolean, isShown: Boolean) -> Boolean =
        { _, _, isShown -> isShown },
    private val isToldPaid: (attemptId: String) -> Boolean = { false },
    private val follow: (attemptId: String, isShown: () -> Boolean) -> Unit = { _, _ -> },
    private val onPaidAutomatically: (attemptId: String, publicKey: String, sats: ULong) -> Unit = { _, _, _ -> },
    private val addMissing: suspend (LightningActivity) -> Unit = {},
) : PaykitOutcomeEffects {
    companion object {
        private const val TAG = "PaykitAppOutcomeEffects"

        /** The activity an attempt made, once its rail gave one. */
        fun activity(attempt: PaykitMethodAttempt): Activity? = when (attempt.rail) {
            PaykitMethodAttempt.Rail.LIGHTNING -> attempt.paymentHash?.let { Activity.Wallet(it) }
            PaykitMethodAttempt.Rail.ONCHAIN -> attempt.txid?.let { Activity.Wallet(it) }
            PaykitMethodAttempt.Rail.USDT -> attempt.usdtTransferId?.let { Activity.Usdt(it) }
        }

        // Only a hash of the description stands in some invoices.
        private fun descriptionOf(bolt11: String): String =
            runCatching { Bolt11Invoice.fromStr(bolt11).invoiceDescription() as? Bolt11InvoiceDescription.Direct }
                .getOrNull()?.description.orEmpty()
    }

    enum class Notice {
        PAID, FAILED, NEEDS_CHECK,

        /** A payment to a contact that went through, for no request. */
        CONTACT_PAID,

        /** A payment to a contact that failed, for no request. */
        CONTACT_FAILED,
    }

    /** The attempt a notice is about, and why it failed if this phone knows that. */
    data class Ended(
        val attemptId: String,
        val failure: PaykitPaymentFailure? = null,
        val earlierPayment: Toast.EarlierPayment? = null,
    )

    /** Where a paid attempt shows: a wallet activity, by payment hash or txid, or a USDT transfer. */
    sealed interface Activity {
        data class Wallet(val id: String) : Activity
        data class Usdt(val transferId: String) : Activity
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
        activityRepo: ActivityRepo,
        checks: PaykitPaymentChecks,
        usdtContacts: PaykitUsdtContacts,
        rails: Lazy<PaykitLivePaymentRails>,
        requests: Lazy<PaykitWalletRequests>,
        pendingPaymentRepo: PendingPaymentRepo,
        automaticPayments: Lazy<PaykitAutomaticPayments>,
    ) : this(
        checks = checks,
        linkContact = { publicKey, activity ->
            when (activity) {
                is Activity.Wallet -> activityRepo.setPaymentContact(publicKey, activity.id).getOrThrow()
                is Activity.Usdt -> usdtContacts.set(activity.transferId, publicKey)
            }
        },
        notify = { notice, ended ->
            val (type, description, testTag) = when (notice) {
                Notice.PAID, Notice.CONTACT_PAID -> Triple(
                    Toast.ToastType.SUCCESS,
                    context.getString(R.string.wallet__payment_request_paid),
                    "PaymentRequestPaidToast",
                )

                Notice.FAILED, Notice.CONTACT_FAILED -> Triple(
                    Toast.ToastType.ERROR,
                    PaykitPaymentFailure.message(ended.failure, context),
                    "PaymentRequestFailedToast",
                )

                Notice.NEEDS_CHECK -> Triple(
                    Toast.ToastType.WARNING,
                    context.getString(R.string.wallet__payment_request_needs_check),
                    "PaymentRequestNeedsCheckToast",
                )
            }
            Logger.info("Telling the end of a payment that no screen shows: '${notice.name}'", context = TAG)
            ToastEventBus.send(
                type = type,
                title = context.getString(
                    when (notice) {
                        Notice.CONTACT_PAID -> R.string.wallet__toast_payment_sent_title
                        Notice.CONTACT_FAILED -> R.string.slashtags__error_pay_title
                        else -> R.string.wallet__payment_request
                    }
                ),
                description = description,
                testTag = testTag,
                // Nothing else tells it, so a message about another payment waits, also one with the same words.
                replaceKey = ended.attemptId,
                earlierPayment = ended.earlierPayment,
                interruptible = false,
            )
        },
        onchainSend = { rails.get().onchainRecord(it) },
        requestNote = { requests.get().paidNote(it) },
        showNote = { paymentHash, note -> activityRepo.setRequestNote(paymentHash, note) },
        isToldByApp = pendingPaymentRepo::tellsEnd,
        isToldPaid = pendingPaymentRepo::isToldPaid,
        follow = pendingPaymentRepo::follow,
        onPaidAutomatically = { attemptId, publicKey, sats ->
            automaticPayments.get().onPaid(attemptId, publicKey, sats)
        },
        addMissing = { activityRepo.insertMissing(WalletActivity.Lightning(it)) },
    )

    override suspend fun apply(
        outcome: PaymentOutcome,
        payment: PaymentEntry?,
        attempt: PaykitMethodAttempt?,
        isShown: Boolean,
    ) {
        val attemptId = PaykitOutcomeRank.attemptId(outcome)
        when (PaykitOutcomeRank.of(outcome)) {
            PaykitOutcomeRank.PAID -> {
                checks.clear(attemptId)
                link(payment, attempt)
                addNote(payment, attempt)
                when {
                    attempt?.allowance != null ->
                        payment?.payee?.let(PubkyPublicKeyFormat::fromBytes)
                            ?.let { tellPaidAutomatically(attempt, it) }

                    attempt == null && tellPaidAutomatically(attemptId, payment) -> Unit
                    !isToldByApp(attemptId, true, isShown) ->
                        notify(
                            paidNotice(payment, attempt),
                            Ended(attemptId, earlierPayment = earlierPayment(payment, attempt)),
                        )
                }
            }

            PaykitOutcomeRank.FAILED -> {
                checks.clear(attemptId)
                // Nobody waits for an automatic payment: its request asks the user now.
                val isAutomatic = if (attempt != null) attempt.allowance != null else payment?.allowance != null
                if (!isAutomatic && !isToldByApp(attemptId, false, isShown)) {
                    val isForNoRequest = payment != null && payment.requestHash == null
                    val notice = if (isForNoRequest) Notice.CONTACT_FAILED else Notice.FAILED
                    notify(notice, Ended(attemptId, attempt?.failure, earlierPayment(payment, attempt)))
                }
            }

            PaykitOutcomeRank.NEEDS_CHECK -> {
                // Saved before the outcome is acknowledged, so the user sees it until a conclusive outcome replaces it.
                checks.save(
                    PaykitPaymentCheck.of(
                        attemptId = attemptId,
                        requestHash = payment?.requestHash,
                        periodStartsAt = payment?.period?.startsAt,
                        activity = attempt?.let(::activityOf),
                    ),
                )
                // The request of one a restore brought back says that it may be paid, and nothing happened to it here.
                val isLeftToRequest = payment?.restored == true && payment.requestHash != null
                // Nor is there a doubt to tell when only Paykit couldn't record yet that it was paid.
                val isKnownPaid = attempt?.state == PaykitMethodAttempt.State.PAID || isToldPaid(attemptId)
                if (!isShown && !isLeftToRequest && !isKnownPaid) {
                    notify(
                        Notice.NEEDS_CHECK,
                        Ended(attemptId, earlierPayment = earlierPayment(payment, attempt)),
                    )
                }
            }

            PaykitOutcomeRank.OPEN -> Unit
        }
    }

    override fun leaveToScreen(attemptId: String, isShown: () -> Boolean) = follow(attemptId, isShown)

    override suspend fun keepUnanswered(
        attempt: PaykitMethodAttempt,
        requestHash: ByteArray?,
        periodStartsAt: ULong?,
        isToldPaid: Boolean,
    ) {
        checks.save(check(attempt, requestHash, periodStartsAt, isToldPaid))
    }

    override suspend fun showOpen(attempt: PaykitMethodAttempt) {
        val paymentHash = attempt.paymentHash ?: return
        val bolt11 = attempt.bolt11 ?: return
        val sats = PaykitBitcoin.satsRoundedUp(Amount(PaykitBitcoin.ASSET, attempt.amountValue)) ?: return
        addMissing(
            LightningActivity.create(
                // What the node calls the payment, so its own record of it lands on the same row.
                id = paymentHash,
                txType = PaymentType.SENT,
                status = PaymentState.PENDING,
                value = sats,
                invoice = bolt11,
                timestamp = attempt.createdAtMs.milliseconds.inWholeSeconds.toULong(),
                message = descriptionOf(bolt11),
                contact = attempt.payee?.let { PubkyPublicKeyFormat.fromBytes(it.fromHex()) },
            )
        )
    }

    override suspend fun tellPaid(attempt: PaykitMethodAttempt) {
        if (!isToldByApp(attempt.attemptId, true, false)) {
            notify(
                paidNotice(payment = null, attempt),
                Ended(attempt.attemptId, earlierPayment = earlierPayment(payment = null, attempt)),
            )
        }
    }

    // By the journal where Paykit's list lacks the payment.
    private fun paidNotice(payment: PaymentEntry?, attempt: PaykitMethodAttempt?): Notice {
        val isForNoRequest = payment?.let { it.requestHash == null } ?: attempt?.let { it.paysFor == null } ?: false
        return if (isForNoRequest) Notice.CONTACT_PAID else Notice.PAID
    }

    override fun tellPaidAutomatically(attempt: PaykitMethodAttempt, publicKey: String) {
        if (!attempt.isToldPaid) onPaidAutomatically(attempt.attemptId, publicKey, attempt.sats ?: return)
    }

    // By what Paykit has of the payment, for when the journal can't give the attempt. Whether that was enough.
    private fun tellPaidAutomatically(attemptId: String, payment: PaymentEntry?): Boolean {
        val publicKey = payment?.takeIf { it.allowance != null }?.payee?.let(PubkyPublicKeyFormat::fromBytes)
            ?: return false
        val sats = PaykitBitcoin.satsRoundedUp(payment.paid ?: payment.amount) ?: return false
        onPaidAutomatically(attemptId, publicKey, sats)
        return true
    }

    /** The check of a payment whose end nobody told, see [keepUnanswered]. */
    fun check(
        attempt: PaykitMethodAttempt,
        requestHash: ByteArray?,
        periodStartsAt: ULong?,
        isToldPaid: Boolean,
    ): PaykitPaymentCheck {
        val activity = if (isToldPaid) null else activityOf(attempt)
        return PaykitPaymentCheck.of(attempt.attemptId, requestHash, periodStartsAt, activity)
    }

    private fun earlierPayment(payment: PaymentEntry?, attempt: PaykitMethodAttempt?): Toast.EarlierPayment {
        // By the journal where Paykit's list lacks the payment. A contact it can't read must not hold back the notice.
        val journaled = attempt?.takeIf { payment == null }
        val payee = payment?.payee ?: journaled?.payee?.let { runCatching { it.fromHex() }.getOrNull() }
        return Toast.EarlierPayment(
            publicKey = payee?.let(PubkyPublicKeyFormat::fromBytes),
            sats = payment?.amount?.let(PaykitBitcoin::satsRoundedUp)
                ?: journaled?.takeIf { it.rail != PaykitMethodAttempt.Rail.USDT }?.msats
                    ?.let(PaykitBitcoin::satsRoundedUp),
        )
    }

    private fun activityOf(attempt: PaykitMethodAttempt): Activity? {
        val send = attempt.takeIf { it.rail == PaykitMethodAttempt.Rail.ONCHAIN }?.let { onchainSend(it.attemptId) }
        // A swap pays on-chain through a Lightning hold payment, which is the row the wallet's activity shows.
        send?.holdHash?.let { return Activity.Wallet(it) }
        // While nobody answered for a send from savings, only its record names the transaction that may have gone out.
        return activity(attempt) ?: send?.candidateTxid?.let { Activity.Wallet(it) }
    }

    // A missing activity must not hold back the outcome: it is acknowledged either way, and only the link is lost.
    private suspend fun link(payment: PaymentEntry?, attempt: PaykitMethodAttempt?) {
        val activity = attempt?.let(::activityOf) ?: return
        val publicKey = payment?.payee?.let(PubkyPublicKeyFormat::fromBytes) ?: return
        runSuspendCatching { linkContact(publicKey, activity) }.onFailure {
            Logger.warn("Failed to link a Paykit payment to its contact", it, context = TAG)
        }
    }

    // A note too long for the invoice's description reaches the payer only with the request.
    private suspend fun addNote(payment: PaymentEntry?, attempt: PaykitMethodAttempt?) {
        val paymentHash = attempt?.takeIf { it.rail == PaykitMethodAttempt.Rail.LIGHTNING }?.paymentHash ?: return
        payment ?: return
        runSuspendCatching {
            requestNote(payment).takeIf { it.isNotEmpty() }?.let { showNote(paymentHash, it) }
        }.onFailure {
            Logger.warn("Failed to read the note of a paid request", it, context = TAG)
        }
    }
}

/**
 * A payment that may have paid, as Paykit reported it or gave no answer for it, or that paid with its record still
 * awaiting confirmation (Paykit spec 7.2, 8.3), until a paid or failed outcome for the same attempt replaces it. Also
 * the request of one that paid, for a store that can list it as open; that one names no activity.
 */
@Serializable
data class PaykitPaymentCheck(
    val attemptId: String,
    /** The request's hash, lowercase hex. */
    val requestHash: String? = null,
    /** The wallet activity: a payment hash or a txid. */
    val activityId: String? = null,
    val usdtTransferId: String? = null,
    /** The Billing Period's start, in epoch milliseconds, for a recurring request's payment. */
    val periodStartsAt: Long? = null,
) {
    companion object {
        fun of(
            attemptId: String,
            requestHash: ByteArray?,
            periodStartsAt: ULong?,
            activity: PaykitAppOutcomeEffects.Activity?,
        ) = PaykitPaymentCheck(
            attemptId = attemptId,
            requestHash = requestHash?.toHex(),
            activityId = (activity as? PaykitAppOutcomeEffects.Activity.Wallet)?.id,
            usdtTransferId = (activity as? PaykitAppOutcomeEffects.Activity.Usdt)?.transferId,
            periodStartsAt = periodStartsAt?.toLong(),
        )
    }

    /** Whether this check is kept for [id], a payment hash, txid or USDT transfer ID. */
    fun isFor(id: String): Boolean = activityId.equals(id, ignoreCase = true) || usdtTransferId == id

    /**
     * Whether it is for a payment of [request]: of its current Billing Period, or of any when a recurring request has
     * none to pay.
     */
    fun isFor(request: PaykitIncomingRequest): Boolean = requestHash == request.id.requestHash.toHex() &&
        (periodStartsAt == null || request.period == null || request.period.startsAt.toLong() == periodStartsAt)
}

/** The payments to check, in a file next to the Paykit store so it goes with the store. */
@Singleton
class PaykitPaymentChecks internal constructor(
    private val file: PaykitJsonFile<List<PaykitPaymentCheck>>,
    private val failedAttempts: () -> Set<String> = { emptySet() },
    private val journalUpdates: () -> Flow<Any?> = { flowOf(Unit) },
) {
    companion object {
        const val FILE = "payment-checks.json"
    }

    @Inject
    constructor(store: PaykitWalletStore, requests: Lazy<PaykitWalletRequests>) : this(
        PaykitJsonFile(store.file(FILE), ListSerializer(PaykitPaymentCheck.serializer()), store = store) {
            emptyList()
        },
        failedAttempts = {
            requests.get().journal.attempts()
                .filter { it.state == PaykitMethodAttempt.State.FAILED }
                .mapTo(mutableSetOf()) { it.attemptId }
        },
        journalUpdates = { requests.get().journal.news.map { it.results }.distinctUntilChanged() },
    )

    private val lock = Any()
    private val state by lazy { MutableStateFlow(runCatching { file.load() }.getOrDefault(emptyList())) }

    /**
     * The checks that still count, read from the file on first collection and kept current by [save], [clear] and
     * journal updates.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val checks: Flow<List<PaykitPaymentCheck>> = flow {
        emitAll(
            state.flatMapLatest { saved ->
                if (saved.isEmpty()) flowOf(emptyList()) else journalUpdates().map { open(saved) }
            }.distinctUntilChanged(),
        )
    }

    /**
     * The checks that still count. Paykit never tells the end of an attempt that only an app before this one knew,
     * but the payment method can. While that can't be read, each saved check counts.
     */
    fun all(): List<PaykitPaymentCheck> = open(synchronized(lock) { file.load() })

    /** Saves [check], replacing one for its attempt. Throws when the file can't be written. */
    fun save(check: PaykitPaymentCheck) = write { checks -> checks.filter { it.attemptId != check.attemptId } + check }

    fun clear(attemptId: String) = write { checks -> checks.filter { it.attemptId != attemptId } }

    /** Reads the file again once the store it lives in was deleted, so no other wallet's checks stay on screen. */
    fun reload() = synchronized(lock) { state.update { runCatching { file.load() }.getOrDefault(emptyList()) } }

    private fun open(checks: List<PaykitPaymentCheck>): List<PaykitPaymentCheck> {
        if (checks.isEmpty()) return checks
        val failed = runCatching { failedAttempts() }.getOrNull() ?: return checks
        return checks.filter { it.attemptId !in failed }
    }

    private fun write(change: (List<PaykitPaymentCheck>) -> List<PaykitPaymentCheck>) = synchronized(lock) {
        val changed = file.update(change = change)
        state.update { changed }
    }
}

/**
 * The contact each USDT transfer paid through Paykit went to, by transfer ID: USDT transfers carry no contact. Kept by
 * the identity that paid, its public key in lowercase hex, as another one signed in to this wallet has its own
 * contacts, and next to the Paykit store, so it goes with the store.
 */
@Singleton
class PaykitUsdtContacts internal constructor(
    private val file: PaykitJsonFile<Map<String, Map<String, String>>>,
    private val identity: () -> String?,
    private val onBackupChanged: () -> Unit = {},
) {
    companion object {
        private const val FILE = "usdt-contacts.json"
        internal val serializer = MapSerializer(
            String.serializer(),
            MapSerializer(String.serializer(), String.serializer()),
        )
    }

    @Inject
    constructor(
        store: PaykitWalletStore,
        walletBackup: PaykitWalletBackupStore,
        keychain: Keychain,
        json: Json,
    ) : this(
        PaykitJsonFile(store.file(FILE), serializer, store = store) { emptyMap() },
        { KeychainPaykitEnrollmentStateStore(keychain, json).load()?.identity },
        walletBackup::onRecordsChanged,
    )

    private val lock = Any()
    private val state by lazy { MutableStateFlow(runCatching { file.load() }.getOrDefault(emptyMap())) }

    /**
     * The public key of who was paid or paid, by transfer ID, for the transfers of the identity [publicKey], read from
     * the file on first collection.
     */
    fun contacts(publicKey: Flow<String?>): Flow<Map<String, String>> =
        combine(flow { emitAll(state) }, publicKey) { contacts, key -> key?.let(::hex)?.let(contacts::get).orEmpty() }

    /** Reads the file again once the store it lives in was deleted, so no other wallet's contacts stay on screen. */
    fun reload() = synchronized(lock) { state.update { runCatching { file.load() }.getOrDefault(emptyMap()) } }

    /**
     * Keeps [publicKey] for a transfer of the identity enrolled here. Throws without one, as nothing says then whose
     * transfer it is, and when that is not [owner], who can have left this phone while the transfer was looked up.
     */
    fun set(transferId: String, publicKey: String, owner: ByteArray? = null) {
        val key = identity()?.let(::hex)?.takeIf { owner == null || it == owner.toHex() }
            ?: throw PaykitWalletClosedError()
        change { it + (key to (it[key].orEmpty() + (transferId to publicKey))) }
    }

    /** Every identity's contacts for the wallet's backup; throws when they can't be read. */
    fun backup(): Map<String, Map<String, String>> = synchronized(lock) { file.load() }

    /** Adds a backup's [contacts]. A transfer this wallet already has a contact for keeps it. */
    fun restore(contacts: Map<String, Map<String, String>>) = change { here ->
        here + contacts.filterValues { it.isNotEmpty() }.mapValues { (key, added) -> added + here[key].orEmpty() }
    }

    private fun hex(publicKey: String): String? = PubkyPublicKeyFormat.toBytes(publicKey)?.toHex()

    private fun change(
        change: (Map<String, Map<String, String>>) -> Map<String, Map<String, String>>,
    ) = synchronized(lock) {
        var isChanged = false
        val changed = file.update { contacts -> change(contacts).also { isChanged = it != contacts } }
        if (isChanged) onBackupChanged()
        state.update { changed }
    }
}
