package to.bitkit.services.paykit

import com.synonym.paykit.AcceptOptions
import com.synonym.paykit.AccountEvent
import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.NotNowKind
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestList
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PayeeActivityList
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PayeeStatus
import com.synonym.paykit.PaymentDecision
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOptions
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.PeriodView
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestList
import com.synonym.paykit.RecurringRequestStatus
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestConversion
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestDraft
import com.synonym.paykit.RequestId
import com.synonym.paykit.ShownDestination
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletReceiveReport
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletionHandler
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import to.bitkit.async.appScope
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromHex
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitRequestPrice
import to.bitkit.models.PaykitRequestPricing
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRail
import to.bitkit.repositories.PaykitReceivedPaymentContacts
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPresenter
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The user's choice for the next payment, shared by the request flows and the payment method's rails. */
@Singleton
class PaykitPaymentPlanStage @Inject constructor() {
    val plans = PaykitPaymentPlans()
}

/** The payer and payee calls the request flows make on the open Paykit wallet. */
@Suppress("TooManyFunctions", "LargeClass")
@Singleton
class PaykitWalletRequests internal constructor(
    private val wallet: () -> NativeWallet?,
    private val orders: PaykitJsonFile<List<PaykitSentRequest>>,
    val journal: PaykitMethodJournal,
    private val ledger: PaykitJsonFile<Map<String, PaykitOutcomeRank>>,
    private val walletBackup: PaykitWalletBackupStore,
    private val plans: PaykitPaymentPlans,
    private val effects: () -> PaykitOutcomeEffects?,
    private val usdtAddress: suspend () -> String,
    private val orderPayments: PaykitOrderPayments,
    private val receipts: PaykitReceipts,
    private val rails: () -> PaykitPaymentRails,
    private val ioDispatcher: CoroutineDispatcher,
    private val clock: Clock = Clock.System,
    private val canPayWithoutRequest: Boolean = PaykitFeatureFlags.canPayWithoutRequest,
    /** The user's USDT setting, which the payment method checks as a fresh USDT attempt starts. */
    val isUsdtEnabled: suspend () -> Boolean = { true },
    private val onBackupChanged: () -> Unit = {},
    private val scheduleReminders: suspend (suspend () -> List<PaykitIncomingRequest>) -> Unit = {},
    /** Which of the requests an Allowance pays, given the ones a payment was already begun for. */
    private val covered: suspend (List<PaykitIncomingRequest>, Set<String>) -> PaykitCoveredRequests =
        { _, _ -> PaykitCoveredRequests() },
    /** The user changed something in Paykit, or a payment ended, which Paykit's own store holds. */
    private val onStoreChanged: () -> Unit = {},
    /**
     * A call failed that can have left a message for a contact all the same. The feed is read again now, unless the
     * call is one that it makes again itself.
     */
    private val onMessageLeft: (readsNow: Boolean) -> Unit = {},
    /** Whether another phone goes on with the wallet, so nothing can be paid or dismissed here. */
    private val isPaused: () -> Boolean = { false },
    /** Paykit refused a payment because another phone goes on with the wallet. */
    private val onPaused: (NativeWallet) -> Unit = {},
    /** Whether the user's profile is being deleted, with the wallet, so no payment starts any more. */
    private val isDeletingProfile: () -> Boolean = { false },
    private val isExpected: suspend () -> Boolean = { false },
    /** A read of the wallet's feed is about to begin, also one that a payment by hand waits for. */
    private val onReading: suspend (NativeWallet, isAlone: () -> Boolean) -> Unit = { _, _ -> },
    /** The wallet answered a read of its feed, with its records listed, and nothing else happened with that yet. */
    private val onReadAnswered: () -> Unit = {},
    /** A read of the feed made here returned, for Paykit's own store to be backed up with where it ended. */
    private val onStoreRead: suspend (NativeWallet, WalletReceiveReport, isPaused: () -> Boolean) -> Unit =
        { _, _, _ -> },
    /** The keys of the contacts saved in the wallet. */
    private val savedContacts: suspend (NativeWallet) -> List<String> = { emptyList() },
    /** A read of the wallet's feed brought private payment lists of these contacts. */
    private val onListsReceived: (NativeWallet, Set<String>) -> Unit = { _, _ -> },
    private val isListSender: (String) -> Boolean = { false },
    /** The open [wallet] while its lists are shown and the user can act on them. */
    private val listedWallet: () -> NativeWallet? = wallet,
    /** Whether this is the open wallet, be it only for a withdrawal, or null while none is. */
    private val isOpen: (NativeWallet?) -> Boolean = { it === wallet() },
    /** Whether all records of the wallet's account were listed and reconciled since the server lost it. */
    private val isReconciledSinceLoss: (NativeWallet) -> Boolean = { false },
    private val underWay: PaykitActionsUnderWay = PaykitActionsUnderWay(),
    /** No Allowance pays the request with this key any more, also after a restart unless `canWrite` says no. */
    private val leaveToUser: (key: String, canWrite: () -> Boolean) -> Unit = { _, _ -> },
    /** The request the user declines doesn't open by itself any more, whatever comes of that. */
    private val markDeclined: suspend (PaykitIncomingRequest) -> Unit = {},
    /** Changes with each thing Paykit writes, so that one of its calls that takes long is seen to go on. */
    private val storeWrites: StateFlow<Long> = MutableStateFlow(0L),
    /** Answers from the call on whether the wallet open then still is, also when it opened again since. */
    private val openCheck: () -> () -> Boolean = { { true } },
) {
    companion object {
        private const val TAG = "PaykitWalletRequests"
        private const val NO_DESTINATION = "no_destination"
        private const val DESTINATION_CHANGED = "destination_changed"
        private const val BLOCKED = "blocked"
        private const val PRIVATE_LIST_KIND = "paykit.private_payment_list"
        private const val IN_PROGRESS = "payment_in_progress"
        private const val NO_ANSWER = "transport_no_answer"
        private const val INVOICE_PAID = "invoice_paid"
        private const val INVOICE_PENDING = "invoice_pending"

        /** Paykit's code for a call whose wait for the user's own Dispatch the app ended, before anything was made. */
        private const val WAIT_ENDED = "wait_ended"

        /** The app's own: nothing was paid, as [contactHold] has it held back. */
        private const val EARLIER_UNANSWERED = "earlier_payment_unanswered"

        /** Paykit's code for a rejection of a request already accepted, which a payment of it that failed did. */
        private const val ALREADY_ACCEPTED = "already_accepted"
        const val METHOD_JOURNAL_FILE = "method-journal.json"
        const val SENT_REQUESTS_FILE = "sent-requests.json"
        const val OUTCOMES_FILE = "outcomes.json"
        private const val SUBSCRIBED = "subscribed"

        /** The pause between two looks at whether Paykit knows how the recent payments ended. */
        private val RECENT_PAUSE = 1.seconds

        private const val CANCELLED = "cancelled"
        private const val REJECTED = "rejected"
        private const val ALREADY_PAID = "already_paid"
        private const val DEADLINE_PASSED = "deadline_passed"
        private const val PAUSED = "paused"
        private const val NOT_FOUND = "not_found"

        /** Refusals of a request that has ended, as on another device or at its payee, or that Paykit has no more. */
        private val REQUEST_ENDED = setOf(CANCELLED, REJECTED, ALREADY_PAID, DEADLINE_PASSED, NOT_FOUND)
        private const val LIMIT_REACHED = "allowance_limit"

        private const val EXECUTION_HELD = "allowance_execution_held"

        /** The payment method paid nothing, or can pay none of the payee's endpoints now. */
        private const val NOT_SUBMITTED = "method_not_submitted"

        /**
         * Refusals that say nothing of the request. A later read can lift most: the payee's payment details, or a
         * record, haven't arrived yet, or a server wasn't reached or gave no answer. A payment that may have gone out
         * is no refusal. Also while the server lost the account, which it can tell as an app that isn't current, or
         * contradicts what it showed before, and until all records are listed after it started again. What was asked
         * for before the loss Paykit never pays by itself then. A pause ends when the user goes on with the wallet
         * here.
         */
        private val WAITING = setOf(
            "waiting_for_list",
            "record_read_owed",
            "read_again",
            "client_not_now",
            "value_awaits_key",
            "records_unlisted",
            "records_not_listed",
            "scope_keys_awaited",
            "floor_unreadable",
            "identity_unavailable",
            "dispatch_unavailable",
            "homeserver",
            "transport",
            NO_ANSWER,
            "stopped",
            "alarm",
            "chain",
            "recovery_required",
            "own_recovery_required",
            "dispatch_recovery_required",
            "dispatch_not_found",
            "dispatch_stale_generation",
            "dispatch_not_current",
            "gone",
            PAUSED,
        )

        /** Refusals of the payee's details: they were replaced or withdrawn since they were looked up. */
        private val CHANGED_DETAILS = setOf("destination", DESTINATION_CHANGED)

        /** How long the payer's proof may take once the money is here, before the request is closed without it. */
        private val PROOF_WAIT = 1.hours

        // Paykit names a receipt only while this wallet confirms its payment: a restored one does once it has synced,
        // or never, so it isn't asked at each pass for good.
        private val RECEIPT_WAIT = 10.minutes

        /** Tells the payer's app, in the same words from every Bitkit, why a request that was paid is closed. */
        private const val PAID_OUTSIDE_REASON = "Paid outside Paykit"

        /**
         * How long after a cancel its payer may still pay the subscription without having heard of it: by then the last
         * payment list it got has run out. Paykit gives up on a message after as long.
         */
        private val UNHEARD_CANCEL_LIMIT = 30.days

        /** How long after the feed was read to its end a payment needs no read of its own. */
        private val FRESH_READ = 5.seconds

        /** How often a payment under an Allowance reads the feed anew, before it waits as any other request. */
        private const val MAX_AUTOMATIC_TRIES = 3

        /** How long a payment under an Allowance waits for a read of the feed to end before each further one. */
        private val NEXT_TRY_WAIT = 5.seconds

        /** How long until it is tried again to keep the warning that a payment may have gone out. */
        private val KEEP_RETRY_DELAY = 30.seconds

        /** How long until the lists are told again of a change that came while they couldn't be read. */
        private val READ_RETRY_DELAY = 30.seconds

        /** The most reads that look for the end of the feed in one go. */
        private const val MAX_FEED_READS = 20

        /** How long before a payment further reads may still begin, while more of the feed waits. */
        private val CATCH_UP = 20.seconds

        /**
         * How long the user waits for Paykit's server before a payment while nothing comes from it. Shorter than Paykit
         * itself waits for any answer, 10 seconds or more, after which it may write that none came.
         */
        private val ANSWER_WAIT = 9.seconds

        private val ENDED = setOf(
            OneTimeRequestStatus.CANCELLED,
            OneTimeRequestStatus.REJECTED,
            OneTimeRequestStatus.PAID,
        )

        /** A received request that nothing has answered or paid. */
        private val UNANSWERED =
            setOf(OneTimeRequestStatus.OPEN, OneTimeRequestStatus.HELD, OneTimeRequestStatus.EXPIRED)
        private val UNANSWERED_RECURRING =
            setOf(RecurringRequestStatus.OPEN, RecurringRequestStatus.HELD, RecurringRequestStatus.EXPIRED)

        /** A subscription that is over: none of its Billing Periods is paid any more. */
        private val STOPPED = setOf(RecurringRequestStatus.CANCELLED, RecurringRequestStatus.REJECTED)

        /** Refusals of a send that say the contact takes no request from this identity; nothing went out. */
        private val RECIPIENT_REFUSALS =
            setOf("dispatch_not_admitted", "dispatch_quota_connect_requests", "counterparty_blocked")

        /** Paykit's code for a send it can't tell the end of: the request may still go out. */
        private const val MAYBE_SENT = "maybe_sent"

        private const val MAYBE_CREDITED = "maybe_credited"

        /** Paykit's codes for a credit it can't tell to be safe, which only a shop operator should confirm. */
        private val UNCONFIRMED_CREDIT_CODES = setOf(MAYBE_CREDITED, "settlement_bucket_full")

        fun status(status: PayeeStatus, current: PaykitSentRequest.Status): PaykitSentRequest.Status {
            // Paid stays paid: a request paid without a proof is cancelled at the payer, which undoes no payment.
            if (current == PaykitSentRequest.Status.PAID) return current
            return when (status) {
                // This wallet's own record reads requested whatever became of the message, so it undoes neither.
                PayeeStatus.REQUESTED -> when (current) {
                    PaykitSentRequest.Status.CANCELLED, PaykitSentRequest.Status.FAILED -> current
                    else -> PaykitSentRequest.Status.REQUESTED
                }

                PayeeStatus.ACCEPTED -> PaykitSentRequest.Status.ACCEPTED
                PayeeStatus.REJECTED -> PaykitSentRequest.Status.DECLINED
                PayeeStatus.CANCELLED -> PaykitSentRequest.Status.CANCELLED
                PayeeStatus.PROOF_RECEIVED -> PaykitSentRequest.Status.PROOF_RECEIVED
                PayeeStatus.RECEIPTED -> PaykitSentRequest.Status.PAID
                PayeeStatus.OTHER -> current
            }
        }

        /**
         * Where [order] stands by its [record]. A subscription stays accepted while its periods are paid, until either
         * side ends it; a cancel of this wallet's stands until the payer's app answers it.
         */
        fun status(record: PayeeRequest, order: PaykitSentRequest): PaykitSentRequest.Status {
            if (order.frequency == null) return status(record.status, order.status)
            val isCancelledHere = order.status == PaykitSentRequest.Status.CANCELLED
            if (record.status == PayeeStatus.ACCEPTED && isCancelledHere) return order.status
            return status(record.status, order.status)
        }

        /** A request asks the payer once their inbox took it; until then Paykit holds it and tries again. */
        fun status(delivery: MessageDelivery?): PaykitSentRequest.Status = when (delivery) {
            is MessageDelivery.Accepted -> PaykitSentRequest.Status.REQUESTED
            is MessageDelivery.Failed -> PaykitSentRequest.Status.FAILED
            else -> PaykitSentRequest.Status.SENDING
        }
    }

    @Inject
    constructor(
        store: PaykitWalletStore,
        walletService: Lazy<PaykitWalletService>,
        pubkyRepo: Lazy<PubkyRepo>,
        stage: PaykitPaymentPlanStage,
        effects: Lazy<PaykitAppOutcomeEffects>,
        rails: Lazy<PaykitLivePaymentRails>,
        usdtRail: Lazy<PaykitUsdtLiveRail>,
        activityRepo: Lazy<ActivityRepo>,
        receipts: PaykitReceipts,
        usdtPreferences: Lazy<UsdtPreferencesRepo>,
        walletBackup: PaykitWalletBackupStore,
        reminders: Lazy<PaykitSubscriptionReminders>,
        automaticPayments: Lazy<PaykitAutomaticPayments>,
        storeBackups: PaykitStoreBackups,
        contactLists: Lazy<PaykitContactLists>,
        requestPresenter: Lazy<PaymentRequestPresenter>,
        underWay: PaykitActionsUnderWay,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        wallet = { walletService.get().nativeWallet },
        orders = PaykitJsonFile(
            store.file(SENT_REQUESTS_FILE),
            ListSerializer(PaykitSentRequest.serializer()),
            store = store,
            canWrite = { walletService.get().nativeWallet != null },
        ) { emptyList() },
        journal = PaykitMethodJournal(
            PaykitJsonFile(
                store.file(METHOD_JOURNAL_FILE),
                ListSerializer(PaykitMethodAttempt.serializer()),
                store = store,
                canWrite = { walletService.get().nativeWallet != null },
            ) { emptyList() },
        ),
        ledger = PaykitJsonFile(
            store.file(OUTCOMES_FILE),
            MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
            store = store,
            canWrite = { walletService.get().nativeWallet != null },
        ) { emptyMap() },
        walletBackup = walletBackup,
        plans = stage.plans,
        effects = { effects.get() },
        usdtAddress = { usdtRail.get().ownAddress() },
        orderPayments = PaykitOrderPayments(
            rails = { rails.get() },
            paymentsVersion = { activityRepo.get().activitiesChanged.value },
        ),
        receipts = receipts,
        rails = { rails.get() },
        ioDispatcher = ioDispatcher,
        isUsdtEnabled = { usdtPreferences.get().enabled.first() },
        onBackupChanged = walletBackup::onRecordsChanged,
        scheduleReminders = { reminders.get().reschedule(it) },
        covered = { incoming, tried -> automaticPayments.get().covered(incoming, tried) },
        onStoreChanged = { walletService.get().onStoreChanged() },
        onMessageLeft = { walletService.get().onMessageLeft(it) },
        isPaused = { walletService.get().isPaused.value },
        onPaused = { walletService.get().onPaused(it) },
        isDeletingProfile = { pubkyRepo.get().isDeletingProfile() },
        isExpected = { walletService.get().isWalletExpected() },
        onReading = { wallet, isAlone -> automaticPayments.get().onReading(wallet, isAlone) },
        onReadAnswered = { automaticPayments.get().onRead() },
        onStoreRead = storeBackups::onRead,
        savedContacts = { contactLists.get().contacts(it) },
        onListsReceived = { wallet, senders -> contactLists.get().listsReceived(wallet, senders) },
        isListSender = { contactLists.get().hasSentList(it) },
        listedWallet = { walletService.get().listedWallet },
        isOpen = { walletService.get().isOpen(it) },
        isReconciledSinceLoss = { walletService.get().isReconciledSinceLoss(it) },
        underWay = underWay,
        leaveToUser = { key, canWrite -> automaticPayments.get().leaveToUser(key, canWrite) },
        markDeclined = { requestPresenter.get().markDeclined(it) },
        storeWrites = store.writes,
        openCheck = { walletService.get().openCheck() },
    )

    /** Whether another phone goes on with the wallet: its requests are shown here, and wait for no answer. */
    val isWalletPaused: Boolean get() = isPaused()

    /**
     * Answers from now on whether the wallet whose lists are read now is still open, and is still the same one: nothing
     * tells of the end of a request once it closed. One that is closing already counts as open until it closed.
     */
    fun walletCheck(): () -> Boolean {
        val store = storeVersion.value
        val isOpen = openCheck()
        val listed = listedWallet()
        return { listed != null && listedWallet() === listed && storeVersion.value == store && isOpen() }
    }

    /** Whether a wallet that is closed now still opens for the signed-in identity, so that its lists are to come. */
    suspend fun isWalletExpected(): Boolean = isExpected()

    private val scope = appScope(ioDispatcher, TAG)
    private val incomingExpiry = TimedReload()
    private val dueChange = TimedReload()
    private val sentExpiry = TimedReload()
    private val askedReload = TimedReload()
    private val readRetry = ReadRetry()
    private val ordersLock = Any()

    // The orders a send is under way for, by ID, which decides them itself.
    private val sendsInFlight = mutableSetOf<String>()

    @Volatile
    private var lastRead: FeedRead? = null

    // How many reads of the feed failed. What came before one can miss a cancellation.
    private val failedReads = AtomicLong()

    // How many [onReturn] there had been when the last read of the feed began.
    @Volatile
    private var returnsAtRead = 0L

    private val readToPayLock = Any()
    private var readToPay: ReadToPay? = null

    private val _receivedLists = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** How many private payment lists each contact sent since the app started. */
    val receivedLists = _receivedLists.asStateFlow()

    private val _identityUpdates = MutableStateFlow(0L)

    /**
     * How many reads brought a newer version of the identity's document since the app started. Another app or device
     * may sign for the identity since then.
     */
    val identityUpdates = _identityUpdates.asStateFlow()

    /** Whether [publicKey] ever sent this wallet a private payment list, which may be used up or expired by now. */
    suspend fun hasSentList(publicKey: String): Boolean = withContext(ioDispatcher) {
        PubkyPublicKeyFormat.canonicalizedStored(publicKey)?.let(isListSender) ?: false
    }

    @Volatile
    private var behind: NativeWallet? = null

    /** Whether the last read of [wallet] left more of the feed or of its records, or stopped at an event. */
    private fun isBehind(wallet: NativeWallet): Boolean = behind === wallet

    private data class WholeRead(val wallet: NativeWallet, val number: Long)

    // The last read that brought all its wallet did itself.
    @Volatile
    private var wholeRead: WholeRead? = null

    // How many reads had begun by the end of the last proposal that Paykit may not list, see [onProposalUnlisted].
    @Volatile
    private var readsAtProposal = 0L

    // The reads of the feed. One is under way from what is looked at before it until it is over.
    private data class FeedReads(val begun: Long = 0, val underWay: Int = 0)

    private val reads = MutableStateFlow(FeedReads())

    // Whether a payment under an Allowance was put off for the reads under way.
    private val isPutOff = AtomicBoolean()

    private val _putOffEnds = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Emits once the reads of the feed ended that a payment under an Allowance waited no longer for. Not each of them
     * tells the automatic payments of its end by itself.
     */
    val putOffEnds: SharedFlow<Unit> = _putOffEnds.asSharedFlow()

    private fun putOffForReads() {
        isPutOff.set(true)
        // They can have ended just now.
        endPutOff()
    }

    private fun endPutOff() {
        if (reads.value.underWay == 0 && isPutOff.getAndSet(false)) _putOffEnds.tryEmit(Unit)
    }

    @Volatile
    private var blockedAtRead: BlockList? = null

    // Read once for the many payments a wallet sync goes through, until the orders change or their file is deleted.
    private var receivedContacts: PaykitReceivedPaymentContacts? = null

    // The requests that the identity's connected services sent, as last read, and what each asks for and where.
    private var serviceRecords: List<PayeeRequest> = emptyList()
    private var serviceRequests: List<PaykitSentRequest> = emptyList()
    private val outcomesMutex = Mutex()

    /** The payments Paykit began and hasn't answered yet. */
    private val unanswered = CopyOnWriteArrayList<UnansweredPayment>()

    /** The payment of each attempt that Paykit is about to credit, until [keepChecked]. */
    private val verifiedPayments = ConcurrentHashMap<String, VerifiedPayment>()

    /** The USDT transfer that the proof of each attempt names, credited or not, until [keepChecked]. */
    private val usdtTransfers = ConcurrentHashMap<String, PaykitUsdtReceived>()

    // When each receipt was first asked for again, by the record it is in.
    private val receiptsAskedAtMs = ConcurrentHashMap<String, Long>()

    // The records Paykit couldn't say whether to credit, each as it read then, with the wallet that was asked.
    private val unconfirmedCredits = ConcurrentHashMap<String, UnconfirmedCredit>()

    // The same for those Paykit credited nothing for, which every read asks for again.
    private val uncredited = ConcurrentHashMap<String, UnconfirmedCredit>()

    // Only what was answered since the wallet last reconciled counts.
    private val reconciliations = MutableStateFlow(0)

    // Conflated: a signal sent while one waits for a collector busy reloading is folded into it, never lost.
    private val _changes = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits when a request or a payment changed, so screens that show them reload. */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    private val awaited = PaykitAwaitedPayments(scope)

    // Nobody waits for a payment under an Allowance.
    private val automaticScreen = object : PaykitPaymentScreen {
        override fun isShown() = false
        override fun onBegan(attemptId: String) = awaited.onBeganInPass()
    }

    // Moves on with everything that can change what the wallet lists.
    private val news = AtomicLong()

    // The wallet goes through all its requests for either list, so it is asked for both at once.
    private val requestsRead =
        PaykitSharedRead(scope, news::get, clock::nowMs, awaited) {
            it.requestLists().also { lists -> noteListed(lists.oneTime.complete && lists.recurring.complete) }
        }
    private val oneTimeRead: PaykitSharedRead<OneTimeRequestList> = requestsRead.part(
        expiriesMs = { list -> list.entries.filter(::isUnanswered).mapNotNull { it.payableUntilMs } },
    ) { it.oneTime }
    private val recurringRead: PaykitSharedRead<RecurringRequestList> = requestsRead.part(
        expiriesMs = { list -> list.entries.filter(::isUnanswered).mapNotNull { it.proposalExpiresAtMs?.toLong() } },
    ) { it.recurring }
    private val paymentsRead = PaykitSharedRead(scope, news::get, clock::nowMs, awaited) { it.payments() }
    private val blockedRead = PaykitSharedRead(scope, news::get, clock::nowMs, awaited) { blockedPeers(it) }
    private val activityRead =
        PaykitSharedRead(scope, news::get, clock::nowMs, awaited) {
            it.payeeActivity().also { list -> noteListed(list.complete) }
        }

    // Whether a list read since the last news wasn't complete. The read of the feed that completes it brings no event.
    private val hasIncomplete = AtomicBoolean()

    private fun noteListed(isComplete: Boolean) {
        if (!isComplete) hasIncomplete.set(true)
    }

    private val listedRequests =
        PaykitLastListed<OneTimeRequest>(clock::nowMs, ::isUnanswered) { PaykitIncomingRequest.key(it.id) }
    private val listedRecurring =
        PaykitLastListed<RecurringRequest>(clock::nowMs, ::isUnanswered) { PaykitIncomingRequest.key(it.id) }
    private val listedActivity =
        PaykitLastListed<PayeeRequest>(clock::nowMs, { it.status == PayeeStatus.REQUESTED }) {
            it.requestHash?.toHex().orEmpty()
        }

    private fun isUnanswered(request: OneTimeRequest): Boolean =
        request.status in UNANSWERED && request.receipt == null

    private fun isUnanswered(request: RecurringRequest): Boolean =
        request.status in UNANSWERED_RECURRING && !PaykitIncomingRequest.isSubscribed(request)

    // The requests and periods that a wallet said are in doubt only since the server lost the account. Each read of the
    // feed begins it anew.
    private val beforeLoss = AtomicReference(BeforeLoss(wallet = null))

    // The wallet whose last update of its older payments loaded none of those still missing.
    private val stalledHistory = AtomicReference<NativeWallet?>()

    private val _storeVersion = MutableStateFlow(0L)

    /** Moves on once the store or its identity is another one, so no list read before counts any more. */
    val storeVersion: StateFlow<Long> = _storeVersion.asStateFlow()

    private val lastRecurring = LastRead<PaykitRecurringRead>()
    private val lastBlocked = LastRead<Set<String>>()
    private val lastAnswers = LastRead<SentAnswers>()

    /** What a read gave last, however old, null once the store is another one. */
    private inner class LastRead<T : Any> {
        @Volatile
        private var last: Pair<Long, T>? = null

        val value: T? get() = last?.takeIf { (store, _) -> store == _storeVersion.value }?.second

        suspend fun keep(read: suspend () -> T): T {
            val store = _storeVersion.value
            return read().also { last = store to it }
        }
    }

    private val _paying = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The incoming requests and Billing Periods being paid now, by key. Paykit can take a minute to list its requests
     * while a payment is under way, so until then only this says which one it pays.
     */
    val paying: StateFlow<Set<String>> = _paying.asStateFlow()

    private val _dismissed = MutableStateFlow<List<String>>(emptyList())

    /**
     * The keys of what the user dismissed in this store since the app started, in order, so every screen takes it off
     * at once. What was read before one was added can still list it as open.
     */
    val dismissed: StateFlow<List<String>> = _dismissed.asStateFlow()

    // One payment holds a key at a time, the user's or one under an Allowance, and only that one lets go of it.
    private val payingLock = Any()
    private val payingAutomatically = mutableSetOf<String>()
    private val neverMade = mutableSetOf<String>()

    /**
     * Whether the last payment for [key] ended before Paykit was told to make it or began to, so it changed nothing,
     * and none before it may have gone out.
     */
    fun wasNeverMade(key: String): Boolean =
        synchronized(payingLock) { key in neverMade } && synchronized(sentOutLock) { key !in sentOut }

    private fun noteNeverMade(key: String) = synchronized(payingLock) { neverMade += key }

    /** Whether the payment of [paying] under way for [key] is one under an Allowance. */
    fun isPayingAutomatically(key: String): Boolean = synchronized(payingLock) { key in payingAutomatically }

    private fun take(key: String, isAutomatic: Boolean): Boolean = synchronized(payingLock) {
        if (key in _paying.value) return@synchronized false
        neverMade -= key
        if (isAutomatic) payingAutomatically += key
        _paying.update { it + key }
        true
    }

    private fun release(key: String) {
        synchronized(payingLock) {
            payingAutomatically -= key
            _paying.update { it - key }
        }
        notifyChanged()
    }

    // Held only to count, or to begin a close, never while either goes on.
    private val callsLock = Any()
    private var unansweredCalls = 0
    private var callsEnded: CompletableDeferred<Unit>? = null

    /**
     * Whether a payment made here has no answer from Paykit yet, by hand or under an Allowance. One it answered that
     * isn't confirmed yet doesn't count.
     */
    val hasUnansweredPayment: Boolean get() = synchronized(callsLock) { unansweredCalls > 0 }

    /**
     * Runs [beginClose] unless a payment has no answer yet, and answers whether it ran. No payment starts to count
     * meanwhile, so one that counts later finds its wallet closing and moves no money. [beginClose] only notes that.
     */
    fun closeUnlessPaying(beginClose: () -> Unit): Boolean = synchronized(callsLock) {
        if (unansweredCalls > 0) return@synchronized false
        beginClose()
        true
    }

    // A payment counts before [pay] asks whether the profile is being deleted, and a deletion begins before it asks for
    // the payments, so one of the two always sees the other.
    private suspend fun <T> counted(pay: suspend () -> T): T {
        synchronized(callsLock) { unansweredCalls++ }
        return try {
            pay()
        } finally {
            val ended = synchronized(callsLock) {
                unansweredCalls--
                if (unansweredCalls == 0) callsEnded.also { callsEnded = null } else null
            }
            ended?.complete(Unit)
        }
    }

    /** Waits until no screen waits for a payment by hand, for what asks the wallet and can as well come after it. */
    suspend fun awaitPaymentsByHand() = awaited.awaitNoneByHand()

    /** Returns once no request is open to pay and nobody waits for a payment by hand. */
    suspend fun awaitNothingToPay() = awaited.awaitNoneByHandOrOpen()

    /** Whether an Allowance is about to pay, so that what asks the wallet and can as well come after it waits. */
    val isAutomaticPaymentFirst: Boolean get() = awaited.isAutomaticFirst

    /** Notice checks yield to the same screens as lists, including a payment that has yet to reach Paykit. */
    internal val paymentHasPriority: Boolean
        get() = hasUnansweredPayment || paymentNews.value.isPaying || paying.value.isNotEmpty() ||
            !awaited.mayRead(PaykitWaitingRead(isForReminders = false), isFirst = false)

    /** Wait off the payment path. The notice checks priority again before asking the wallet. */
    internal suspend fun awaitNoticeTurn() {
        awaitNothingToPay()
        awaited.awaitCurrentAutomatic()
        val end = synchronized(callsLock) {
            if (unansweredCalls == 0) null else callsEnded ?: CompletableDeferred<Unit>().also { callsEnded = it }
        }
        end?.await()
        paying.first { it.isEmpty() }
        paymentNews.first { !it.isPaying }
    }

    /** Waits until no Allowance is about to pay, but not for long, for what nobody asked for just now. */
    suspend fun awaitAutomaticPayment() = awaited.awaitNoAutomatic()

    /** A request may just have arrived that an Allowance pays, see [PaykitAwaitedPayments.expectAutomatic]. */
    fun expectAutomaticPayment() = awaited.expectAutomatic()

    /** Goes on expecting it only if an Allowance [canPay] something now. */
    suspend fun checkExpectedPayment(canPay: suspend () -> Boolean) = awaited.checkExpected(canPay)

    /** Has nothing wait for a payment under an Allowance any more. */
    fun endAutomaticPayment() = awaited.endAutomatic()

    // What the user just did goes out without waiting for a payment under an Allowance.
    private fun onChangedByUser() {
        endAutomaticPayment()
        onStoreChanged()
    }

    /** Runs a [pass] of the automatic payments, see [PaykitAwaitedPayments.duringPass]. */
    suspend fun duringAutomaticPass(pass: suspend () -> Unit) = awaited.duringPass(pass)

    /** The pass found something an Allowance can pay now, see [PaykitAwaitedPayments.expectInPass]. */
    fun expectPaymentInPass() = awaited.expectInPass()

    /** Whether the pass has more to pay after its next payment, see [PaykitAwaitedPayments.onBeganInPass]. */
    fun noteMoreInPass(hasMore: () -> Boolean) = awaited.noteMoreInPass(hasMore)

    /**
     * Has the lists wait, see [readingForList], for a request or Billing Period just opened to pay, while the app is
     * [onScreen] and until [screen] no longer [isShown] it.
     */
    suspend fun whileOpen(screen: StateFlow<*>, onScreen: Flow<Boolean>, isShown: () -> Boolean) =
        awaited.whileOpen(screen, onScreen, isShown)

    private fun requireProfileStays(onRefused: () -> Unit = {}) {
        if (!isDeletingProfile()) return
        onRefused()
        throw PaykitWalletClosedError()
    }

    // The requests and periods the user began to pay since the app started, by key.
    private val answeredByHand = MutableStateFlow(emptySet<String>())

    // The requests the user ended whose end Paykit kept, by key, and the orders whose cancel it kept, by ID. Their
    // records don't say so before a whole read of the feed that began after it.
    private val keptEndsLock = Any()
    private var keptEnds = emptySet<String>()
    private var keptCancels = emptySet<String>()

    // The requests whose end was sent or refused for good since, by key, each with the news as of then, until their
    // record is read again.
    private var sentEnds = emptyMap<String, Long>()

    // The requests and periods a payment went out for, or may have, by key: Paykit can still read one open then. A
    // failed attempt takes its request out again, also when the feed brings the failure before the pay call returns.
    private val sentOutLock = Any()
    private val sentOut = mutableSetOf<String>()
    private val failedAttempts = mutableSetOf<String>()

    // What each attempt of [sentOut] pays, by attempt ID, as Paykit may not list its payment any more once it failed.
    private val sentOutByAttempt = mutableMapOf<String, String>()

    // The requests of payments that go out again, gone once their payment dropped them.
    private val paidAgain = Collections.newSetFromMap(WeakHashMap<PaykitReviewedRequest, Boolean>())

    // region Payer

    /**
     * The one-time requests this identity received, as [receivedRequests] tells them, with how each was paid. One an
     * Allowance pays now is being paid from the start until its payment ended, as the user has nothing to decide; one
     * it can't pay yet stays payable meanwhile.
     */
    suspend fun incomingRequests(): List<PaykitIncomingRequest> = incomingRead().requests

    /** What [incomingRequests] gives, with what that same read could open. */
    suspend fun incomingRead(): PaykitReceivedRead = withContext(ioDispatcher) {
        lateinit var read: PaykitReceivedRead
        val received = withRails { receivedRead().also { read = it }.requests }
        val requests = runSuspendCatching { withAutomaticPayments(received) }.getOrElse {
            Logger.warn("Failed to read which requests are paid automatically", it, context = TAG)
            received
        }
        PaykitReceivedRead(requests, read.hasAll, read.listed, read.blocked)
    }

    private suspend fun withAutomaticPayments(requests: List<PaykitIncomingRequest>): List<PaykitIncomingRequest> {
        val covered = covered(requests, triedRequests())
        val begun = journal.attempts()
            .filter { it.allowance != null && it.state != PaykitMethodAttempt.State.FAILED }
            .mapNotNull { it.paysFor }.toSet()
        return requests.map {
            val isBegun = it.status == PaykitIncomingRequest.Status.BEING_PAID &&
                (it.key in begun || isPayingAutomatically(it.key))
            when {
                isBegun || it.key in covered.waiting -> it.copy(awaitsAutomaticPayment = true)
                it.key in covered.beingPaid ->
                    it.copy(status = PaykitIncomingRequest.Status.BEING_PAID, awaitsAutomaticPayment = true)

                else -> it
            }
        }
    }

    // Only the icon of a paid request needs how it was paid, so whoever decides something by the requests doesn't ask.
    private suspend fun withRails(read: suspend () -> List<PaykitIncomingRequest>): List<PaykitIncomingRequest> {
        if (isWithoutPaidWith()) return read()
        // Before the requests, as each call may wait for the wallet, and one that Paykit says is paid is shown at once.
        val rails = readPaymentRails(openWallet())
        return read().map {
            if (it.status == PaykitIncomingRequest.Status.PAID) it.copy(paidWith = rails[it.key]) else it
        }
    }

    /** The one-time requests [payee] made so far. */
    suspend fun requestsOf(payee: String): List<PaykitIncomingRequest> =
        receivedRequests(isShared = false).filter { PubkyPublicKeyFormat.matches(it.payee, payee) }

    /**
     * The one-time requests, without the open, held and ended ones of payees this identity blocked, as on Bitkit 3.2,
     * and without how they were paid, which only [incomingRequests] tells.
     * One being paid, or that a payment may have gone out for, reads as being paid. An Allowance that starts asks the
     * wallet itself, not [isShared]: what a feed read still under way has brought counts for it too. So does an
     * automatic payment just before it, for its request alone, see [receivedRequest].
     */
    suspend fun receivedRequests(isShared: Boolean = true): List<PaykitIncomingRequest> =
        receivedRead(isShared).requests

    /** What [receivedRequests] gives, with whether that same read could open every record. */
    suspend fun receivedRead(isShared: Boolean = true): PaykitReceivedRead = incomingExpiry.reading {
        val nowMs = clock.nowMs()
        val wallet = openWallet()
        var hasAll = false
        var listed = emptySet<String>()
        var blockedKeys = emptySet<String>()
        val requests = readReceived(wallet, nowMs) { blocked ->
            val read = if (isShared) {
                oneTimeRead.timed(wallet)
            } else {
                PaykitSharedRead.Timed(wallet.requests(), readTimeMs(nowMs, clock.nowMs()))
            }
            read.also {
                hasAll = it.value.whole(wallet).leftOut == 0uL && !isWalletPaused
                listed = listedNow(it.value.entries.map(OneTimeRequest::id))
                if (!isWalletPaused) {
                    blockedKeys = it.value.entries.blockedKeys { payee ->
                        blocked.isNotEmpty() && payee.toHex() in blocked
                    }
                }
            }
        }
        // One being paid is open again when its payment is never made, and the wallet may not list it anew by then.
        val open = requests.filter { it.isOpen || it.statusBeforePayment != null }
        incomingExpiry.schedule(open.mapNotNull { it.expiresAtMs }, minOf(nowMs, clock.nowMs()))
        PaykitReceivedRead(requests, hasAll, listed, blockedKeys)
    }

    // While another phone goes on with the wallet, what is read here says nothing of now.
    private fun listedNow(ids: List<RequestId>): Set<String> =
        if (isWalletPaused) emptySet() else ids.map { PaykitIncomingRequest.key(it) }.toSet()

    /**
     * The one-time requests as [receivedRequests] tells them, with how each was paid, also while the list isn't
     * complete. It is only for showing them: a record still to come may say that one was paid or ended, so no other one
     * expires meanwhile.
     */
    suspend fun receivedSoFar(): List<PaykitIncomingRequest> = withContext(ioDispatcher) {
        val wallet = openWallet()
        withRails { readReceived(wallet, clock.nowMs()) { oneTimeRead.timed(wallet) } }
    }

    /**
     * The one-time request [id] as [receivedRequests] tells it, or null when Paykit can't open it now: that says
     * nothing of what became of it. It is asked of the wallet itself, without the other requests, and fails as well
     * while some can be missing.
     */
    suspend fun receivedRequest(id: RequestId): PaykitIncomingRequest? = receivedRequestRead(id).requests.singleOrNull()

    /** The same single-request read, retaining a block for a notice posted while the contact was being blocked. */
    internal suspend fun receivedRequestRead(id: RequestId): PaykitReceivedRead = incomingExpiry.reading {
        val startedAtMs = clock.nowMs()
        val wallet = openWallet()
        val blocked = blockedRead.of(wallet)
        val askedAt = news.get()
        val request = wallet.requestOrNull(id) ?: return@reading PaykitReceivedRead(emptyList(), hasAll = false)
        val read = PaykitLastListed.Read(listOf(request), readAtMs = emptyMap(), unread = emptySet())
        val received = asReceived(read, isWhole = true, askedAt, minOf(startedAtMs, clock.nowMs()), blocked, wallet)
        val blockedKeys = if (isWalletPaused) {
            emptySet()
        } else {
            read.entries.blockedKeys { blocked.isNotEmpty() && it.toHex() in blocked }
        }
        PaykitReceivedRead(received, hasAll = false, listed = listedNow(listOf(id)), blocked = blockedKeys)
    }

    // Null when Paykit can't open it now. It looks itself whether records can be missing, and fails then as a whole
    // list does.
    private suspend fun NativeWallet.requestOrNull(id: RequestId): OneTimeRequest? =
        runSuspendCatching { request(id) }.getOrElse {
            when (refusalCode(it)) {
                NOT_FOUND -> null
                PAUSED -> throw PaykitRequestsError.WalletPaused()
                else -> throw it
            }
        }

    // What the wallet has of a request that is about to be paid. Paykit refuses to tell one while records can be
    // missing, which can be over by the time it is asked to pay, so what it lists of it by then counts.
    private suspend fun NativeWallet.requestToPay(id: RequestId): OneTimeRequest? =
        runSuspendCatching { requestOrNull(id) }.getOrElse {
            if (!it.isListIncomplete()) throw it
            val key = PaykitIncomingRequest.key(id)
            oneTimeRead.of(this).entries.firstOrNull { listed -> PaykitIncomingRequest.key(listed.id) == key }
        }

    private suspend fun readReceived(
        wallet: NativeWallet,
        startedAtMs: Long,
        read: suspend (Set<String>) -> PaykitSharedRead.Timed<OneTimeRequestList>,
    ): List<PaykitIncomingRequest> {
        // Before the requests, as each call may wait for the wallet, and one that Paykit says is paid is shown at once.
        val blocked = blockedRead.of(wallet)
        val askedAt = news.get()
        val listRead = read(blocked)
        // The clock can be set back during the read. One that expires during it is read again.
        val nowMs = minOf(startedAtMs, clock.nowMs())
        val list = listRead.value
        val listed = listedRequests.complete(list.entries, list.complete, list.leftOut, wallet, listRead.atMs)
        // Before anything that can be cancelled: the copies kept above are of this read, too.
        if (list.complete) forgetSentEnds(list.entries.map { PaykitIncomingRequest.key(it.id) }, askedAt)
        return asReceived(listed, list.complete, askedAt, nowMs, blocked, wallet)
    }

    /**
     * What the user and the Allowances go by of the requests [listed], as Paykit told them for who asked as of the news
     * [askedAt]: without those of [blocked] payees that ask for nothing any more. [isWhole] says that no record can be
     * missing.
     */
    private suspend fun asReceived(
        listed: PaykitLastListed.Read<OneTimeRequest>,
        isWhole: Boolean,
        askedAt: Long,
        nowMs: Long,
        blocked: Set<String>,
        wallet: NativeWallet,
    ): List<PaykitIncomingRequest> {
        val beingPaid = synchronized(sentOutLock) { sentOut + _paying.value }
        val read = listed.entries.map { PaykitIncomingRequest.key(it.id) } - listed.unread
        val ended = shownEnded(read.takeIf { isWhole }, askedAt)
        val received = listed.entries.filter { it.status != OneTimeRequestStatus.BLOCKED }.mapNotNull { request ->
            PubkyPublicKeyFormat.fromBytes(request.id.payee)?.let {
                val key = PaykitIncomingRequest.key(request.id)
                val isUnread = key in listed.unread
                val isBeingPaid = key in beingPaid
                // One that may be behind expires only once it is read again, as its record may say that it was paid.
                if (isUnread || !isWhole) {
                    val readAtMs = listed.readAtMs.getValue(key)
                    PaykitIncomingRequest.from(request, it, readAtMs, isBeingPaid).behind(readAtMs, isWhole)
                } else {
                    PaykitIncomingRequest.from(request, it, nowMs, isBeingPaid)
                }.copy(isUnread = isWalletPaused || isUnread)
            }
        }
        val inDoubt = inDoubtSinceLoss(received.filterNot { it.id.payee.toHex() in blocked }, wallet)
        return received.map {
            val request = if (it.key in inDoubt) it.beforeLoss(nowMs, isBeingPaid = it.key in beingPaid) else it
            // Only now, as one from before the loss wasn't open until here.
            if (it.key in ended) request.declined() else request
        }.filterNot {
            // Paykit doesn't mark what a restore holds as blocked.
            (it.isOver || it.status == PaykitIncomingRequest.Status.HELD) && it.id.payee.toHex() in blocked
        }
    }

    /**
     * The recurring requests contacts sent this identity, with each period due since the user subscribed. Those of a
     * payee it blocked are left out, as on Bitkit 3.2, unless a payment of a period may have gone out.
     */
    suspend fun recurringRequests(): List<PaykitIncomingRequest> = recurringForLists().requests

    /** What [recurringRequests] gives, with when that was read. */
    suspend fun recurringForLists(): PaykitRecurringRead = lastRecurring.keep {
        val read = dueChange.reading(::readRecurringRequests)
        // A screen shows the kept one, so one read without the ways its periods were paid keeps those known before.
        if (isWithoutPaidWith()) read.withPaidWaysOf(lastRecurring.value) else read
    }

    /** The proposed subscriptions the open wallet has right now, for a look that shows nothing. */
    suspend fun listedProposals(): PaykitListedProposals = withContext(ioDispatcher) {
        val wallet = openWallet()
        val list = recurringRead.timed(wallet, sinceMs = clock.nowMs()).value.whole(wallet)
        val blocked = blockedRead.of(wallet)
        val nowMs = clock.nowMs()
        val requests = list.entries.filterNot { isBlocked(it, blocked) }.mapNotNull { request ->
            PubkyPublicKeyFormat.fromBytes(request.id.payee)?.let { PaykitIncomingRequest.from(request, it, nowMs) }
        }
        PaykitListedProposals(
            entries = requests.toProposals(clock.now()),
            isWhole = list.leftOut == 0uL,
            listed = list.entries.map { PaykitIncomingRequest.key(it.id) }.toSet(),
        )
    }

    private suspend fun readRecurringRequests(): PaykitRecurringRead {
        val wallet = openWallet()
        val askedAt = news.get()
        val read = recurringRead.timed(wallet)
        read.value.whole(wallet)
        val nowMs = clock.nowMs()
        val requests = recurringOf(read, wallet, askedAt, nowMs)
        val expiriesMs = requests.flatMap { it.duePayments() }.mapNotNull { it.expiresAtMs }
        // A proposal shows as expired only once it was read since, which is due now where this read was before that.
        val proposalExpiriesMs = requests.filter { !it.isSubscribed && !it.isOver }.mapNotNull { it.expiresAtMs }
            .filter { it > read.atMs }.map { it.coerceAtLeast(nowMs + 1) }
        val startsMs = requests.mapNotNull { nextStartMs(it, nowMs) }
        val endMs = clock.nowMs()
        if (endMs < nowMs) {
            // The clock was set back while the list was put together: it is read again at once.
            dueChange.schedule(listOf(endMs + 1), endMs)
        } else {
            dueChange.schedule(expiriesMs + proposalExpiriesMs + startsMs, nowMs)
        }
        // The clock can be set back since the read as well.
        return PaykitRecurringRead(
            requests = requests,
            atMs = minOf(read.atMs, nowMs),
            hasAll = read.value.leftOut == 0uL && !isWalletPaused,
            listed = listedNow(read.value.entries.map(RecurringRequest::id)),
        )
    }

    /**
     * The recurring requests as [recurringForLists] tells them, also while the list isn't complete. It is only for
     * showing them: a record still to come may say that a period was paid or a proposal accepted, so no period is due
     * and no other proposal expires meanwhile.
     */
    suspend fun recurringSoFar(): PaykitRecurringRead = withContext(ioDispatcher) {
        val wallet = openWallet()
        val askedAt = news.get()
        val read = recurringRead.timed(wallet)
        val nowMs = clock.nowMs()
        val soFar = PaykitRecurringRead(recurringOf(read, wallet, askedAt, nowMs), minOf(read.atMs, nowMs))
        if (isWithoutPaidWith()) soFar.withPaidWaysOf(lastRecurring.value) else soFar
    }

    private suspend fun recurringOf(
        read: PaykitSharedRead.Timed<RecurringRequestList>,
        wallet: NativeWallet,
        askedAt: Long,
        nowMs: Long,
    ): List<PaykitIncomingRequest> {
        val list = read.value
        val listed = listedRecurring.complete(list.entries, list.complete, list.leftOut, wallet, read.atMs)
        if (listed.entries.isEmpty()) return emptyList()
        val blocked = blockedRead.of(wallet)
        val dismissedPeriods = dismissedPeriods(wallet)
        val rails = if (isWithoutPaidWith()) {
            emptyMap()
        } else {
            paymentRails(paymentsRead.of(wallet).filter { it.period != null })
        }
        val beingPaid = synchronized(sentOutLock) { sentOut + _paying.value }
        val read = list.entries.map { PaykitIncomingRequest.key(it.id) }
        if (list.complete) forgetSentEnds(read, askedAt)
        val ended = shownEnded(read.takeIf { list.complete }, askedAt)
        return listed.entries.mapNotNull { entry ->
            val payee = PubkyPublicKeyFormat.fromBytes(entry.id.payee) ?: return@mapNotNull null
            val key = PaykitIncomingRequest.key(entry.id)
            val request = if (key in ended) PaykitIncomingRequest.ended(entry) else entry
            val isUnread = key in listed.unread
            val readAtMs = listed.readAtMs.getValue(key)
            PaykitIncomingRequest.from(
                request = request,
                payee = payee,
                nowMs = nowMs,
                dismissedPeriods = dismissedPeriods[key].orEmpty(),
                attempted = beingPaid.mapNotNullTo(mutableSetOf()) { PaykitIncomingRequest.period(it, request) },
                paidWith = request.periods.mapNotNull { view ->
                    rails[PaykitIncomingRequest.key(request.id, view.billingPeriod)]?.let { view.billingPeriod to it }
                }.toMap(),
                isWhole = list.complete,
                readAtMs = readAtMs,
            ).let { if (isUnread || !list.complete) it.behind(readAtMs, list.complete) else it }
                .copy(isUnread = isWalletPaused || isUnread)
                .takeUnless { isBlocked(request, blocked) && it.unclearPeriods.isEmpty() }
                ?.let {
                    // One the user ended asks for nothing any more.
                    if (isBlocked(request, blocked) || key in ended) return@let it
                    withPeriodsBeforeLoss(it, request, nowMs, wallet)
                }
        }
    }

    /**
     * The recurring requests and the sent ones as last read, null before that. It is for a screen that opens while the
     * wallet, which takes one call at a time, waits for its server: its lists can take as long as that call. What was
     * read later than now, as before the clock was set back, tells nothing of what expired.
     */
    suspend fun lastSubscriptions(): Pair<PaykitRecurringRead, PaykitSentRead>? =
        withContext(ioDispatcher) {
            val recurring = lastRecurring.value ?: return@withContext null
            val blocked = lastBlocked.value ?: return@withContext null
            val nowMs = clock.nowMs()
            if (recurring.atMs > nowMs) return@withContext null
            val answers = lastAnswers.value?.takeIf { it.atMs <= nowMs }
            recurring to PaykitSentRead(sentRequests(blocked).map { it.checkedBy(answers, nowMs) }, nowMs)
        }

    // One past its deadline is paid by nobody any more, so it stays as it is. One whose payment gets ready here is in
    // doubt all the same until Paykit pays it.
    private suspend fun withPeriodsBeforeLoss(
        subscription: PaykitIncomingRequest,
        request: RecurringRequest,
        nowMs: Long,
        wallet: NativeWallet,
    ): PaykitIncomingRequest {
        val attempted = subscription.attemptedPeriods
        val unpaid = request.periods.filter { it.mayBePaid && !it.beingPaidHere }.map { it.billingPeriod }.toSet()
        val open = subscription.copy(attemptedPeriods = attempted - unpaid).duePayments()
            .filter { due -> due.expiresAtMs?.let { it <= nowMs } != true }
        val inDoubt = inDoubtSinceLoss(open, wallet)
        if (inDoubt.isEmpty()) return subscription
        val periods = open.filter { it.key in inDoubt }.mapNotNull { it.period }.toSet()
        return subscription.copy(
            openAttemptedPeriods = subscription.openAttemptedPeriods + periods.intersect(attempted),
            periodsBeforeLoss = periods,
        )
    }

    /**
     * The keys of those [requests] that may be paid only since the server lost the account, which Paykit tells without
     * asking anybody. None that a payment from here may have gone out for: the server's note of that is gone too. And
     * none before all records were reconciled, as another app's record of a payment may only come with them.
     */
    private suspend fun inDoubtSinceLoss(requests: List<PaykitIncomingRequest>, wallet: NativeWallet): Set<String> {
        val unclear = requests.filter { it.status == PaykitIncomingRequest.Status.MAY_BE_PAID && !it.isUnread }
        if (unclear.isEmpty() || !isReconciledSinceLoss(wallet)) return emptySet()
        val paidFor = paidFromHere() ?: return emptySet()
        // A read that comes meanwhile replaces the set, so what was asked before it isn't kept.
        val known = beforeLoss.updateAndGet { if (it.wallet === wallet) it else BeforeLoss(wallet) }.keys
        val inDoubt = unclear.filter { it.key !in paidFor && (it.key in known || isOnlyBeforeLoss(it, wallet)) }
            .mapTo(mutableSetOf()) { it.key }
        known += inDoubt
        return inDoubt
    }

    // Only the refusal counts, and that comes before Paykit asks which way to pay, so [plans] prepare nothing for it.
    private suspend fun isOnlyBeforeLoss(request: PaykitIncomingRequest, wallet: NativeWallet): Boolean {
        val options = previewOptions(isPublic = false, confirmed = listOfNotNull(request.held))
        val error = runSuspendCatching {
            val period = request.period
            if (period == null) {
                wallet.requestDestinationPreview(request.id, options)
            } else {
                wallet.periodDestinationPreview(request.id, period, options)
            }
        }.exceptionOrNull()
        return (error as? WalletException)?.let(::failure)?.refusal()?.isOnlyBeforeLoss == true
    }

    // The keys of the requests and periods a payment from here may have gone out for, null when they can't be read.
    private suspend fun paidFromHere(): Set<String>? = withContext(ioDispatcher) {
        runSuspendCatching {
            journal.attempts().filter { it.state != PaykitMethodAttempt.State.FAILED }.mapNotNull { it.paysFor }.toSet()
        }.onFailure { Logger.warn("Failed to read the payments made", it, context = TAG) }.getOrNull()
    }

    // Paykit marks only a running one as blocked, not one that was canceled or that a restore holds.
    private fun isBlocked(request: RecurringRequest, blocked: Set<String>): Boolean =
        request.status == RecurringRequestStatus.BLOCKED || request.id.payee.toHex() in blocked

    // When the next unpaid period of a renewing subscription starts, and with it is due.
    private fun nextStartMs(request: PaykitIncomingRequest, nowMs: Long): Long? {
        val recurrence = request.recurrence?.takeIf { request.isRenewing } ?: return null
        return PaykitBillingPeriods.upcoming(recurrence, request.paidPeriods, nowMs).firstOrNull()?.startsAt?.toLong()
    }

    // The due periods the user dismissed, by request. While they can't be read only those dismissed since the app
    // started are known, and earlier ones are offered again.
    private suspend fun dismissedPeriods(wallet: NativeWallet): Map<String, Set<ULong>> =
        runSuspendCatching { walletBackup.load().dismissedPeriods(wallet.identity()) }.getOrElse {
            Logger.warn(
                "Failed to read the dismissed periods: '${PaykitWalletService.describe(it)}'",
                context = TAG,
            )
            _dismissed.value.groupBy { key -> PaykitIncomingRequest.requestKey(key) }.mapValues { (_, keys) ->
                keys.mapNotNull { key -> PaykitIncomingRequest.periodStartsAt(key) }.toSet()
            }
        }

    /**
     * The keys of the requests a payment was ever begun for, by the user or under an Allowance. One of the user's that
     * was refused before its attempt counts here until the app restarts, and [PaykitAutomaticPayments] keeps it.
     */
    suspend fun triedRequests(): Set<String> =
        withContext(ioDispatcher) { journal.attempts().mapNotNull { it.paysFor }.toSet() + answeredByHand.value }

    /** What Paykit keeps of the payment it began as [attemptId] so far. */
    suspend fun attempt(attemptId: String): PaykitMethodAttempt? = withContext(ioDispatcher) {
        runSuspendCatching { journal.attempt(attemptId) }
            .onFailure { Logger.warn("Failed to read payment attempt '$attemptId'", it, context = TAG) }
            .getOrNull()
    }

    /** Whether an Allowance made the Lightning payment of [paymentHash] that ended as [isPaid] says. */
    suspend fun isAutomatic(paymentHash: String, isPaid: Boolean): Boolean =
        attemptOf(paymentHash, isPaid)?.allowance != null

    /** Whether Paykit made the Lightning payment of [paymentHash] that ended as [isPaid] says, so its outcome tells. */
    suspend fun isAttempted(paymentHash: String, isPaid: Boolean): Boolean = attemptOf(paymentHash, isPaid) != null

    private suspend fun attemptOf(paymentHash: String, isPaid: Boolean) = withContext(ioDispatcher) {
        runSuspendCatching {
            journal.attempts().lastOrNull {
                it.paymentHash.equals(paymentHash, ignoreCase = true) &&
                    !(isPaid && it.state == PaykitMethodAttempt.State.FAILED)
            }
        }.onFailure { Logger.warn("Failed to read who made '$paymentHash'", it, context = TAG) }.getOrNull()
    }

    /**
     * What a Lightning payment made for Paykit pays without its routing fee, rounded up as Send shows it; null for any
     * other payment.
     */
    suspend fun lightningAmountSats(paymentHash: String): ULong? = withContext(ioDispatcher) {
        runSuspendCatching {
            journal.attempts().lastOrNull {
                it.paymentHash.equals(paymentHash, ignoreCase = true) &&
                    it.rail == PaykitMethodAttempt.Rail.LIGHTNING && it.state != PaykitMethodAttempt.State.FAILED
            }?.let { PaykitBitcoin.satsRoundedUp(Amount(PaykitBitcoin.ASSET, it.amountValue)) }
        }.onFailure { Logger.warn("Failed to read what '$paymentHash' pays", it, context = TAG) }.getOrNull()
    }

    /** The payment due for each unpaid period of the subscriptions the user pays, oldest first. */
    suspend fun duePayments(): List<PaykitIncomingRequest> = recurringRequests().allDuePayments()

    /**
     * The other side of each subscription still running, whichever side pays it. Only one the Subscriptions screen
     * shows counts, as the user can end no other: not one of a blocked contact, nor one without an order here. One the
     * user is just subscribing to counts as well. The lists are read anew: a read of the feed still under way can have
     * brought one since the last time.
     */
    suspend fun activeSubscriptions(): Set<String> {
        // Before the lists, which show one whose acceptance is over by then.
        val accepting = underWay.accepting().mapNotNull(PaykitIncomingRequest::payee)
        expireReads()
        return (withoutPaidWith { shownActive() }.map { it.counterparty } + accepting).toSet()
    }

    private suspend fun shownActive(): List<PaykitSubscription> {
        val shown = recurringRequests().mapNotNull { it.toSubscription() } +
            sentRequests().mapNotNull { it.toSubscription() }
        return shown.filter { it.state == PaykitSubscription.State.ACTIVE }
    }

    /**
     * The subscriptions still running, whichever side pays them, for a profile deletion, which has to end each. Unlike
     * [activeSubscriptions] it has those with a blocked contact too, as they go on, and one whose cancel isn't
     * recorded yet: until then another app of the user pays it. One the user is just subscribing to counts as well,
     * and can't be ended before that is over, as its first payment.
     */
    suspend fun runningSubscriptions(): PaykitRunningSubscriptions = withContext(ioDispatcher) {
        val wallet = openWallet()
        // Before the lists, which show one whose acceptance is over by then.
        val accepting = underWay.accepting()
        val shown = shownActive().map { it.id }.toSet()
        val read = recurringRead.timed(wallet)
        val list = read.value.whole(wallet)
        val nowMs = clock.nowMs()
        val beingPaid = synchronized(sentOutLock) { sentOut + _paying.value }
        val received = listedRecurring.complete(list.entries, list.complete, list.leftOut, wallet, read.atMs).entries
            .mapNotNull { entry ->
                val payee = PubkyPublicKeyFormat.fromBytes(entry.id.payee) ?: return@mapNotNull null
                val request = if (isCancelUnrecorded(entry)) {
                    entry.copy(status = RecurringRequestStatus.SUBSCRIBED)
                } else {
                    entry
                }
                PaykitIncomingRequest.from(request, payee, nowMs).toSubscription()?.running(shown)
                    ?.copy(received = entry.id, mayBePaid = mayBePaid(entry, beingPaid))
            }
        val created = synchronized(ordersLock) { orders.load() }.mapNotNull { it.toSubscription()?.running(shown) }
        val records = runSuspendCatching { activityRead.of(wallet) }.onFailure {
            Logger.warn("Failed to list what was sold: '${PaykitWalletService.describe(it)}'", context = TAG)
        }.getOrNull()
        val isWhole = list.leftOut == 0uL && records != null && records.complete && records.leftOut == 0uL
        val running = (received + created).filter { it.id !in accepting }
        PaykitRunningSubscriptions(
            subscriptions = running + accepting.map { PaykitRunningSubscription(it, mayBePaid = true) },
            isWhole = isWhole,
        )
    }

    private fun PaykitSubscription.running(shown: Set<String>): PaykitRunningSubscription? =
        takeIf { it.state == PaykitSubscription.State.ACTIVE }
            ?.let { PaykitRunningSubscription(id = it.id, endsAt = it.endsAt, isShown = it.id in shown) }

    // Whether a payment of the [request] is under way or unclear, also one of [beingPaid] that Paykit doesn't show yet.
    private fun mayBePaid(request: RecurringRequest, beingPaid: Set<String>): Boolean {
        val (paid, unpaid) = request.periods.partition { it.paid }
        val open = beingPaid - paid.map { PaykitIncomingRequest.key(request.id, it.billingPeriod) }.toSet()
        return unpaid.any { it.mayBePaid || it.beingPaidHere } ||
            open.any { PaykitIncomingRequest.isOf(it, PaykitIncomingRequest.key(request.id)) }
    }

    // Paykit names who canceled a request only once its server has recorded that.
    private fun isCancelUnrecorded(request: RecurringRequest): Boolean =
        request.status == RecurringRequestStatus.CANCELLED && request.stoppedBy == null &&
            (request.acceptanceCreatedAtMs != null || request.periods.isNotEmpty())

    /**
     * Ends [subscription] of [wallet] as the user would by hand; one that ended meanwhile is no error. Returns the
     * message that tells the payer of one this identity created, null for any other and for a cancel that Paykit kept.
     */
    suspend fun end(subscription: PaykitRunningSubscription, wallet: NativeWallet): String? = try {
        if (subscription.received == null) {
            cancelSubscription(subscription.id, wallet)
        } else {
            endSubscription(subscription.received, wallet)
            null
        }
    } catch (_: PaykitRequestsError.Unavailable) {
        null
    }

    /**
     * Whether a payer may still have to hear that this identity canceled a subscription, and could pay it until then:
     * Paykit kept the cancel, or tries to send it, or can't say. One that failed for good counts for
     * [UNHEARD_CANCEL_LIMIT], and one Paykit no longer knows only if it is of [justSent].
     */
    suspend fun isCancelOnItsWay(wallet: NativeWallet, justSent: Set<String> = emptySet()): Boolean =
        withContext(ioDispatcher) {
            synchronized(ordersLock) { orders.load() }
                .any { it.isCancelKept || isCancelOnItsWay(it, wallet, justSent) }
        }

    private suspend fun isCancelOnItsWay(
        order: PaykitSentRequest,
        wallet: NativeWallet,
        justSent: Set<String>,
    ): Boolean {
        val msgId = order.cancelMsgId ?: return false
        val delivery = runSuspendCatching { wallet.messageDelivery(msgId) }.getOrElse {
            Logger.warn("Failed to look up a cancel: '${PaykitWalletService.describe(it)}'", context = TAG)
            return true
        }
        return when (delivery) {
            is MessageDelivery.Accepted -> false
            is MessageDelivery.Failed -> {
                // Below zero once the clock was set back, so it still counts then.
                val sinceMs = clock.nowMs() - (order.cancelSentAtMs ?: delivery.failedAtMs.toLong())
                sinceMs < UNHEARD_CANCEL_LIMIT.inWholeMilliseconds
            }
            null -> msgId in justSent
            else -> true
        }
    }

    /**
     * The keys of what the wallet has, for telling whether something shown before is gone: every request, those
     * [incomingRequests] leaves out for a blocked payee included, and the unpaid periods of the subscriptions. A
     * blocked payee's subscription counts by its own key, as Paykit tells no unpaid periods of it meanwhile. Null
     * while Paykit can't open some records, each of which may be one shown before, and while another phone goes on with
     * the wallet.
     */
    suspend fun listedKeys(): Set<String>? = withContext(ioDispatcher) {
        val wallet = openWallet()
        val due = withoutPaidWith { duePayments() }.map { it.key }
        val blocked = blockedRead.of(wallet)
        val recurring = recurringRead.of(wallet).whole(wallet)
        val oneTime = oneTimeRead.of(wallet).whole(wallet)
        if (recurring.leftOut + oneTime.leftOut > 0uL || isWalletPaused) return@withContext null
        val hidden = recurring.entries.filter { isBlocked(it, blocked) }.map { it.id }
        (oneTime.entries.map { it.id } + hidden).mapTo(due.toMutableSet()) { PaykitIncomingRequest.key(it) }
    }

    // A payment ledger that can't be read doesn't empty the list.
    private suspend fun readPaymentRails(wallet: NativeWallet): Map<String, PaykitMethodAttempt.Rail> =
        runSuspendCatching { paymentRails(paymentsRead.of(wallet)) }.getOrElse {
            Logger.warn("Failed to read how requests were paid", it, context = TAG)
            emptyMap()
        }

    private class BeforeLoss(val wallet: NativeWallet?) {
        val keys: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    /**
     * A read of [wallet]'s feed that Paykit answered at [atMs], see [wasLastReadWhole] and [wasLastReadToEnd]. No other
     * read has its [number].
     */
    private class FeedRead(
        val number: Long,
        val wallet: NativeWallet,
        val atMs: Long,
        val isWhole: Boolean,
        val isAtEnd: Boolean,
        val wasStopped: Boolean,
        val failedBefore: Long,
    )

    /** The latest read of the feed that a payment by hand waited for. */
    private class ReadToPay(val wallet: NativeWallet, val end: Deferred<Result<PaykitFeedReadEnd>>)

    private class BlockList(val wallet: NativeWallet, val peers: Set<String>)

    private class VerifiedPayment(val payments: List<String>, val usdt: PaykitUsdtReceived?)

    // How each request and Billing Period was paid, by key. The endpoint of an on-chain payment from spending says
    // savings, so the wallet's own attempt goes first.
    private fun paymentRails(payments: List<PaymentEntry>): Map<String, PaykitMethodAttempt.Rail> {
        // Without the attempts the endpoint still tells the way of every other payment.
        val fromSpending = runCatching { journal.attempts().filter { it.viaSpending }.map { it.attemptId }.toSet() }
            .onFailure { Logger.warn("Failed to read the payments from spending", it, context = TAG) }
            .getOrDefault(emptySet())
        return payments.filter { it.paidByMethod }.mapNotNull { payment ->
            val id = RequestId(payment.payee, payment.requestHash ?: return@mapNotNull null)
            val rail = PaykitMethodAttempt.Rail.LIGHTNING.takeIf { payment.attemptId in fromSpending }
                ?: PaykitWalletPaymentMethod.rail(payment.endpoint) ?: return@mapNotNull null
            (payment.period?.let { PaykitIncomingRequest.key(id, it) } ?: PaykitIncomingRequest.key(id)) to rail
        }.toMap()
    }

    // Nothing arrives when a request expires or a Billing Period starts, so the lists that show it are told at that
    // moment.
    private inner class TimedReload {
        private var job: Job? = null
        private var nextMs: Long? = null
        private var hasFailed = false

        fun schedule(changesMs: List<Long>, nowMs: Long) {
            val isDue = synchronized(this) {
                // A list read before that moment lacks the change, and this read ends its reload: it is told now. So is
                // the first one that works after a read that failed since then, which would wait for the next try
                // otherwise. After any other failure nothing is told at once, or lists that fail now and then would
                // have each other read on and on.
                val isDue = hasFailed || job?.isActive == true && nextMs?.let { it <= nowMs } == true
                if (hasFailed) readRetry.onChangeTold()
                hasFailed = false
                job?.cancel()
                nextMs = changesMs.filter { it > nowMs }.minOrNull()
                job = nextMs?.let {
                    scope.launch {
                        // From now, as reading the list can take a while.
                        delay((it - clock.nowMs()).milliseconds)
                        onDue(it)
                        notifyChanged()
                    }
                }
                isDue
            }
            if (isDue) notifyChanged()
        }

        /** Reads a list that shows the change. */
        suspend fun <T> reading(read: suspend () -> T): T = withContext(ioDispatcher) {
            runSuspendCatching { read() }
                // The lists are read again once a wallet opens.
                .onFailure { if (it !is PaykitWalletClosedError) onReadFailed(it) }
                .getOrThrow()
        }

        private fun onReadFailed(error: Throwable) = synchronized(this) {
            nextMs?.takeIf { it <= clock.nowMs() }?.let(::onDue)
            // A damaged file reads the same each time, also once a moment came, and no read completes the list of a
            // wallet that another phone goes on with.
            if (PaykitWalletService.isLasting(error)) return@synchronized
            // The lists are told once one that isn't complete yet is, and once a wallet opens after one that closed.
            // Of any other failure nothing tells the end.
            val isTold = error.isListIncomplete() || error is WalletException.Closed
            hasFailed = readRetry.start(isOwed = !isTold) || hasFailed
        }

        // Each moment counts once, or a list that keeps failing after it would have the others read on and on.
        private fun onDue(atMs: Long) = synchronized(this) {
            if (nextMs != atMs) return@synchronized
            nextMs = null
            readRetry.onChangeDue()
        }

        fun reset() = synchronized(this) {
            job?.cancel()
            nextMs = null
            hasFailed = false
        }
    }

    // A list that can't be read is read again after a while, as the screens don't show that it failed. One that only
    // isn't complete is too once a moment came, as it may lack that change.
    private inner class ReadRetry {
        private var job: Job? = null
        private var hasChangeCome = false

        fun onChangeDue() = synchronized(this) { hasChangeCome = true }

        /** Has the lists told again after a while if that [isOwed] or a moment came; returns whether one came. */
        fun start(isOwed: Boolean): Boolean = synchronized(this) {
            if ((isOwed || hasChangeCome) && job?.isActive != true) {
                job = scope.launch {
                    delay(READ_RETRY_DELAY)
                    notifyChanged()
                }
            }
            hasChangeCome
        }

        /** The lists are told of the change that came, so a later failure is only an ordinary one. */
        fun onChangeTold() = reset()

        fun reset() = synchronized(this) {
            job?.cancel()
            hasChangeCome = false
        }
    }

    /** The note of the request [payment] paid, or the name of its subscription; empty when it has none. */
    suspend fun paidNote(payment: PaymentEntry): String {
        val requestHash = payment.requestHash ?: return ""
        val requests = if (payment.period == null) receivedRequests() else recurringRequests()
        return requests.firstOrNull {
            it.id.requestHash.contentEquals(requestHash) && it.id.payee.contentEquals(payment.payee)
        }?.note.orEmpty()
    }

    /**
     * The ways a payment of the request can go now, for its review, this wallet's first choice first. Nothing is paid.
     * What the review shows by itself, such as the price at the rate a request in another currency agreed on, is passed
     * on by [pay] for that way only, as is what a restore left open about the request, which is [held], and that it may
     * be paid since the server lost the account. Throws the refusal the payment would get, and
     * [PaykitRequestsError.Blocked] for a payee the user blocked.
     */
    suspend fun destinations(id: RequestId, held: PaymentRefusal?): List<PaykitDestination> =
        withContext(ioDispatcher) {
            val wallet = openWallet()
            // The wallet does nothing else during a read, so without an answer this ends as a payment does.
            if (readToPayOf(wallet) != null && !isAnsweredBeforePayment(wallet)) throw PaykitRequestsError.NoAnswer()
            val key = PaykitIncomingRequest.key(id)
            val request = wallet.requestToPay(id)
            val review = PaykitPreview(hasRates = request?.conversion != null, paysFor = key)
            preview(review, isPublic = false, confirmed = listOfNotNull(held), reviewedIn = wallet) {
                wallet.requestDestinationPreview(id, it)
            }
        }

    /**
     * The ways the Billing Period of [request] can be paid now, as [destinations] tells them for a one-time request.
     * The feed is read first, as the payee may have sent the period's details.
     */
    suspend fun periodDestinations(request: PaykitIncomingRequest): List<PaykitDestination> =
        periodDestinations(request, isReviewed = true)

    private suspend fun periodDestinations(
        request: PaykitIncomingRequest,
        isReviewed: Boolean,
        onRead: suspend () -> Unit = {},
    ): List<PaykitDestination> = withContext(ioDispatcher) {
        val period = request.period ?: throw PaykitRequestsError.NoDestination()
        val wallet = openWallet()
        if (!isAnsweredBeforePayment(wallet)) throw PaykitRequestsError.NoAnswer()
        onRead()
        val review = PaykitPreview(hasRates = request.conversion != null, paysFor = request.key)
        val reviewedIn = wallet.takeIf { isReviewed }
        preview(review, isPublic = false, confirmed = listOfNotNull(request.held), reviewedIn = reviewedIn) {
            wallet.periodDestinationPreview(request.id, period, it)
        }
    }

    /**
     * The ways a contact can be paid [amount] now without a request: at the details it keeps for this wallet, or at its
     * public endpoints if [isPublic]. Until the user entered the amount, [isEntered] is false and none is left out for
     * the amount it takes. Nothing is paid. Fails with [PaykitRequestsError.NoAnswer] once Paykit goes on for too long
     * without any sign of an answer, and a late one is dropped.
     */
    suspend fun contactDestinations(
        publicKey: String,
        amount: Amount,
        isPublic: Boolean,
        isEntered: Boolean,
    ): List<PaykitDestination> = withContext(ioDispatcher) {
        val payee = PubkyPublicKeyFormat.toBytes(publicKey) ?: throw PaykitRequestsError.InvalidPublicKey()
        val wallet = openContactWallet()
        answerOf {
            preview(PaykitPreview(judgesAmount = isEntered), isPublic) {
                wallet.contactDestinationPreview(payee, amount, it)
            }
        }
    }

    /** What [ask] gives. Fails with [PaykitRequestsError.NoAnswer] as [untilSilent] says, and drops a late answer. */
    private suspend fun <T : Any> answerOf(ask: suspend () -> T): T {
        // On a job of its own: a preview that began goes on to its end, which can take Paykit much longer.
        val answer = scope.async { runSuspendCatching { ask() } }
        try {
            return untilSilent { answer.await() }?.getOrThrow() ?: throw PaykitRequestsError.NoAnswer()
        } finally {
            // One that still waits for its turn is not asked for any more.
            answer.cancel()
        }
    }

    /**
     * Runs beside a wait of the user for [contactDestinations], until cancelled or no longer [isShown]. The wallet can
     * still record a payment before it gets to that, which is given up on, see [stopDispatchWaits]: the payment stays
     * as it was shown, and the resumes record it later. Never while the payment method pays anything.
     */
    suspend fun stopWaitsBeforePreview(isShown: () -> Boolean) = withContext(ioDispatcher) {
        val wallet = listedWallet() ?: return@withContext
        var seen = journal.running.events()

        fun isPaying(): Boolean {
            val since = seen
            seen = journal.running.events()
            return journal.running.isAnyMoving(since)
        }
        stopDispatchWaits(isShown, ::isPaying) { wallet.stopWaitingForDispatch() }
    }

    /**
     * Whether the wallet's feed can be read, by a read made just now or anew. Paykit says that it waits for a contact's
     * details also when it couldn't ask for them. A read that Paykit stopped doesn't count.
     */
    suspend fun isFeedReadable(): Boolean = withContext(ioDispatcher) {
        listedWallet()?.let { readForUser(it) }?.isSuccess == true && lastRead?.wasStopped != true
    }

    // One that may be paid since the server lost the account has ways only where the user reviews it, which says so.
    private suspend fun preview(
        preview: PaykitPreview,
        isPublic: Boolean,
        confirmed: List<PaymentRefusal> = emptyList(),
        reviewedIn: NativeWallet? = null,
        ask: suspend (PaymentOptions) -> List<ShownDestination>,
    ): List<PaykitDestination> {
        suspend fun ways(confirmed: List<PaymentRefusal>) =
            plans.previewing(preview) { ask(previewOptions(isPublic, confirmed)) }
                .filter { it.confirmations.all(PaykitDestination::isShownInReview) }
                .map { PaykitDestination.of(it, isPublic, confirmed) }

        val shown = runSuspendCatching {
            runSuspendCatching { ways(confirmed) }.getOrElse {
                val doubt = reviewedIn?.let { wallet -> doubtSinceLoss(it, preview.paysFor, wallet) }
                ways(confirmed + (doubt ?: throw it))
            }
        }
        // Before Paykit's own refusal, which only says that it can't be paid once its one invoice expired.
        preview.requestInvoices.values.awaitAll().firstNotNullOfOrNull { it }
            ?.let { throw PaykitRequestsError.InvoiceSent(it) }
        val invoices = preview.requestInvoices.keys.toList()
        // Paykit always shows a way or says why there is none, so each asks for what the user never confirms here.
        return shown.getOrThrow().map { it.copy(requestInvoices = invoices) }
            .ifEmpty { throw PaykitRequestsError.Blocked() }
    }

    // What Paykit wants confirmed when [error] says that only the account's loss leaves open whether [paysFor] is paid.
    // Nothing is, as in the lists, before the records tell all they can.
    private suspend fun doubtSinceLoss(error: Throwable, paysFor: String?, wallet: NativeWallet): PaymentRefusal? {
        val refusal = (error as? WalletException)?.let(::failure)?.refusal() ?: return null
        if (paysFor == null || !refusal.isOnlyBeforeLoss || !isReconciledSinceLoss(wallet)) return null
        return refusal.takeIf { paidFromHere()?.contains(paysFor) == false }
    }

    private fun previewOptions(isPublic: Boolean, confirmed: List<PaymentRefusal>) = PaymentOptions(
        endpoint = null,
        listApp = null,
        publicEndpointsConfirmed = isPublic,
        unconfirmedIdentityConfirmed = false,
        confirmedRefusals = confirmed,
        expectedPayloadHash = null,
        expectedAmount = null,
    )

    /** Paykit's code for a payment or preview it refused; null for any other error. */
    fun refusalCode(error: Throwable): String? = when (error) {
        is WalletException -> failure(error)?.code()
        is PaykitRequestsError.NoDestination -> NO_DESTINATION
        is PaykitRequestsError.Blocked -> BLOCKED
        is PaykitRequestsError.NoAnswer -> NO_ANSWER
        is PaykitRequestsError.InvoiceSent ->
            if (error.failure == PaykitPaymentFailure.ALREADY_PAID) INVOICE_PAID else INVOICE_PENDING

        else -> null
    }

    /** How a payment ends that Paykit refused with [error]; null for any other error. */
    fun refusal(error: Throwable): PaykitPayResult? {
        val refusal = (error as? WalletException)?.let(::failure)?.refusal()
        val attempted = refusal?.attemptedFailure()
        if ((attempted ?: refusal)?.kind() is RefusalKind.MayBePaid) return PaykitPayResult.MayBePaid
        // Paykit's last check before handing the payment over found the payee's details replaced or withdrawn.
        if (attempted?.kind() is RefusalKind.Destination) return PaykitPayResult.Refused(DESTINATION_CHANGED)
        // Or that the request had ended by then, so Paykit closed the attempt and nothing went out.
        attempted?.kind()?.endedCode?.let { return PaykitPayResult.Refused(it) }
        return refusalCode(error)?.let { PaykitPayResult.Refused(it, isPassing = attempted?.kind()?.isPassing == true) }
    }

    // As the codes in [REQUEST_ENDED]: what an attempt failed for comes without its own.
    private val RefusalKind.endedCode: String?
        get() = when (this) {
            is RefusalKind.Cancelled -> CANCELLED
            is RefusalKind.Rejected -> REJECTED
            is RefusalKind.AlreadyPaid -> ALREADY_PAID
            is RefusalKind.DeadlinePassed -> DEADLINE_PASSED
            is RefusalKind.NotFound -> NOT_FOUND
            else -> null
        }

    // As the codes in [WAITING].
    private val RefusalKind.isPassing: Boolean
        get() = when (this) {
            is RefusalKind.DispatchUnavailable, is RefusalKind.IdentityUnavailable -> true
            is RefusalKind.WaitingForList -> !deviceClockBehind
            is RefusalKind.NotNow -> when (reason) {
                is NotNowKind.RecordReadOwed, is NotNowKind.ReadAgain, is NotNowKind.ValueAwaitsKey,
                is NotNowKind.RecordsUnlisted, is NotNowKind.RecordsNotListed, is NotNowKind.FloorUnreadable,
                is NotNowKind.WaitEnded -> true

                else -> false
            }

            else -> false
        }

    /**
     * Pays the request to exactly the reviewed [destination], staging [plan] for the method. [screen] shows how the
     * payment ends.
     */
    suspend fun pay(
        request: PaykitIncomingRequest,
        plan: PaykitPaymentPlan,
        destination: PaykitDestination,
        screen: PaykitPaymentScreen,
    ): PaykitPayment = untilPaid(screen) { watched ->
        val id = request.id
        val key = PaykitIncomingRequest.key(id)
        // Kept for after a restart too, as no Allowance may pay it then either.
        val onRefused = { wallet: NativeWallet -> leaveToUser(key) { wallet() === wallet } }
        paying(key, plan, onRefused) { wallet ->
            val payee = PubkyPublicKeyFormat.fromBytes(id.payee)
            val invoiced = invoiced(plan, destination)
            if (!isAnsweredBeforePayment(wallet)) return@paying unanswered(key)
            val staged = invoiced.copy(request = reviewed(request, wallet), payee = payee, destination = destination)
            payReviewed(staged, PaidObligation(id.requestHash), wallet, watched) {
                wallet.payRequest(id, destination.paymentOptions)
            }
        }
    }

    /**
     * Pays the Billing Period of [request], of a subscription the user accepted, to exactly the reviewed [destination].
     * See [pay] for the rest.
     */
    suspend fun payPeriod(
        request: PaykitIncomingRequest,
        plan: PaykitPaymentPlan,
        destination: PaykitDestination,
        screen: PaykitPaymentScreen,
    ): PaykitPayment = untilPaid(screen) { watched ->
        val period = request.period ?: throw PaykitRequestsError.NoDestination()
        try {
            paying(request.key, plan) { wallet ->
                val invoiced = invoiced(plan, destination)
                if (!isAnsweredBeforePayment(wallet)) return@paying unanswered(request.key)
                val reviewed = PaykitReviewedRequest(
                    key = request.key,
                    expiresAtMs = request.expiresAtMs,
                    clock = clock,
                    note = request.note,
                    paymentReference = request.paymentReference,
                )
                val staged = invoiced.copy(request = reviewed, payee = request.payee, destination = destination)
                payReviewed(staged, PaidObligation(request.id.requestHash, period), wallet, watched) {
                    wallet.payPeriod(request.id, period, destination.paymentOptions)
                }
            }
        } finally {
            // Also for a payment whose caller is gone.
            moveReminders()
        }
    }

    /**
     * Pays the [request]'s [sats] under the Allowance [allowanceId] without asking, to its Lightning invoice only and
     * never to the payee's public endpoints. Leaves a request the user is paying alone. [isStillCovered] is asked right
     * before the payment goes out, once no other one to the payee runs, and nothing is paid without its yes. The
     * request waits when that can't be told, as without a connection. When the last read of the feed got too old by
     * then, or another one ended while that was asked or is under way, everything is looked at again, by a new read if
     * it needs one, as long as [isAppOnScreen]. It waits as well while the profile is being deleted.
     */
    suspend fun payUnderAllowance(
        request: PaykitIncomingRequest,
        allowanceId: String,
        sats: ULong,
        isAppOnScreen: Flow<Boolean> = flowOf(true),
        isStillCovered: suspend (NativeWallet) -> Boolean,
    ): PaykitAutomaticPayResult = withContext(ioDispatcher) {
        val wallet = openWallet()
        val key = PaykitIncomingRequest.key(request.id)
        counted {
            if (isDeletingProfile()) return@counted PaykitAutomaticPayResult.WAITING
            if (!take(key, isAutomatic = true)) return@counted PaykitAutomaticPayResult.REFUSED
            try {
                var isPutOffByRead = false
                repeat(MAX_AUTOMATIC_TRIES) {
                    stopBeforeTry(key, wallet, isAppOnScreen)?.let { return@counted it }
                    try {
                        return@counted payOnNewRead(request, allowanceId, sats, wallet, isStillCovered)
                    } catch (error: NotBegun) {
                        error.result?.let { return@counted it }
                        isPutOffByRead = error.isByRead
                    }
                }
                // The end of a read that came between may start no pass by itself, also when it is over by now. A
                // check that only took too long starts none, as the next one can take as long.
                if (isPutOffByRead || reads.value.underWay > 0) putOffForReads()
                PaykitAutomaticPayResult.WAITING
            } finally {
                release(key)
            }
        }
    }

    // Nothing is paid during a read of the feed, and the user's own payment goes first, so each try waits for both.
    // When that takes long there is none, as it would only read the feed again behind the read under way. Null when
    // there may be one. A payment by hand of the same request waits for this to end.
    private suspend fun stopBeforeTry(
        key: String,
        wallet: NativeWallet,
        isAppOnScreen: Flow<Boolean>,
    ): PaykitAutomaticPayResult? {
        val isTimeUp = withTimeoutOrNull(NEXT_TRY_WAIT) {
            combine(reads, awaited.hasByHand, answeredByHand, isAppOnScreen) { reads, hasByHand, answered, isOnScreen ->
                reads.underWay == 0 && !hasByHand || key in answered || !isOnScreen
            }.first { it }
        } == null
        return when {
            wallet() !== wallet || key in answeredByHand.value || !isAppOnScreen.first() ->
                PaykitAutomaticPayResult.STOPPED

            // One by hand can also have begun since.
            isTimeUp || awaited.hasByHand.first() -> {
                if (reads.value.underWay > 0) logWait("read-under-way")
                if (isTimeUp) putOffForReads()
                PaykitAutomaticPayResult.WAITING
            }

            else -> null
        }
    }

    /** Pays as [payUnderAllowance] says, or throws [NotBegun], without a result when that has to be looked at again. */
    private suspend fun payOnNewRead(
        request: PaykitIncomingRequest,
        allowanceId: String,
        sats: ULong,
        wallet: NativeWallet,
        isStillCovered: suspend (NativeWallet) -> Boolean,
    ): PaykitAutomaticPayResult {
        val id = request.id
        // The payee may have cancelled it, or either side ended the Allowance, since the last read. Paykit doesn't look
        // in the feed before it pays, so nothing is paid after a read that failed.
        val read = newReadToPayBy(wallet) ?: run {
            logWait("read-failed")
            return PaykitAutomaticPayResult.WAITING
        }
        val plan = PaykitPaymentPlan(
            rail = PaykitMethodAttempt.Rail.LIGHTNING,
            amountSats = sats,
            lightningFeeCapMsats = PaykitBitcoin.automaticFeeCapMsats(sats),
            request = reviewed(request, wallet, allowanceId),
            payee = PubkyPublicKeyFormat.fromBytes(id.payee),
        )
        return try {
            val payment = payReviewed(plan, PaidObligation(id.requestHash), wallet, automaticScreen) {
                val readsBefore = reads.value.begun
                // Another payment to the payee can have taken long.
                if (!mayPayBy(read)) throw NotBegun(null, isByRead = reads.value.underWay > 0)
                // Or further on in the feed: it is paid once that is read.
                requireNoMore(wallet)
                val isCovered = runSuspendCatching { isStillCovered(wallet) }.getOrElse {
                    val description = PaykitWalletService.describe(it)
                    Logger.warn("Failed to tell whether to pay under an allowance: '$description'", context = TAG)
                    logWait("check-failed")
                    throw NotBegun(PaykitAutomaticPayResult.WAITING)
                }
                if (!isCovered) throw NotBegun(PaykitAutomaticPayResult.STOPPED)
                // Again as the last thing, as a read can begin or end, or the user leave, while that asks the wallet,
                // which can take long too.
                if (!mayPayBy(read)) throw NotBegun(null, isByRead = reads.value.begun != readsBefore)
                requireNoMore(wallet)
                // What was asked can be from before a read that is over by now.
                if (reads.value.begun != readsBefore) throw NotBegun(null, isByRead = true)
                wallet.payUnderAllowance(id, allowanceId.fromHex(), PaykitBitcoin.LIGHTNING_BOLT11)
            }
            keepIfSentOut(PaykitIncomingRequest.key(id), payment)
            automaticResult(payment.result, payment.attempt?.failure)
        } catch (error: WalletException) {
            automaticResult(refusedResult(error, wallet, hasBegun = false))
        }
    }

    /** The read of the feed a payment under an Allowance goes by, made now unless one just was, or null. */
    private suspend fun newReadToPayBy(wallet: NativeWallet): FeedRead? = newRead(wallet)?.takeIf(::mayPayBy)
        ?: readFeedToPay(wallet).map { lastRead?.takeIf { it.wallet === wallet } }.getOrNull()

    // By the time of the read itself, as what follows it can take long. Whom the wallet keeps as a contact and what an
    // Allowance allows can have changed elsewhere since the user left.
    private fun mayPayBy(read: FeedRead): Boolean =
        isNew(read.atMs) && read.failedBefore == failedReads.get() && returnsAtRead == paymentNews.value.returns

    // The wallet takes one call at a time: a payment goes out right after a read under way, whatever that brings. The
    // reads are asked first, as each notes what it left before it is over.
    private fun requireNoMore(wallet: NativeWallet) {
        val isReading = reads.value.underWay > 0
        if (!isReading && !isBehind(wallet)) return
        logWait(if (isReading) "read-under-way" else "behind")
        throw NotBegun(null, isByRead = isReading)
    }

    private fun logWait(reason: String) = Logger.info("Automatic payment waits as '$reason'", context = TAG)

    /**
     * A payment that Paykit was never told to make, for one under an Allowance as [result] says. Null has that tried
     * again, and [isByRead] says whether another read of the feed came between.
     */
    private class NotBegun(
        val result: PaykitAutomaticPayResult? = null,
        val isByRead: Boolean = false,
    ) : AppError("Nothing was paid: '$result'")

    private fun automaticResult(
        result: PaykitPayResult,
        failure: PaykitPaymentFailure? = null,
    ): PaykitAutomaticPayResult = when (result) {
        is PaykitPayResult.Outcome if PaykitOutcomeRank.of(result.outcome) == PaykitOutcomeRank.FAILED ->
            if (failure == PaykitPaymentFailure.BALANCE_TOO_LOW) {
                PaykitAutomaticPayResult.INSUFFICIENT_BALANCE
            } else {
                PaykitAutomaticPayResult.LEFT_TO_USER
            }

        is PaykitPayResult.Outcome, is PaykitPayResult.Pending -> PaykitAutomaticPayResult.STARTED
        is PaykitPayResult.MayBePaid -> PaykitAutomaticPayResult.LEFT_TO_USER
        is PaykitPayResult.Refused -> when {
            result.code == LIMIT_REACHED -> PaykitAutomaticPayResult.LIMIT_REACHED
            result.code == EXECUTION_HELD -> PaykitAutomaticPayResult.HELD
            result.code == NOT_SUBMITTED -> PaykitAutomaticPayResult.NOT_SUBMITTED
            result.isPassing || result.code in WAITING -> PaykitAutomaticPayResult.WAITING
            result.code in CHANGED_DETAILS -> PaykitAutomaticPayResult.LEFT_TO_USER
            else -> PaykitAutomaticPayResult.REFUSED
        }
    }

    // The invoice of an LNURL is asked for before Paykit is told to pay: Paykit waits only so long for the payment
    // method, and a slow server would use that up.
    private suspend fun invoiced(plan: PaykitPaymentPlan, destination: PaykitDestination): PaykitPaymentPlan {
        if (destination.endpoint != PaykitBitcoin.LIGHTNING_LNURL) return plan
        val msats = PaykitBitcoin.msats(destination.amount) ?: return plan
        val invoice = runSuspendCatching { rails().invoice(destination.payload, msats, plan.comment) }.getOrElse {
            Logger.warn("Failed to get the invoice of an LNURL", it, context = TAG)
            throw it as? PaykitRailNotSent ?: PaykitRailNotSent("invoice unavailable", PaykitPaymentFailure.of(it))
        }
        return plan.copy(lnurlInvoice = invoice)
    }

    // Paykit needs its server for the payment too, and would only wait for it anew, so it isn't told to pay.
    private fun unanswered(key: String): PaykitPayment {
        Logger.warn("Got no answer from Paykit's server before a payment", context = TAG)
        noteNeverMade(key)
        return PaykitPayment(PaykitPayResult.Refused(NO_ANSWER), attempt = null)
    }

    /**
     * Reads the feed before a payment by hand or its review, and answers whether Paykit's server says anything. A read
     * that fails otherwise doesn't stop a payment the user makes.
     */
    private suspend fun isAnsweredBeforePayment(wallet: NativeWallet): Boolean {
        val isAnswered = isReadToPayAnswered(wallet) ?: return false
        // One that only lost its connection gets its answer over the next one.
        return isAnswered || isReadToPayAnswered(wallet) == true
    }

    private suspend fun isReadToPayAnswered(wallet: NativeWallet): Boolean? = readForUser(wallet)?.let(::isAnswered)

    private suspend fun readForUser(wallet: NativeWallet): Result<PaykitFeedReadEnd>? =
        untilSilent { joinReadToPay(wallet).await() }

    /** What [ask] gives, or null after [ANSWER_WAIT] without any sign of an answer, which is a write to the store. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun <T : Any> untilSilent(ask: suspend () -> T): T? {
        val answer = flow<T?> { emit(ask()) }
        val silence = storeWrites.transformLatest<Long, T?> {
            delay(ANSWER_WAIT)
            emit(null)
        }
        return merge(answer, silence).first()
    }

    private fun isAnswered(read: Result<PaykitFeedReadEnd>): Boolean {
        val error = read.exceptionOrNull()
        return error !is WalletException.OutcomeUnknown || refusalCode(error) != NO_ANSWER
    }

    // The read goes on when nobody waits for it any more, and the next payment joins it: the wallet makes only one at
    // a time.
    private fun joinReadToPay(wallet: NativeWallet): Deferred<Result<PaykitFeedReadEnd>> = synchronized(readToPayLock) {
        readToPayOf(wallet) ?: scope.async { readFeedUnlessFresh(wallet) }.also { end ->
            readToPay = ReadToPay(wallet, end)
            end.invokeOnCompletion {
                synchronized(readToPayLock) { readToPay = readToPay?.takeUnless { it.end === end } }
            }
        }
    }

    private fun readToPayOf(wallet: NativeWallet): Deferred<Result<PaykitFeedReadEnd>>? =
        synchronized(readToPayLock) { readToPay?.takeIf { it.wallet === wallet && it.end.isActive }?.end }

    /** Waits until the read a payment by hand began is over, also one left behind. */
    suspend fun awaitReadToPay() {
        synchronized(readToPayLock) { readToPay }?.end?.join()
    }

    private suspend fun readFeedUnlessFresh(wallet: NativeWallet): Result<PaykitFeedReadEnd> =
        if (newRead(wallet) != null) Result.success(PaykitFeedReadEnd.COMPLETE) else readFeedToPay(wallet)

    // A request its payee cancelled meanwhile is then not paid.
    private suspend fun readFeedToPay(wallet: NativeWallet): Result<PaykitFeedReadEnd> =
        runSuspendCatching { catchUp(wallet) }.onFailure {
            Logger.warn("Failed to read Paykit before a payment: '${PaykitWalletService.describe(it)}'", context = TAG)
        }

    /** The last read of [wallet]'s feed, if that brought all there is and is still new. */
    private fun newRead(wallet: NativeWallet): FeedRead? =
        lastRead?.takeIf { it.wallet === wallet && it.isWhole && isNew(it.atMs) }

    private fun isNew(readAtMs: Long) = clock.nowMs() - readAtMs in 0..<FRESH_READ.inWholeMilliseconds

    // One read ends after a few pages, and the cancellation can be on a later one. The user waits meanwhile, so no
    // further read begins after a while. Answers where the last one ended.
    internal suspend fun catchUp(wallet: NativeWallet): PaykitFeedReadEnd {
        val startedAtMs = clock.nowMs()
        repeat(MAX_FEED_READS) {
            val end = readFeed(wallet)
            val isTimeUp = clock.nowMs() - startedAtMs >= CATCH_UP.inWholeMilliseconds
            if (end != PaykitFeedReadEnd.MORE || isTimeUp) return end
        }
        return PaykitFeedReadEnd.MORE
    }

    /**
     * Reads the feed of [wallet] anew to its end, however many reads that takes: with more to do Paykit ends each after
     * a single message. Answers where that ended, and the caller limits the time.
     * [activeSubscriptions] is up to date only after [PaykitFeedReadEnd.COMPLETE]: the sent requests, also one whose
     * send ended unclear, followed their records then too, which a read alone leaves to the next pass. A subscription
     * that may have gone out, so its payer can have accepted it, leaves it [PaykitFeedReadEnd.INCOMPLETE].
     */
    suspend fun bringUpToDate(wallet: NativeWallet): PaykitFeedReadEnd = withContext(ioDispatcher) {
        // Before the read, so none is judged by an older one.
        val unclear = unclearSends()
        var end = readFeed(wallet)
        while (end == PaykitFeedReadEnd.MORE) end = readFeed(wallet)
        if (end != PaykitFeedReadEnd.COMPLETE) return@withContext end
        // Before the records, so those are at least as new.
        val decided = decidedCancels(wallet)
        val activity = soldActivity(wallet)
        val hasDecided = decideSends(unclear, activity, wallet)
        if (follow(activity.records, wallet, decided) || hasDecided) notifyChanged()
        if (isSubscriptionUndecided()) PaykitFeedReadEnd.INCOMPLETE else end
    }

    private fun isSubscriptionUndecided(): Boolean = synchronized(ordersLock) { orders.load() }
        .any { it.frequency != null && it.isSendUnclear && it.isUnanswered }

    // [onRefused] comes before a refusal while the profile is being deleted.
    private suspend fun paying(
        key: String,
        plan: PaykitPaymentPlan,
        onRefused: (NativeWallet) -> Unit = {},
        pay: suspend (NativeWallet) -> PaykitPayment,
    ): PaykitPayment = withContext(ioDispatcher) {
        if (plan.sendMax) throw PaykitRequestsError.FixedAmount()
        val wallet = openWallet()
        // First, so a payment under an Allowance that still gets ready stops, and none begins after this one.
        answeredByHand.update { it + key }
        // Before it counts as being paid, so the lists never show that of one that isn't.
        requireProfileStays { onRefused(wallet) }
        while (!take(key, isAutomatic = false)) _paying.first { key !in it }
        try {
            pay(wallet).also {
                if ((it.result as? PaykitPayResult.Refused)?.code == WAIT_ENDED) noteNeverMade(key)
                keepIfSentOut(key, it)
            }
        } catch (error: PaykitRailNotSent) {
            // Only what is asked for before Paykit is told to pay throws it.
            noteNeverMade(key)
            throw error
        } finally {
            release(key)
        }
    }

    // Reads that only show a list wait until it answers, see [readingForList].
    private suspend fun untilPaid(
        screen: PaykitPaymentScreen,
        pay: suspend (PaykitPaymentScreen) -> PaykitPayment,
    ): PaykitPayment = awaited.during(screen::isShown) { answerOf(screen, pay) }

    /**
     * Has [pay] make a payment for [screen], and answers as soon as the payment method knows that it went through,
     * which it does long before Paykit while that waits for its server. Paykit's own answer is still handled as it
     * comes, and says nothing new to the user then. While the user waits for that server it is given up on, see
     * [stopDispatchWaits]: the seconds count anew once Paykit is told to pay, as what comes before that can take long.
     * [pay] fails while the profile is being deleted.
     */
    private suspend fun answerOf(
        screen: PaykitPaymentScreen,
        pay: suspend (PaykitPaymentScreen) -> PaykitPayment,
    ): PaykitPayment {
        val began = CompletableDeferred<String>()
        val isTold = MutableStateFlow(false)
        val watched = object : PaykitPaymentScreen by screen {
            override fun onTold() {
                screen.onTold()
                isTold.update { true }
            }

            override fun onBegan(attemptId: String) {
                screen.onBegan(attemptId)
                began.complete(attemptId)
            }
        }
        val wallet = listedWallet()
        val call = scope.async {
            runSuspendCatching { counted { pay(watched) } }.onFailure {
                if (it is WalletException) logRefused(refusalCode(it) ?: PaykitWalletService.describe(it))
            }
        }
        // From before the call: the payment can wait for its turn behind another one that is still recorded.
        val stops = scope.launch {
            var seen = 0L

            // Whether the payment method paid it at any time since the last look.
            suspend fun isPaying(): Boolean {
                val since = seen
                seen = journal.running.events()
                return began.isCompleted && journal.running.isMoving(began.await(), since, ownCalls = 0)
            }
            isTold.collectLatest {
                stopDispatchWaits(screen::isShown, ::isPaying) { wallet?.stopWaitingForDispatch() }
            }
        }
        val paid = scope.launch {
            if (endOf(began.await())?.state != PaykitMethodAttempt.State.PAID) awaitCancellation()
        }
        try {
            select<Unit> {
                paid.onJoin {}
                call.onJoin {}
            }
        } catch (error: CancellationException) {
            call.cancel()
            throw error
        } finally {
            paid.cancel()
            stops.cancel()
        }
        // Also once Paykit answered: an error of its own can't say then that nothing was sent.
        val attempt = if (began.isCompleted) attempt(began.await()) else null
        if (attempt == null || attempt.state != PaykitMethodAttempt.State.PAID) return call.await().getOrThrow()
        if (!screen.isShown()) effects()?.tellPaid(attempt)
        return PaykitPayment(PaykitPayResult.Outcome(PaymentOutcome.PaidUnreported(attempt.attemptId)), attempt)
    }

    /** What a payment is for: a request, or a Billing Period of it. */
    private class PaidObligation(val requestHash: ByteArray, val period: BillingPeriod? = null)

    /** A payment made now by [screen], which may still wait for how it ends. */
    private class UnansweredPayment(val screen: PaykitPaymentScreen) {
        /** The attempt that pays it, once the payment method began one. */
        @Volatile
        var attemptId: String? = null

        /** What the feed brought of it before its answer. */
        val outcomes = mutableListOf<PaymentOutcome>()

        /** What still records an answer that left its end open. */
        var recording: Job? = null

        fun isShown(): Boolean = screen.isShown()
    }

    /**
     * Pays with [plan] staged, and keeps the warning of a payment that began and that Paykit gave no answer for.
     * [onNoting] gets what ends once that is kept, or nothing is to keep, which can take longer than the answer.
     */
    private suspend fun payReviewed(
        plan: PaykitPaymentPlan,
        obligation: PaidObligation?,
        wallet: NativeWallet,
        screen: PaykitPaymentScreen,
        onNoting: (Job) -> Unit = {},
        pay: suspend () -> PaymentResult,
    ): PaykitPayment {
        val payment = UnansweredPayment(screen)
        var result: PaykitPayResult? = null
        var wasTold = true
        var telling: Job? = null
        // A call that gives no answer, or whose caller left, decided nothing.
        var end: (PaykitPaymentNews) -> PaykitPaymentNews = { it.ended(isDecided = false, payment.attemptId) }
        journal.note { it.begun() }
        try {
            val answer = unlessUnknown(hasBegun = { payment.attemptId != null }) {
                val onBegan = { attemptId: String ->
                    payment.attemptId = attemptId
                    journal.note { it.began(attemptId) }
                    screen.onBegan(attemptId)
                    if (screen === automaticScreen) {
                        telling = scope.launch { tellPaidAutomatically(attemptId, plan.payee, wallet) }
                    }
                }
                plans.during(plan, onBegan) {
                    unanswered += payment
                    Logger.info("Telling Paykit to pay on '${plan.rail}'", context = TAG)
                    screen.onTold()
                    try {
                        pay().also { if (payment.attemptId == null) refuseLate(it) }
                    } finally {
                        if (payment.attemptId == null) unanswered -= payment
                    }
                }
            }
            val decided = answer?.let { decide(it, wallet, payment) } ?: PaykitPayResult.Pending
            result = decided
            val error = (answer?.decision as? PaymentDecision.Error)?.error
            val isDecided = decided.isDecided && error?.let(::leavesOpen) != true
            end = { it.ended(isDecided, payment.attemptId) }
            val outcome = (decided as? PaykitPayResult.Outcome)?.outcome
            val attemptId = outcome?.let(PaykitOutcomeRank::attemptId) ?: payment.attemptId
            return PaykitPayment(decided, attemptId?.let { runCatching { journal.attempt(it) }.getOrNull() })
        } catch (error: WalletException) {
            end = { it.ended(isDecided = !leavesOpen(error), payment.attemptId) }
            throw error
        } catch (error: NotBegun) {
            end = { it.notBegun() }
            wasTold = false
            throw error
        } finally {
            // From here on Paykit's outcome tells it. A notice on its way goes first: a sign-out waits for this payment
            // before it empties the notices, and the next identity would see one that came after that.
            withContext(NonCancellable) { telling?.cancelAndJoin() }
            // Whatever its answer, Paykit may have kept the payment.
            if (wasTold) if (screen === automaticScreen) onStoreChanged() else onChangedByUser()
            val keeping = scope.async(start = CoroutineStart.UNDISPATCHED) {
                if (result !is PaykitPayResult.Outcome && payment in unanswered) record(result, payment, wallet)
                val isDecided = result != null && result !is PaykitPayResult.Pending
                isDecided || keepUnanswered(payment.attemptId, obligation)
            }
            onNoting(
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    payment.recording?.join()
                    if (!keeping.await()) keepLater(payment.attemptId, obligation, wallet)
                },
            )
            // A user who looks on sees a pending one at once, also while a busy wallet has yet to record another.
            val isShownAtOnce = result is PaykitPayResult.Pending && payment.isShown()
            if (!isShownAtOnce) withContext(NonCancellable) { keeping.join() }
            journal.note(end)
        }
    }

    // As soon as the payment method knows, as for a payment by hand: Paykit still writes its records then.
    // Not once the user signed out, when [wallet] can stay open for a while: the next identity would hear of it.
    private suspend fun tellPaidAutomatically(attemptId: String, payee: String?, wallet: NativeWallet) {
        val attempt = endOf(attemptId)?.takeIf { it.state == PaykitMethodAttempt.State.PAID } ?: return
        if (listedWallet() !== wallet) return
        effects()?.tellPaidAutomatically(attempt, payee ?: return)
    }

    // The method can still be told to pay it, by then beside another payment to the same contact.
    private fun refuseLate(answer: PaymentResult) {
        val outcome = (answer.decision as? PaymentDecision.Outcome)?.outcome ?: return
        journal.running.refuse(PaykitOutcomeRank.attemptId(outcome))
    }

    // Whether Paykit wrote how the payment ended, or made none. Else it has to ask.
    private val PaykitPayResult.isDecided: Boolean
        get() = when (this) {
            is PaykitPayResult.Outcome -> outcome is PaymentOutcome.Paid || outcome is PaymentOutcome.Failed
            is PaykitPayResult.MayBePaid, is PaykitPayResult.Refused -> true
            is PaykitPayResult.Pending -> false
        }

    // Whether Paykit may still hold a payment of the same request open after [error], this one or an earlier one. It
    // refuses to pay the request again until it was asked.
    private fun leavesOpen(error: WalletException) =
        error is WalletException.OutcomeUnknown || error is WalletException.Storage || refusalCode(error) == IN_PROGRESS

    // The wallet may not open it right now, so what it lacks then is that of the [request] that is paid.
    private suspend fun reviewed(
        request: PaykitIncomingRequest,
        wallet: NativeWallet,
        allowance: String? = null,
    ): PaykitReviewedRequest {
        val key = PaykitIncomingRequest.key(request.id)
        val current = wallet.requestToPay(request.id)
        return PaykitReviewedRequest(
            key = key,
            expiresAtMs = if (current != null) current.payableUntilMs else request.expiresAtMs,
            clock = clock,
            note = current?.note ?: request.note,
            allowance = allowance,
            paymentReference = request.paymentReference,
        )
    }

    /**
     * What a payment of [request] that goes out again asks right before it does: whether the request can still be paid,
     * for as long as the payment keeps it.
     */
    fun review(request: PaykitIncomingRequest): PaykitReviewedRequest {
        val reviewed = PaykitReviewedRequest(request.key, request.expiresAtMs, clock, request.note)
        synchronized(paidAgain) { paidAgain += reviewed }
        return reviewed
    }

    // Nothing went out when the method never began an attempt or knows it failed, and an outcome that came meanwhile
    // says more than the missing answer. Answers whether that is kept, or needn't be.
    private suspend fun keepUnanswered(
        attemptId: String?,
        paid: PaidObligation?,
    ): Boolean = withContext(NonCancellable) {
        attemptId ?: return@withContext true
        val result = runSuspendCatching {
            outcomesMutex.withLock {
                val attempt = journal.attempt(attemptId)?.takeIf { it.state != PaykitMethodAttempt.State.FAILED }
                val rank = ledger.load()[attemptId] ?: PaykitOutcomeRank.OPEN
                if (attempt != null && rank == PaykitOutcomeRank.OPEN) {
                    effects()?.keepUnanswered(attempt, paid?.requestHash, paid?.period?.startsAt)
                }
            }
        }.onFailure { Logger.warn("Failed to keep that a Paykit payment may have gone out", it, context = TAG) }
        notifyChanged()
        result.isSuccess
    }

    // A file that can't be written now may be later. The next open of the wallet asks how the payment ended.
    private suspend fun keepLater(attemptId: String?, paid: PaidObligation?, wallet: NativeWallet) {
        do delay(KEEP_RETRY_DELAY) while (wallet() === wallet && !keepUnanswered(attemptId, paid))
    }

    private fun keepIfSentOut(key: String, payment: PaykitPayment) = synchronized(sentOutLock) {
        val isSentOut = when (val result = payment.result) {
            is PaykitPayResult.Outcome ->
                PaykitOutcomeRank.of(result.outcome) != PaykitOutcomeRank.FAILED &&
                    PaykitOutcomeRank.attemptId(result.outcome) !in failedAttempts

            // The payment's own attempt can say that nothing went out, as when the wallet closed first or its failure
            // was handled already. Without one, or while none can be read, it may have.
            is PaykitPayResult.Pending -> payment.attempt?.let {
                it.state != PaykitMethodAttempt.State.FAILED && it.attemptId !in failedAttempts
            } ?: true

            is PaykitPayResult.MayBePaid, is PaykitPayResult.Refused -> false
        }
        if (!isSentOut) return@synchronized
        sentOut += key
        val attemptId = (payment.result as? PaykitPayResult.Outcome)?.outcome?.let(PaykitOutcomeRank::attemptId)
            ?: payment.attempt?.attemptId
        if (attemptId != null) sentOutByAttempt[attemptId] = key
    }

    private fun releaseFailed(attemptId: String, payment: PaymentEntry?) = synchronized(sentOutLock) {
        failedAttempts += attemptId
        val sentOutKey = sentOutByAttempt.remove(attemptId)
        val paidKey = payment?.requestHash?.let { hash ->
            val id = RequestId(payment.payee, hash)
            payment.period?.let { PaykitIncomingRequest.key(id, it) } ?: PaykitIncomingRequest.key(id)
        }
        (paidKey ?: sentOutKey)?.let { sentOut -= it }
    }

    /**
     * The store was deleted: the payments that went out were that store's, and the next one may list their requests as
     * open again and holds none of the receipts asked for. A wallet restored next says itself what was dismissed.
     */
    fun forgetPayments() {
        _dismissed.update { emptyList() }
        synchronized(sentOutLock) {
            sentOut.clear()
            failedAttempts.clear()
            sentOutByAttempt.clear()
        }
        synchronized(payingLock) { neverMade.clear() }
        synchronized(keptEndsLock) {
            keptEnds = emptySet()
            keptCancels = emptySet()
            sentEnds = emptyMap()
        }
        receiptsAskedAtMs.clear()
        synchronized(ordersLock) {
            serviceRecords = emptyList()
            serviceRequests = emptyList()
            receivedContacts = null
        }
    }

    // The calls that pay without a request, by payee, until each has its answer and that is noted: Paykit takes every
    // one as another payment.
    private val contactPayments = ConcurrentHashMap<String, Any>()

    /**
     * Why [payContact] pays [publicKey] nothing now, null when it can, also once the user was [asked]. The journal
     * knows of an earlier payment also after its call was answered and after a restart, until it learns how that ended.
     */
    suspend fun contactHold(publicKey: String, asked: PaykitPayAgain? = null): PaykitContactHold? {
        val payee = PubkyPublicKeyFormat.toBytes(publicKey)?.toHex() ?: return null
        if (contactPayments.containsKey(payee)) return PaykitContactHold.UnderWay
        // Without an open wallet nothing can be paid, which asking for the contact's details then says.
        val wallet = listedWallet() ?: return null
        return runSuspendCatching { holdOf(payee, wallet.identity().toHex(), asked) }.getOrElse {
            Logger.warn("Failed to read the open payments to a contact", it, context = TAG)
            PaykitContactHold.Unknown
        }
    }

    // Read from the journal anew each time, as an earlier payment ends by itself.
    private suspend fun holdOf(payee: String, payer: String, asked: PaykitPayAgain?): PaykitContactHold? =
        withContext(ioDispatcher) {
            // One that names no payer can be the user's own.
            val isToPayee = { attempt: PaykitMethodAttempt ->
                attempt.paysFor == null && attempt.payee == payee && (attempt.payer == null || attempt.payer == payer)
            }
            // Those that never left hold nothing back, also while the node that looks up the others still starts.
            runCatching { journal.endNeverSent(isToPayee) }
                .onFailure { Logger.warn("Failed to end the unsent payments to a contact", it, context = TAG) }
            val since = journal.running.events()
            val attempts = journal.attempts()
            val open = attempts.filter { it.state == PaykitMethodAttempt.State.SUBMITTING && isToPayee(it) }
                .map { it.attemptId }.toSet()
            val again = PaykitPayAgain(payer, payee, open)
            val isAskedPaid = attempts.any {
                it.attemptId in asked?.attemptIds.orEmpty() && it.state == PaykitMethodAttempt.State.PAID
            }
            when {
                isAskedPaid || asked?.isBetweenSame(again) == false -> PaykitContactHold.Over
                open.any { journal.running.isMoving(it, since, ownCalls = 0) } -> PaykitContactHold.UnderWay
                open.isEmpty() || asked?.allows(again) == true -> null
                else -> PaykitContactHold.Open(again)
            }
        }

    /**
     * Pays a contact without a request, to exactly the reviewed [destination]. While an earlier payment to the contact
     * holds it back, see [contactHold], it is refused, unless the user agreed on the [screen] to pay beside every one
     * that is still open. Once one the user was asked about went through, it is refused for good. See [pay] for the
     * rest.
     */
    suspend fun payContact(
        publicKey: String,
        plan: PaykitPaymentPlan,
        destination: PaykitDestination,
        screen: PaykitPaymentScreen,
    ): PaykitPayment = untilPaid(screen) { watched ->
        val payee = PubkyPublicKeyFormat.toBytes(publicKey) ?: throw PaykitRequestsError.InvalidPublicKey()
        requireProfileStays()
        val wallet = openContactWallet()
        payingAlone(payee, wallet, screen.payAgain) { isAlone, onNoting ->
            if (destination.isPublic && isPaidPrivately(publicKey, destination.amount)) {
                return@payingAlone PaykitPayment(PaykitPayResult.Refused(DESTINATION_CHANGED), attempt = null)
            }
            val invoiced = invoiced(plan, destination)
            val reviewed = invoiced.copy(
                payee = PubkyPublicKeyFormat.fromBytes(payee),
                destination = destination,
                payAgain = screen.payAgain,
            )
            val payment = payReviewed(reviewed, obligation = null, wallet, watched, onNoting) {
                // Again as the last thing, as the earlier payment can go through while this one waits for its turn.
                if (!isAlone()) throw NotBegun()
                wallet.payWithoutRequest(payee, destination.amount, destination.paymentOptions)
            }
            // The payment method looks once more right before anything leaves.
            if (payment.attempt?.failure == PaykitPaymentFailure.EARLIER_PAID) refusedForEarlier() else payment
        }
    }

    /**
     * Has [pay] make a payment to [payee], unless an earlier one of the [wallet]'s identity holds it back, also after
     * what the user was [asked], or it isn't noted yet that one may have gone out. [pay] is told whether that is still
     * so, and hands over what notes that.
     */
    private suspend fun payingAlone(
        payee: ByteArray,
        wallet: NativeWallet,
        asked: PaykitPayAgain?,
        pay: suspend (isAlone: suspend () -> Boolean, onNoting: (Job) -> Unit) -> PaykitPayment,
    ): PaykitPayment {
        val key = payee.toHex()
        val call = Any()
        if (contactPayments.putIfAbsent(key, call) != null) return refusedForEarlier()
        var noting: Job? = null
        try {
            val payer = runSuspendCatching { wallet.identity().toHex() }.getOrNull()

            // Null when it can't be read.
            suspend fun isAlone(): Boolean? = runSuspendCatching { holdOf(key, checkNotNull(payer), asked) == null }
                .onFailure { Logger.warn("Failed to read the open payments to a contact", it, context = TAG) }
                .getOrNull()

            return when (isAlone()) {
                // Refused like a payment whose attempt can't be saved.
                null -> throw PaykitRailNotSent("journal unavailable")
                true -> pay({ isAlone() == true }) { noting = it }
                false -> refusedForEarlier()
            }
        } catch (_: NotBegun) {
            return refusedForEarlier()
        } finally {
            val free: CompletionHandler = { contactPayments.remove(key, call) }
            noting?.invokeOnCompletion(free) ?: free(null)
        }
    }

    private fun refusedForEarlier(): PaykitPayment {
        Logger.warn("Refused a payment to a contact, as an earlier one didn't end yet", context = TAG)
        return PaykitPayment(PaykitPayResult.Refused(EARLIER_UNANSWERED), attempt = null)
    }

    /**
     * Whether [publicKey] is saved, so its public endpoints are no substitute for its private list. Fails as
     * [contactDestinations] while Paykit gives no answer, which doesn't say that it isn't.
     */
    suspend fun isContact(publicKey: String): Boolean = withContext(ioDispatcher) {
        val wallet = openContactWallet()
        PubkyPublicKeyFormat.canonicalizedStored(publicKey) in answerOf { savedContacts(wallet) }
    }

    // As when the contact was saved since the review.
    private suspend fun isPaidPrivately(publicKey: String, amount: Amount): Boolean {
        if (!isContact(publicKey)) return false
        val own = runSuspendCatching { contactDestinations(publicKey, amount, isPublic = false, isEntered = true) }
        val refusal = own.exceptionOrNull() ?: return true
        return !PaykitContactPayment.isPaidPublicly(this, publicKey, refusal)
    }

    // Paykit decided, so its answer is recorded even when the caller, such as a closed sheet, no longer waits for it.
    private suspend fun decide(
        result: PaymentResult,
        wallet: NativeWallet,
        payment: UnansweredPayment,
    ): PaykitPayResult = withContext(NonCancellable) {
        notifyChanged()
        when (val decision = result.decision) {
            is PaymentDecision.Outcome -> {
                val rank = PaykitOutcomeRank.of(decision.outcome)
                Logger.info("Paykit answered a payment with '${rank.name}'", context = TAG)
                val answer = PaykitPayResult.Outcome(decision.outcome)
                val recording = scope.launch(start = CoroutineStart.UNDISPATCHED) { record(answer, payment, wallet) }
                if (rank == PaykitOutcomeRank.OPEN) payment.recording = recording
                // Paykit has it as paid for good, or tells its end later, so a user who looks on needn't wait for a
                // wallet that is busy.
                val isShownAtOnce = rank == PaykitOutcomeRank.PAID || rank == PaykitOutcomeRank.OPEN
                if (!isShownAtOnce || !payment.isShown()) recording.join()
                answer
            }

            is PaymentDecision.Error -> refusedResult(decision.error, wallet, hasBegun = payment.attemptId != null)
        }
    }

    // Acts on the outcome Paykit answered, if any, and on what the feed brought of [payment] before. The pay went
    // through: a failure to record it never fails it, and the feed hands the outcome over again, as it is not
    // acknowledged.
    private suspend fun record(
        result: PaykitPayResult?,
        payment: UnansweredPayment,
        wallet: NativeWallet,
    ) = withContext(NonCancellable) {
        runSuspendCatching {
            outcomesMutex.withLock {
                unanswered -= payment
                val answer = (result as? PaykitPayResult.Outcome)?.outcome
                // The strongest first, so none is told that another one overtook.
                val outcomes = (payment.outcomes + listOfNotNull(answer)).sortedByDescending(PaykitOutcomeRank::of)
                // Before the feed can bring the end, which would then be told next to the screen that shows it.
                if (leavesEndToScreen(result)) {
                    val attemptId = answer?.let(PaykitOutcomeRank::attemptId) ?: payment.attemptId
                    attemptId?.let { effects()?.leaveToScreen(it, payment::isShown) }
                }
                applyOutcomes(outcomes, wallet) { payment.isShown() && isLeftToScreen(it, result) }
            }
        }.onFailure {
            Logger.warn(
                "Failed to handle a Paykit payment outcome: '${PaykitWalletService.describe(it)}'",
                context = TAG,
            )
        }
    }

    /**
     * Whether the screen that made a payment goes on to tell its [outcome] once it has the [result]: the end that was
     * answered, or any one while it waits for that. A refusal says that nothing was sent. No screen tells that a
     * payment may have gone out.
     */
    private fun isLeftToScreen(outcome: PaymentOutcome, result: PaykitPayResult?): Boolean {
        val end = PaykitOutcomeRank.of(outcome).takeIf { it >= PaykitOutcomeRank.FAILED } ?: return false
        return leavesEndToScreen(result) || when (result) {
            is PaykitPayResult.Outcome -> PaykitOutcomeRank.of(result.outcome) == end
            is PaykitPayResult.Refused -> end == PaykitOutcomeRank.FAILED
            is PaykitPayResult.Pending, is PaykitPayResult.MayBePaid, null -> false
        }
    }

    /** Whether the screen that made a payment waits for its end after the [result]. */
    private fun leavesEndToScreen(result: PaykitPayResult?): Boolean = when (result) {
        is PaykitPayResult.Outcome -> PaykitOutcomeRank.of(result.outcome) < PaykitOutcomeRank.FAILED
        is PaykitPayResult.Pending -> true
        is PaykitPayResult.MayBePaid, is PaykitPayResult.Refused, null -> false
    }

    // Paykit answers a payment that may have gone out with its outcome, also when the wallet stopped meanwhile, so an
    // error that says what failed paid nothing. One that doesn't, once the method has begun to pay, or that refuses
    // nothing, as when the wallet closes, may hide a payment: it is pending, never "nothing was sent". Before that
    // nothing was sent, as when a read before the payment got no answer, unless Paykit kept what it sends by itself.
    private fun mayHavePaid(error: WalletException, hasBegun: Boolean) = when (error) {
        is WalletException.OutcomeUnknown -> hasBegun || error.failure.keptBatch() != null
        is WalletException.Storage -> hasBegun
        else -> hasBegun && failure(error) == null
    }

    // Only an error of Paykit's own can prove that nothing went out, so any other leaves the outcome unknown.
    private suspend fun unlessUnknown(hasBegun: () -> Boolean, pay: suspend () -> PaymentResult): PaymentResult? =
        runSuspendCatching { pay() }.getOrElse { error ->
            if (error is NotBegun || error is WalletException && !mayHavePaid(error, hasBegun())) throw error
            Logger.warn("Paykit payment outcome unknown: '${PaykitWalletService.describe(error)}'", context = TAG)
            notifyChanged()
            null
        }

    private fun refusedResult(error: WalletException, wallet: NativeWallet, hasBegun: Boolean): PaykitPayResult {
        if (mayHavePaid(error, hasBegun)) {
            Logger.warn("Paykit payment outcome unknown: '${PaykitWalletService.describe(error)}'", context = TAG)
            return PaykitPayResult.Pending
        }
        val code = refusalCode(error) ?: PaykitWalletService.describe(error)
        logRefused(code)
        if (PaykitWalletService.isPaused(error)) onPaused(wallet)
        return refusal(error) ?: PaykitPayResult.Refused(code)
    }

    private fun logRefused(code: String) = Logger.warn("Refused a Paykit payment with code '$code'", context = TAG)

    private fun failure(error: WalletException) = when (error) {
        is WalletException.NeedsUser -> error.failure
        is WalletException.RetryLater -> error.failure
        is WalletException.OutcomeUnknown -> error.failure
        is WalletException.NotSent -> error.failure
        is WalletException.Permanent -> error.failure
        is WalletException.Recovery -> error.failure
        else -> null
    }

    /**
     * Subscribes to the proposal [request], held after a restore or not, and returns the payment due now. Its ways are
     * read before the acceptance, which approves the payment too, so Paykit refuses one that changed since. A
     * subscription is accepted without an Allowance, so nothing pays the later periods by itself.
     */
    suspend fun subscribe(request: PaykitIncomingRequest): PaykitSubscriptionAcceptance = withContext(ioDispatcher) {
        val subject = PaykitActionsUnderWay.Subject.Subscription(PaykitIncomingRequest.key(request.id))
        val wallet = openWallet()
        underWay.onStep(subject)
        val destinations = proposedDestinations(request, onRead = { underWay.onStep(subject) })
        underWay.onStep(subject)
        // The screen says what a held one means before the user answers, so only that refusal is confirmed here.
        val held = request.held?.let { AcceptOptions(possiblyCancelledConfirmed = it, blockedConfirmed = null) }
        val sent = runSuspendCatching { wallet.acceptSubscription(request.id, held) }.onFailure {
            onCallFailed(it)
            val code = (it as? WalletException)?.let(::failure)?.code()
            if (code in REQUEST_ENDED) {
                // The screens can still show it open.
                notifyChanged()
                throw if (code == DEADLINE_PASSED) PaykitRequestsError.Expired() else PaykitRequestsError.Unavailable()
            }
            // What waits there can be this acceptance, given before a restart.
            if (it.isBehindKept()) return@withContext PaykitSubscriptionAcceptance.Kept
            // One accepted earlier, as on another device, is subscribed to all the same.
            if (code != SUBSCRIBED) throw it
        }.getOrNull()
        if (sent?.delivery is MessageDelivery.Kept) {
            onMessageLeft(true)
            return@withContext PaykitSubscriptionAcceptance.Kept
        }
        underWay.onAnswered(subject)
        notifyChanged()
        onChangedByUser()
        // The acceptance went out: a caller gone meanwhile still gets the subscription's reminders.
        withContext(NonCancellable) { rescheduleReminders() }
        // Accepted all the same when that can't be read: the payment then waits in the list.
        val requests = runSuspendCatching { withoutPaidWith { recurringRequests() } }.onFailure {
            Logger.warn(
                "Failed to read the first payment of a subscription: '${PaykitWalletService.describe(it)}'",
                context = TAG,
            )
        }.getOrNull() ?: return@withContext PaykitSubscriptionAcceptance.Sent(null)
        underWay.onStep(subject)
        val subscription = requests.firstOrNull { PaykitIncomingRequest.key(it.id) == subject.id }
        // As last read, it doesn't show the acceptance yet.
        if (subscription?.isUnread == true) return@withContext PaykitSubscriptionAcceptance.Sent(null)
        // One Paykit pays nothing of is no success.
        if (subscription?.isRenewing != true) throw PaykitRequestsError.Unavailable()
        // Accepted earlier, its first period can be paid already, so what is due now gets a review of its own.
        val approved = destinations.takeIf { sent != null }
        val first = subscription.duePayments().firstOrNull { it.isPayable }
            ?.let { due -> PaykitFirstPayment(due, approved.takeIf { due.period == request.period }) }
        PaykitSubscriptionAcceptance.Sent(first)
    }

    /**
     * The ways the first period of the proposal [request] can go now; null before it starts or while none is known. One
     * that may be paid already has none, so that its payment gets a review of its own, which says so. [onRead] is for
     * the end of the feed's read before that.
     */
    private suspend fun proposedDestinations(
        request: PaykitIncomingRequest,
        onRead: suspend () -> Unit,
    ): List<PaykitDestination>? {
        val startsAt = request.period?.startsAt?.toLong() ?: return null
        if (startsAt > clock.nowMs()) return null
        return runSuspendCatching { periodDestinations(request, isReviewed = false, onRead = onRead) }
            .onFailure { Logger.info("Can't tell yet where a subscription is paid: '${it.message}'", context = TAG) }
            .getOrNull()
    }

    /**
     * Takes a request off the user's list: a subscription's due period is only no longer asked for here, and the
     * subscription goes on; any other request is declined.
     */
    suspend fun dismiss(request: PaykitIncomingRequest) {
        // The list waits for it, and the user mustn't.
        endAutomaticPayment()
        val period = request.period
        if (!request.isSubscribed || period == null) {
            return decline(
                request.id,
                before = { if (!request.isRecurring) leaveDeclined(request, it) },
                onEnded = { noteDismissed(request.key) },
            )
        }
        withContext(ioDispatcher + NonCancellable) {
            val wallet = openWallet()
            val identity = wallet.identity()
            closeRequests { it == request.key }
            val key = PaykitIncomingRequest.key(request.id)
            walletBackup.update {
                // A wipe may have cleared it for the next wallet meanwhile.
                if (wallet() !== wallet) throw PaykitWalletClosedError()
                it.withDismissedPeriod(identity, key, period.startsAt)
            }
            noteDismissed(request.key)
            notifyChanged()
            moveReminders()
        }
    }

    private fun noteDismissed(key: String) {
        // First, so no list that counts it as known shows what was read before it.
        expireReads()
        _dismissed.update { it + key }
    }

    // Nobody waits for the reminders, as they can wait for a payment under an Allowance.
    private fun moveReminders() = scope.launch {
        rescheduleReminders { withoutPaidWith { readingForReminders { recurringRequests() } } }
    }

    // Before the call, so no Allowance pays it either when the app closes before Paykit keeps the decline.
    private suspend fun leaveDeclined(request: PaykitIncomingRequest, wallet: NativeWallet) {
        // First: one an Allowance may still pay doesn't open by itself, and one left to the user does.
        markDeclined(request)
        leaveToUser(request.key) { wallet() === wallet }
    }

    // A period paid or a subscription ended here moves its reminder now, not at the next `receive`.
    private suspend fun rescheduleReminders(
        read: suspend () -> List<PaykitIncomingRequest> = { withoutPaidWith { recurringRequests() } },
    ) {
        runSuspendCatching { scheduleReminders(read) }
            .onFailure { Logger.warn("Failed to reschedule subscription reminders", it, context = TAG) }
    }

    /**
     * Declines the request, to the end even when the screen that asked for it closes. Paykit refuses that while a
     * payment of it is under way or may have gone out, and the request stays. Fails with
     * [PaykitRequestsError.Unavailable] when it had ended before, as on another device. [before] runs first, to the
     * end as well and with the same wallet, and [onEnded] once it is declined, before the lists reload.
     */
    suspend fun decline(
        id: RequestId,
        before: suspend (NativeWallet) -> Unit = {},
        onEnded: () -> Unit = {},
    ) {
        end(id, openWallet(), before, onEnded, waitsForReminders = false) { reject(id, it) }
    }

    /**
     * Ends a subscription the user pays, to the end as [decline] does, so no later period is due. Returns whether
     * Paykit still has it to send, or something it kept earlier.
     */
    suspend fun endSubscription(id: RequestId): Boolean = keptOrBehind { endSubscription(id, openWallet()) }

    private suspend fun endSubscription(id: RequestId, wallet: NativeWallet): Boolean =
        end(id, wallet) { it.cancelRequest(id, null) }

    // Only for the user's own ends: one behind what Paykit kept earlier was not kept itself, so others have to fail.
    private suspend fun keptOrBehind(call: suspend () -> Boolean): Boolean =
        runSuspendCatching { call() }.getOrElse { if (it.isBehindKept()) true else throw it }

    /**
     * Takes note of a call that failed, as it can have left a message for a contact all the same: the next read of the
     * feed finishes that. It comes at once with [readsNow], which a call the feed itself makes again doesn't ask for:
     * one that keeps failing would have the feed read without a pause.
     */
    private fun onCallFailed(error: Throwable, readsNow: Boolean = true) {
        if (error.leavesMessage()) onMessageLeft(readsNow)
    }

    /**
     * Runs a [call] that ends a request, and returns whether it had ended before, as the [ended] refusals say. One
     * whose end Paykit kept to send it later, which [onKept] notes, counts as ended by the call, as the user would else
     * end it a second time.
     */
    private suspend fun ending(
        onKept: () -> Unit,
        ended: Set<String> = REQUEST_ENDED,
        call: suspend () -> Unit,
    ): Boolean {
        runSuspendCatching { call() }.onFailure {
            // Noted first, so the read that follows counts for it.
            if (it.isKept()) onKept()
            onCallFailed(it)
            if (!it.isKept()) {
                if (refusalCode(it) in ended) return true
                throw it
            }
            Logger.warn("Paykit kept the end of a request: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        return false
    }

    // Returns whether Paykit kept the end to send it later.
    private suspend fun end(
        id: RequestId,
        wallet: NativeWallet,
        before: suspend (NativeWallet) -> Unit = {},
        onEnded: () -> Unit = {},
        waitsForReminders: Boolean = true,
        answer: suspend (NativeWallet) -> Unit,
    ): Boolean = withContext(ioDispatcher + NonCancellable) {
        before(wallet)
        // At once: Paykit takes the answer only after a payment under way, which then sends nothing any more. That
        // can be one of a subscription's Billing Period.
        val key = PaykitIncomingRequest.key(id)
        closeRequests { PaykitIncomingRequest.isOf(it, key) }
        var isKept = false
        val hadEnded = ending(
            // Until the record says so, Paykit itself leaves the request to the user, also after a restart.
            onKept = {
                isKept = true
                synchronized(keptEndsLock) { keptEnds += key }
            },
        ) { answer(wallet) }
        if (!isKept) underWay.onAnswered(PaykitActionsUnderWay.Subject.Subscription(key))
        if (!hadEnded) onEnded()
        notifyChanged()
        onChangedByUser()
        if (waitsForReminders) rescheduleReminders() else moveReminders()
        if (hadEnded) throw PaykitRequestsError.Unavailable()
        isKept
    }

    private suspend fun reject(id: RequestId, wallet: NativeWallet) {
        runSuspendCatching { wallet.rejectRequest(id, null) }.getOrElse {
            if (refusalCode(it) != ALREADY_ACCEPTED) throw it
            wallet.cancelRequest(id, null)
        }
    }

    private fun beingPaid(): List<PaykitReviewedRequest> =
        listOfNotNull(plans.current?.request) + journal.running.requests() +
            synchronized(paidAgain) { paidAgain.toList() }

    private fun closeRequests(isEnded: (key: String) -> Boolean) =
        beingPaid().filter { isEnded(it.key) }.forEach { it.close() }

    /** A payment under the Allowance [id] that is still being prepared sends nothing any more. */
    fun closeAllowance(id: String) = beingPaid().filter { it.allowance == id }.forEach { it.close() }

    // Paykit waits only so long for a payment, so what it learns afterwards can still stop one that is being prepared.
    private suspend fun closeEndedRequests(wallet: NativeWallet) {
        if (beingPaid().isEmpty()) return
        // A payment under way here shows as being paid until it ended, so a paid request was paid another way.
        val ended = oneTimeRead.of(wallet).whole(wallet).entries
            .filter { it.status in ENDED || it.receipt != null || PaykitIncomingRequest.isContradictory(it) }
            .map { PaykitIncomingRequest.key(it.id) }.toSet()
        closeRequests { it in ended }
    }

    private suspend fun closeBlockedRequests(wallet: NativeWallet) {
        if (beingPaid().isEmpty()) return
        val blocked = blockedRead.of(wallet)
        closeRequests { key -> blocked.any(key::startsWith) }
    }

    private suspend fun closeEndedPeriods(wallet: NativeWallet) {
        if (beingPaid().none { PaykitIncomingRequest.isPeriod(it.key) }) return
        val requests = recurringRead.of(wallet).whole(wallet).entries
        val stopped = requests.filter { it.status in STOPPED || PaykitIncomingRequest.isContradictory(it) }
            .map { PaykitIncomingRequest.key(it.id) }
        val paid = requests.flatMap { request ->
            request.periods.filter { it.paid }.map { PaykitIncomingRequest.key(request.id, it.billingPeriod) }
        }.toSet()
        closeRequests { key -> key in paid || stopped.any { PaykitIncomingRequest.isOf(key, it) } }
    }

    /**
     * Whether the user blocked the payee of [request], which can stay listed all the same. It decides on a payment, so
     * it asks the wallet itself.
     */
    suspend fun isPayeeBlocked(request: PaykitIncomingRequest): Boolean =
        withContext(ioDispatcher) { request.id.payee.toHex() in blockedPeers(openWallet()) }

    // Whom the user blocked, from the wallet's own copy: nothing asks the server.
    private suspend fun blockedPeers(wallet: NativeWallet): Set<String> =
        lastBlocked.keep { wallet.blockedCounterparties().map { it.toHex() }.toSet() }

    /**
     * Has the lists read anew when they go by others than [blocked], whom the server just named: another app blocked or
     * unblocked someone, which the wallet's own copy has from that answer on without an event.
     */
    fun onBlocksFetched(blocked: List<ByteArray>) {
        // Paykit marks the requests itself, and a read of them can begin before anything asks who is blocked. Nobody
        // counts as blocked until then, so a launch reads them again only when the server names someone.
        val known = blockedRead.lastValue ?: emptySet<String>().takeIf { requestsRead.hasBegun }
        if (known != null && blocked.mapTo(mutableSetOf()) { it.toHex() } != known) notifyChanged()
    }

    // The event of another app's block comes before Paykit's own list has it, which a later read without events brings.
    private suspend fun isBlockListChanged(wallet: NativeWallet): Boolean {
        val blocked = runSuspendCatching { blockedRead.of(wallet) }.getOrElse {
            Logger.warn("Failed to read who is blocked: '${PaykitWalletService.describe(it)}'", context = TAG)
            return false
        }
        val before = blockedAtRead?.takeIf { it.wallet === wallet }?.peers.orEmpty()
        blockedAtRead = BlockList(wallet, blocked)
        return blocked != before
    }

    // endregion

    // region Payee

    /**
     * Sends a request to [payer] for [price], payable to [endpoints], and keeps the order. When [watch] lets it keep
     * none, nothing goes out, and this ends as canceled. The sign-in it is made in can end first, as [isCurrent] tells:
     * it then fails with [PubkyContactError.SignInChanged], and nothing goes out either.
     */
    suspend fun sendRequest(
        payer: String,
        price: PaykitRequestPrice,
        note: String,
        expiresAtMs: Long?,
        endpoints: List<ListEndpoint>,
        watch: PaykitSendWatch? = null,
        isCurrent: () -> Boolean = { true },
    ): PaykitSentRequest = withContext(ioDispatcher) {
        val wallet = openWallet()
        val order = PaykitSentRequest(
            id = UUID.randomUUID().toString(),
            payer = payer,
            sats = price.sats ?: 0uL,
            note = note,
            createdAtMs = clock.nowMs(),
            expiresAtMs = expiresAtMs,
            invoice = endpoints.firstOrNull { it.identifier == PaykitBitcoin.LIGHTNING_BOLT11 }?.payload,
            address = endpoints.firstOrNull { PaykitBitcoin.isOnchain(it.identifier) }?.payload,
            usdCents = price.amount.atomic.takeIf { price.amount.asset == PaykitAsset.USD },
            usdtUnits = price.usdtUnits,
            appId = runSuspendCatching { wallet.appId().toHex() }.getOrNull(),
        )
        send(order, price.rates, endpoints, wallet, watch, isCurrent)
    }

    /** Where a request asks for USDT: this wallet's own address, the same for every request. */
    suspend fun usdtEndpoint(): ListEndpoint = withContext(ioDispatcher) {
        ListEndpoint(PaykitUsdtProfile.IDENTIFIER, usdtAddress())
    }

    /**
     * Proposes the subscription [draft] to [payer]. It names no destination: each period is paid to the endpoints the
     * payer finds then, of the kinds the user accepts. [watch] and [isCurrent] are asked as for [sendRequest].
     */
    suspend fun sendSubscription(
        payer: String,
        draft: PaykitSubscriptionDraft,
        watch: PaykitSendWatch? = null,
        isCurrent: () -> Boolean,
    ): PaykitSentRequest = withContext(ioDispatcher) {
        val nowMs = clock.nowMs()
        val order = PaykitSentRequest(
            id = UUID.randomUUID().toString(),
            payer = payer,
            sats = draft.amount.atomic.takeIf { draft.amount.asset == PaykitAsset.BTC } ?: 0uL,
            note = draft.name,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + draft.expiresIn.inWholeMilliseconds,
            usdCents = draft.amount.atomic.takeIf { draft.amount.asset == PaykitAsset.USD },
            frequency = draft.frequency,
            description = draft.description.ifEmpty { null },
            iconUri = draft.iconUri,
            acceptedEndpointIdentifiers = draft.acceptedEndpointIdentifiers,
        )
        val rates = PaykitRequestPricing.rates(
            requested = draft.amount.asset,
            endpoints = draft.acceptedEndpointIdentifiers,
            market = null,
            at = clock.now(),
        )
        runSuspendCatching { send(order, rates, endpoints = null, openWallet(), watch, isCurrent) }
            .getOrElse { throw if (isTooLong(it)) PaykitRequestsError.SubscriptionTooLong() else it }
    }

    // Its name goes out as the payment reference, which has a limit of its own.
    private fun isTooLong(error: Throwable): Boolean = when (error) {
        is WalletException.InvalidInput -> error.field == "payment_reference"
        is WalletException -> failure(error)?.code() == "message_too_large"
        else -> false
    }

    private suspend fun send(
        order: PaykitSentRequest,
        rates: List<ConversionRate>,
        endpoints: List<ListEndpoint>?,
        wallet: NativeWallet,
        watch: PaykitSendWatch?,
        isCurrent: () -> Boolean,
    ): PaykitSentRequest {
        val peer = PubkyPublicKeyFormat.toBytes(order.payer) ?: throw PaykitRequestsError.InvalidPublicKey()
        // Asked with the wallet in hand: it is the sign-in's own, and one closed since sends nothing.
        if (!isCurrent()) throw PubkyContactError.SignInChanged
        // The last thing before the order is kept: from here on the request goes out, whether or not the user leaves.
        if (watch?.mayKeep() == false) throw CancellationException("The send ended before its order was kept")
        synchronized(ordersLock) { sendsInFlight += order.id }
        val sent = try {
            // The order is kept before the request goes out, so a crash in between can still be matched (host guide,
            // "Selling with a request"). It is listed as being sent meanwhile, as the user can have left. What was read
            // of the wallet still holds, and is all the lists get until the wallet has sent it.
            mutateOrders(wallet) { it + order }
            watch?.onKept(order)
            _changes.tryEmit(Unit)
            sendNow(order, draft(order, rates, endpoints), peer, wallet, watch)
        } finally {
            synchronized(ordersLock) { sendsInFlight -= order.id }
        }
        return tried(sent, wallet)
    }

    /**
     * [order] as it stands once Paykit tried its request, which it does right after the call that keeps it. The payer's
     * server can take long to answer, so this holds up no other send and not the close of the wallet, and the screen
     * goes on before it ends, see [PaykitRequestSender]. The request goes out whatever becomes of this.
     */
    private suspend fun tried(order: PaykitSentRequest, wallet: NativeWallet): PaykitSentRequest {
        val msgId = order.msgId?.takeIf { order.status == PaykitSentRequest.Status.SENDING } ?: return order
        return runSuspendCatching {
            if (status(wallet.messageDeliveryAfterTry(msgId)) != PaykitSentRequest.Status.SENDING) {
                if (followDeliveries(wallet)) notifyChanged()
            }
            order(order.id)
        }.onFailure {
            Logger.debug(
                "Stopped following a Paykit request's first try: '${PaykitWalletService.describe(it)}'",
                context = TAG,
            )
        }.getOrNull() ?: order
    }

    private fun draft(order: PaykitSentRequest, rates: List<ConversionRate>, endpoints: List<ListEndpoint>?) =
        RequestDraft(
            amount = amountOf(order),
            destination = endpoints?.let { RequestDestination.Endpoints(it) } ?: RequestDestination.Any,
            paymentReference = PaykitPaymentReference.of(order.note, order.id),
            proposalExpiresAtMs = order.expiresAtMs?.toULong(),
            paymentDeadlineMs = order.paymentDeadlineMs?.toULong(),
            // An empty list goes along as it is, for Paykit to refuse: none at all would mean any way to pay.
            acceptedEndpointIdentifiers = order.acceptedEndpointIdentifiers.takeIf { order.frequency != null },
            conversion = rates.takeIf { it.isNotEmpty() }?.let { RequestConversion.Fixed(it) },
            recurrence = order.recurrence,
            periodDeadlineS = null,
            perPeriodEndpoints = false,
            metadataJson = order.frequency?.let {
                PaykitSubscriptionMetadata(order.description, iconUri = order.iconUri)
                    .toJson(order.note).encodeToByteArray()
            },
            inviteCode = null,
        )

    private suspend fun sendNow(
        order: PaykitSentRequest,
        draft: RequestDraft,
        peer: ByteArray,
        wallet: NativeWallet,
        watch: PaykitSendWatch?,
    ): PaykitSentRequest {
        val sent = runSuspendCatching { wallet.sendRequestUnlessSlow(peer, draft) }
            .getOrElse { return lookedUp(order, it, wallet, watch) }
        // One Paykit keeps is sent by the next read of the feed, and by no pass before that.
        if (sent.delivery is MessageDelivery.Kept) onMessageLeft(true) else onChangedByUser()

        // A payment to the request's own address may have been found meanwhile, which stays.
        fun PaykitSentRequest.sent() = copy(
            requestHash = sent.request?.requestHash?.toHex(),
            msgId = sent.msgId,
            status = if (isUnanswered) status(sent.delivery) else status,
        )
        // The request is out, so a failure to record that never fails the send: the user would send a second one. The
        // feed follows the kept order to its record.
        val recorded = runSuspendCatching {
            mutateOrders(wallet) { orders -> orders.map { if (it.id == order.id) it.sent() else it } }
            synchronized(ordersLock) { orders.load() }.firstOrNull { it.id == order.id }
        }.onFailure { Logger.warn("Failed to record a sent Paykit request", it, context = TAG) }.getOrNull()
        notifyChanged()
        return recorded ?: order.sent()
    }

    // A request without an answer is kept once the user waited for one: Paykit then sends it with the next read of the
    // feed. It is asked for until the call ends, as Paykit takes that only while the request's first try is under way.
    private suspend fun NativeWallet.sendRequestUnlessSlow(peer: ByteArray, draft: RequestDraft) = coroutineScope {
        val impatience = launch {
            while (true) {
                delay(PaykitRequestSender.ANSWER_WAIT)
                stopWaitingForFirstTry()
            }
        }
        try {
            sendRequest(peer, draft)
        } finally {
            impatience.cancel()
        }
    }

    /**
     * What became of [order], whose send ended in [error]. Any error Paykit answered with says that no request exists,
     * but [MAYBE_SENT]. After that one, or an error that isn't Paykit's, a second send could reach the payer beside the
     * first, so this throws only once the feed shows that there is no first one. While that can't be read, the order
     * stays sending, and the feed decides it later. An order without a request goes, unless [watch] says that the user
     * took it as on its way: that one stays, as failed.
     */
    private suspend fun lookedUp(
        order: PaykitSentRequest,
        error: Throwable,
        wallet: NativeWallet,
        watch: PaykitSendWatch?,
    ): PaykitSentRequest {
        if (error is WalletException.Closed) throw error
        val isRefused = error is WalletException && failure(error)?.code() != MAYBE_SENT
        // One that ended unclear is looked up right here, which reads the feed.
        onCallFailed(error, readsNow = isRefused)
        if (!isRefused) {
            Logger.warn("Paykit request's send ended unclear: '${PaykitWalletService.describe(error)}'", context = TAG)
            // The kept requests and the sends under way are read in one go: a twin has its record or is still sending.
            val (activity, saved) = runSuspendCatching {
                activityOfWholeFeed(wallet)?.let { activity ->
                    synchronized(ordersLock) { orders.load().takeUnless { hasTwinInFlight(order, it) } }
                        ?.let { activity to it }
                }
            }.onFailure {
                Logger.warn(
                    "Failed to look up a Paykit request's send: '${PaykitWalletService.describe(it)}'",
                    context = TAG,
                )
            }.getOrNull() ?: return order
            recordOf(order, activity.records, saved)?.let { return link(order, it, wallet) }
            if (!activity.isComplete) return order
        }
        val staysListed = watch?.mayDrop() == false
        runCatching { endUnsent(order, staysListed) }.onSuccess { isChanged -> if (isChanged) notifyChanged() }
        val isRecipientUnavailable = (error as? WalletException)?.let(::failure)?.code() in RECIPIENT_REFUSALS
        throw if (isRecipientUnavailable) PaykitRequestsError.RecipientUnavailable() else error
    }

    private fun link(order: PaykitSentRequest, record: PayeeRequest, wallet: NativeWallet): PaykitSentRequest {
        runCatching {
            mutateOrders(wallet) { orders -> orders.map { if (it.id == order.id) it.linkedTo(record) else it } }
        }.onFailure { Logger.warn("Failed to record a sent Paykit request", it, context = TAG) }
        notifyChanged()
        onChangedByUser()
        return order.linkedTo(record)
    }

    private class SoldActivity(val records: List<PayeeRequest>, val isComplete: Boolean, val isLoading: Boolean)

    private suspend fun soldActivity(wallet: NativeWallet): SoldActivity {
        val activity = wallet.payeeActivity().whole(wallet)
        // Each record Paykit can't open may be any request's.
        return SoldActivity(
            activity.own(wallet),
            isComplete = activity.leftOut == 0uL,
            isLoading = activity.notLoaded > 0uL,
        )
    }

    // What this wallet sold, once its feed was read to the end; null while something may still be missing.
    private suspend fun activityOfWholeFeed(wallet: NativeWallet): SoldActivity? {
        repeat(MAX_FEED_READS) {
            when (readFeed(wallet)) {
                PaykitFeedReadEnd.COMPLETE -> return soldActivity(wallet)
                PaykitFeedReadEnd.DEFERRED, PaykitFeedReadEnd.INCOMPLETE -> return null
                PaykitFeedReadEnd.MORE -> Unit
            }
        }
        return null
    }

    // Decides the requests whose send ended without an answer, also when the app was closed during it: one with a
    // record was sent, and one without never was, unless Paykit can't open every record. The feed is read after those
    // sends ended, so none is judged by an older read.
    private suspend fun decideUnclearSends(wallet: NativeWallet) {
        val unclear = unclearSends()
        if (unclear.isEmpty()) return
        val activity = activityOfWholeFeed(wallet) ?: return
        if (decideSends(unclear, activity, wallet)) notifyChanged()
    }

    private fun unclearSends(): Set<String> = synchronized(ordersLock) {
        orders.load().filter { it.isSendUnclear && it.id !in sendsInFlight }.map { it.id }.toSet()
    }

    // By the activity of a feed read after they ended. Returns whether one changed.
    private fun decideSends(unclear: Set<String>, activity: SoldActivity, wallet: NativeWallet): Boolean =
        mutateOrders(wallet) { orders ->
            orders.indices.fold(orders) { decided, index ->
                val order = decided[index]
                if (order.id !in unclear || !order.isSendUnclear) return@fold decided
                // The record found could be the one of a send still under way, so that one takes it first.
                if (hasTwinInFlight(order, decided)) return@fold decided
                val record = recordOf(order, activity.records, decided)
                val mayMissRecord = !activity.isComplete || activity.isLoading && order.mayHaveMoved()
                if (record == null && mayMissRecord) return@fold decided
                decided.toMutableList().apply { set(index, record?.let(order::linkedTo) ?: order.neverSent()) }
            }
        }

    // Paykit moves the record of a payment only once its request's expiry is past, and a subscription's never.
    private fun PaykitSentRequest.mayHaveMoved() =
        frequency == null && (expiresAtMs == null || isPastExpiry(clock.nowMs()))

    /** Whether a send under way asks for the same as [order], so that nothing in their records tells the two apart. */
    private fun hasTwinInFlight(order: PaykitSentRequest, orders: List<PaykitSentRequest>): Boolean {
        val inFlight = synchronized(ordersLock) { sendsInFlight - order.id }
        return orders.any { it.id in inFlight && it.hasTermsOf(order) }
    }

    private fun PaykitSentRequest.hasTermsOf(other: PaykitSentRequest): Boolean =
        amount == other.amount && note == other.note && invoice == other.invoice && address == other.address &&
            recurrence == other.recurrence &&
            isSameExpiry(expiresAtMs?.toULong(), other.expiresAtMs?.toULong()) &&
            PubkyPublicKeyFormat.matches(payer, other.payer)

    // An order from the backup of an iPhone has its time rounded to the millisecond, where its terms have it cut off.
    private fun isSameExpiry(one: ULong?, other: ULong?): Boolean =
        if (one == null || other == null) one == other else maxOf(one, other) - minOf(one, other) <= 1uL

    /**
     * The record of [order]'s request, by the payment reference it was sent with. A note is the reference of every
     * request that carries it, so the payer, the amount, the expiry and the order's own invoice or address, or a
     * subscription's periods, must be the record's too, and one that another order holds is not this one's.
     */
    private fun recordOf(
        order: PaykitSentRequest,
        records: List<PayeeRequest>,
        orders: List<PaykitSentRequest>,
    ): PayeeRequest? {
        val peer = PubkyPublicKeyFormat.toBytes(order.payer) ?: return null
        val reference = PaykitPaymentReference.of(order.note, order.id)
        val amount = amountOf(order)
        val linked = orders.mapNotNullTo(mutableSetOf()) { it.requestHash }
        return records.firstOrNull { record ->
            val hash = record.requestHash?.toHex()
            val bitcoin = (record.destination as? RequestDestination.Endpoints)?.endpoints.orEmpty()
                .filter { it.identifier != PaykitUsdtProfile.IDENTIFIER }.map { it.payload }
            hash != null && hash !in linked && record.paymentReference == reference &&
                record.recurring == (order.recurrence != null) && record.recurrence == order.recurrence &&
                record.payer.contentEquals(peer) && record.amount == amount &&
                isSameExpiry(record.proposalExpiresAtMs, order.expiresAtMs?.toULong()) &&
                bitcoin.toSet() == setOfNotNull(order.invoice, order.address)
        }
    }

    /**
     * Whom each request gave its address and invoice, which tell the payer of a received payment: those this wallet
     * sent and those of the identity's connected services.
     */
    internal fun receivedPaymentContacts(): PaykitReceivedPaymentContacts = synchronized(ordersLock) {
        receivedContacts
            ?: PaykitReceivedPaymentContacts.from(orders.load() + serviceRequests).also { receivedContacts = it }
    }

    /** What the identity's connected services, such as a shop, sold, as last read. */
    internal fun serviceRecords(): List<PayeeRequest> = synchronized(ordersLock) { serviceRecords }

    /** Whether a request of this identity asks for savings at [address], which is then one of this wallet's own. */
    internal fun hasRequestAddress(address: String): Boolean =
        receivedPaymentContacts().contactsForAddresses(listOf(address)).isNotEmpty()

    /** The requests this identity sent, without those to a contact it blocked, as on Bitkit 3.2. */
    suspend fun sentRequests(): List<PaykitSentRequest> = readSent().requests

    /**
     * What [sentRequests] gives, for the lists that show it beside other requests, with when that was read. Nothing
     * once its file is damaged, as no later read gets over that; the file stays as it is.
     */
    suspend fun sentForLists(): PaykitSentRead = try {
        readSent()
    } catch (e: SerializationException) {
        Logger.warn("Failed to decode the sent requests: '${PaykitWalletService.describe(e)}'", context = TAG)
        PaykitSentRead(emptyList(), clock.nowMs())
    }

    private suspend fun readSent(): PaykitSentRead = sentExpiry.reading {
        val wallet = wallet()
        val startedMs = clock.nowMs()
        val blocked = wallet?.let { blockedRead.of(it) }.orEmpty()
        val expiredAtMs = sentRequests(blocked).filter { it.isOverdue(startedMs) && !it.isSendUnclear }
            .mapNotNull { it.expiresAtMs }.maxOrNull()
        val answers = if (wallet == null || expiredAtMs == null) {
            null
        } else {
            lastAnswers.keep { sentAnswers(activityRead.timed(wallet, sinceMs = expiredAtMs), wallet) }
        }
        // Last, so that what a read of the feed brings meanwhile counts, such as an acceptance.
        val sent = sentRequests(blocked)
        val endMs = clock.nowMs()
        val atMs = readTimeMs(startedMs, endMs)
        sentExpiry.schedule(sent.filter { it.mayBeAccepted }.mapNotNull { it.expiresAtMs }, atMs)
        val requests = sent.map {
            // Of one that expired meanwhile the next read, which is due now, looks for the record.
            val expiredMeanwhile = !it.isOverdue(atMs) && it.isOverdue(endMs)
            if (expiredMeanwhile) it.copy(isRecordUnloaded = true) else it.checkedBy(answers, atMs)
        }
        PaykitSentRead(requests, atMs)
    }

    private fun PaykitSentRequest.isOverdue(nowMs: Long) = mayBeAccepted && isPastExpiry(nowMs)

    // Without the records a proposal doesn't count as expired, as its payer may have accepted it in time. Nor does a
    // request whose send ended unclear: until that is settled nothing tells which record is its own.
    private fun PaykitSentRequest.checkedBy(answers: SentAnswers?, nowMs: Long): PaykitSentRequest {
        if (!isOverdue(nowMs)) return this
        val isUnchecked = isSendUnclear || answers?.mayHoldOneFor(this) ?: (frequency != null)
        return if (isUnchecked) copy(isRecordUnloaded = true) else this
    }

    private fun sentAnswers(read: PaykitSharedRead.Timed<PayeeActivityList>, wallet: NativeWallet): SentAnswers {
        val list = read.value
        // Each record Paykit can't open or still has to load may be any request's.
        val missing = list.leftOut + list.notLoaded
        return SentAnswers(read, listedActivity.complete(list.entries, list.complete, missing, wallet, read.atMs))
    }

    /** What the records say of the sent requests, whose orders follow them only later. [listed] is as last read. */
    private class SentAnswers(
        private val read: PaykitSharedRead.Timed<PayeeActivityList>,
        private val listed: PaykitLastListed.Read<PayeeRequest>,
    ) {
        /** When the read of the records began. */
        val atMs: Long get() = read.atMs

        private val records = listed.entries.associateBy { it.requestHash?.toHex() }

        /** Whether [request], which expired unanswered, may have been answered in time all the same. */
        fun mayHoldOneFor(request: PaykitSentRequest): Boolean {
            val record = records[request.requestHash]
            return when {
                // One that a whole list since its deadline had unanswered stays expired until its record says more.
                record != null -> !request.copy(status = status(record, request)).mayBeAccepted ||
                    !request.isPastExpiry(listed.readAtMs.getValue(request.requestHash.orEmpty()))

                // A record still to come may say so.
                !read.value.complete || !request.isPastExpiry(read.atMs) || read.value.leftOut > 0uL -> true
                // One from an older backup is as it was then, and its record, still to load, may say that it was paid
                // since. The record of a subscription never moves.
                else -> request.frequency == null && read.value.notLoaded > 0uL
            }
        }
    }

    /**
     * Whether older payments, whose records moved to the user's homeserver, are being loaded from there, as after a
     * restore. No more once an update of them ended without any, as what is still missing then may never come.
     */
    suspend fun isHistoryLoading(): Boolean = askedReload.reading {
        val wallet = openWallet()
        stalledHistory.get() !== wallet && missingPayments(wallet) > 0
    }

    /** How many older payments are still to load. */
    suspend fun missingPayments(wallet: NativeWallet): Int =
        (oneTimeRead.of(wallet).whole(wallet).notLoaded + activityRead.of(wallet).whole(wallet).notLoaded).toInt()

    /** Shows what was loaded since [missing] payments were still to load, and tells how many are now. */
    suspend fun showLoaded(wallet: NativeWallet, missing: Int): Int {
        expireReads()
        val left = missingPayments(wallet)
        if (left != missing) {
            followOrders(wallet)
            notifyChanged()
        }
        return left
    }

    /** An update of the older payments ended; [isStalled] when some are missing and it loaded none of them. */
    fun onHistoryUpdated(wallet: NativeWallet, isStalled: Boolean) {
        val stalled = wallet.takeIf { isStalled }
        if (stalledHistory.getAndSet(stalled) !== stalled) notifyChanged()
    }

    private fun sentRequests(blocked: Set<String>): List<PaykitSentRequest> =
        synchronized(ordersLock) { orders.load() }
            .filterNot { PubkyPublicKeyFormat.toBytes(it.payer)?.toHex() in blocked }
            .sortedByDescending { it.createdAtMs }

    /**
     * The sent requests for the wallet's backup, by ID, each with its receipt when that is in [receipts]; throws when
     * they can't be read. A subscription is left out: it is listed again from Paykit's own record.
     */
    fun backup(receipts: List<PaykitReceipt> = emptyList()): Map<String, PaykitBackedUpRequest> =
        backedUp(synchronized(ordersLock) { orders.load() }, receipts)

    /**
     * Has [keep] keep the sent requests elsewhere and then forgets them, as another identity goes on with their file:
     * also one that can't be decoded, which would keep that identity from its own. No wallet may be open.
     */
    fun putAwaySent(keep: (List<PaykitSentRequest>) -> Unit) = synchronized(ordersLock) {
        val sent = try {
            orders.load()
        } catch (e: SerializationException) {
            Logger.warn("Failed to decode the sent requests: '${PaykitWalletService.describe(e)}'", context = TAG)
            null
        }
        keep(sent.orEmpty())
        if (sent == null || sent.isNotEmpty()) orders.save(emptyList()) { isOpen(null) }
        receivedContacts = null
    }

    /**
     * Adds a backup's [requests] missing here, and to the others what only the backup knows. The feed finds their
     * records by request hash. [wallet] is the open one, null while none is. [transfers] is every USDT transfer the
     * backup has, also one that its own request is left without.
     */
    fun restore(
        requests: List<PaykitSentRequest>,
        wallet: NativeWallet?,
        transfers: List<PaykitUsdtReceived> = emptyList(),
    ) {
        val isChanged = mutateOrders(wallet) { orders ->
            val known = transfers + (orders + requests).mapNotNull { it.usdtReceived }
            settled(requests, orders, known)
        }
        if (isChanged) notifyChanged()
    }

    // Where the request with the ID or the hash of a backup's copy is.
    private fun indexOfCopy(orders: List<PaykitSentRequest>, backedUp: PaykitSentRequest): Int {
        val hash = backedUp.requestHash
        // One here already can have another ID there: a phone without its order lists it anew from Paykit's record.
        return orders.indexOfFirst { it.id == backedUp.id || hash != null && it.requestHash == hash }
    }

    private fun withCopy(
        orders: List<PaykitSentRequest>,
        backedUp: PaykitSentRequest,
        index: Int = indexOfCopy(orders, backedUp),
    ): List<PaykitSentRequest> {
        if (index < 0) return orders + backedUp
        return orders.toMutableList().also { it[index] = it[index].filledFrom(backedUp) }
    }

    // Those that match one here by ID or hash go first. A send that is unclear here is then matched by its terms only
    // where one request of the backup and one here have them: otherwise the order of the copies would say which it is.
    private fun merged(backedUp: List<PaykitSentRequest>, orders: List<PaykitSentRequest>): List<PaykitSentRequest> {
        val (known, others) = backedUp.sortedWith(compareBy({ it.requestHash ?: it.id }, { it.id }))
            .partition { indexOfCopy(orders, it) >= 0 }
        val matched = known.map { indexOfCopy(orders, it) }.toSet()
        val filled = known.fold(orders) { all, copy -> withCopy(all, copy) }
        // One whose hash is known here by now belongs to that request.
        val new = others.filter { indexOfCopy(filled, it) < 0 }
        val unclear = filled.indices.filter { filled[it].isSendUnclear && it !in matched }
        val byTerms = unclear.mapNotNull { index ->
            val hashes = new.filter { filled[index].hasCarriedTermsOf(it) }.map { it.requestHash }.distinct()
            val hash = hashes.singleOrNull() ?: return@mapNotNull null
            val here = unclear.count { other ->
                new.any { it.requestHash == hash && filled[other].hasCarriedTermsOf(it) }
            }
            if (here == 1) hash to index else null
        }.toMap()
        val result = others.fold(filled) { all, copy ->
            withCopy(all, copy, byTerms[copy.requestHash] ?: indexOfCopy(all, copy))
        }
        // The sorting only settles the matching. The new ones stay in the order the backup has them.
        val added = result.drop(orders.size).sortedBy { order ->
            backedUp.indexOfFirst { indexOfCopy(listOf(order), it) >= 0 }
        }
        return result.take(orders.size) + added
    }

    // All but the USDT transfers is merged first, which nothing else depends on. Then each transfer goes to one request
    // and each request gets one, in an order that doesn't depend on that of the copies, and none that the request's own
    // receipt doesn't name. One whose payments can't be read takes a transfer only from who has that same receipt.
    // [known] has the transfers as they were before the merge.
    private fun settled(
        backedUp: List<PaykitSentRequest>,
        orders: List<PaykitSentRequest>,
        known: List<PaykitUsdtReceived>,
    ): List<PaykitSentRequest> {
        val result = merged(
            backedUp.map { it.copy(usdtReceived = null) },
            orders.map { it.copy(usdtReceived = null) },
        ).toMutableList()
        val transfers = known.associateBy { it.transfer.lowercase() }
        if (transfers.isEmpty()) return result
        val payments = receipts.paymentsByMessage()
        fun namedBy(order: PaykitSentRequest) = order.receiptMsgId?.let(payments::get).orEmpty()
        val namings = result.flatMap { namedBy(it).distinct() }.groupingBy { it }.eachCount()
        val given = mutableSetOf<String>()

        // [source] is the receipt of the request or copy that has the transfer.
        fun give(transfer: PaykitUsdtReceived?, index: Int, source: String? = null) {
            val id = transfer?.transfer?.lowercase() ?: return
            val named = namedBy(result[index])
            val receipt = result[index].receiptMsgId
            val mayShow = id in named || named.isEmpty() && (receipt == null || receipt == source)
            if (result[index].usdtReceived != null || id in given || !mayShow) return
            result[index] = result[index].copy(usdtReceived = transfer)
            given += id
        }
        // One that a single receipt names is that receipt's request's.
        result.indices.forEach { index ->
            give(namedBy(result[index]).firstNotNullOfOrNull { id -> transfers[id].takeIf { namings[id] == 1 } }, index)
        }
        val copies = backedUp.mapNotNull { copy ->
            indexOfCopy(result, copy).takeIf { it >= 0 }?.let { it to copy }
        }
        fun PaykitSentRequest.isPaid() = status == PaykitSentRequest.Status.PAID || paidAtMs != null
        // Then what a request holds here. A copy that knows it is paid can name the transfer that paid it instead,
        // unless two receipts name the one held. That other one is given at once, where it is free and each request
        // that holds it here got another: only then is the one held let go. In the order of the hashes, not the
        // phone's.
        orders.indices.sortedBy { orders[it].requestHash ?: orders[it].id }.forEach { index ->
            val order = orders[index]
            val held = order.usdtReceived ?: return@forEach
            if ((namings[held.transfer.lowercase()] ?: 0) < 2 && !order.isPaid()) {
                copies.filter { (at, copy) -> at == index && copy.isPaid() }
                    .sortedBy { (_, copy) -> copy.usdtReceived?.transfer?.lowercase().orEmpty() }
                    .forEach { (_, copy) ->
                        val other = copy.usdtReceived?.transfer?.lowercase()
                        val isHeld = orders.indices.any {
                            orders[it].usdtReceived?.transfer?.lowercase() == other && result[it].usdtReceived == null
                        }
                        if (!isHeld) give(copy.usdtReceived, index, copy.receiptMsgId)
                    }
            }
            give(held, index, order.receiptMsgId)
        }
        // Then what the backup holds, a request with a receipt first and then one that a copy knows is paid.
        copies.sortedWith(
            compareBy<Pair<Int, PaykitSentRequest>>(
                { result[it.first].receiptMsgId == null },
                { !it.second.isPaid() },
                { result[it.first].requestHash ?: result[it.first].id },
                { it.second.usdtReceived?.transfer.orEmpty() },
            )
        ).forEach { (index, copy) -> give(copy.usdtReceived, index, copy.receiptMsgId) }
        return result
    }

    // The other phone can have listed it from Paykit's record, which has the note as it was carried.
    private fun PaykitSentRequest.hasCarriedTermsOf(other: PaykitSentRequest): Boolean =
        usdtUnits == other.usdtUnits &&
            copy(note = PaykitPaymentReference.carried(note))
                .hasTermsOf(other.copy(note = PaykitPaymentReference.carried(other.note)))

    private fun backedUp(
        orders: List<PaykitSentRequest>,
        receipts: List<PaykitReceipt> = emptyList(),
    ): Map<String, PaykitBackedUpRequest> {
        val byMessage = receipts.associateBy { it.msgId }
        return orders.mapNotNull { order ->
            val receipt = order.receiptMsgId?.let(byMessage::get)
            PaykitBackedUpRequest.of(order, receipt)?.let { order.id to it }
        }.toMap()
    }

    /**
     * Ends a subscription this identity proposed, whether or not the payer accepted it. Fails with
     * [PaykitRequestsError.Unavailable] when it was canceled before, as by the payer. Returns as [endSubscription].
     */
    suspend fun cancelSubscription(id: String): Boolean =
        keptOrBehind { cancelSubscription(id, openWallet()) == null }

    // Returns the message that tells the payer, null when Paykit kept it to send it later.
    private suspend fun cancelSubscription(
        id: String,
        wallet: NativeWallet,
    ): String? = withContext(ioDispatcher + NonCancellable) {
        // One whose record isn't known yet can't be cancelled at the payer, so it isn't shown cancelled either.
        if (order(id)?.record == null && follow(ownActivity(wallet), wallet)) notifyChanged()
        val record = order(id)?.record ?: throw PaykitRequestsError.UnknownRequest()
        var isKept = false
        var msgId: String? = null
        fun PaykitSentRequest.cancelled() = copy(
            status = PaykitSentRequest.Status.CANCELLED,
            isCancelKept = isKept,
            cancelMsgId = msgId ?: cancelMsgId,
            cancelSentAtMs = if (msgId != null) clock.nowMs() else cancelSentAtMs,
        )
        fun markCancelled() = mutateOrders(wallet) { orders -> orders.map { if (it.id == id) it.cancelled() else it } }
        val hadEnded = ending(
            onKept = {
                isKept = true
                synchronized(keptEndsLock) { keptCancels += id }
                // Before the read that follows, which can already find it refused.
                markCancelled()
            },
            // A record that isn't found doesn't say so: the payer can still have the subscription.
            ended = setOf(CANCELLED),
        ) { msgId = wallet.cancelSentRequest(record.fromHex(), null) }
        if (!isKept) underWay.onAnswered(PaykitActionsUnderWay.Subject.Subscription(id))
        onChangedByUser()
        if (!isKept) markCancelled()
        notifyChanged()
        if (hadEnded) throw PaykitRequestsError.Unavailable()
        msgId
    }

    /**
     * Ends the open requests of the app [appId], which was removed from its identity or leaves it, as nobody can pay
     * them any more. Paykit's record of one reads requested to the identity's next app too. One paid before still shows
     * it. The feed still decides one whose send is unclear, which fails when it never went out. [wallet] is the open
     * one, null while none is. Without [endsSent] only those end that never went out: the app may still be there, so
     * the payer can pay the rest. [endsUnknown] also ends those whose app isn't known here, once the whole profile
     * goes, or a subscription that waits to be sent, which goes with the app's store. They can be the next app's once
     * there is one.
     */
    fun onAppRemoved(
        appId: String,
        wallet: NativeWallet?,
        endsSent: Boolean = true,
        endsUnknown: Boolean = !endsSent,
    ) {
        val nowMs = clock.nowMs()
        fun isEnding(order: PaykitSentRequest) =
            (order.status == PaykitSentRequest.Status.SENDING || endsSent && order.isUnanswered) &&
                order.expiresAtMs?.let { it <= nowMs } != true
        val isChanged = runCatching {
            mutateOrders(wallet) { orders ->
                orders.map {
                    val isOfApp = it.appId == appId || it.appId == null && endsUnknown
                    if (isOfApp && isEnding(it)) it.copy(status = PaykitSentRequest.Status.CANCELLED) else it
                }
            }
        }.onFailure {
            Logger.warn("Failed to end the requests of a removed Paykit app", it, context = TAG)
        }.getOrDefault(false)
        if (isChanged) notifyChanged()
    }

    private fun order(id: String): PaykitSentRequest? =
        synchronized(ordersLock) { orders.load() }.firstOrNull { it.id == id }

    // endregion

    // region Feed

    /**
     * Shows what a `receive` brought. The lists reload when it brought events, as [hasEvents] tells, which can bring
     * incoming requests or change their status, when someone was blocked or unblocked, and as long as one isn't
     * complete. A payment being prepared for a request that the read ended stops at once.
     */
    suspend fun showRead(wallet: NativeWallet, hasEvents: Boolean) {
        // What the read left unsaid, such as a restore accounted for, only shows once a list is read again.
        expireReads()
        notifyRead(wallet, hasEvents)
        stopEndedPayments(wallet)
    }

    private suspend fun notifyRead(wallet: NativeWallet, hasEvents: Boolean) {
        val hasNews = isBlockListChanged(wallet) || hasEvents
        if (hasIncomplete.getAndSet(false) || hasNews) notifyChanged()
    }

    /**
     * Stops each payment still being prepared whose request a `receive` ended. Without such a payment it reads nothing.
     */
    // Each by itself, so a list that can't be read leaves the others checked.
    suspend fun stopEndedPayments(wallet: NativeWallet) =
        listOf(::closeEndedRequests, ::closeEndedPeriods, ::closeBlockedRequests).forEach { close ->
            runSuspendCatching { close(wallet) }.onFailure {
                val reason = PaykitWalletService.describe(it)
                Logger.warn("Failed to check the requests being paid: '$reason'", context = TAG)
            }
        }

    private val listReads get() = listOf(blockedRead, oneTimeRead, recurringRead, paymentsRead)

    /** Whether [readLists] read them all from this store since the app started, so that the screens show something. */
    val hasReadLists: Boolean get() = listReads.all { it.wasRead }

    /**
     * Reads what the lists show since the last news, unless one of them did already. While they wait for a payment it
     * reads nothing more, and doesn't wait either: the lists follow by themselves.
     */
    suspend fun readLists(wallet: NativeWallet) {
        // The payments last, as a request that arrived can open meanwhile, and only the rows need them.
        listReads.forEach { it.prepare(wallet) }
    }

    /**
     * Runs after each `receive` and after payments resume: acts on and acknowledges payment outcomes, follows the
     * orders' records and credits each payment that arrived. The lists reload when that changed what they show.
     */
    suspend fun afterReceive(wallet: NativeWallet) {
        stopEndedPayments(wallet)
        runSuspendCatching { handleOutcomes(wallet.paymentOutcomes(), wallet) }.onFailure {
            Logger.warn(
                "Failed to handle Paykit payment outcomes: '${PaykitWalletService.describe(it)}'",
                context = TAG
            )
        }
        runSuspendCatching { decideUnclearSends(wallet) }.onFailure {
            Logger.warn(
                "Failed to look up Paykit requests whose send ended unclear: '${PaykitWalletService.describe(it)}'",
                context = TAG,
            )
        }
        runSuspendCatching { followOrders(wallet) }.onFailure {
            Logger.warn("Failed to refresh Paykit sent requests: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        refreshReceipts(wallet)
    }

    /**
     * Reads the feed of [wallet]. Nothing is paid under an Allowance meanwhile, nor after a read that left more. One
     * that reached the end spares a payment right after it a read of its own, unless a later one found more.
     * [onAnswered] gets the wallet's answer before anything else happens with it.
     */
    suspend fun receive(wallet: NativeWallet, onAnswered: (WalletReceiveReport) -> Unit = {}): WalletReceiveReport =
        reading(wallet) { begun ->
            val (ends, cancels) = synchronized(keptEndsLock) { keptEnds to keptCancels }
            val start = underWay.feedReadBegins()
            val returns = paymentNews.value.returns
            val failedBefore = failedReads.get()
            readOnce(wallet).also { report ->
                returnsAtRead = returns
                // In the order of the answers: what follows this one can take longer than a later read, or fail.
                lastRead = FeedRead(
                    number = begun.begun,
                    wallet = wallet,
                    atMs = clock.nowMs(),
                    isWhole = PaykitFeedReadEnd.of(report) == PaykitFeedReadEnd.COMPLETE,
                    isAtEnd = !report.more && !report.stopped,
                    wasStopped = report.stopped,
                    failedBefore = failedBefore,
                )
                onAnswered(report)
                // Paykit pays nothing before its records are listed.
                if (report.recordsUnlisted == null) onReadAnswered()
                behind = wallet.takeIf { report.more || report.stopped || report.recordsUnlisted != null }
                val hasAllOwn = PaykitFeedReadEnd.hasAllOwn(report)
                if (hasAllOwn) {
                    wholeRead = WholeRead(wallet, begun.begun)
                    onKeptSent(ends, cancels)
                }
                // Also in a read that leaves more, as what was kept is sent before the feed is read.
                if (report.hasRefusedKept()) underWay.onRefused()
                if (hasAllOwn) underWay.feedWasRead(start)
            }
        }

    /**
     * Reads the feed of [wallet], which is open for that or a withdrawal alone. What the read brings is left to the
     * next wallet, also for the lists.
     */
    suspend fun receiveAside(wallet: NativeWallet): WalletReceiveReport = reading(wallet) { wallet.receive() }

    /**
     * Runs the [edit] of the record of [wallet], which can be open for that alone. Before the first one Paykit can read
     * the feed by itself, and more than once, so the look before it counts as one that missed something.
     */
    suspend fun <T> editingRecord(wallet: NativeWallet, edit: suspend () -> T): T =
        reading(wallet, isOneRead = false) { edit() }

    /**
     * Makes the push [call] of [wallet]. Paykit reads the feed by itself in it only as long as it owes a first read, as
     * after a restore. Without one nothing under an Allowance waits while the relay is asked, so what can wait for it
     * comes after [awaitReconciled].
     */
    suspend fun <T> callingPush(wallet: NativeWallet, call: suspend () -> T): T {
        val owesRead = runSuspendCatching { wallet.restoreState().reconciling }.getOrDefault(true)
        return if (owesRead) editingRecord(wallet, call) else call()
    }

    /** Returns once Paykit owes no first read of [wallet] any more, or can't say so. */
    suspend fun awaitReconciled(wallet: NativeWallet) {
        reconciliations.first { runSuspendCatching { !wallet.restoreState().reconciling }.getOrDefault(true) }
    }

    private suspend fun <T> reading(
        wallet: NativeWallet,
        isOneRead: Boolean = true,
        read: suspend (FeedReads) -> T,
    ): T {
        val begun = reads.updateAndGet { FeedReads(it.begun + 1, it.underWay + 1) }
        return try {
            onReading(wallet) { isOneRead && begun.underWay == 1 && reads.value == begun }
            read(begun)
        } finally {
            reads.updateAndGet { it.copy(underWay = it.underWay - 1) }
            endPutOff()
        }
    }

    // The next read can begin before [onRead], and looks at what is stored by now. One that failed can have stored
    // something too.
    private suspend fun readOnce(wallet: NativeWallet): WalletReceiveReport {
        var isAnswered = false
        return try {
            wallet.receive().also { isAnswered = true }
        } finally {
            if (!isAnswered) failedReads.incrementAndGet()
            expireReads()
        }
    }

    // What Paykit kept was sent or refused for good, so the records say how the requests stand. An answer of the payer
    // that still waits for a key or another record changes them once it is there.
    private fun onKeptSent(ends: Set<String>, cancels: Set<String>) = synchronized(keptEndsLock) {
        // Not what a read meanwhile found sent already, as its record may have been read since.
        val sent = ends intersect keptEnds
        if (sent.isNotEmpty()) {
            // The lists read before now don't tell how these stand.
            expireReads()
            val sentAt = news.get()
            sentEnds += sent.associateWith { sentAt }
        }
        keptEnds -= ends
        keptCancels -= cancels
    }

    /**
     * The requests that read as ended whatever is known of their record: Paykit still keeps the end, or can't open the
     * record since that was sent, so that it stays as it was before. [listed] are the ones just read, for who asked as
     * of the news [askedAt]: what was sent only after that isn't in them. Null for a list that isn't complete, which
     * can lack the record of the end.
     */
    private fun shownEnded(listed: List<String>?, askedAt: Long): Set<String> = synchronized(keptEndsLock) {
        keptEnds + sentEnds.notIn(listed.orEmpty(), askedAt).keys
    }

    // Once a whole list has their records, which the lists then go by. The read of one request changes no list.
    private fun forgetSentEnds(listed: List<String>, askedAt: Long) = synchronized(keptEndsLock) {
        sentEnds = sentEnds.notIn(listed, askedAt)
    }

    private fun Map<String, Long>.notIn(listed: List<String>, askedAt: Long) =
        filterNot { (key, sentAt) -> sentAt <= askedAt && key in listed }

    /**
     * The orders whose kept cancel was sent or refused for good by now, by ID. For one from before the wallet opened
     * the first whole read since then tells.
     */
    private fun decidedCancels(wallet: NativeWallet): Set<String> {
        if (wholeRead?.wallet !== wallet) return emptySet()
        // The orders first: a cancel on its way is noted as waiting before its order says so.
        val kept = synchronized(ordersLock) { orders.load() }.filter { it.isCancelKept }
        val waiting = synchronized(keptEndsLock) { keptCancels }
        return kept.filter { it.id !in waiting }.mapTo(mutableSetOf()) { it.id }
    }

    /** Takes note of what the read of the feed that returned [report] brought, and answers where it ended. */
    fun onRead(wallet: NativeWallet, report: WalletReceiveReport): PaykitFeedReadEnd =
        PaykitFeedReadEnd.of(report).also {
            // Also one without events can change what is listed, and bring a record that puts a request in more doubt.
            expireReads()
            beforeLoss.set(BeforeLoss(wallet))
            noteReceivedLists(wallet, report)
            noteIdentityUpdate(report)
        }

    private fun noteReceivedLists(wallet: NativeWallet, report: WalletReceiveReport) {
        val senders = report.senders { it.kind == PRIVATE_LIST_KIND }
        if (senders.isEmpty()) return
        // Before whoever waits for a list hears of it.
        runCatching { onListsReceived(wallet, senders) }.onFailure {
            Logger.warn("Failed to remember who sent a private payment list", it, context = TAG)
        }
        _receivedLists.update { lists -> lists + senders.associateWith { lists.getOrDefault(it, 0) + 1 } }
    }

    private fun noteIdentityUpdate(report: WalletReceiveReport) {
        val isUpdated = report.events.any {
            (it.data as? WalletEventData.Account)?.event is AccountEvent.IdentityUpdated
        }
        if (isUpdated) _identityUpdates.update { it + 1 }
    }

    /** Whether the last feed read of [wallet] brought all there is, see [PaykitFeedReadEnd.COMPLETE]. */
    fun wasLastReadWhole(wallet: NativeWallet): Boolean = lastWholeRead(wallet) != null

    /** The number of the last feed read of [wallet] if that is so, see [wasLastReadWhole]. */
    fun lastWholeRead(wallet: NativeWallet): Long? =
        lastRead?.takeIf { it.wallet === wallet && it.isWhole }?.number

    /**
     * Whether the last feed read of [wallet] got to the end of the feed, so that it knows whom it keeps as contacts.
     * Unlike after [wasLastReadWhole], it may still wait for a key or keep something to send.
     */
    fun wasLastReadToEnd(wallet: NativeWallet): Boolean = lastRead?.let { it.wallet === wallet && it.isAtEnd } == true

    /**
     * Whether a feed read of [wallet] since it opened brought all it did itself, see [PaykitFeedReadEnd.hasAllOwn], and
     * began after the last [onProposalUnlisted].
     */
    fun wasReadWhole(wallet: NativeWallet): Boolean =
        wholeRead?.let { it.wallet === wallet && it.number > readsAtProposal } == true

    /** A proposal ended that may be on its way without Paykit listing it, which only a read from now on can tell. */
    fun onProposalUnlisted() {
        readsAtProposal = reads.value.begun
    }

    /** Reads the feed of [wallet] again, and returns whether that got to its end, with every record there. */
    suspend fun readToEnd(wallet: NativeWallet): Boolean = withContext(ioDispatcher) {
        runSuspendCatching { isReadToEnd(wallet) }.getOrElse {
            Logger.warn("Failed to read Paykit to its end: '${PaykitWalletService.describe(it)}'", context = TAG)
            false
        }
    }

    private suspend fun isReadToEnd(wallet: NativeWallet): Boolean {
        repeat(MAX_FEED_READS) {
            val end = readFeed(wallet)
            if (end != PaykitFeedReadEnd.MORE) return end == PaykitFeedReadEnd.COMPLETE && !isBehind(wallet)
        }
        return false
    }

    // A read made here goes through the feed as the service's does, so what it brings is handled and reaches the lists.
    // As a payment or a look-up waits for it, it leaves the orders to the next pass.
    internal suspend fun readFeed(wallet: NativeWallet): PaykitFeedReadEnd {
        val report = receive(wallet)
        val end = onRead(wallet, report)
        onStoreRead(wallet, report, isPaused)
        stopEndedPayments(wallet)
        runSuspendCatching { handleOutcomes(wallet.paymentOutcomes(), wallet) }.onFailure {
            Logger.warn(
                "Failed to handle Paykit payment outcomes: '${PaykitWalletService.describe(it)}'",
                context = TAG,
            )
        }
        notifyRead(wallet, hasEvents = report.events.isNotEmpty())
        return end
    }

    /**
     * Acts on the [outcomes] the feed brought. One of a payment whose screen still waits for Paykit's answer is left to
     * that answer, so nothing tells the end over the screen that is about to show it.
     */
    suspend fun handleOutcomes(outcomes: List<PaymentOutcome>, wallet: NativeWallet) = outcomesMutex.withLock {
        val others = outcomes.filterNot { outcome ->
            val attemptId = PaykitOutcomeRank.attemptId(outcome)
            val payment = unanswered.firstOrNull { it.attemptId == attemptId && it.isShown() }
            payment?.outcomes?.add(outcome) == true
        }
        // One Paykit is still unsure of is no news: it is asked for again, and shows until then that it may be paid.
        applyOutcomes(others, wallet) { it is PaymentOutcome.Uncertain }
    }

    /** The payments that Paykit couldn't tell of, until it told how they ended. Null while they can't be read. */
    fun uncertainPayments(): Set<String>? = runCatching { ledger.load() }
        .onFailure { Logger.warn("Failed to read what Paykit told of its payments", it, context = TAG) }
        .getOrNull()
        ?.filterValues { it == PaykitOutcomeRank.NEEDS_CHECK }?.keys

    // The feed and a payment's own answer both hand outcomes over, so the ledger is read and written by one at a time.
    private suspend fun applyOutcomes(
        outcomes: List<PaymentOutcome>,
        wallet: NativeWallet,
        isShown: (PaymentOutcome) -> Boolean,
    ) {
        // A wallet closed meanwhile, as for a sign-out or wipe, may have its store deleted: nothing of it is written.
        if (outcomes.isEmpty() || wallet() !== wallet) return
        // The wallet goes through all its payments to list them, so the one of a single outcome is asked for alone.
        val payments = when (val outcome = outcomes.singleOrNull()) {
            null -> wallet.payments()
            else -> listOfNotNull(wallet.payment(PaykitOutcomeRank.attemptId(outcome)))
        }
        val handler = PaykitPaymentOutcomes(
            ledger = ledger,
            apply = { outcome ->
                val attemptId = PaykitOutcomeRank.attemptId(outcome)
                val attempt = runCatching { journal.attempt(attemptId) }.getOrNull()
                val payment = payments.firstOrNull { it.attemptId == attemptId }
                if (PaykitOutcomeRank.of(outcome) == PaykitOutcomeRank.FAILED) releaseFailed(attemptId, payment)
                effects()?.apply(outcome, payment, attempt, isShown(outcome))
            },
            acknowledge = { wallet.acknowledgePaymentOutcome(it) },
        )
        try {
            handler.handle(outcomes)
        } finally {
            // One that can't be handled leaves the others done.
            notifyChanged()
            onStoreChanged()
        }
    }

    /** The attempts whose payment isn't known to have ended, read anew as the store may be another one by now. */
    fun openPayments(): StateFlow<Set<String>> {
        runCatching { journal.attempts() }
            .onFailure { Logger.warn("Failed to read the Paykit payments still open", it, context = TAG) }
        return journal.open
    }

    /**
     * Shows the open payments that left on the node in the activity. The node saves one only after sending it, so it
     * may lack one the app ended with.
     */
    suspend fun showOpenPayments() = withContext(ioDispatcher) {
        openNodePayments().forEach { attempt ->
            runSuspendCatching { effects()?.showOpen(attempt) }
                .onFailure { Logger.warn("Failed to show an open payment", it, context = TAG) }
        }
    }

    /**
     * The open payments that pay an invoice again whose earlier failure the node may still have on record, by lowercase
     * payment hash. It replaces a record only after sending the invoice.
     */
    suspend fun paymentsMadeAgain(): Map<String, PaykitMethodAttempt> = withContext(ioDispatcher) {
        openNodePayments().filter { it.earlierNodeRecordMs != null }
            .mapNotNull { attempt -> attempt.paymentHash?.let { it.lowercase() to attempt } }
            .toMap()
    }

    /** Whether a payment of [paymentHash] was given to the node and it isn't known how it ended. */
    suspend fun hasOpenNodePayment(paymentHash: String): Boolean = withContext(ioDispatcher) {
        openNodePayments().any { it.paymentHash.equals(paymentHash, ignoreCase = true) }
    }

    private fun openNodePayments(): List<PaykitMethodAttempt> {
        val since = journal.running.events()
        return runCatching { journal.attempts() }.getOrDefault(emptyList())
            .filter { it.state == PaykitMethodAttempt.State.SUBMITTING && it.lightningRail == LightningRail.Ldk }
            .filterNot { it.awaitsLightningAdmission }
            // One still being sent can be refused by the node, which then tells how it ended.
            .filterNot { journal.running.isMoving(it.attemptId, since, ownCalls = 0) }
    }

    /** Whether a USDT payment was just made, see [PaykitMethodJournal.recentUsdt]. */
    fun hasRecentUsdt(): Boolean = journal.recentUsdt(clock.nowMs()).isNotEmpty()

    /** Waits until [wallet] knows how each USDT payment just made ended, or until none is recent any more. */
    suspend fun awaitRecentUsdt(wallet: NativeWallet) {
        while (true) {
            val recent = journal.recentUsdt(clock.nowMs())
            val entries = payments(wallet).associateBy { it.attemptId }
            // While the call that makes one runs, the payments last read lack it.
            val isAnyUnknown = recent.any {
                it.state == PaykitMethodAttempt.State.SUBMITTING || entries[it.attemptId]?.isBehind(it.state) ?: true
            }
            if (!isAnyUnknown) return
            delay(RECENT_PAUSE)
        }
    }

    /** Waits until the payment of [attemptId] is known to have ended and returns it, or null when none is kept. */
    suspend fun endOf(attemptId: String): PaykitMethodAttempt? = withContext(ioDispatcher) {
        openPayments().first { attemptId !in it }
        runCatching { journal.attempt(attemptId) }.getOrNull()
            ?.takeIf { it.state != PaykitMethodAttempt.State.SUBMITTING }
    }

    /**
     * Warns of every payment whose end Paykit never told, as the store that knew it can't be opened any more: a new app
     * never hears how they ended, and a restored one hears it later. The next store can list the request of one known
     * to be paid as open, also of one that Paykit told was paid: it needn't have told anyone else yet.
     */
    suspend fun keepUnfinished() = withContext(ioDispatcher) {
        outcomesMutex.withLock {
            unfinishedPayments().forEach { (attempt, isToldPaid) ->
                effects()?.keepUnanswered(attempt, attempt.requestHash, attempt.periodStartsAt, isToldPaid)
            }
        }
        notifyChanged()
    }

    /** The payments [keepUnfinished] warns of, each with whether Paykit told that it was paid. */
    fun unfinishedPayments(): List<Pair<PaykitMethodAttempt, Boolean>> {
        val outcomes = ledger.load()
        return journal.attempts().mapNotNull { attempt ->
            val told = outcomes[attempt.attemptId] ?: PaykitOutcomeRank.OPEN
            val isKept = when (told) {
                PaykitOutcomeRank.OPEN ->
                    attempt.state == PaykitMethodAttempt.State.SUBMITTING ||
                        attempt.state == PaykitMethodAttempt.State.PAID && attempt.paysFor != null

                PaykitOutcomeRank.PAID -> attempt.paysFor != null
                // One to check was kept as it was told.
                PaykitOutcomeRank.NEEDS_CHECK, PaykitOutcomeRank.FAILED -> false
            }
            if (isKept) attempt to (told == PaykitOutcomeRank.PAID) else null
        }
    }

    /**
     * The payments under the Allowance [id] whose end Paykit didn't tell yet, by attempt. None while they can't be
     * read: then only the amount the Allowance holds for them tells of them.
     */
    fun openAttemptsUnder(id: String): Set<String> = runCatching { unfinishedPayments() }
        .onFailure { Logger.warn("Failed to read the open payments of an allowance", it, context = TAG) }
        .getOrDefault(emptyList())
        .filter { (attempt, isToldPaid) -> attempt.allowance == id && !isToldPaid }
        .mapTo(mutableSetOf()) { (attempt, _) -> attempt.attemptId }

    /** What happened around the payments since the app started. */
    val paymentNews: StateFlow<PaykitPaymentNews> get() = journal.news

    /** The user came back to the app, or the app got back online. */
    fun onReturn() = journal.note { it.copy(returns = it.returns + 1) }

    /** The payments [wallet] keeps, as of the last news. */
    suspend fun payments(wallet: NativeWallet): List<PaymentEntry> = paymentsRead.of(wallet)

    /** Runs a store reset between outcome handlings, so none writes the deleted store's files back after it. */
    suspend fun <T> betweenOutcomes(block: () -> T): T = outcomesMutex.withLock { block() }

    // What this wallet sold. The identity's other apps, such as a shop, sell under a label and credit it themselves;
    // their requests are kept for the names of their payers.
    private suspend fun ownActivity(wallet: NativeWallet): List<PayeeRequest> =
        wallet.payeeActivity().whole(wallet).own(wallet)

    private fun PayeeActivityList.own(wallet: NativeWallet): List<PayeeRequest> {
        val (own, services) = entries.partition { it.label == null }
        // Until a read reaches the end they can be short, and a name shown already would go again.
        if (!isBehind(wallet)) keepServiceRecords(services)
        return own
    }

    private fun keepServiceRecords(records: List<PayeeRequest>) {
        val requests = records.mapNotNull { PaykitSentRequest.ofService(it) }
        val hasChanged = synchronized(ordersLock) {
            serviceRecords = records
            val isNew = requests != serviceRequests
            if (isNew) {
                serviceRequests = requests
                receivedContacts = null
            }
            isNew
        }
        // A payment can be in the activity list before its request is read here, as after the app's launch.
        if (hasChanged) notifyChanged()
    }

    suspend fun followOrders(wallet: NativeWallet) {
        // Before the records, so those are at least as new.
        val decided = decidedCancels(wallet)
        val records = ownActivity(wallet)
        // The orders follow their records first, so a payment credited next finds its own.
        var isChanged = follow(records, wallet, decided)
        var isStale = false
        // Both from before the asks, as either can change while one is under way.
        val reconciliation = reconciliations.value
        val isReadWhole = wasLastReadWhole(wallet)
        records.filter { it.status == PayeeStatus.PROOF_RECEIVED && !it.recurring && it.requestHash != null }
            .filterNot { isLeftUnconfirmed(it.record, it.creditState(), wallet) }
            .forEach { record ->
                val asked = UnconfirmedCredit(WeakReference(wallet), record.creditState(), reconciliation)
                runSuspendCatching { wallet.confirmPayment(record.record, null) }.also {
                    keepChecked(it.getOrNull(), record, wallet)
                }.onSuccess {
                    if (!isNewAnswer(it, record.record, asked)) return@onSuccess
                    isStale = true
                    onStoreChanged()
                }.onFailure {
                    onCallFailed(it, readsNow = false)
                    leaveUnconfirmed(it, record.record, asked, isReadWhole)
                    Logger.warn(
                        "Failed to credit a Paykit payment: '${PaykitWalletService.describe(it)}'",
                        context = TAG
                    )
                }
            }
        // A recurring request is credited by Billing Period, each with its own record (host guide, "Selling with a
        // request").
        records.filter { it.recurring }.flatMap { request -> request.periods.filter { it.paid && !it.credited } }
            .filterNot { isLeftUnconfirmed(it.record, it.creditState(), wallet) }
            .forEach { period ->
                val asked = UnconfirmedCredit(WeakReference(wallet), period.creditState(), reconciliation)
                runSuspendCatching { wallet.confirmPayment(period.record, null) }.onSuccess {
                    if (!isNewAnswer(it, period.record, asked)) return@onSuccess
                    isStale = true
                    onStoreChanged()
                }.onFailure {
                    onCallFailed(it, readsNow = false)
                    leaveUnconfirmed(it, period.record, asked, isReadWhole)
                    Logger.warn(
                        "Failed to credit a subscription's period: '${PaykitWalletService.describe(it)}'",
                        context = TAG,
                    )
                }
            }
        // A confirmation leaves the records read above stale.
        val current = if (isStale) ownActivity(wallet) else records
        keepPeriodReceipts(current)
        if (isStale && follow(current, wallet)) isChanged = true
        if (creditReceived(wallet)) isChanged = true
        if (isChanged) notifyChanged()
        keepMissedReceipts(current, wallet)
        closePaidOutside(wallet, current)
    }

    // What a later read can show otherwise of a record whose payment arrived. Kotlin compares byte arrays by identity,
    // so two reads of a record never compare equal as a whole.
    private fun PayeeRequest.creditState() = listOf(status, attemptId, amount, stoppedBy, divergent)

    private fun PeriodView.creditState() = listOf(details.size)

    private fun isLeftUnconfirmed(record: ByteArray, state: List<Any?>, wallet: NativeWallet): Boolean {
        val left = unconfirmedCredits[record.toHex()] ?: return false
        return left.wallet.get() === wallet && left.state == state && left.reconciliation == reconciliations.value
    }

    // These answers show the payment as received but unconfirmed and ask nothing (host guide, "Crediting a payment
    // exactly once"), so they aren't asked for again until the record changes or the wallet opens anew. Any other is,
    // by every read. So is maybe_credited while records are still to be listed, as listing them can lift it.
    private fun leaveUnconfirmed(error: Throwable, record: ByteArray, asked: UnconfirmedCredit, isReadWhole: Boolean) {
        val code = error.walletFailure()?.code()
        if (code !in UNCONFIRMED_CREDIT_CODES || code == MAYBE_CREDITED && !isReadWhole) return
        unconfirmedCredits[record.toHex()] = asked
    }

    // Without a [receipt] Paykit credits nothing, as while the payment confirms. Every read asks again, but only the
    // first such answer counts as a change until the record changes or the wallet opens anew. A notice that Paykit adds
    // with a later one is backed up by itself, see [PaykitStoreBackups.onNotices].
    private fun isNewAnswer(receipt: String?, record: ByteArray, asked: UnconfirmedCredit): Boolean =
        receipt != null || uncredited.put(record.toHex(), asked)?.isSameAs(asked) != true

    /** Paykit finished reconciling the wallet, which can lift maybe_credited: each credit is asked about once more. */
    fun onReconciled() {
        reconciliations.update { it + 1 }
    }

    /**
     * Each order takes on the status of its record in [records], and a request no order is of gets one; returns whether
     * an order changed. One whose cancel Paykit kept stays canceled until that is [decided].
     */
    private suspend fun follow(
        records: List<PayeeRequest>,
        wallet: NativeWallet,
        decided: Set<String> = emptySet(),
    ): Boolean {
        val deliveries = deliveriesUnderWay(wallet)
        // Until then a record can still be of an order whose send ended unclear.
        val isReadWhole = wasLastReadWhole(wallet)
        return mutateOrders(wallet) { saved ->
            val orders = saved + unlisted(records.filter { it.recurring || isReadWhole }, saved)
            orders.indices.fold(orders) { updated, index ->
                val current = updated[index]
                val hash = current.requestHash ?: return@fold updated
                val record = records.firstOrNull { it.requestHash?.toHex() == hash } ?: return@fold updated
                val order = if (current.isCancelKept && current.id in decided) current.reopened() else current
                val isSending = record.status == PayeeStatus.REQUESTED &&
                    order.status == PaykitSentRequest.Status.SENDING && order.msgId != null
                val status = when {
                    order.isCancelKept -> order.status
                    isSending -> status(deliveries[order.msgId])
                    else -> status(record, order)
                }
                val followed = order.copy(
                    record = record.record.toHex(),
                    status = status,
                    attemptId = record.attemptId ?: order.attemptId,
                    stopReason = PaykitStopReason.of(record.stopReason),
                    submittedPeriods = record.periods.filter { it.paid }.toBillingPeriods(),
                    paidPeriods = record.periods.filter { it.credited }.toBillingPeriods(),
                )
                updated.toMutableList().apply { set(index, followed) }
            }
        }
    }

    // A restore brings back Paykit's records without the orders, or without those sent after the last backup. A record
    // that may be of an order whose send ended unclear, or is under way, is left to that one.
    private fun unlisted(records: List<PayeeRequest>, orders: List<PaykitSentRequest>): List<PaykitSentRequest> {
        val listed = orders.mapNotNullTo(mutableSetOf()) { it.requestHash }
        val unclear = orders.filter { it.isSendUnclear }
        return records.mapNotNull { record ->
            val hash = record.requestHash?.toHex()?.takeIf { it !in listed } ?: return@mapNotNull null
            val request = if (record.recurring) record.toSentSubscription() else PaykitSentRequest.ofOwn(record)
            request?.takeIf { unclear.none { it.mayBeOf(record) } }?.also { listed += hash }
        }
    }

    // Whether [record], which no order holds, may be of this one, whose send is unclear.
    private fun PaykitSentRequest.mayBeOf(record: PayeeRequest): Boolean {
        val isAlike = recurrence == null && !record.recurring &&
            PaykitPaymentReference.of(note, id) == record.paymentReference &&
            PubkyPublicKeyFormat.toBytes(payer).contentEquals(record.payer)
        return isAlike || recordOf(this, listOf(record), orders = emptyList()) != null
    }

    private fun List<PeriodView>.toBillingPeriods() =
        map { it.billingPeriod.toPaykitBillingPeriod() }.sortedBy { it.startsAt }

    /** Takes the USDT transfer that the proof of [attemptId] names, found in this wallet as Paykit checks the proof. */
    fun onUsdtReceived(attemptId: String, received: PaykitUsdtReceived) {
        usdtTransfers[attemptId] = received
    }

    /**
     * Takes what the payment Paykit is about to credit for [attemptId] is known by, for the receipt it sends, and its
     * transfer when it is in [usdt].
     */
    fun onPaymentVerified(attemptId: String, payments: List<String>, usdt: PaykitUsdtReceived? = null) {
        verifiedPayments[attemptId] = VerifiedPayment(payments, usdt)
    }

    /**
     * Keeps what Paykit's check of the proof in [record] found, once it answered: the credited payment with the receipt
     * [msgId], or else the USDT transfer that the proof names.
     */
    private fun keepChecked(msgId: String?, record: PayeeRequest, wallet: NativeWallet) {
        val attemptId = record.attemptId ?: return
        val hash = record.requestHash?.toHex() ?: return
        val payment = verifiedPayments.remove(attemptId)
        val received = usdtTransfers.remove(attemptId)
        runCatching {
            when {
                msgId == null -> received != null && keepUncredited(received, hash, wallet)
                else -> payment != null && keepReceipt(msgId, payment, hash, wallet)
            }
        }.onSuccess { isChanged ->
            if (isChanged) notifyChanged()
        }.onFailure {
            Logger.warn("Failed to keep a payment of a Paykit request", it, context = TAG)
        }
    }

    // It stays with the first request whose proof names it, as one transfer never shows with two, unless only this
    // one's receipt names it. A paid request keeps what paid it, whatever an older proof names, and takes only the one
    // its receipt names, which it can lack after a restore.
    private fun keepUncredited(received: PaykitUsdtReceived, hash: String, wallet: NativeWallet): Boolean =
        mutateOrders(wallet) { orders ->
            val order = orders.firstOrNull { it.requestHash == hash } ?: return@mutateOrders orders
            val payments by lazy { receipts.paymentsByMessage() }
            fun isNamedByReceipt(of: PaykitSentRequest) =
                of.receiptMsgId?.let { payments[it]?.contains(received.transfer.lowercase()) } == true
            val isNamed = isNamedByReceipt(order)
            val isOpen = order.receiptMsgId == null && order.status != PaykitSentRequest.Status.PAID
            if (!isNamed && !isOpen) return@mutateOrders orders
            val holders = orders.filter { it !== order && it.usdtReceived?.transfer == received.transfer }
            if (holders.any { !isNamed || isNamedByReceipt(it) }) return@mutateOrders orders
            orders.map {
                when {
                    it === order -> it.copy(usdtReceived = received)
                    it in holders -> it.copy(usdtReceived = null)
                    else -> it
                }
            }
        }

    // For that payment alone: another one to the same address was not credited, nor was a USDT transfer the request
    // kept before. The credited transfer is this request's, whichever other one a proof named it for.
    private fun keepReceipt(msgId: String, payment: VerifiedPayment, hash: String, wallet: NativeWallet): Boolean {
        receipts.add(msgId, payment.payments)
        val transfer = payment.usdt?.transfer
        return mutateOrders(wallet) { orders ->
            orders.map {
                when {
                    it.requestHash == hash -> it.copy(receiptMsgId = msgId, usdtReceived = payment.usdt)
                    transfer != null && it.usdtReceived?.transfer == transfer -> it.copy(usdtReceived = null)
                    else -> it
                }
            }
        }
    }

    // A Billing Period's record names the attempt that paid it only in its receipt. A receipt that couldn't be kept
    // stays for the next pass.
    private fun keepPeriodReceipts(records: List<PayeeRequest>) =
        records.flatMap { it.periods }.mapNotNull { it.receipt }.forEach { receipt ->
            runCatching {
                verifiedPayments[receipt.attemptId]?.let { receipts.add(receipt.messageId, it.payments) }
            }.onSuccess {
                verifiedPayments.remove(receipt.attemptId)
                usdtTransfers.remove(receipt.attemptId)
            }.onFailure {
                Logger.warn("Failed to keep the receipt of a subscription's period", it, context = TAG)
            }
        }

    // The payment is credited and its receipt sent already when it is kept, so one that couldn't be is asked for again:
    // Paykit then checks the payment once more and names the receipt it sent.
    private suspend fun keepMissedReceipts(records: List<PayeeRequest>, wallet: NativeWallet) {
        val missing = synchronized(ordersLock) { orders.load() }
            .filter { it.receiptMsgId == null }
            .mapNotNullTo(mutableSetOf()) { it.requestHash }
        val nowMs = clock.nowMs()
        records.filter { it.status == PayeeStatus.RECEIPTED && !it.recurring && it.requestHash?.toHex() in missing }
            .filter {
                val askedAtMs = receiptsAskedAtMs.getOrPut(it.record.toHex()) { nowMs }
                nowMs - askedAtMs < RECEIPT_WAIT.inWholeMilliseconds
            }
            .forEach { record ->
                runSuspendCatching { wallet.confirmPayment(record.record, null) }.also {
                    keepChecked(it.getOrNull(), record, wallet)
                }.onFailure {
                    onCallFailed(it, readsNow = false)
                    Logger.warn(
                        "Failed to read a Paykit receipt again: '${PaykitWalletService.describe(it)}'",
                        context = TAG,
                    )
                }
            }
    }

    // A request's own address or invoice says who paid what, so its payment counts also when no proof of it comes.
    private suspend fun creditReceived(wallet: NativeWallet): Boolean {
        val searched = synchronized(ordersLock) { orders.load() }
        val found = orderPayments.find(searched)
        if (found.isEmpty()) return false
        // Before the save, which can fail.
        orderPayments.keepLooking(found.keys)
        return mutateOrders(wallet) { orders ->
            orders.map { order ->
                // One that changed during the search, as by a payment recorded since, is looked up again instead.
                val payment = found[order.id]?.takeIf { order in searched } ?: return@map order
                order.copy(
                    status = PaykitSentRequest.Status.PAID,
                    paidWith = payment.rail,
                    paidAtMs = payment.paidAtMs,
                )
            }
        }
    }

    // The payer's app still offers to pay a request whose payment it knows nothing of, so it is told. Only once the
    // feed is read whole, as the proof may be in what is still to come; one that comes later counts all the same.
    private suspend fun closePaidOutside(wallet: NativeWallet, records: List<PayeeRequest>) {
        if (!isSynced) return
        val paidBeforeMs = clock.nowMs() - PROOF_WAIT.inWholeMilliseconds
        val paid = synchronized(ordersLock) { orders.load() }
            .filter { order -> order.paidAtMs?.let { it <= paidBeforeMs } == true }
            .mapNotNullTo(mutableSetOf()) { it.record }
        records.filter { it.status == PayeeStatus.REQUESTED || it.status == PayeeStatus.ACCEPTED }
            .filter { it.record.toHex() in paid }
            .forEach { record ->
                runSuspendCatching {
                    wallet.cancelSentRequest(record.record, PAID_OUTSIDE_REASON)
                }.onSuccess { onStoreChanged() }.onFailure {
                    onCallFailed(it, readsNow = false)
                    Logger.warn(
                        "Failed to close a request paid outside Paykit: '${PaykitWalletService.describe(it)}'",
                        context = TAG,
                    )
                }
            }
    }

    /**
     * After a flush: a request or receipt it delivered no longer shows as being sent. The feed says nothing of a
     * delivery, so its next read can be long after. The caller tells the lists of the requests when this says that one
     * of them changed.
     */
    suspend fun followDeliveries(wallet: NativeWallet): Boolean {
        val hasChanged = runSuspendCatching {
            val ended = deliveriesUnderWay(wallet).mapValues { status(it.value) }
                .filterValues { it != PaykitSentRequest.Status.SENDING }
            if (ended.isEmpty()) {
                false
            } else {
                mutateOrders(wallet) { orders ->
                    orders.map { order ->
                        val status = ended[order.msgId]?.takeIf { order.status == PaykitSentRequest.Status.SENDING }
                        if (status == null) order else order.copy(status = status)
                    }
                }
            }
        }.onFailure {
            Logger.warn(
                "Failed to refresh Paykit requests just sent: '${PaykitWalletService.describe(it)}'",
                context = TAG,
            )
        }.getOrDefault(false)
        refreshReceipts(wallet)
        return hasChanged
    }

    private suspend fun refreshReceipts(wallet: NativeWallet) {
        runSuspendCatching { receipts.refresh(wallet) }.onFailure {
            Logger.warn("Failed to refresh Paykit receipts: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
    }

    // Where the requests still on their way stand; one that can't be read now stays as it is until the next pass.
    private suspend fun deliveriesUnderWay(wallet: NativeWallet): Map<String, MessageDelivery?> =
        synchronized(ordersLock) { orders.load() }
            .filter { it.status == PaykitSentRequest.Status.SENDING }
            .mapNotNull { it.msgId }
            .associateWith { msgId ->
                runSuspendCatching { wallet.messageDelivery(msgId) }.onFailure {
                    Logger.warn(
                        "Failed to read a Paykit request's delivery: '${PaykitWalletService.describe(it)}'",
                        context = TAG,
                    )
                }.getOrNull()
            }

    private fun amountOf(order: PaykitSentRequest) = Amount(order.amount.asset.code, order.amount.value)

    // endregion

    private fun openWallet(): NativeWallet = listedWallet() ?: throw PaykitWalletClosedError()

    private fun openContactWallet(): NativeWallet {
        if (!canPayWithoutRequest) throw PaykitRequestsError.PayWithoutRequestUnavailable()
        return openWallet()
    }

    // Writes only a change, and says whether there was one.
    private fun mutateOrders(
        wallet: NativeWallet?,
        change: (List<PaykitSentRequest>) -> List<PaykitSentRequest>,
    ): Boolean = synchronized(ordersLock) {
        val current = orders.load()
        val changed = change(current)
        // Only while [wallet] is still the open one, or none is when it is null, checked under the lock the store's
        // deletion takes.
        (changed != current).also { if (it) save(current, changed) { isOpen(wallet) } }
    }

    private fun save(current: List<PaykitSentRequest>, changed: List<PaykitSentRequest>, canWrite: () -> Boolean) {
        orders.save(changed, canWrite)
        receivedContacts = null
        if (backedUp(changed) != backedUp(current)) onBackupChanged()
    }

    // A shutdown clears the open wallet before it closes the one sending, so the unsent order is dropped, or fails when
    // it [staysListed], while its file still holds it, whether or not that wallet is still open: only the file it was
    // saved to holds its random ID.
    private fun endUnsent(order: PaykitSentRequest, staysListed: Boolean): Boolean = synchronized(ordersLock) {
        val current = orders.load()
        val changed = current.mapNotNull {
            when {
                it.id != order.id -> it
                staysListed -> it.neverSent()
                else -> null
            }
        }
        (changed != current).also { isChanged ->
            if (isChanged) save(current, changed) { orders.load().any { it.id == order.id } }
        }
    }

    /** Moves on with [expireReads], so what was read while it did may be out of date. */
    val timesExpired: Long get() = news.get()

    /** What was read before may be out of date, so who asks next reads it anew. No list reloads for that. */
    fun expireReads() {
        news.incrementAndGet()
    }

    /** Tells the request lists to reload, as when the wallet opens and its requests become readable. */
    fun notifyChanged() {
        expireReads()
        reloadNow()
    }

    /**
     * Tells the request lists to reload, as what they show besides changed and the wallet didn't: what was read of it
     * since the last news still holds.
     */
    fun reloadNow() {
        _changes.tryEmit(Unit)
    }

    /** Tells the request lists to reload at [atMs], as nothing arrives when what they show besides changes then. */
    fun reloadAt(atMs: Long) {
        val nowMs = clock.nowMs()
        // It can have passed since it was asked for.
        askedReload.schedule(listOf(atMs.coerceAtLeast(nowMs + 1)), nowMs)
    }

    /** Tells the request lists to reload after a while, as what they show besides couldn't be read. */
    fun reloadLater() {
        readRetry.start(isOwed = true)
    }

    /** Whether the open wallet has read its feed since it opened, so its requests include what that read brought. */
    @Volatile
    var isSynced = false
        private set

    /** The open wallet read its feed: the lists reload, now with what it brought. */
    fun onSynced() {
        if (isSynced) return
        isSynced = true
        notifyChanged()
    }

    /** The closed wallet's store goes or is replaced. Called before [onReset], which has the lists read again. */
    fun onStoreReplaced() {
        (listReads + activityRead).forEach { it.forget() }
        _storeVersion.update { it + 1 }
    }

    /** The identity signed out: what it had under way is nothing to the next one. */
    fun forgetActions() {
        underWay.reset()
        contactPayments.clear()
    }

    /** The wallet opened, closed or lost its store: its requests are read again before they count as synced. */
    fun onReset() {
        isSynced = false
        wholeRead = null
        lastRead = null
        behind = null
        stalledHistory.set(null)
        verifiedPayments.clear()
        usdtTransfers.clear()
        listOf(incomingExpiry, dueChange, sentExpiry, askedReload).forEach { it.reset() }
        readRetry.reset()
        synchronized(ordersLock) { receivedContacts = null }
        notifyChanged()
    }
}

/** What keeps a payment to a contact, made for no request, from going out now. */
sealed interface PaykitContactHold {
    /** Another one is being made right now. */
    data object UnderWay : PaykitContactHold

    /** Nothing tells how earlier ones ended, so another goes out only once the user agreed to pay [again]. */
    data class Open(val again: PaykitPayAgain) : PaykitContactHold

    /** One the user was asked about went through, or another identity would pay now: what was opened beside it ends. */
    data object Over : PaykitContactHold

    /** Whether there is an earlier one can't be read. */
    data object Unknown : PaykitContactHold
}

/**
 * What the user is asked before paying a contact while earlier payments to it can still go through: the ones of
 * [attemptIds], from [payer] to [payee], both keys as lowercase hex. It says nothing of any other one, and is never
 * saved. Those stay known once [isAgreed] ended, as one that went through since ends the payment opened beside it.
 */
data class PaykitPayAgain(
    val payer: String,
    val payee: String,
    val attemptIds: Set<String>,
    val isAgreed: Boolean = false,
) {
    fun isBetweenSame(other: PaykitPayAgain): Boolean = payer == other.payer && payee == other.payee

    /** Whether the user agreed to pay beside every payment [now] names. */
    fun allows(now: PaykitPayAgain): Boolean =
        isAgreed && isBetweenSame(now) && attemptIds.containsAll(now.attemptIds)
}

/** What a payment outcome does in the app before Paykit is told it was handled. */
interface PaykitOutcomeEffects {
    /**
     * With [isShown] nothing is told of the [outcome] here: the screen that made the payment, as the Send sheet, shows
     * it or has it told once it closes, or Paykit still asks how the payment ended.
     */
    suspend fun apply(
        outcome: PaymentOutcome,
        payment: PaymentEntry?,
        attempt: PaykitMethodAttempt?,
        isShown: Boolean = false,
    )

    /** Leaves the end of [attemptId], still open, to the screen that made it, unless [isShown] says that it closed. */
    fun leaveToScreen(attemptId: String, isShown: () -> Boolean)

    /**
     * Keeps, also across a restart, that [attempt] may have paid: it began, and Paykit didn't answer how it ended. With
     * [isToldPaid] it did, so only the request is held back, which another store can list as open.
     */
    suspend fun keepUnanswered(
        attempt: PaykitMethodAttempt,
        requestHash: ByteArray?,
        periodStartsAt: ULong? = null,
        isToldPaid: Boolean = false,
    )

    /** Shows [attempt], a Lightning payment whose end isn't known, as pending, unless the activity has or had it. */
    suspend fun showOpen(attempt: PaykitMethodAttempt)

    /** Tells that [attempt], whose screen closed, went through, unless it was told before. */
    suspend fun tellPaid(attempt: PaykitMethodAttempt)

    /** Tells that [attempt], made under an Allowance, paid [publicKey], unless it was told before. */
    fun tellPaidAutomatically(attempt: PaykitMethodAttempt, publicKey: String)
}

sealed class PaykitRequestsError(message: String, cause: Throwable? = null) : AppError(message, cause) {
    class InvalidPublicKey : PaykitRequestsError("Invalid Pubky public key")
    class UnknownRequest : PaykitRequestsError("Unknown payment request")
    class Unavailable : PaykitRequestsError("The payment request can't be paid any more")
    class Expired : PaykitRequestsError("The payment request has expired")
    class NoDestination : PaykitRequestsError("No way to pay this request")
    class Blocked : PaykitRequestsError("The payee is blocked")

    /** A payment for no request paid the request's own invoice or still can, as [failure] says. */
    class InvoiceSent(val failure: PaykitPaymentFailure) :
        PaykitRequestsError("The request's invoice was sent otherwise: '$failure'")

    class FixedAmount : PaykitRequestsError("A payment request is paid its own amount")
    class RecipientUnavailable : PaykitRequestsError("The contact can't receive payment requests")
    class SubscriptionTooLong : PaykitRequestsError("The subscription's name or description is too long")
    class WalletPaused : PaykitRequestsError("Another phone goes on with this wallet")
    class Offline : PaykitRequestsError("The phone has no network, so nothing was sent")
    class PreparationTimeout : PaykitRequestsError("The request wasn't prepared in time, so nothing was sent")
    class DeletionTimeout(cause: Throwable? = null) :
        PaykitRequestsError("Paykit's server gave no answer, so contacts may still be there", cause)
    class PaymentUnderWay : PaykitRequestsError("A payment made here has no answer yet")
    class NotUpToDate(cause: Throwable? = null) : PaykitRequestsError("The wallet couldn't read all that waits", cause)
    class PayWithoutRequestUnavailable : PaykitRequestsError("Paying without a request is not available yet")
    class NoAnswer : PaykitRequestsError("Paykit's server gave no answer, so nothing was paid")
    class RecordsNotListed : PaykitRequestsError("The wallet hasn't read all its records yet")
}

private class UnconfirmedCredit(
    val wallet: WeakReference<NativeWallet>,
    val state: List<Any?>,
    val reconciliation: Int,
) {
    fun isSameAs(other: UnconfirmedCredit): Boolean = wallet.get() === other.wallet.get() &&
        state == other.state && reconciliation == other.reconciliation
}

/** A screen that makes a payment. */
fun interface PaykitPaymentScreen {
    /** Whether it still shows how the payment ends; the app tells the user otherwise. */
    fun isShown(): Boolean

    /** What the user was asked before a payment to a contact with earlier ones still open. */
    val payAgain: PaykitPayAgain? get() = null

    /** Paykit is told to make the payment now. */
    fun onTold() = Unit

    /** Paykit begins the payment as [attemptId]. */
    fun onBegan(attemptId: String) = Unit
}

/** The ways [request] can be paid now, whether it is a one-time request or a Billing Period of a subscription. */
suspend fun PaykitWalletRequests.destinationsOf(request: PaykitIncomingRequest): List<PaykitDestination> =
    if (request.isDuePeriod) periodDestinations(request) else destinations(request.id, request.held)

/** Pays [request], a one-time request or a Billing Period of a subscription, to the reviewed [destination]. */
suspend fun PaykitWalletRequests.payRequest(
    request: PaykitIncomingRequest,
    plan: PaykitPaymentPlan,
    destination: PaykitDestination,
    screen: PaykitPaymentScreen,
): PaykitPayment = if (request.isDuePeriod) {
    payPeriod(request, plan, destination, screen)
} else {
    pay(request, plan, destination, screen)
}

private fun PaykitRecurringRead.withPaidWaysOf(last: PaykitRecurringRead?): PaykitRecurringRead {
    val known = last?.requests.orEmpty().associate { it.key to it.periodsPaidWith }
    val shown = requests.map { it.copy(periodsPaidWith = known[it.key].orEmpty()) }
    return PaykitRecurringRead(shown, atMs, hasAll, listed)
}

private object WithoutPaidWith : CoroutineContext.Element, CoroutineContext.Key<WithoutPaidWith> {
    override val key: CoroutineContext.Key<*> get() = this
}

/**
 * Runs a [read] of the requests for who shows no row of them: the payments, which only say which way each paid one was
 * paid, aren't read before it.
 */
suspend fun <T> withoutPaidWith(read: suspend () -> T): T = withContext(WithoutPaidWith) { read() }

internal suspend fun isWithoutPaidWith(): Boolean = currentCoroutineContext()[WithoutPaidWith] != null

/** What the subscriptions among these recurring requests have due, the oldest first. */
fun List<PaykitIncomingRequest>.allDuePayments(): List<PaykitIncomingRequest> =
    filter { it.isSubscribed }.flatMap { it.duePayments() }.sortedBy { it.period?.startsAt }

/** [request] as it is now, without the way it was paid, null when the wallet lists it no more. */
suspend fun PaykitWalletRequests.current(request: PaykitIncomingRequest): PaykitIncomingRequest? = withoutPaidWith {
    if (!request.isDuePeriod) return@withoutPaidWith incomingRequests().firstOrNull { it.key == request.key }
    val key = PaykitIncomingRequest.key(request.id)
    val subscription = recurringRequests().firstOrNull { PaykitIncomingRequest.key(it.id) == key }
        ?: return@withoutPaidWith null
    // A period neither due nor paid was dismissed, passed its deadline or ended with its subscription.
    (subscription.duePayments() + subscription.paidPayments()).firstOrNull { it.key == request.key }
        ?: request.copy(status = PaykitIncomingRequest.Status.UNAVAILABLE)
}
