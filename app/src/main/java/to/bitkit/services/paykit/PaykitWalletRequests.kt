package to.bitkit.services.paykit

import com.synonym.paykit.AcceptOptions
import com.synonym.paykit.Amount
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PayeeStatus
import com.synonym.paykit.PaymentDecision
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOptions
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestDraft
import com.synonym.paykit.RequestId
import com.synonym.paykit.WalletException
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromHex
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock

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
    private val plans: PaykitPaymentPlans,
    private val effects: () -> PaykitOutcomeEffects?,
    private val usdtAddress: suspend () -> String,
    private val ioDispatcher: CoroutineDispatcher,
    private val clock: Clock = Clock.System,
    private val contactPay: () -> PaykitContactPayWallet? = { null },
    private val canPayWithoutRequest: Boolean = PaykitFeatureFlags.canPayWithoutRequest,
    /** The user's USDT setting, which the payment method checks as a fresh USDT attempt starts. */
    val isUsdtEnabled: suspend () -> Boolean = { true },
    private val scheduleReminders: suspend (suspend () -> List<PaykitIncomingRequest>) -> Unit = {},
    private val receipts: () -> PaykitReceipts? = { null },
    private val creditQuestions: PaykitCreditQuestions = PaykitCreditQuestions(),
) {
    companion object {
        private const val TAG = "PaykitWalletRequests"
        private const val SUBSCRIBED = "subscribed"
        private const val WAITING_FOR_LIST = "waiting_for_list"

        /** Refusals a period is paid past to the payee's public endpoints, as the contact pay sheet offers them. */
        private val PUBLIC_ENDPOINT_FALLBACKS = setOf(
            WAITING_FOR_LIST,
            "waiting_for_list_clock_behind",
            "no_destination",
        )
        const val METHOD_JOURNAL_FILE = "method-journal.json"
        const val SENT_REQUESTS_FILE = "sent-requests.json"
        const val OUTCOMES_FILE = "outcomes.json"

        fun status(status: PayeeStatus, current: PaykitSentRequest.Status): PaykitSentRequest.Status = when (status) {
            // A cancel this wallet sent stands until the payee answers it.
            PayeeStatus.REQUESTED if current == PaykitSentRequest.Status.CANCELLED -> current
            PayeeStatus.ACCEPTED if current == PaykitSentRequest.Status.CANCELLED -> current
            PayeeStatus.REQUESTED -> PaykitSentRequest.Status.REQUESTED
            PayeeStatus.ACCEPTED -> PaykitSentRequest.Status.ACCEPTED
            PayeeStatus.REJECTED -> PaykitSentRequest.Status.DECLINED
            PayeeStatus.CANCELLED -> PaykitSentRequest.Status.CANCELLED
            PayeeStatus.PROOF_RECEIVED -> PaykitSentRequest.Status.PROOF_RECEIVED
            PayeeStatus.RECEIPTED -> PaykitSentRequest.Status.PAID
            PayeeStatus.OTHER -> current
        }
    }

    @Inject
    constructor(
        store: PaykitWalletStore,
        walletService: Lazy<PaykitWalletService>,
        stage: PaykitPaymentPlanStage,
        effects: Lazy<PaykitAppOutcomeEffects>,
        usdtRail: Lazy<PaykitUsdtLiveRail>,
        usdtPreferences: Lazy<UsdtPreferencesRepo>,
        reminders: Lazy<PaykitSubscriptionReminders>,
        receipts: Lazy<PaykitReceipts>,
        creditQuestions: PaykitCreditQuestions,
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
        plans = stage.plans,
        effects = { effects.get() },
        usdtAddress = { usdtRail.get().ownAddress() },
        ioDispatcher = ioDispatcher,
        isUsdtEnabled = { usdtPreferences.get().enabled.first() },
        scheduleReminders = { reminders.get().reschedule(it) },
        receipts = { receipts.get() },
        creditQuestions = creditQuestions,
    )

    private val ordersLock = Any()
    private val outcomesMutex = Mutex()

    // Conflated: a signal sent while one waits for a collector busy reloading is folded into it, never lost.
    private val _changes = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    // The refusals each acceptance made here took, by request.
    private val acceptances = ConcurrentHashMap<String, List<PaymentRefusal>>()

    /** Emits when a request or a payment changed, or the lists must read again, so screens that show them reload. */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    private val _dataChanges = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits only when a request or a payment changed, never when the lists just read again: the backup follows it. */
    val dataChanges: SharedFlow<Unit> = _dataChanges.asSharedFlow()

    // region Payer

    /** The one-time requests; recurring ones show only under Subscriptions. */
    suspend fun incomingRequests(): List<PaykitIncomingRequest> = withContext(ioDispatcher) {
        openWallet().requests().mapNotNull { request ->
            PubkyPublicKeyFormat.fromBytes(request.id.payee)?.let { PaykitIncomingRequest.from(request, it) }
        }
    }

    /** The recurring requests contacts sent this identity, with the period due now. */
    suspend fun recurringRequests(): List<PaykitIncomingRequest> = withContext(ioDispatcher) {
        val nowMs = clock.nowMs()
        openWallet().recurringRequests().mapNotNull { request ->
            PubkyPublicKeyFormat.fromBytes(request.id.payee)?.let { PaykitIncomingRequest.from(request, it, nowMs) }
        }
    }

    /**
     * Pays [request]'s current Billing Period, accepting the subscription first while it isn't. A subscription is
     * accepted without an Allowance, so nothing pays a later period by itself.
     */
    suspend fun payPeriod(
        request: PaykitIncomingRequest,
        plan: PaykitPaymentPlan,
        confirmed: List<PaymentRefusal> = emptyList(),
    ): PaykitPayResult = withContext(ioDispatcher) {
        val period = request.period ?: throw PaykitRequestsError.UnknownRequest()
        val wallet = openWallet()
        // Only refusals an acceptance made here took are left out of the payment. A retry for the payment's own
        // question finds its acceptance made, so it neither accepts again nor hands the payment those refusals.
        var taken = acceptances[request.id.key]
        if (taken == null && !request.isSubscribed) {
            val acceptance = acceptOptions(confirmed)
            val refused = runSuspendCatching {
                PaykitRecordReadOwed.retrying(receive = { receiveForRetry(wallet) }) {
                    wallet.acceptSubscription(request.id, acceptance)
                }
            }.exceptionOrNull()
            // Accepted now, or earlier (`subscribed`): either way the acceptance's refusals stay out of the payment.
            if (refused == null || failureCode(refused) == SUBSCRIBED) {
                taken = listOfNotNull(acceptance?.possiblyCancelledConfirmed, acceptance?.blockedConfirmed)
                acceptances[request.id.key] = taken
            }
            // A request held after a restore, or a blocked payee's, is accepted only on the user's yes to that refusal.
            val question = (refused as? WalletException.NeedsUser)?.failure?.refusal()
                ?.let(PaykitPaymentConfirmation::from)
            if (question != null) return@withContext PaykitPayResult.NeedsConfirmation(question)
            // An acceptance that landed earlier answers `subscribed`; the period is paid all the same.
            if (refused != null && failureCode(refused) != SUBSCRIBED) throw refused
        }
        val forPayment = confirmed.filter { refusal -> taken.orEmpty().none { it === refusal } }
        suspend fun pay(publicEndpoints: Boolean): PaymentResult? {
            val options = PaymentOptions(
                endpoint = null,
                listApp = null,
                publicEndpointsConfirmed = publicEndpoints,
                unconfirmedIdentityConfirmed = false,
                confirmedRefusals = forPayment,
            )
            return unlessUnknown { plans.during(plan) { wallet.payPeriod(request.id, period, options) } }
        }
        var paid: PaykitPayResult? = null
        try {
            var result = pay(false)
            // Bitkit's subscriptions name no destination and Bitkit sends no Private Payment List, so a period waiting
            // for one would wait for good: the Pay the user tapped for this payee pays its public endpoints instead.
            val decision = result?.decision
            if (decision is PaymentDecision.Error && failureCode(decision.error) in PUBLIC_ENDPOINT_FALLBACKS) {
                result = pay(true)
            }
            paid = result?.let { decide(it, wallet) } ?: PaykitPayResult.Pending
        } finally {
            // The acceptance stands when the payment fails or is cancelled, so screens show it.
            if (paid == null && !request.isSubscribed) notifyChanged()
            // Kept only for a retry of the payment's own question: a decided, failed or cancelled payment needs it
            // no more.
            if (paid !is PaykitPayResult.NeedsConfirmation) acceptances.remove(request.id.key)
            // A cancelled payment still moves the reminder of the subscription it may have accepted.
            withContext(NonCancellable) { rescheduleReminders() }
        }
        paid
    }

    /** The user dismissed the question a period's payment asked: the acceptance kept for its retry goes. */
    fun forgetAcceptance(id: RequestId) {
        acceptances.remove(id.key)
    }

    /** The held-after-restore and blocked refusals the user confirmed, which an acceptance takes. */
    private fun acceptOptions(confirmed: List<PaymentRefusal>): AcceptOptions? {
        val held = confirmed.firstOrNull { it.kind() is RefusalKind.HeldAfterRestore }
        val blocked = confirmed.firstOrNull { it.kind() is RefusalKind.Blocked }
        if (held == null && blocked == null) return null
        return AcceptOptions(possiblyCancelledConfirmed = held, blockedConfirmed = blocked)
    }

    /** Pays the request, staging [plan] for the method. [confirmed] carries the refusals the user said yes to. */
    suspend fun pay(
        id: RequestId,
        plan: PaykitPaymentPlan,
        confirmed: List<PaymentRefusal> = emptyList(),
    ): PaykitPayResult = withContext(ioDispatcher) {
        val wallet = openWallet()
        val options = PaymentOptions(
            endpoint = null,
            listApp = null,
            publicEndpointsConfirmed = false,
            unconfirmedIdentityConfirmed = false,
            confirmedRefusals = confirmed,
        )
        val result = unlessUnknown { plans.during(plan) { wallet.payRequest(id, options) } }
            ?: return@withContext PaykitPayResult.Pending
        decide(result, wallet)
    }

    /**
     * Pays a contact the plan's amount without a request: to its private list, or to [publicEndpoint] when the user
     * chose one of its public endpoints.
     */
    suspend fun payContact(
        publicKey: String,
        plan: PaykitPaymentPlan,
        publicEndpoint: PaykitPublicEndpoint? = null,
        confirmed: List<PaymentRefusal> = emptyList(),
    ): PaykitPayResult = withContext(ioDispatcher) {
        val payee = PubkyPublicKeyFormat.toBytes(publicKey) ?: throw PaykitRequestsError.InvalidPublicKey()
        val payer = openContactPay()
        val wallet = openWallet()
        val amount = if (plan.rail == PaykitMethodAttempt.Rail.USDT) {
            PaykitUsdtProfile.amount(plan.usdtUnits ?: 0uL)
        } else {
            PaykitBitcoin.amount(plan.amountSats)
        }
        // Public endpoints are paid only when the user picked one; the wallet never switches lists by itself.
        val options = PaymentOptions(
            endpoint = publicEndpoint?.identifier,
            listApp = publicEndpoint?.appId,
            publicEndpointsConfirmed = publicEndpoint != null,
            unconfirmedIdentityConfirmed = false,
            confirmedRefusals = confirmed,
        )
        val result = unlessUnknown { plans.during(plan) { payer.payWithoutRequest(payee, amount, options) } }
            ?: return@withContext PaykitPayResult.Pending
        decide(result, wallet)
    }

    /** The public endpoints a contact may be paid at now. */
    suspend fun publicEndpoints(publicKey: String): List<PaykitPublicEndpoint> = withContext(ioDispatcher) {
        val payee = PubkyPublicKeyFormat.toBytes(publicKey) ?: throw PaykitRequestsError.InvalidPublicKey()
        openContactPay().payeePublicEndpoints(payee, unconfirmedIdentityConfirmed = false)
    }

    private suspend fun decide(result: PaymentResult, wallet: NativeWallet): PaykitPayResult {
        notifyChanged()
        return when (val decision = result.decision) {
            is PaymentDecision.Outcome -> {
                // The pay went through: a failure to record it never fails it, and the feed hands the outcome over
                // again, as it is not acknowledged.
                runSuspendCatching { handleOutcomes(listOf(decision.outcome), wallet) }.onFailure {
                    Logger.warn(
                        "Failed to handle a Paykit payment outcome: '${PaykitWalletService.describe(it)}'",
                        context = TAG,
                    )
                }
                PaykitPayResult.Outcome(decision.outcome)
            }

            is PaymentDecision.Error -> refusedResult(decision.error)
        }
    }

    // A pay whose outcome Paykit doesn't know may have sent: it is pending, never "nothing was sent".
    private suspend fun unlessUnknown(pay: suspend () -> PaymentResult): PaymentResult? = try {
        pay()
    } catch (error: WalletException.OutcomeUnknown) {
        Logger.warn("Paykit payment outcome unknown: '${PaykitWalletService.describe(error)}'", context = TAG)
        notifyChanged()
        null
    }

    private fun refusedResult(error: WalletException): PaykitPayResult {
        val failure = failure(error)
        val confirmation = failure?.refusal()?.let(PaykitPaymentConfirmation::from)
        if (confirmation != null) return PaykitPayResult.NeedsConfirmation(confirmation)
        if (error is WalletException.OutcomeUnknown) {
            Logger.warn("Paykit payment outcome unknown: '${PaykitWalletService.describe(error)}'", context = TAG)
            return PaykitPayResult.Pending
        }
        val code = failure?.code() ?: PaykitWalletService.describe(error)
        Logger.warn("Refused a Paykit payment with code '$code'", context = TAG)
        return PaykitPayResult.Refused(code)
    }

    private fun failureCode(error: Throwable): String? = (error as? WalletException)?.let(::failure)?.code()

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
     * The payer's cancellation of a request: declines a one-time request or a subscription proposal, and ends a
     * subscription the user pays, so no later period is due (host guide, `cancel_request`).
     */
    suspend fun decline(id: RequestId) = withContext(ioDispatcher) {
        val wallet = openWallet()
        PaykitRecordReadOwed.retrying(receive = { receiveForRetry(wallet) }) { wallet.cancelRequest(id, null) }
        acceptances.remove(id.key)
        notifyChanged()
        // A caller gone once the cancel went out still drops the ended subscription's reminder.
        withContext(NonCancellable) { rescheduleReminders() }
    }

    /** A period paid or a subscription ended here moves its reminder now, not at the next `receive`. */
    private suspend fun rescheduleReminders() {
        runSuspendCatching { scheduleReminders { recurringRequests() } }
            .onFailure { Logger.warn("Failed to reschedule subscription reminders", it, context = TAG) }
    }

    // endregion

    // region Payee

    /** Sends a request to [payer] for [sats], payable to [endpoints], and keeps the order. */
    suspend fun sendRequest(
        payer: String,
        sats: ULong,
        note: String,
        expiresAtMs: Long?,
        endpoints: List<ListEndpoint>,
    ): PaykitSentRequest = withContext(ioDispatcher) {
        val order = PaykitSentRequest(
            id = UUID.randomUUID().toString(),
            payer = payer,
            sats = sats,
            note = note,
            createdAtMs = clock.nowMs(),
            expiresAtMs = expiresAtMs,
            invoice = endpoints.firstOrNull { it.identifier == PaykitBitcoin.LIGHTNING_BOLT11 }?.payload,
            address = endpoints.firstOrNull { PaykitBitcoin.isOnchain(it.identifier) }?.payload,
        )
        send(order, PaykitBitcoin.amount(sats), endpoints)
    }

    /** Sends a request to [payer] for [usdtUnits] of USDT, payable to this wallet's USDT address. */
    suspend fun sendUsdtRequest(
        payer: String,
        usdtUnits: ULong,
        note: String,
        expiresAtMs: Long?,
    ): PaykitSentRequest = withContext(ioDispatcher) {
        val address = usdtAddress()
        val order = PaykitSentRequest(
            id = UUID.randomUUID().toString(),
            payer = payer,
            sats = 0uL,
            note = note,
            createdAtMs = clock.nowMs(),
            expiresAtMs = expiresAtMs,
            usdtUnits = usdtUnits,
        )
        send(
            order,
            PaykitUsdtProfile.amount(usdtUnits),
            listOf(ListEndpoint(PaykitUsdtProfile.IDENTIFIER, address)),
        )
    }

    /** Proposes a subscription of [sats] a period to [payer], paid to this wallet's public endpoints. */
    suspend fun sendSubscription(
        payer: String,
        sats: ULong,
        note: String,
        frequency: SubscriptionFrequency,
    ): PaykitSentRequest = withContext(ioDispatcher) {
        val order = PaykitSentRequest(
            id = UUID.randomUUID().toString(),
            payer = payer,
            sats = sats,
            note = note,
            createdAtMs = clock.nowMs(),
            frequency = frequency,
        )
        send(order, PaykitBitcoin.amount(sats), endpoints = null, frequency.recurrence(order.createdAtMs))
    }

    private suspend fun send(
        order: PaykitSentRequest,
        amount: Amount,
        endpoints: List<ListEndpoint>?,
        recurrence: Recurrence? = null,
    ): PaykitSentRequest {
        val peer = PubkyPublicKeyFormat.toBytes(order.payer) ?: throw PaykitRequestsError.InvalidPublicKey()
        val wallet = openWallet()
        // The order is kept before the request goes out, so a crash in between can still be matched (host guide,
        // "Selling with a request").
        mutateOrders(wallet) { it + order }
        val draft = RequestDraft(
            amount = amount,
            destination = endpoints?.let { RequestDestination.Endpoints(it) } ?: RequestDestination.Any,
            paymentReference = PaykitPaymentReference.of(order.note, order.id),
            proposalExpiresAtMs = order.expiresAtMs?.toULong(),
            paymentDeadlineMs = null,
            acceptedEndpointIdentifiers = null,
            conversion = null,
            recurrence = recurrence,
            periodDeadlineS = null,
            perPeriodEndpoints = false,
            metadataJson = null,
            inviteCode = null,
        )
        val sent = runSuspendCatching {
            PaykitRecordReadOwed.retrying(receive = { receiveForRetry(wallet) }) { wallet.sendRequest(peer, draft) }
        }.getOrElse { error ->
            // Only a request Paykit surely didn't send loses its order; any other may still land, and the feed matches
            // the order to its record.
            if (isNeverSent(error)) {
                runCatching { dropUnsent(order) }.onSuccess { isDropped -> if (isDropped) notifyChanged() }
            }
            throw error
        }
        val requestHash = sent.request?.requestHash?.toHex()
        // The feed may have followed the order to its record meanwhile: what it found stays.
        mutateOrders(wallet) { orders ->
            orders.map {
                if (it.id != order.id) return@map it
                it.copy(
                    requestHash = it.requestHash ?: requestHash,
                    status = if (it.status == order.status) PaykitSentRequest.Status.REQUESTED else it.status,
                )
            }
        }
        notifyChanged()
        return synchronized(ordersLock) { orders.load() }.firstOrNull { it.id == order.id }
            ?: order.copy(requestHash = requestHash, status = PaykitSentRequest.Status.REQUESTED)
    }

    suspend fun sentRequests(): List<PaykitSentRequest> = withContext(ioDispatcher) {
        synchronized(ordersLock) { orders.load() }.sortedByDescending { it.createdAtMs }
    }

    suspend fun cancelSentRequest(id: String) = withContext(ioDispatcher) {
        val wallet = openWallet()
        if (order(id).record == null) followOrders(wallet)
        // A request whose record isn't known yet can't be cancelled at the payer, so it isn't shown cancelled either.
        val record = order(id).record ?: throw PaykitRequestsError.UnknownRequest()
        PaykitRecordReadOwed.retrying(receive = { receiveForRetry(wallet) }) {
            wallet.cancelSentRequest(record.fromHex(), null)
        }
        mutateOrders(wallet) { orders ->
            orders.map { if (it.id == id) it.copy(status = PaykitSentRequest.Status.CANCELLED) else it }
        }
        notifyChanged()
    }

    private fun order(id: String): PaykitSentRequest = synchronized(ordersLock) { orders.load() }
        .firstOrNull { it.id == id } ?: throw PaykitRequestsError.UnknownRequest()

    // endregion

    // region Feed

    /**
     * Runs after each `receive` and after payments resume: acts on and acknowledges payment outcomes, follows the
     * orders' records and credits each proof that arrived. [hasEvents] tells the lists to reload, as events can bring
     * incoming requests or change their status.
     */
    suspend fun afterReceive(wallet: NativeWallet, hasEvents: Boolean = false) {
        runSuspendCatching { handleOutcomes(wallet.paymentOutcomes(), wallet) }.onFailure {
            Logger.warn(
                "Failed to handle Paykit payment outcomes: '${PaykitWalletService.describe(it)}'",
                context = TAG
            )
        }
        runSuspendCatching { followOrders(wallet) }.onFailure {
            Logger.warn("Failed to refresh Paykit sent requests: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        runSuspendCatching { receipts()?.refresh(wallet) }.onFailure {
            Logger.warn("Failed to refresh Paykit receipts: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        if (hasEvents) notifyChanged()
    }

    // A retry's receive reads the feed as the service's does, so what it brings is handled and reaches the lists. While
    // following orders, it leaves them to the pass under way.
    private suspend fun receiveForRetry(wallet: NativeWallet, followsOrders: Boolean = true) {
        val hasEvents = wallet.receive().events.isNotEmpty()
        if (followsOrders) return afterReceive(wallet, hasEvents)
        runSuspendCatching { handleOutcomes(wallet.paymentOutcomes(), wallet) }.onFailure {
            Logger.warn(
                "Failed to handle Paykit payment outcomes: '${PaykitWalletService.describe(it)}'",
                context = TAG,
            )
        }
        if (hasEvents) notifyChanged()
    }

    /** The strongest outcome handled per attempt, for the wallet backup. */
    suspend fun outcomeLedger(): Map<String, PaykitOutcomeRank> = outcomesMutex.withLock { ledger.load() }

    /**
     * Puts a backup's ledger back before its wallet runs, so outcomes the restore brings back act once. No wallet is
     * open yet, so [canWrite] says whether the start restoring it still counts.
     */
    suspend fun restoreOutcomeLedger(ranks: Map<String, PaykitOutcomeRank>, canWrite: () -> Boolean) =
        outcomesMutex.withLock { ledger.save(ranks, canWrite) }

    // The feed and a payment's own answer both hand outcomes over, so the ledger is read and written by one at a time.
    suspend fun handleOutcomes(outcomes: List<PaymentOutcome>, wallet: NativeWallet) = outcomesMutex.withLock {
        // A wallet closed meanwhile, as for a sign-out or wipe, may have its store deleted: nothing of it is written.
        if (outcomes.isEmpty() || wallet() !== wallet) return@withLock
        val payments = wallet.payments()
        var isRanked = false
        val handler = PaykitPaymentOutcomes(
            ledger = ledger,
            apply = { outcome ->
                val attemptId = PaykitOutcomeRank.attemptId(outcome)
                val attempt = runCatching { journal.attempt(attemptId) }.getOrNull()
                effects()?.apply(outcome, payments.firstOrNull { it.attemptId == attemptId }, attempt)
            },
            acknowledge = { wallet.acknowledgePaymentOutcome(it) },
            onRanked = { isRanked = true },
        )
        // Only a new rank counts, kept even when an acknowledgement after it fails; a failed one alone changes nothing.
        try {
            handler.handle(outcomes)
        } finally {
            if (isRanked) notifyChanged()
        }
    }

    /** Runs a store reset between outcome handlings, so none writes the deleted store's files back after it. */
    suspend fun <T> betweenOutcomes(block: () -> T): T = outcomesMutex.withLock { block() }

    suspend fun followOrders(wallet: NativeWallet) {
        val records = wallet.payeeActivity()
        var isChanged = false
        var hasReceived = false
        // A recurring request is credited by Billing Period, each with its own record (host guide, "Selling with a
        // request").
        val oneTime = records.filter {
            it.status == PayeeStatus.PROOF_RECEIVED && !it.recurring && it.requestHash != null
        }
        val periods = records.filter { it.recurring }.flatMap { request ->
            request.periods.filter { it.paid && !it.credited }
        }
        val credits = oneTime.map { it.record } + periods.map { it.record }
        credits.forEach {
            credit(it, wallet) { hasReceived = true }
                .onSuccess { isChanged = true }
                .onFailure { e ->
                    if (creditRisk(e) != null) return@onFailure
                    val reason = PaykitWalletService.describe(e)
                    Logger.warn("Failed to credit a Paykit payment: '$reason'", context = TAG)
                }
        }
        // A confirmation, or a retry's receive even when the retry then failed, leaves the records read above stale.
        val current = if (isChanged || hasReceived) wallet.payeeActivity() else records
        val isFollowed = mutateOrders(wallet) { orders ->
            orders.indices.fold(orders) { updated, index ->
                val order = updated[index].let {
                    if (it.requestHash != null) it else it.copy(requestHash = unlinkedRecord(it, current, updated))
                }
                val hash = order.requestHash ?: return@fold updated
                val record = current.firstOrNull { it.requestHash?.toHex() == hash } ?: return@fold updated
                val followed = order.copy(record = record.record.toHex(), status = status(record.status, order.status))
                updated.toMutableList().apply { set(index, followed) }
            }
        }
        if (isFollowed || isChanged) notifyChanged()
    }

    /** The identity's credit questions and answers go with it. */
    fun resetCreditQuestions() = creditQuestions.reset()

    /** A received payment Paykit credits only once the user accepts the risk of counting it twice. */
    val creditQuestion: StateFlow<PaykitCreditQuestion?> get() = creditQuestions.question

    /** The user said yes to the credit asked about: the next question shows, and this one is credited. */
    suspend fun acceptCredit() {
        val record = creditQuestions.accept() ?: return
        creditAccepted(record)
    }

    /** The user put the credit asked about off for this launch: the next question shows. */
    fun dismissCredit() = creditQuestions.dismiss()

    /** Credits the payment [record] (hex) holds once the user accepted the risk its refusal named. */
    suspend fun creditAccepted(record: String) = withContext(ioDispatcher) {
        val wallet = wallet() ?: throw PaykitWalletClosedError()
        // A failure reaches the user; a refusal asked again is the next question, not a failure.
        credit(record.fromHex(), wallet).onFailure {
            if (creditRisk(it) == null) throw it
            return@withContext
        }
        // The credited request leaves the active list now, not at the next receive.
        runSuspendCatching { followOrders(wallet) }.onFailure {
            Logger.warn("Failed to refresh Paykit sent requests: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        notifyChanged()
    }

    // Credits a received payment, and Paykit signs and sends its receipt, whose line on the received payment follows
    // it. A refusal only the user's yes can lift is asked, never answered here.
    private suspend fun credit(
        record: ByteArray,
        wallet: NativeWallet,
        onReceive: () -> Unit = {},
    ): Result<Unit> {
        val askedIn = creditQuestions.generation
        return creditOnce(record, wallet, onReceive).onFailure { e ->
            creditRisk(e)?.let { creditQuestions.ask(record, it, askedIn) }
        }
    }

    // [onReceive] runs before a retry's receive, so the caller knows the records it read are stale.
    private suspend fun creditOnce(
        record: ByteArray,
        wallet: NativeWallet,
        onReceive: () -> Unit,
    ): Result<Unit> = runSuspendCatching {
        val receive: suspend () -> Unit = {
            onReceive()
            receiveForRetry(wallet, followsOrders = false)
        }
        PaykitRecordReadOwed.retrying(receive = receive) {
            val confirm = suspend { wallet.confirmPayment(record, creditQuestions.details(record)) }
            val receipts = receipts()
            if (receipts != null) receipts.credit(confirm) { attemptOf(record, wallet) } else confirm()
        }
        Unit
    }

    private fun creditRisk(error: Throwable): PaykitCreditQuestion.Risk? =
        (error as? WalletException.NeedsUser)?.let { PaykitCreditQuestion.Risk.from(it.failure.code()) }

    // The attempt a credited record's proof reported: a one-time request's own, or its period's receipt.
    private suspend fun attemptOf(record: ByteArray, wallet: NativeWallet): String? = runSuspendCatching {
        wallet.payeeActivity().firstNotNullOfOrNull { request ->
            if (request.record.contentEquals(record)) return@firstNotNullOfOrNull request.attemptId
            request.periods.firstOrNull { it.record.contentEquals(record) }?.receipt?.attemptId
        }
    }.getOrNull()

    /**
     * The record an order whose send went unanswered made: the only one to that payer for that amount that no other
     * order holds, while no other unlinked order asks that payer for that amount, as either could have made it.
     */
    private fun unlinkedRecord(
        order: PaykitSentRequest,
        records: List<PayeeRequest>,
        orders: List<PaykitSentRequest>,
    ): String? {
        val peer = PubkyPublicKeyFormat.toBytes(order.payer) ?: return null
        val isAmbiguous = orders.any {
            it.id != order.id && it.requestHash == null && it.sats == order.sats && it.usdtUnits == order.usdtUnits &&
                (it.frequency != null) == (order.frequency != null) &&
                PubkyPublicKeyFormat.toBytes(it.payer).contentEquals(peer)
        }
        if (isAmbiguous) return null
        val amount = order.usdtUnits?.let(PaykitUsdtProfile::amount) ?: PaykitBitcoin.amount(order.sats)
        val linked = orders.mapNotNullTo(mutableSetOf()) { it.requestHash }
        val matches = records.filter {
            val hash = it.requestHash?.toHex()
            it.payer.contentEquals(peer) && it.amount == amount && it.recurring == (order.frequency != null) &&
                hash != null && hash !in linked
        }
        return matches.singleOrNull()?.requestHash?.toHex()
    }

    // endregion

    private fun openWallet(): NativeWallet = wallet() ?: throw PaykitWalletClosedError()

    private fun openContactPay(): PaykitContactPayWallet =
        contactPay()?.takeIf { canPayWithoutRequest } ?: throw PaykitRequestsError.PayWithoutRequestUnavailable()

    // Writes only a change, and says whether there was one.
    private fun mutateOrders(
        wallet: NativeWallet,
        change: (List<PaykitSentRequest>) -> List<PaykitSentRequest>,
    ): Boolean = synchronized(ordersLock) {
        val current = orders.load()
        val changed = change(current)
        // Only while [wallet] is still the open one, checked under the lock the store's deletion takes.
        (changed != current).also { if (it) orders.save(changed) { wallet() === wallet } }
    }

    // A shutdown clears the open wallet before it closes the one sending, so the unsent order is dropped while its file
    // still holds it, whether or not that wallet is still open: only the file it was saved to holds its random ID.
    private fun dropUnsent(order: PaykitSentRequest): Boolean = synchronized(ordersLock) {
        val current = orders.load()
        val changed = current.filterNot { it.id == order.id }
        (changed != current).also { isDropped ->
            if (isDropped) orders.save(changed) { orders.load().any { it.id == order.id } }
        }
    }

    private fun isNeverSent(error: Throwable): Boolean = when (error) {
        is WalletException.NotSent, is WalletException.InvalidInput, is WalletException.Closed,
        is WalletException.NotJoined,
        -> true

        else -> PaykitRecordReadOwed.isRecordReadOwed(error)
    }

    /** A request or a payment changed: the lists reload, and the next backup takes it. */
    fun notifyChanged() {
        _dataChanges.tryEmit(Unit)
        reloadLists()
    }

    // The lists read again, as when the wallet opens and its requests become readable; nothing changed to back up.
    private fun reloadLists() {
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
        reloadLists()
    }

    /** The wallet opened, closed or lost its store: its requests are read again before they count as synced. */
    fun onReset() {
        isSynced = false
        reloadLists()
    }

    /** The identity went: the acceptances made for it go too, and screens reload. */
    fun reset() {
        acceptances.clear()
        onReset()
    }
}

/** What a payment outcome does in the app before Paykit is told it was handled. */
interface PaykitOutcomeEffects {
    suspend fun apply(outcome: PaymentOutcome, payment: PaymentEntry?, attempt: PaykitMethodAttempt?)
}

sealed class PaykitRequestsError(message: String) : AppError(message) {
    class InvalidPublicKey : PaykitRequestsError("Invalid Pubky public key")
    class UnknownRequest : PaykitRequestsError("Unknown payment request")
    class PayWithoutRequestUnavailable : PaykitRequestsError("Paying without a request is not available yet")
}
