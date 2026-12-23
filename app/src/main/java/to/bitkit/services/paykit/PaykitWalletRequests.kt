package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PayeeStatus
import com.synonym.paykit.PaymentDecision
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOptions
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestConversion
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestDraft
import com.synonym.paykit.RequestId
import com.synonym.paykit.ShownDestination
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletReceiveReport
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import to.bitkit.async.appScope
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitRequestPrice
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.PaykitReceivedPaymentContacts
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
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
@Suppress("TooManyFunctions")
@Singleton
class PaykitWalletRequests internal constructor(
    private val wallet: () -> NativeWallet?,
    private val orders: PaykitJsonFile<List<PaykitSentRequest>>,
    val journal: PaykitMethodJournal,
    private val ledger: PaykitJsonFile<Map<String, PaykitOutcomeRank>>,
    /** The keys of the requests dismissed before Paykit told them from the ones their payee canceled. Only read. */
    private val dismissed: PaykitJsonFile<Set<String>>,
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
    /** The user changed something in Paykit, or a payment ended, which Paykit's own store holds. */
    private val onStoreChanged: () -> Unit = {},
    /** A read of the feed made here returned, for Paykit's own store to be backed up with where it ended. */
    private val onStoreRead: suspend (NativeWallet, WalletReceiveReport) -> Unit = { _, _ -> },
) {
    companion object {
        private const val TAG = "PaykitWalletRequests"
        private const val NO_DESTINATION = "no_destination"
        private const val DESTINATION_CHANGED = "destination_changed"
        private const val UNSUPPORTED_ENDPOINT = "unsupported_endpoint"
        private const val BLOCKED = "blocked"

        /** Paykit's code for a rejection of a request already accepted, which a payment of it that failed did. */
        private const val USAGE = "usage"
        const val METHOD_JOURNAL_FILE = "method-journal.json"
        const val SENT_REQUESTS_FILE = "sent-requests.json"
        const val OUTCOMES_FILE = "outcomes.json"
        const val DISMISSED_REQUESTS_FILE = "dismissed-requests.json"

        /** How long the payer's proof may take once the money is here, before the request is closed without it. */
        private val PROOF_WAIT = 1.hours

        // Paykit names a receipt only while this wallet confirms its payment: a restored one does once it has synced,
        // or never, so it isn't asked at each pass for good.
        private val RECEIPT_WAIT = 10.minutes

        /** Tells the payer's app, in the same words from every Bitkit, why a request that was paid is closed. */
        private const val PAID_OUTSIDE_REASON = "Paid outside Paykit"

        /** How long after the feed was read to its end a payment needs no read of its own. */
        private val FRESH_READ = 5.seconds

        /** The most reads that look for the end of the feed in one go. */
        private const val MAX_FEED_READS = 20

        private val ENDED = setOf(
            OneTimeRequestStatus.CANCELLED,
            OneTimeRequestStatus.REJECTED,
            OneTimeRequestStatus.PAID,
        )

        /** Refusals of a send that say the contact takes no request from this identity; nothing went out. */
        private val RECIPIENT_REFUSALS =
            setOf("dispatch_not_admitted", "dispatch_quota_connect_requests", "counterparty_blocked")

        /** Refusals of a send while a recovery notice holds this wallet's writes; nothing was written or went out. */
        private val WRITES_HELD_REFUSALS =
            setOf("recovery_required", "own_recovery_required", "dispatch_recovery_required")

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
                // This wallet cancels only what was paid, so a cancel is the payer's as well.
                PayeeStatus.REJECTED, PayeeStatus.CANCELLED -> PaykitSentRequest.Status.DECLINED
                PayeeStatus.PROOF_RECEIVED -> PaykitSentRequest.Status.PROOF_RECEIVED
                PayeeStatus.RECEIPTED -> PaykitSentRequest.Status.PAID
                PayeeStatus.OTHER -> current
            }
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
        stage: PaykitPaymentPlanStage,
        effects: Lazy<PaykitAppOutcomeEffects>,
        rails: Lazy<PaykitLivePaymentRails>,
        usdtRail: Lazy<PaykitUsdtLiveRail>,
        activityRepo: Lazy<ActivityRepo>,
        receipts: PaykitReceipts,
        usdtPreferences: Lazy<UsdtPreferencesRepo>,
        walletBackup: PaykitWalletBackupStore,
        storeBackups: PaykitStoreBackups,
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
        dismissed = PaykitJsonFile(
            store.file(DISMISSED_REQUESTS_FILE),
            SetSerializer(String.serializer()),
            store = store,
            canWrite = { walletService.get().nativeWallet != null },
        ) { emptySet() },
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
        onStoreChanged = storeBackups::onChanged,
        onStoreRead = storeBackups::onRead,
    )

    private val scope = appScope(ioDispatcher, TAG)
    private val incomingExpiry = ExpiryReload()
    private val sentExpiry = ExpiryReload()
    private val ordersLock = Any()

    // The orders a send is under way for, by ID, which decides them itself.
    private val sendsInFlight = mutableSetOf<String>()

    @Volatile
    private var lastRead: FeedRead? = null

    @Volatile
    private var blockedAtRead: BlockList? = null

    // Read once for the many payments a wallet sync goes through, until the orders change or their file is deleted.
    private var receivedContacts: PaykitReceivedPaymentContacts? = null

    // The requests that the identity's connected services sent, as last read, and what each asks for and where.
    private var serviceRecords: List<PayeeRequest> = emptyList()
    private var serviceRequests: List<PaykitSentRequest> = emptyList()
    private val outcomesMutex = Mutex()

    /** The payment of each attempt that Paykit is about to credit, until [keepChecked]. */
    private val verifiedPayments = ConcurrentHashMap<String, VerifiedPayment>()

    /** The USDT transfer that the proof of each attempt names, credited or not, until [keepChecked]. */
    private val usdtTransfers = ConcurrentHashMap<String, PaykitUsdtReceived>()

    // When each receipt was first asked for again, by the record it is in.
    private val receiptsAskedAtMs = ConcurrentHashMap<String, Long>()

    // Conflated: a signal sent while one waits for a collector busy reloading is folded into it, never lost.
    private val _changes = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits when a request or a payment changed, so screens that show them reload. */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    private val _paying = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The incoming requests being paid now, by key. Paykit lists its requests only once a payment under way has
     * ended, which can take a minute, so until then only this says which one it pays.
     */
    val paying: StateFlow<Set<String>> = _paying.asStateFlow()

    // The requests a payment went out for, or may have, by key: Paykit can still read one open then. A failed attempt
    // takes its request out again, also when the feed brings the failure before the pay call returns.
    private val sentOutLock = Any()
    private val sentOut = mutableSetOf<String>()
    private val failedAttempts = mutableSetOf<String>()

    // The requests of payments that go out again, gone once their payment dropped them.
    private val paidAgain = Collections.newSetFromMap(WeakHashMap<PaykitReviewedRequest, Boolean>())

    // region Payer

    /**
     * The requests this identity received, without the open and the ended ones of payees it blocked, as on Bitkit 3.2.
     * One being paid, or that a payment may have gone out for, reads as being paid.
     */
    suspend fun incomingRequests(): List<PaykitIncomingRequest> = withContext(ioDispatcher) {
        val nowMs = clock.nowMs()
        val wallet = openWallet()
        val listed = wallet.requests()
        val beingPaid = synchronized(sentOutLock) { sentOut + _paying.value }
        val blocked = blockedPeers(wallet)
        val requests = listed.filter { it.status != OneTimeRequestStatus.BLOCKED }.mapNotNull { request ->
            PubkyPublicKeyFormat.fromBytes(request.id.payee)?.let {
                val isBeingPaid = PaykitIncomingRequest.key(request.id) in beingPaid
                PaykitIncomingRequest.from(request, it, nowMs, isBeingPaid)
            }
        }.filterNot { it.isOver && it.id.payee.toHex() in blocked }
        incomingExpiry.schedule(requests.filter { it.isPayable }.mapNotNull { it.expiresAtMs }, nowMs)
        withPaymentRails(withDismissals(requests), wallet)
    }

    /** The keys of all requests the wallet has, those [incomingRequests] leaves out for a blocked payee included. */
    suspend fun listedKeys(): Set<String> = withContext(ioDispatcher) {
        openWallet().requests().mapTo(mutableSetOf()) { PaykitIncomingRequest.key(it.id) }
    }

    private fun withDismissals(requests: List<PaykitIncomingRequest>): List<PaykitIncomingRequest> {
        if (requests.none { it.status == PaykitIncomingRequest.Status.CANCELLED }) return requests
        val keys = runCatching { dismissed.load() }.getOrElse {
            Logger.warn("Failed to read which requests were dismissed", it, context = TAG)
            return requests
        }
        return requests.map {
            val isDismissed = it.status == PaykitIncomingRequest.Status.CANCELLED && it.key in keys
            if (isDismissed) it.copy(status = PaykitIncomingRequest.Status.DECLINED) else it
        }
    }

    private suspend fun withPaymentRails(
        requests: List<PaykitIncomingRequest>,
        wallet: NativeWallet,
    ): List<PaykitIncomingRequest> {
        if (requests.none { it.status == PaykitIncomingRequest.Status.PAID }) return requests
        // Only the icon of a paid request needs it, so a payment ledger that can't be read doesn't empty the list.
        val rails = runSuspendCatching { paymentRails(wallet.payments()) }.getOrElse {
            Logger.warn("Failed to read how requests were paid", it, context = TAG)
            return requests
        }
        return requests.map { request ->
            if (request.status != PaykitIncomingRequest.Status.PAID) return@map request
            request.copy(paidWith = rails[request.key])
        }
    }

    private class FeedRead(val wallet: NativeWallet, val atMs: Long)

    private class BlockList(val wallet: NativeWallet, val peers: Set<String>)

    private class VerifiedPayment(val payments: List<String>, val usdt: PaykitUsdtReceived?)

    // The endpoint of an on-chain payment from spending says savings, so the wallet's own attempt goes first.
    private fun paymentRails(payments: List<PaymentEntry>): Map<String, PaykitMethodAttempt.Rail?> {
        // Without the attempts the endpoint still tells the way of every other payment.
        val fromSpending = runCatching { journal.attempts().filter { it.viaSpending }.map { it.attemptId }.toSet() }
            .onFailure { Logger.warn("Failed to read the payments from spending", it, context = TAG) }
            .getOrDefault(emptySet())
        return payments.filter { it.paidByMethod }.mapNotNull { payment ->
            val requestHash = payment.requestHash ?: return@mapNotNull null
            val rail = PaykitMethodAttempt.Rail.LIGHTNING.takeIf { payment.attemptId in fromSpending }
                ?: PaykitWalletPaymentMethod.rail(payment.endpoint)
            PaykitIncomingRequest.key(RequestId(payment.payee, requestHash)) to rail
        }.toMap()
    }

    // Nothing arrives when a request expires, so the lists that show it are told at that moment.
    private inner class ExpiryReload {
        private var job: Job? = null

        fun schedule(expiriesMs: List<Long>, nowMs: Long) = synchronized(this) {
            job?.cancel()
            job = expiriesMs.filter { it > nowMs }.minOrNull()?.let {
                scope.launch {
                    delay((it - nowMs).milliseconds)
                    notifyChanged()
                }
            }
        }
    }

    /** The note of the request [payment] paid, empty when it has none. */
    suspend fun paidNote(payment: PaymentEntry): String {
        val requestHash = payment.requestHash ?: return ""
        return incomingRequests().firstOrNull {
            it.id.requestHash.contentEquals(requestHash) && it.id.payee.contentEquals(payment.payee)
        }?.note.orEmpty()
    }

    /**
     * The ways a payment of the request can go now, for its review, this wallet's first choice first. Nothing is paid.
     * What the review shows by itself, such as the price at the rate a request in another currency agreed on, is passed
     * on by [pay] for that way only, as is what a restore left open about the request, which is [held]. Throws the
     * refusal the payment would get, and [PaykitRequestsError.Blocked] for a payee the user blocked.
     */
    suspend fun destinations(id: RequestId, held: PaymentRefusal?): List<PaykitDestination> =
        withContext(ioDispatcher) {
            val wallet = openWallet()
            val key = PaykitIncomingRequest.key(id)
            val request = wallet.requests().firstOrNull { PaykitIncomingRequest.key(it.id) == key }
            val hasRates = request?.conversion != null
            preview(PaykitPreview(hasRates = hasRates), isPublic = false, confirmed = listOfNotNull(held)) {
                wallet.requestDestinationPreview(id, it)
            }
        }

    /**
     * The ways a contact can be paid [amount] now without a request: at the details it keeps for this wallet, or at its
     * public endpoints if [isPublic]. Until the user entered the amount, [isEntered] is false and none is left out for
     * the amount it takes. Nothing is paid.
     */
    suspend fun contactDestinations(
        publicKey: String,
        amount: Amount,
        isPublic: Boolean,
        isEntered: Boolean,
    ): List<PaykitDestination> = withContext(ioDispatcher) {
        val payee = PubkyPublicKeyFormat.toBytes(publicKey) ?: throw PaykitRequestsError.InvalidPublicKey()
        val wallet = openContactWallet()
        preview(PaykitPreview(judgesAmount = isEntered), isPublic) {
            wallet.contactDestinationPreview(payee, amount, it)
        }
    }

    private suspend fun preview(
        preview: PaykitPreview,
        isPublic: Boolean,
        confirmed: List<PaymentRefusal> = emptyList(),
        ask: suspend (PaymentOptions) -> List<ShownDestination>,
    ): List<PaykitDestination> {
        val options = PaymentOptions(
            endpoint = null,
            listApp = null,
            publicEndpointsConfirmed = isPublic,
            unconfirmedIdentityConfirmed = false,
            confirmedRefusals = confirmed,
            expectedPayloadHash = null,
            expectedAmount = null,
        )
        return plans.previewing(preview) { ask(options) }
            .filter { it.confirmations.all(PaykitDestination::isShownInReview) }
            .map { PaykitDestination.of(it, isPublic, confirmed) }
            // Paykit always shows a way or says why there is none, so each asks for what the user never confirms here.
            .ifEmpty { throw PaykitRequestsError.Blocked() }
    }

    /** Paykit's code for a payment or preview it refused; null for any other error. */
    fun refusalCode(error: Throwable): String? = when (error) {
        is WalletException -> failure(error)?.code()
        is PaykitRequestsError.NoDestination -> NO_DESTINATION
        is PaykitRequestsError.Blocked -> BLOCKED
        else -> null
    }

    /**
     * Pays the request to exactly the reviewed [destination], staging [plan] for the method. [isShown] says whether the
     * caller still shows how the payment ends; the app tells the user otherwise.
     */
    suspend fun pay(
        id: RequestId,
        plan: PaykitPaymentPlan,
        destination: PaykitDestination,
        isShown: () -> Boolean,
    ): PaykitPayment = paying(id, plan) { wallet ->
        val payee = PubkyPublicKeyFormat.fromBytes(id.payee)
        val invoiced = invoiced(plan, destination)
        readFeedUnlessFresh(wallet)
        payReviewed(invoiced.copy(request = reviewed(id, wallet), payee = payee), id.requestHash, wallet, isShown) {
            wallet.payRequest(id, destination.paymentOptions)
        }
    }

    // The invoice of an LNURL is asked for before Paykit is told to pay: the wallet does nothing else until the payment
    // method returns, so a cancel that arrives while a server is slow would go unread.
    private suspend fun invoiced(plan: PaykitPaymentPlan, destination: PaykitDestination): PaykitPaymentPlan {
        if (destination.endpoint != PaykitBitcoin.LIGHTNING_LNURL) return plan
        val msats = PaykitBitcoin.msats(destination.amount) ?: return plan
        val invoice = runSuspendCatching { rails().invoice(destination.payload, msats, plan.comment) }.getOrElse {
            Logger.warn("Failed to get the invoice of an LNURL", it, context = TAG)
            throw it as? PaykitRailNotSent ?: PaykitRailNotSent("invoice unavailable", PaykitPaymentFailure.of(it))
        }
        return plan.copy(lnurlInvoice = invoice)
    }

    // A request its payee cancelled meanwhile is then not paid. A read that fails doesn't stop the payment.
    private suspend fun readFeedUnlessFresh(wallet: NativeWallet) {
        val sinceRead = lastRead?.takeIf { it.wallet === wallet }?.let { clock.nowMs() - it.atMs }
        if (sinceRead != null && sinceRead in 0..<FRESH_READ.inWholeMilliseconds) return
        runSuspendCatching { readFeed(wallet) }.onFailure {
            Logger.warn("Failed to read Paykit before a payment: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
    }

    private suspend fun paying(
        id: RequestId,
        plan: PaykitPaymentPlan,
        pay: suspend (NativeWallet) -> PaykitPayment,
    ): PaykitPayment = withContext(ioDispatcher) {
        if (plan.sendMax) throw PaykitRequestsError.FixedAmount()
        val wallet = openWallet()
        val key = PaykitIncomingRequest.key(id)
        _paying.update { it + key }
        try {
            pay(wallet).also { keepIfSentOut(key, it.result) }
        } finally {
            _paying.update { it - key }
            notifyChanged()
        }
    }

    /** Pays with [plan] staged, and keeps the warning of a payment that began and that Paykit gave no answer for. */
    private suspend fun payReviewed(
        plan: PaykitPaymentPlan,
        requestHash: ByteArray?,
        wallet: NativeWallet,
        isShown: () -> Boolean,
        pay: suspend () -> PaymentResult,
    ): PaykitPayment {
        var began: String? = null
        var isAnswered = false
        try {
            val answer = unlessUnknown(hasBegun = { began != null }) {
                plans.during(plan) {
                    try {
                        pay()
                    } finally {
                        began = plans.attemptId
                    }
                }
            }
            val result = answer?.let { decide(it, wallet, hasBegun = began != null, isShown) }
                ?: PaykitPayResult.Pending
            isAnswered = result !is PaykitPayResult.Pending
            val decided = (result as? PaykitPayResult.Outcome)?.let { PaykitOutcomeRank.attemptId(it.outcome) }
            val attempt = (decided ?: began)?.let { runCatching { journal.attempt(it) }.getOrNull() }
            return PaykitPayment(result, attempt)
        } finally {
            // Whatever its answer, Paykit may have kept the payment.
            onStoreChanged()
            if (!isAnswered) keepUnanswered(began, requestHash)
        }
    }

    private suspend fun reviewed(id: RequestId, wallet: NativeWallet): PaykitReviewedRequest {
        val key = PaykitIncomingRequest.key(id)
        val request = wallet.requests().firstOrNull { PaykitIncomingRequest.key(it.id) == key }
        return PaykitReviewedRequest(key, request?.payableUntilMs, clock, request?.note.orEmpty())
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
    // says more than the missing answer.
    private suspend fun keepUnanswered(attemptId: String?, requestHash: ByteArray?) = withContext(NonCancellable) {
        attemptId ?: return@withContext
        runSuspendCatching {
            outcomesMutex.withLock {
                val attempt = journal.attempt(attemptId)?.takeIf { it.state != PaykitMethodAttempt.State.FAILED }
                val rank = ledger.load()[attemptId] ?: PaykitOutcomeRank.OPEN
                if (attempt != null && rank == PaykitOutcomeRank.OPEN) effects()?.keepUnanswered(attempt, requestHash)
            }
        }.onFailure { Logger.warn("Failed to keep that a Paykit payment may have gone out", it, context = TAG) }
        notifyChanged()
    }

    private fun keepIfSentOut(key: String, result: PaykitPayResult) = synchronized(sentOutLock) {
        val isSentOut = when (result) {
            is PaykitPayResult.Outcome ->
                PaykitOutcomeRank.of(result.outcome) != PaykitOutcomeRank.FAILED &&
                    PaykitOutcomeRank.attemptId(result.outcome) !in failedAttempts

            is PaykitPayResult.Pending -> true
            is PaykitPayResult.MayBePaid, is PaykitPayResult.Refused -> false
        }
        if (isSentOut) sentOut += key
    }

    private fun releaseFailed(attemptId: String, payment: PaymentEntry?) = synchronized(sentOutLock) {
        failedAttempts += attemptId
        val requestHash = payment?.requestHash ?: return@synchronized
        sentOut -= PaykitIncomingRequest.key(RequestId(payment.payee, requestHash))
    }

    /**
     * The store was deleted: the payments that went out were that store's, and the next one may list their requests as
     * open again and holds none of the receipts asked for.
     */
    fun forgetPayments() {
        synchronized(sentOutLock) {
            sentOut.clear()
            failedAttempts.clear()
        }
        receiptsAskedAtMs.clear()
        synchronized(ordersLock) {
            serviceRecords = emptyList()
            serviceRequests = emptyList()
            receivedContacts = null
        }
    }

    /** Pays a contact without a request, to exactly the reviewed [destination]. See [pay] for the rest. */
    suspend fun payContact(
        publicKey: String,
        plan: PaykitPaymentPlan,
        destination: PaykitDestination,
        isShown: () -> Boolean,
    ): PaykitPayment = withContext(ioDispatcher) {
        val payee = PubkyPublicKeyFormat.toBytes(publicKey) ?: throw PaykitRequestsError.InvalidPublicKey()
        val wallet = openContactWallet()
        val invoiced = invoiced(plan, destination)
        val reviewed = invoiced.copy(payee = PubkyPublicKeyFormat.fromBytes(payee))
        payReviewed(reviewed, requestHash = null, wallet, isShown) {
            wallet.payWithoutRequest(payee, destination.amount, destination.paymentOptions)
        }
    }

    // Paykit decided, so its answer is recorded even when the caller, such as a closed sheet, no longer waits for it.
    private suspend fun decide(
        result: PaymentResult,
        wallet: NativeWallet,
        hasBegun: Boolean,
        isShown: () -> Boolean,
    ): PaykitPayResult = withContext(NonCancellable) {
        notifyChanged()
        when (val decision = result.decision) {
            is PaymentDecision.Outcome -> {
                // The pay went through: a failure to record it never fails it, and the feed hands the outcome over
                // again, as it is not acknowledged.
                runSuspendCatching { handleOutcomes(listOf(decision.outcome), wallet, isShown()) }.onFailure {
                    Logger.warn(
                        "Failed to handle a Paykit payment outcome: '${PaykitWalletService.describe(it)}'",
                        context = TAG,
                    )
                }
                PaykitPayResult.Outcome(decision.outcome)
            }

            is PaymentDecision.Error -> refusedResult(decision.error, hasBegun)
        }
    }

    // Paykit answers a payment that may have gone out with its outcome, also when the wallet stopped meanwhile, so an
    // error that says what failed paid nothing. One that doesn't, or once the method has begun to pay any other that
    // refuses nothing, as when the wallet closes, may hide a payment: it is pending, never "nothing was sent".
    private fun mayHavePaid(error: WalletException, hasBegun: Boolean) = when (error) {
        is WalletException.OutcomeUnknown, is WalletException.Storage, is WalletException.RestoreQuestionOpen -> true
        else -> hasBegun && failure(error) == null
    }

    private fun mayHaveSent(error: WalletException) = when (error) {
        // The wallet may have stopped before it could write that the request went out.
        is WalletException.Recovery -> error.failure.code() !in WRITES_HELD_REFUSALS
        else -> mayHavePaid(error, hasBegun = false)
    }

    // Only a refusal of Paykit's own proves that nothing went out, so any other error leaves the outcome unknown.
    private suspend fun unlessUnknown(hasBegun: () -> Boolean, pay: suspend () -> PaymentResult): PaymentResult? =
        runSuspendCatching { pay() }.getOrElse { error ->
            if (error is WalletException && !mayHavePaid(error, hasBegun())) throw error
            Logger.warn("Paykit payment outcome unknown: '${PaykitWalletService.describe(error)}'", context = TAG)
            notifyChanged()
            null
        }

    private fun refusedResult(error: WalletException, hasBegun: Boolean): PaykitPayResult {
        if (mayHavePaid(error, hasBegun)) {
            Logger.warn("Paykit payment outcome unknown: '${PaykitWalletService.describe(error)}'", context = TAG)
            return PaykitPayResult.Pending
        }
        val failure = failure(error)
        val code = failure?.code() ?: PaykitWalletService.describe(error)
        Logger.warn("Refused a Paykit payment with code '$code'", context = TAG)
        val refusal = failure?.refusal()
        val attempted = refusal?.attemptedFailure()
        if ((attempted ?: refusal)?.kind() is RefusalKind.MayBePaid) return PaykitPayResult.MayBePaid
        // Paykit's last check before handing the payment over found the payee's details replaced or withdrawn, or the
        // way reviewed is gone and none is left that the balance the user picked pays.
        val isChanged = attempted?.kind() is RefusalKind.Destination || code == UNSUPPORTED_ENDPOINT
        return PaykitPayResult.Refused(if (isChanged) DESTINATION_CHANGED else code)
    }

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
     * Declines the request, to the end even when the screen that asked for it closes. Paykit refuses that while a
     * payment of it is under way or may have gone out, and the request stays.
     */
    suspend fun decline(id: RequestId) = withContext(ioDispatcher + NonCancellable) {
        val wallet = openWallet()
        // At once: Paykit takes the decline only after a payment under way, which then sends nothing any more.
        val key = PaykitIncomingRequest.key(id)
        closeRequests { it == key }
        reject(id, wallet)
        onStoreChanged()
        notifyChanged()
    }

    private suspend fun reject(id: RequestId, wallet: NativeWallet) {
        runSuspendCatching { wallet.rejectRequest(id, null) }.getOrElse {
            if (refusalCode(it) != USAGE) throw it
            wallet.cancelRequest(id, null)
        }
    }

    private fun beingPaid(): List<PaykitReviewedRequest> =
        listOfNotNull(plans.current?.request) + journal.running.requests() +
            synchronized(paidAgain) { paidAgain.toList() }

    private fun closeRequests(isEnded: (key: String) -> Boolean) =
        beingPaid().filter { isEnded(it.key) }.forEach { it.close() }

    // Paykit waits only so long for a payment, so what it learns afterwards can still stop one that is being prepared.
    private suspend fun closeEndedRequests(wallet: NativeWallet) {
        if (beingPaid().isEmpty()) return
        // A payment under way here shows as being paid until it ended, so a paid request was paid another way.
        val ended = wallet.requests().filter { it.status in ENDED || it.receipt != null }
            .map { PaykitIncomingRequest.key(it.id) }.toSet()
        closeRequests { it in ended }
        val blocked = blockedPeers(wallet)
        closeRequests { key -> blocked.any(key::startsWith) }
    }

    // Whom the user blocked, from the wallet's own copy: nothing asks the server.
    private suspend fun blockedPeers(wallet: NativeWallet): Set<String> =
        wallet.blockedCounterparties().map { it.toHex() }.toSet()

    // The event of another app's block comes before Paykit's own list has it, which a later read without events brings.
    private suspend fun isBlockListChanged(wallet: NativeWallet): Boolean {
        val blocked = runSuspendCatching { blockedPeers(wallet) }.getOrElse {
            Logger.warn("Failed to read who is blocked: '${PaykitWalletService.describe(it)}'", context = TAG)
            return false
        }
        val before = blockedAtRead?.takeIf { it.wallet === wallet }?.peers.orEmpty()
        blockedAtRead = BlockList(wallet, blocked)
        return blocked != before
    }

    // endregion

    // region Payee

    /** Sends a request to [payer] for [price], payable to [endpoints], and keeps the order. */
    suspend fun sendRequest(
        payer: String,
        price: PaykitRequestPrice,
        note: String,
        expiresAtMs: Long?,
        endpoints: List<ListEndpoint>,
    ): PaykitSentRequest = withContext(ioDispatcher) {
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
        )
        send(order, price.rates, endpoints)
    }

    /** Where a request asks for USDT: this wallet's own address, the same for every request. */
    suspend fun usdtEndpoint(): ListEndpoint = withContext(ioDispatcher) {
        ListEndpoint(PaykitUsdtProfile.IDENTIFIER, usdtAddress())
    }

    private suspend fun send(
        order: PaykitSentRequest,
        rates: List<ConversionRate>,
        endpoints: List<ListEndpoint>,
    ): PaykitSentRequest {
        val peer = PubkyPublicKeyFormat.toBytes(order.payer) ?: throw PaykitRequestsError.InvalidPublicKey()
        val wallet = openWallet()
        synchronized(ordersLock) { sendsInFlight += order.id }
        return try {
            // The order is kept before the request goes out, so a crash in between can still be matched (host guide,
            // "Selling with a request").
            mutateOrders(wallet) { it + order }
            sendNow(order, draft(order, rates, endpoints), peer, wallet)
        } finally {
            synchronized(ordersLock) { sendsInFlight -= order.id }
        }
    }

    private fun draft(order: PaykitSentRequest, rates: List<ConversionRate>, endpoints: List<ListEndpoint>) =
        RequestDraft(
            amount = amountOf(order),
            destination = RequestDestination.Endpoints(endpoints),
            paymentReference = PaykitPaymentReference.of(order.note, order.id),
            proposalExpiresAtMs = order.expiresAtMs?.toULong(),
            paymentDeadlineMs = order.paymentDeadlineMs?.toULong(),
            acceptedEndpointIdentifiers = null,
            conversion = rates.takeIf { it.isNotEmpty() }?.let { RequestConversion.Fixed(it) },
            recurrence = null,
            periodDeadlineS = null,
            perPeriodEndpoints = false,
            metadataJson = null,
            inviteCode = null,
        )

    private suspend fun sendNow(
        order: PaykitSentRequest,
        draft: RequestDraft,
        peer: ByteArray,
        wallet: NativeWallet,
    ): PaykitSentRequest {
        val sent = runSuspendCatching { wallet.sendRequest(peer, draft) }
            .getOrElse { return lookedUp(order, it, wallet) }
        onStoreChanged()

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

    /**
     * What became of [order], whose send ended in [error]. Only Paykit's own refusal says that nothing went out. After
     * any other error a second send could reach the payer beside the first, so this throws only once the feed shows
     * that there is no first one. While that can't be read, the order stays sending, and the feed decides it later.
     */
    private suspend fun lookedUp(
        order: PaykitSentRequest,
        error: Throwable,
        wallet: NativeWallet,
    ): PaykitSentRequest {
        if (error is WalletException.Closed) throw error
        val isRefused = error is WalletException && !mayHaveSent(error)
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
        runCatching { dropUnsent(order) }.onSuccess { isDropped -> if (isDropped) notifyChanged() }
        val isRecipientUnavailable = (error as? WalletException)?.let(::failure)?.code() in RECIPIENT_REFUSALS
        throw if (isRecipientUnavailable) PaykitRequestsError.RecipientUnavailable() else error
    }

    private fun link(order: PaykitSentRequest, record: PayeeRequest, wallet: NativeWallet): PaykitSentRequest {
        runCatching {
            mutateOrders(wallet) { orders -> orders.map { if (it.id == order.id) it.linkedTo(record) else it } }
        }.onFailure { Logger.warn("Failed to record a sent Paykit request", it, context = TAG) }
        onStoreChanged()
        notifyChanged()
        return order.linkedTo(record)
    }

    private class SoldActivity(val records: List<PayeeRequest>, val isComplete: Boolean)

    // What this wallet sold, once its feed was read to the end; null while something may still be missing.
    private suspend fun activityOfWholeFeed(wallet: NativeWallet): SoldActivity? {
        repeat(MAX_FEED_READS) {
            when (readFeed(wallet)) {
                PaykitFeedReadEnd.COMPLETE -> {
                    // Records Paykit can't open, each of which may be any request's. Counted first, so that one opened
                    // between the two reads is in the activity.
                    val leftOut = wallet.payeeActivityLeftOut()
                    return SoldActivity(ownActivity(wallet), isComplete = leftOut == 0uL)
                }

                PaykitFeedReadEnd.INCOMPLETE -> return null
                PaykitFeedReadEnd.MORE -> Unit
            }
        }
        return null
    }

    // Decides the requests whose send ended without an answer, also when the app was closed during it: one with a
    // record was sent, and one without never was, unless Paykit can't open every record. The feed is read after those
    // sends ended, so none is judged by an older read.
    private suspend fun decideUnclearSends(wallet: NativeWallet) {
        val unclear = synchronized(ordersLock) {
            orders.load().filter { it.isSendUnclear && it.id !in sendsInFlight }.map { it.id }.toSet()
        }
        if (unclear.isEmpty()) return
        val activity = activityOfWholeFeed(wallet) ?: return
        val isChanged = mutateOrders(wallet) { orders ->
            orders.indices.fold(orders) { decided, index ->
                val order = decided[index]
                if (order.id !in unclear || !order.isSendUnclear) return@fold decided
                // The record found could be the one of a send still under way, so that one takes it first.
                if (hasTwinInFlight(order, decided)) return@fold decided
                val record = recordOf(order, activity.records, decided)
                if (record == null && !activity.isComplete) return@fold decided
                decided.toMutableList().apply { set(index, record?.let(order::linkedTo) ?: order.neverSent()) }
            }
        }
        if (isChanged) notifyChanged()
    }

    /** Whether a send under way asks for the same as [order], so that nothing in their records tells the two apart. */
    private fun hasTwinInFlight(order: PaykitSentRequest, orders: List<PaykitSentRequest>): Boolean {
        val inFlight = synchronized(ordersLock) { sendsInFlight - order.id }
        return orders.any {
            it.id in inFlight && it.amount == order.amount && it.note == order.note && it.invoice == order.invoice &&
                it.address == order.address && PubkyPublicKeyFormat.matches(it.payer, order.payer)
        }
    }

    /**
     * The record of [order]'s request, by the payment reference it was sent with. A note is the reference of every
     * request that carries it, so the payer, the amount and the order's own invoice or address must be the record's
     * too, and one that another order holds is not this one's.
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
            hash != null && hash !in linked && !record.recurring && record.paymentReference == reference &&
                record.payer.contentEquals(peer) && record.amount == amount &&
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
    suspend fun sentRequests(): List<PaykitSentRequest> = withContext(ioDispatcher) {
        val blocked = wallet()?.let { blockedPeers(it) }.orEmpty()
        synchronized(ordersLock) { orders.load() }
            .filterNot { PubkyPublicKeyFormat.toBytes(it.payer)?.toHex() in blocked }
            .sortedByDescending { it.createdAtMs }
            .also { sent ->
                sentExpiry.schedule(sent.filter { it.isUnanswered }.mapNotNull { it.expiresAtMs }, clock.nowMs())
            }
    }

    /** The sent requests for the wallet's backup, by ID; throws when they can't be read. */
    fun backup(): Map<String, PaykitBackedUpRequest> = backedUp(synchronized(ordersLock) { orders.load() })

    /** Adds a backup's [requests] missing here. The feed finds their records by request hash. */
    fun restore(requests: List<PaykitSentRequest>, wallet: NativeWallet) {
        val isChanged = mutateOrders(wallet) { orders ->
            val known = orders.mapTo(mutableSetOf()) { it.id }
            orders + requests.filter { it.id !in known }
        }
        if (isChanged) notifyChanged()
    }

    private fun backedUp(orders: List<PaykitSentRequest>): Map<String, PaykitBackedUpRequest> =
        orders.mapNotNull { order -> PaykitBackedUpRequest.of(order)?.let { order.id to it } }.toMap()

    // endregion

    // region Feed

    /**
     * Runs after each `receive` and after payments resume: acts on and acknowledges payment outcomes, follows the
     * orders' records and credits each payment that arrived. The lists reload when it brought events, as [hasEvents]
     * tells, which can bring incoming requests or change their status, and when someone was blocked or unblocked.
     */
    suspend fun afterReceive(wallet: NativeWallet, hasEvents: Boolean = false) {
        runSuspendCatching { closeEndedRequests(wallet) }.onFailure {
            Logger.warn("Failed to check the requests being paid: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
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
        runSuspendCatching { receipts.refresh(wallet) }.onFailure {
            Logger.warn("Failed to refresh Paykit receipts: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        if (isBlockListChanged(wallet) || hasEvents) notifyChanged()
    }

    /**
     * Notes where the read of the feed that just returned [report] ended. One that reached the end spares a payment
     * right after it a read of its own.
     */
    fun onRead(wallet: NativeWallet, report: WalletReceiveReport): PaykitFeedReadEnd =
        PaykitFeedReadEnd.of(report).also {
            if (it == PaykitFeedReadEnd.COMPLETE) lastRead = FeedRead(wallet, clock.nowMs())
        }

    // A read made here goes through the feed as the service's does, so what it brings is handled and reaches the lists.
    // As a payment or a look-up waits for it, it leaves the orders to the next pass.
    private suspend fun readFeed(wallet: NativeWallet): PaykitFeedReadEnd {
        val report = wallet.receive()
        val end = onRead(wallet, report)
        onStoreRead(wallet, report)
        runSuspendCatching { handleOutcomes(wallet.paymentOutcomes(), wallet) }.onFailure {
            Logger.warn(
                "Failed to handle Paykit payment outcomes: '${PaykitWalletService.describe(it)}'",
                context = TAG,
            )
        }
        if (isBlockListChanged(wallet) || report.events.isNotEmpty()) notifyChanged()
        return end
    }

    // The feed and a payment's own answer both hand outcomes over, so the ledger is read and written by one at a time.
    suspend fun handleOutcomes(
        outcomes: List<PaymentOutcome>,
        wallet: NativeWallet,
        isShown: Boolean = false,
    ) = outcomesMutex.withLock {
        // A wallet closed meanwhile, as for a sign-out or wipe, may have its store deleted: nothing of it is written.
        if (outcomes.isEmpty() || wallet() !== wallet) return@withLock
        val payments = wallet.payments()
        val handler = PaykitPaymentOutcomes(
            ledger = ledger,
            apply = { outcome ->
                val attemptId = PaykitOutcomeRank.attemptId(outcome)
                val attempt = runCatching { journal.attempt(attemptId) }.getOrNull()
                val payment = payments.firstOrNull { it.attemptId == attemptId }
                if (PaykitOutcomeRank.of(outcome) == PaykitOutcomeRank.FAILED) releaseFailed(attemptId, payment)
                effects()?.apply(outcome, payment, attempt, isShown)
            },
            acknowledge = { wallet.acknowledgePaymentOutcome(it) },
        )
        handler.handle(outcomes)
        onStoreChanged()
        notifyChanged()
    }

    /** The attempts whose payment isn't known to have ended, read anew as the store may be another one by now. */
    fun openPayments(): StateFlow<Set<String>> {
        runCatching { journal.attempts() }
            .onFailure { Logger.warn("Failed to read the Paykit payments still open", it, context = TAG) }
        return journal.open
    }

    /** Runs a store reset between outcome handlings, so none writes the deleted store's files back after it. */
    suspend fun <T> betweenOutcomes(block: () -> T): T = outcomesMutex.withLock { block() }

    // What this wallet sold. The identity's other apps, such as a shop, sell under a label and credit it themselves;
    // their requests are kept for the names of their payers.
    private suspend fun ownActivity(wallet: NativeWallet): List<PayeeRequest> {
        val (own, services) = wallet.payeeActivity().partition { it.label == null }
        keepServiceRecords(services)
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
        val records = ownActivity(wallet)
        // The orders follow their records first, so a payment credited next finds its own.
        var isChanged = follow(records, wallet)
        var isStale = false
        records.filter { it.status == PayeeStatus.PROOF_RECEIVED && !it.recurring && it.requestHash != null }
            .forEach { record ->
                runSuspendCatching { wallet.confirmPayment(record.record, null) }.also {
                    keepChecked(it.getOrNull(), record, wallet)
                }.onSuccess {
                    isStale = true
                    onStoreChanged()
                }.onFailure {
                    Logger.warn(
                        "Failed to credit a Paykit payment: '${PaykitWalletService.describe(it)}'",
                        context = TAG
                    )
                }
            }
        // A confirmation leaves the records read above stale.
        val current = if (isStale) ownActivity(wallet) else records
        if (isStale && follow(current, wallet)) isChanged = true
        if (creditReceived(wallet)) isChanged = true
        if (isChanged) notifyChanged()
        keepMissedReceipts(records, wallet)
        closePaidOutside(wallet, current)
    }

    /** Each order takes on the status of its record in [records]; returns whether an order changed. */
    private suspend fun follow(records: List<PayeeRequest>, wallet: NativeWallet): Boolean {
        val deliveries = deliveriesUnderWay(wallet)
        return mutateOrders(wallet) { orders ->
            orders.indices.fold(orders) { updated, index ->
                val order = updated[index]
                val hash = order.requestHash ?: return@fold updated
                val record = records.firstOrNull { it.requestHash?.toHex() == hash } ?: return@fold updated
                val isSending = record.status == PayeeStatus.REQUESTED &&
                    order.status == PaykitSentRequest.Status.SENDING && order.msgId != null
                val status = if (isSending) {
                    status(deliveries[order.msgId])
                } else {
                    status(record.status, order.status)
                }
                val followed = order.copy(
                    record = record.record.toHex(),
                    status = status,
                    attemptId = record.attemptId ?: order.attemptId,
                    stopReason = PaykitStopReason.of(record.stopReason),
                )
                updated.toMutableList().apply { set(index, followed) }
            }
        }
    }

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

    // It stays with the first request whose proof names it, as one transfer never shows with two.
    private fun keepUncredited(received: PaykitUsdtReceived, hash: String, wallet: NativeWallet): Boolean =
        mutateOrders(wallet) { orders ->
            if (orders.any { it.usdtReceived?.transfer == received.transfer }) return@mutateOrders orders
            orders.map {
                if (it.requestHash == hash && it.receiptMsgId == null) it.copy(usdtReceived = received) else it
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
                    Logger.warn(
                        "Failed to read a Paykit receipt again: '${PaykitWalletService.describe(it)}'",
                        context = TAG,
                    )
                }
            }
    }

    // A request's own address or invoice says who paid what, so its payment counts also when no proof of it comes.
    private suspend fun creditReceived(wallet: NativeWallet): Boolean {
        val found = orderPayments.find(synchronized(ordersLock) { orders.load() })
        if (found.isEmpty()) return false
        return mutateOrders(wallet) { orders ->
            orders.map { order ->
                val payment = found[order.id] ?: return@map order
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
                runSuspendCatching { wallet.cancelSentRequest(record.record, PAID_OUTSIDE_REASON) }
                    .onSuccess { onStoreChanged() }
                    .onFailure {
                        Logger.warn(
                            "Failed to close a request paid outside Paykit: '${PaykitWalletService.describe(it)}'",
                            context = TAG,
                        )
                    }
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

    private fun openWallet(): NativeWallet = wallet() ?: throw PaykitWalletClosedError()

    private fun openContactWallet(): NativeWallet {
        if (!canPayWithoutRequest) throw PaykitRequestsError.PayWithoutRequestUnavailable()
        return openWallet()
    }

    // Writes only a change, and says whether there was one.
    private fun mutateOrders(
        wallet: NativeWallet,
        change: (List<PaykitSentRequest>) -> List<PaykitSentRequest>,
    ): Boolean = synchronized(ordersLock) {
        val current = orders.load()
        val changed = change(current)
        // Only while [wallet] is still the open one, checked under the lock the store's deletion takes.
        (changed != current).also { if (it) save(current, changed) { wallet() === wallet } }
    }

    private fun save(current: List<PaykitSentRequest>, changed: List<PaykitSentRequest>, canWrite: () -> Boolean) {
        orders.save(changed, canWrite)
        receivedContacts = null
        if (backedUp(changed) != backedUp(current)) onBackupChanged()
    }

    // A shutdown clears the open wallet before it closes the one sending, so the unsent order is dropped while its file
    // still holds it, whether or not that wallet is still open: only the file it was saved to holds its random ID.
    private fun dropUnsent(order: PaykitSentRequest): Boolean = synchronized(ordersLock) {
        val current = orders.load()
        val changed = current.filterNot { it.id == order.id }
        (changed != current).also { isDropped ->
            if (isDropped) save(current, changed) { orders.load().any { it.id == order.id } }
        }
    }

    /** Tells the request lists to reload, as when the wallet opens and its requests become readable. */
    fun notifyChanged() {
        _changes.tryEmit(Unit)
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

    /** The wallet opened, closed or lost its store: its requests are read again before they count as synced. */
    fun onReset() {
        isSynced = false
        lastRead = null
        verifiedPayments.clear()
        usdtTransfers.clear()
        incomingExpiry.schedule(emptyList(), nowMs = 0)
        sentExpiry.schedule(emptyList(), nowMs = 0)
        synchronized(ordersLock) { receivedContacts = null }
        notifyChanged()
    }
}

/** What a payment outcome does in the app before Paykit is told it was handled. */
interface PaykitOutcomeEffects {
    /** [isShown] says that the user already sees how the payment ended, as on the Send sheet that made it. */
    suspend fun apply(
        outcome: PaymentOutcome,
        payment: PaymentEntry?,
        attempt: PaykitMethodAttempt?,
        isShown: Boolean = false,
    )

    /** Keeps, also across a restart, that [attempt] may have paid: it began, and Paykit didn't answer how it ended. */
    suspend fun keepUnanswered(attempt: PaykitMethodAttempt, requestHash: ByteArray?)
}

sealed class PaykitRequestsError(message: String) : AppError(message) {
    class InvalidPublicKey : PaykitRequestsError("Invalid Pubky public key")
    class NoDestination : PaykitRequestsError("No way to pay this request")
    class Blocked : PaykitRequestsError("The payee is blocked")
    class FixedAmount : PaykitRequestsError("A payment request is paid its own amount")
    class RecipientUnavailable : PaykitRequestsError("The contact can't receive payment requests")
    class PayWithoutRequestUnavailable : PaykitRequestsError("Paying without a request is not available yet")
}
