@file:OptIn(ExperimentalTime::class)

package to.bitkit.repositories

import com.synonym.paykit.LinkedPeerRecord
import com.synonym.paykit.LinkedPeerState
import com.synonym.paykit.OutboundPrivateCounterpartySendReport
import com.synonym.paykit.OutboundPrivateMessageStatus
import com.synonym.paykit.PaykitException
import com.synonym.paykit.PaymentConversion
import com.synonym.paykit.PaymentDeadline
import com.synonym.paykit.PaymentRequestLifecycleState
import com.synonym.paykit.PaymentRequestLocalRole
import com.synonym.paykit.PaymentRequestRecord
import com.synonym.paykit.PaymentRequestTerms
import com.synonym.paykit.PrivateJsonObject
import com.synonym.paykit.PrivateStreamCounterpartyIntakeReport
import com.synonym.paykit.PubkyIdentityCapability
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import to.bitkit.async.appScope
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
import to.bitkit.di.SubscriptionClock
import to.bitkit.env.Env
import to.bitkit.ext.isPaykitMessageTooLarge
import to.bitkit.ext.runSuspendCatching
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.Network
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitRequestPayment
import to.bitkit.models.PaykitRequestPricing
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.satsToMsat
import to.bitkit.services.PaykitPaymentRequestProposalTerms
import to.bitkit.services.PaykitPaymentRequestRecurrenceTerms
import to.bitkit.services.PaykitReadLane
import to.bitkit.services.PaykitSdkOperationLock.Priority
import to.bitkit.services.PaykitSdkService
import to.bitkit.services.isBitkitPaymentRequest
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.SubscriptionIcon
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@Serializable
data class PaykitPaymentRequestId(
    val paymentRequestId: String,
    val counterparty: String,
    val billingPeriodStartsAt: String? = null,
)

data class PaykitPaymentRequest(
    val paymentRequestId: String,
    val counterparty: String,
    val amount: PaykitAmount,
    val paymentReference: String,
    val pricing: PaykitRequestPricing = PaykitRequestPricing(),
    val note: String? = null,
    val createdAt: Instant? = null,
    val expiresAt: Instant?,
    val acceptedPaymentEndpointIdentifiers: List<String>,
    val deliveryStatus: PaykitPaymentRequestDeliveryStatus? = null,
    val direction: PaykitPaymentRequestDirection = PaykitPaymentRequestDirection.Incoming,
    val lifecycleState: PaymentRequestLifecycleState = PaymentRequestLifecycleState.PROPOSED,
    val billingPeriod: PaykitBillingPeriod? = null,
    val paymentProofKind: PaykitPaymentProofKind? = null,
    val paymentProofEventId: String? = null,
    val paymentDeadlineAt: Instant? = null,
    val isPaymentInFlight: Boolean = false,
    val proposalStreamItemId: ULong? = null,
    /** An incoming request a Paykit server created for a merchant, such as a Pubky Market order. */
    val isMerchantRequest: Boolean = false,
) {
    val amountValue: String get() = amount.value

    fun payment(method: MethodId, at: Instant, quoteId: String? = null): PaykitRequestPayment =
        pricing.payment(amount, method.rawValue, billingPeriod, at, quoteId)

    fun submissionDeadline(payment: PaykitRequestPayment?): Instant? =
        listOfNotNull(paymentDeadlineAt, payment?.expiresAt).minOrNull()

    enum class ParseFailure(
        val logValue: String,
        val shouldLogIncomingRejection: Boolean = true,
    ) {
        MissingLocalRole("missing_local_role"),
        OutgoingRequest("outgoing_request", shouldLogIncomingRejection = false),
        UnsupportedLocalRole("unsupported_local_role"),
        NonActionableState("non_actionable_state", shouldLogIncomingRejection = false),
        MissingTerms("missing_terms"),
        RecurringRequest("recurring_request", shouldLogIncomingRejection = false),
        UnsupportedRecurrence("unsupported_recurrence"),
        UnsupportedAsset("unsupported_asset"),
        UnsupportedPaymentDeadline("unsupported_payment_deadline"),
        InvalidAmount("invalid_amount"),
        AmountOutOfRange("amount_out_of_range"),
        NoSupportedEndpoint("no_supported_endpoint"),
        InvalidExpiration("invalid_expiration"),
        Expired("expired", shouldLogIncomingRejection = false),
    }

    val id: PaykitPaymentRequestId
        get() = PaykitPaymentRequestId(
            paymentRequestId,
            counterparty,
            billingPeriod?.startsAt?.toString(),
        )

    val canDismiss: Boolean
        get() = !isPaymentInFlight

    val requiresAcceptance: Boolean
        get() = billingPeriod == null && lifecycleState == PaymentRequestLifecycleState.PROPOSED

    fun isProposalExpired(now: Instant): Boolean =
        lifecycleState == PaymentRequestLifecycleState.PROPOSED && expiresAt?.let { it <= now } == true

    fun isPaymentDeadlineExpired(now: Instant): Boolean = paymentDeadlineAt?.let { now > it } == true

    fun isExpired(now: Instant): Boolean = isProposalExpired(now) || isPaymentDeadlineExpired(now)

    fun acceptsLightningInvoiceAmountMsats(
        amountMsats: ULong?,
        paymentTerms: PaykitRequestPayment? = null,
        at: Instant = Clock.System.now(),
    ): Boolean {
        if (amountMsats == null) return true
        val payment = runCatching { payment(MethodId.Bolt11, at, paymentTerms?.quoteId) }.getOrNull() ?: return false
        return payment.isValid(at) && (paymentTerms == null || paymentTerms == payment) &&
            payment.amount.atomic <= ULong.MAX_VALUE / 1000uL && amountMsats == satsToMsat(payment.amount.atomic)
    }

    fun acceptsLightningInvoiceAmountSats(amountSats: ULong): Boolean =
        amountSats == 0uL || acceptsPaymentAmount(amountSats, MethodId.Bolt11)

    fun acceptsPaymentAmount(
        amountSats: ULong,
        method: MethodId,
        paymentTerms: PaykitRequestPayment? = null,
        at: Instant = Clock.System.now(),
    ): Boolean {
        val payment = runCatching { payment(method, at, paymentTerms?.quoteId) }.getOrNull() ?: return false
        return payment.isValid(at) && (paymentTerms == null || paymentTerms == payment) &&
            amountSats == payment.amount.atomic
    }

    fun belongsTo(subscription: PaykitSubscription): Boolean =
        billingPeriod != null &&
            paymentRequestId == subscription.paymentRequestId &&
            counterparty == subscription.counterparty
}

internal sealed interface PaykitPaymentRequestParseResult {
    data class Parsed(val request: PaykitPaymentRequest) : PaykitPaymentRequestParseResult
    data class Rejected(val reason: PaykitPaymentRequest.ParseFailure) : PaykitPaymentRequestParseResult
}

@Singleton
class PaykitPaymentRequestDiagnostics @Inject constructor() {
    companion object {
        private const val TAG = "PaykitPaymentRequestDiagnostics"
    }

    internal fun logParseRejection(
        counterparty: String,
        reason: PaykitPaymentRequest.ParseFailure,
    ) {
        Logger.warn(
            "Rejected incoming Paykit payment request: category='parse' reason='${reason.logValue}' " +
                "counterparty='${counterparty.redactedForPaymentRequestDiagnostics()}'",
            context = TAG,
        )
    }

    internal fun logPresentationRejection(
        counterparty: String,
        reason: IncomingPaykitPaymentRequestFailureReason,
    ) {
        Logger.warn(
            "Rejected incoming Paykit payment request presentation: category='${reason.category}' " +
                "reason='${reason.logValue}' " +
                "counterparty='${counterparty.redactedForPaymentRequestDiagnostics()}'",
            context = TAG,
        )
    }

    internal fun logPresentationFailure(
        counterparty: String,
        error: Throwable,
    ) {
        Logger.warn(
            "Failed to resolve incoming Paykit payment request: " +
                "category='resolution' errorType='${error::class.simpleName ?: "Unknown"}' " +
                "counterparty='${counterparty.redactedForPaymentRequestDiagnostics()}'",
            context = TAG,
        )
    }
}

private fun String.redactedForPaymentRequestDiagnostics(): String =
    PubkyPublicKeyFormat.normalized(this)?.let(PubkyPublicKeyFormat::redacted) ?: "<invalid>"

private data class ParsedPaykitPaymentRequestTerms(
    val terms: PaymentRequestTerms,
    val amount: PaykitAmount,
    val endpoints: List<String>,
    val expiresAt: Instant?,
    val paymentDeadlineAt: Instant?,
    val convertedToBitcoin: Boolean = false,
)

enum class PaykitPaymentRequestDeliveryStatus { Queued, Sent }

enum class PaykitPaymentRequestDirection { Incoming, Outgoing }

data class PaykitPaymentRequestTarget(
    val publicKey: String,
)

data class PaykitPaymentRequestDraft(
    val amount: PaykitAmount,
    val note: String,
    val expiresAt: Instant,
    val acceptedPaymentEndpointIdentifiers: List<String>? = null,
)

data class PaykitPaymentRequestCreation(
    val request: PaykitPaymentRequest,
    val creatorIdentity: String,
    val wasPublishedToActiveState: Boolean,
)

class PaykitSubscriptionDraft(
    val amount: PaykitAmount,
    val name: String,
    val description: String,
    val frequency: PaykitRecurrenceUnit,
    val expiresAt: Instant,
    val iconBytes: ByteArray? = null,
    val acceptedPaymentEndpointIdentifiers: List<String>? = null,
)

data class PaykitSubscriptionCreation(
    val subscription: PaykitSubscription,
    val creatorIdentity: String,
    val wasPublishedToActiveState: Boolean,
)

private data class PaykitPaymentRequestTargetContext(
    val savedPublicKeys: List<String>,
    val linkedPublicKeys: Set<String>,
)

private data class PaykitPaymentRequestTargetDiscovery(
    val targets: List<PaykitPaymentRequestTarget>,
    val isComplete: Boolean,
    val failedPublicKeys: Set<String> = emptySet(),
)

/** Whether the saved contacts' payment request eligibility is known. */
enum class PaykitPaymentRequestTargetsStatus {
    Loading,
    Loaded,
    Failed,
}

/** A refresh blocked by another operation cannot leave the first load spinning; later loads keep their answer. */
private fun PaykitPaymentRequestTargetsStatus.afterBlockedRefresh() =
    takeUnless { it == PaykitPaymentRequestTargetsStatus.Loading } ?: PaykitPaymentRequestTargetsStatus.Failed

data class PaykitPaymentRequestTargetCheck(
    val target: PaykitPaymentRequestTarget?,
    val isComplete: Boolean,
)

sealed class PaykitPaymentRequestError(message: String) : AppError(message) {
    data object RequestUnavailable : PaykitPaymentRequestError("Payment request is unavailable")
    data object RequestExpired : PaykitPaymentRequestError("Payment request has expired")
    data object OperationInProgress : PaykitPaymentRequestError("Payment request operation is already in progress")
    data object SubscriptionTooLong : PaykitPaymentRequestError("Subscription proposal exceeds the message size limit")
    data object RequestTooLong : PaykitPaymentRequestError("Payment request proposal exceeds the message size limit")
}

enum class PaykitPaymentRequestRefreshMode {
    STORED,
    INBOX,
    FULL,
}

@Singleton
class PaykitPaymentRequestRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val paykitSdkService: PaykitSdkService,
    private val settingsStore: SettingsStore,
    private val presentationStore: PaykitPaymentRequestPresentationStore,
    private val diagnostics: PaykitPaymentRequestDiagnostics,
    private val paymentProofStore: PaykitPaymentProofStore,
    private val paymentProofRepo: PaykitPaymentProofRepo,
    private val usdtPayments: PaykitUsdtPaymentRepo,
    private val subscriptionNotificationScheduler: PaykitSubscriptionNotificationScheduler,
    private val clock: Clock,
    @SubscriptionClock private val subscriptionClock: Clock,
    private val lightningRepo: LightningRepo,
    private val currencyRepo: CurrencyRepo,
    private val usdtRepo: UsdtRepo,
    private val allowanceRepo: Lazy<PaykitAllowanceRepo>,
) {
    companion object {
        private const val TAG = "PaykitPaymentRequestRepo"

        /** Maximum number of concurrent public capability lookups per discovery. */
        private const val PAYMENT_REQUEST_DISCOVERY_CONCURRENCY = 8

        private val DECLINED_STATES = setOf(
            PaymentRequestLifecycleState.REJECTED,
            PaymentRequestLifecycleState.CANCELED,
        )
    }

    private val operationMutex = Mutex()
    private val refreshMutex = Mutex()
    private val targetDiscoveryMutex = Mutex()
    private val creationMutex = Mutex()
    private val processingLock = Any()
    private val processingRequestIds = mutableSetOf<PaykitPaymentRequestId>()
    private val processingSubscriptionIds = mutableSetOf<PaykitSubscriptionId>()
    private val stateGeneration = AtomicLong()
    private val completedRefreshVersion = AtomicLong()
    private var completedRefreshGeneration = -1L
    private var completedRefreshProofVersion: Pair<Long, Long>? = null
    private var completedRefreshActionVersion = -1L
    private var actionVersion = 0L
    private var completedRefreshMode = PaykitPaymentRequestRefreshMode.STORED
    private val repoScope = appScope(ioDispatcher, TAG)

    private data class PaymentProofSnapshot(val version: Long, val proofs: List<PendingPaykitPaymentProof>?)

    private val paymentProofSnapshot = MutableStateFlow<PaymentProofSnapshot?>(null)
    private val isReloadingPaymentProofs = AtomicBoolean(false)
    private val lastFailedPaymentProofVersion = AtomicLong(-1L)

    private data class UsdtAttemptSnapshot(
        val version: Long,
        val identity: String,
        val requestIds: Set<PaykitPaymentRequestId>?,
    )

    private val usdtAttemptSnapshot = MutableStateFlow<UsdtAttemptSnapshot?>(null)
    private val isReloadingUsdtAttempts = AtomicBoolean(false)

    private var expirationJob: Job? = null
    private var cachedTargetContext: PaykitPaymentRequestTargetContext? = null
    private val targetRefreshTicket = AtomicLong()
    private val targetWriteTickets = mutableMapOf<String, Long>()
    private val _pendingRequests = MutableStateFlow<List<PaykitPaymentRequest>>(emptyList())
    val pendingRequests: StateFlow<List<PaykitPaymentRequest>> = _pendingRequests.asStateFlow()

    private val _expiredProposals = MutableSharedFlow<List<PaykitPaymentRequest>>(extraBufferCapacity = 8)

    /** Incoming one-time requests that expired before the user accepted or paid them. */
    val expiredProposals: SharedFlow<List<PaykitPaymentRequest>> = _expiredProposals.asSharedFlow()
    private val _paymentRequestHistory = MutableStateFlow<List<PaykitPaymentRequest>>(emptyList())
    val paymentRequestHistory: StateFlow<List<PaykitPaymentRequest>> = _paymentRequestHistory.asStateFlow()
    private val _subscriptions = MutableStateFlow<List<PaykitSubscription>>(emptyList())
    val subscriptions: StateFlow<List<PaykitSubscription>> = _subscriptions.asStateFlow()
    private val _eligibleTargets = MutableStateFlow<List<PaykitPaymentRequestTarget>>(emptyList())
    val eligibleTargets: StateFlow<List<PaykitPaymentRequestTarget>> = _eligibleTargets.asStateFlow()
    private val _eligibleTargetsStatus = MutableStateFlow(PaykitPaymentRequestTargetsStatus.Loading)

    /** Loading until a discovery for the current identity finishes; Failed when it could not check every contact. */
    val eligibleTargetsStatus: StateFlow<PaykitPaymentRequestTargetsStatus> = _eligibleTargetsStatus.asStateFlow()
    private val _isCreatingRequest = MutableStateFlow(false)
    val isCreatingRequest: StateFlow<Boolean> = _isCreatingRequest.asStateFlow()

    val isPaymentSubmissionActive: StateFlow<Boolean>
        get() = paykitSdkService.isPaymentSubmissionActive

    fun setPaymentSubmissionActive(active: Boolean) = paykitSdkService.setPaymentSubmissionActive(active)

    fun beginPaymentReview(): () -> Unit = paykitSdkService.beginPaymentReview()

    @Volatile
    private var activeIdentity: String? = null

    @Volatile
    private var receivedContacts: ReceivedContactsSnapshot? = null

    internal val receivedPaymentContacts: PaykitReceivedPaymentContacts
        get() = receivedContacts?.takeIf { isCurrentState(it.generation, it.identity) }?.contacts
            ?: PaykitReceivedPaymentContacts.Empty

    internal val receivedPaymentContactsGeneration: Long
        get() = stateGeneration.get()

    internal fun invalidateReceivedPaymentContacts() {
        stateGeneration.incrementAndGet()
        receivedContacts = null
    }

    private data class ReceivedContactsSnapshot(
        val generation: Long,
        val identity: String,
        val contacts: PaykitReceivedPaymentContacts,
    )

    private data class RefreshCheckpoint(val actionVersion: Long, val proofVersion: Pair<Long, Long>)

    private data class RequestSnapshot(
        val records: List<PaymentRequestRecord>,
        val blockedPeers: List<LinkedPeerRecord>,
    )

    @Volatile
    private var presentedRequestIds = emptySet<PaykitPaymentRequestId>()

    @Volatile
    private var acceptedOneTimeRequestIds = emptySet<PaykitPaymentRequestId>()

    @Volatile
    private var activatedGeneration = -1L

    @Volatile
    private var subscriptionAcceptedAt = emptyMap<PaykitSubscriptionId, Instant>()

    @Volatile
    private var presentedSubscriptionProposalIds = emptySet<PaykitSubscriptionId>()

    @Volatile
    private var dismissedSubscriptionPaymentIds = emptySet<PaykitPaymentRequestId>()

    init {
        repoScope.launch {
            paymentProofStore.backupStateVersion.collect { loadPaymentProofSnapshot(it) }
        }
        repoScope.launch {
            usdtPayments.paymentRequestStateVersion.collect { loadUsdtAttemptSnapshot(it) }
        }
    }

    private suspend fun loadUsdtAttemptSnapshot(version: Long) {
        val identity = activeIdentity ?: return
        val requestIds = usdtPayments.protectedPaymentAttempts(identity)
            .onFailure { Logger.warn("Failed to read Paykit USDT payment attempts", it, context = TAG) }
            .getOrNull()
            ?.mapNotNullTo(mutableSetOf()) { it.requestId }
        usdtAttemptSnapshot.update { current ->
            val isNewer = current == null || !PubkyPublicKeyFormat.matches(current.identity, identity) ||
                current.version < version || current.version == version && current.requestIds == null
            if (isNewer) UsdtAttemptSnapshot(version, identity, requestIds) else current
        }
    }

    private fun rememberUsdtAttempts(version: Long, identity: String, attempts: List<PaykitUsdtAttempt>) {
        usdtAttemptSnapshot.update { current ->
            val keepsCurrent = current != null && PubkyPublicKeyFormat.matches(current.identity, identity) &&
                current.version > version
            if (keepsCurrent) {
                current
            } else {
                UsdtAttemptSnapshot(version, identity, attempts.mapNotNullTo(mutableSetOf()) { it.requestId })
            }
        }
    }

    private fun currentUsdtAttemptSnapshot(identity: String): UsdtAttemptSnapshot? =
        usdtAttemptSnapshot.value?.takeIf {
            it.version == usdtPayments.paymentRequestStateVersion.value &&
                PubkyPublicKeyFormat.matches(it.identity, identity) && it.requestIds != null
        }

    private fun reloadUsdtAttempts() {
        if (!isReloadingUsdtAttempts.compareAndSet(false, true)) return
        repoScope.launch {
            try {
                loadUsdtAttemptSnapshot(usdtPayments.paymentRequestStateVersion.value)
            } finally {
                isReloadingUsdtAttempts.set(false)
            }
        }
    }

    private suspend fun loadPaymentProofSnapshot(version: Long) {
        val proofs = runSuspendCatching { paymentProofStore.load() }
            .onFailure {
                if (lastFailedPaymentProofVersion.getAndSet(version) != version) {
                    Logger.warn("Failed to read Paykit payment proofs", it, context = TAG)
                }
            }
            .getOrNull()
        paymentProofSnapshot.update { current ->
            val isNewer = current == null || current.version < version ||
                current.version == version && current.proofs == null
            if (isNewer) PaymentProofSnapshot(version, proofs) else current
        }
    }

    /**
     * Reads payment proofs and USDT payment attempts when their snapshots lag the stores, so a payment check right
     * after a write sees that write.
     */
    suspend fun syncPaymentProofs() {
        val version = paymentProofStore.backupStateVersion.value
        if (paymentProofSnapshot.value?.let { it.version == version && it.proofs != null } != true) {
            withContext(ioDispatcher) { loadPaymentProofSnapshot(version) }
        }
        val identity = activeIdentity ?: return
        if (currentUsdtAttemptSnapshot(identity) == null) {
            loadUsdtAttemptSnapshot(usdtPayments.paymentRequestStateVersion.value)
        }
    }

    private fun reloadUnreadablePaymentProofs(version: Long) {
        if (!isReloadingPaymentProofs.compareAndSet(false, true)) return
        repoScope.launch {
            try {
                loadPaymentProofSnapshot(version)
            } finally {
                isReloadingPaymentProofs.set(false)
            }
        }
    }

    suspend fun activate(identity: String) = withContext(ioDispatcher) {
        val normalizedIdentity = PubkyPublicKeyFormat.normalized(identity) ?: return@withContext
        val committedGeneration = activatedGeneration
        if (PubkyPublicKeyFormat.matches(activeIdentity, normalizedIdentity) &&
            committedGeneration == stateGeneration.get()
        ) {
            return@withContext
        }
        val generation = stateGeneration.incrementAndGet()
        operationMutex.withLock {
            if (stateGeneration.get() != generation) return@withLock
            clearStateLocked()
            activeIdentity = null
            acceptedOneTimeRequestIds = emptySet()
            acceptedOneTimeRequestIds = runSuspendCatching {
                presentationStore.loadAcceptedOneTimeIds(normalizedIdentity)
            }
                .onFailure { Logger.error("Failed to restore accepted Paykit payment requests", it, context = TAG) }
                .getOrElse {
                    _eligibleTargetsStatus.update { PaykitPaymentRequestTargetsStatus.Failed }
                    return@withLock
                }
            presentedRequestIds = runSuspendCatching { presentationStore.load(normalizedIdentity) }
                .onFailure { Logger.error("Failed to restore surfaced Paykit payment requests", it, context = TAG) }
                .getOrDefault(emptySet())
            val subscriptionState = runSuspendCatching { presentationStore.loadSubscriptionState(normalizedIdentity) }
                .onFailure { Logger.error("Failed to restore Paykit subscription state", it, context = TAG) }
                .getOrElse {
                    _eligibleTargetsStatus.update { PaykitPaymentRequestTargetsStatus.Failed }
                    return@withLock
                }
            subscriptionAcceptedAt = subscriptionState.acceptedAt
            presentedSubscriptionProposalIds = subscriptionState.presentedProposalIds
            dismissedSubscriptionPaymentIds = subscriptionState.dismissedPaymentIds
            if (stateGeneration.get() != generation) return@withLock
            activeIdentity = normalizedIdentity
            activatedGeneration = generation
        }
        if (activatedGeneration == generation) loadUsdtAttemptSnapshot(usdtPayments.paymentRequestStateVersion.value)
    }

    // A request this install accepted is only reopened by the user,
    // so a refresh during its payment cannot resurface it.
    fun automaticPendingRequests(): List<PaykitPaymentRequest> {
        val paidIds = locallyPaidRequestIds() ?: return emptyList()
        return _pendingRequests.value.filterNot {
            it.id in presentedRequestIds || hasLocalAcceptance(it) || it.id in paidIds
        }
    }

    fun subscriptionProposals(): List<PaykitSubscription> =
        _subscriptions.value.filter { it.isPayer && it.isProposalVisible(subscriptionClock.now()) }

    fun automaticSubscriptionProposals(): List<PaykitSubscription> =
        subscriptionProposals().filterNot { it.id in presentedSubscriptionProposalIds }

    fun pendingRequest(id: PaykitPaymentRequestId): PaykitPaymentRequest? =
        _pendingRequests.value.firstOrNull { it.id == id }

    internal suspend fun isSubscriptionNotificationHandled(id: PaykitPaymentRequestId, identity: String): Boolean {
        val generation = stateGeneration.get()
        return withContext(ioDispatcher) {
            operationMutex.withLock {
                if (completedRefreshGeneration != generation || completedRefreshActionVersion != actionVersion ||
                    !isCurrentState(generation, identity)
                ) {
                    return@withLock false
                }
                if (pendingRequest(id) != null) return@withLock false
                id in dismissedSubscriptionPaymentIds || _paymentRequestHistory.value.any { it.id == id } ||
                    _subscriptions.value.none {
                        it.id == PaykitSubscriptionId(id.paymentRequestId, id.counterparty) &&
                            it.isActive(subscriptionClock.now())
                    }
            }
        }
    }

    fun synchronizeSubscriptionNotifications(enabled: Boolean) {
        val identity = activeIdentity ?: return
        subscriptionNotificationScheduler.synchronize(
            subscriptions = _subscriptions.value,
            acceptedAt = { subscriptionAcceptedAt[it.id] },
            pendingRequestIds = _pendingRequests.value.mapTo(mutableSetOf()) { it.id },
            payerIdentity = identity,
            notificationsEnabled = enabled,
        )
    }

    suspend fun markPresented(request: PaykitPaymentRequest): Boolean {
        val generation = stateGeneration.get()
        val identity = activeIdentity ?: return false
        return withContext(ioDispatcher) {
            operationMutex.withLock {
                if (!isCurrentState(generation, identity)) return@withLock false
                if (_pendingRequests.value.none { it.id == request.id }) return@withLock false
                presentedRequestIds = presentedRequestIds + request.id
                runSuspendCatching { presentationStore.save(identity, presentedRequestIds) }
                    .onFailure { Logger.warn("Failed to persist surfaced Paykit payment requests", it, context = TAG) }
                true
            }
        }
    }

    suspend fun markSubscriptionProposalPresented(
        subscription: PaykitSubscription,
    ): Boolean = withContext(ioDispatcher) {
        operationMutex.withLock {
            val current = _subscriptions.value.firstOrNull { it.id == subscription.id }
                ?.takeIf { it.isPayer && it.isProposalVisible(subscriptionClock.now()) }
                ?: return@withLock false
            if (current.id in presentedSubscriptionProposalIds) return@withLock true
            val identity = activeIdentity ?: return@withLock false
            presentedSubscriptionProposalIds = presentedSubscriptionProposalIds + current.id
            persistSubscriptionState(identity)
            true
        }
    }

    suspend fun dismissSubscriptionPayment(request: PaykitPaymentRequest): Boolean = withContext(ioDispatcher) {
        operationMutex.withLock {
            if (request.billingPeriod == null || _pendingRequests.value.none { it.id == request.id }) {
                return@withLock false
            }
            val identity = activeIdentity ?: return@withLock false
            val updatedDismissedPaymentIds = dismissedSubscriptionPaymentIds + request.id
            val subscriptionState = currentSubscriptionState().copy(
                dismissedPaymentIds = updatedDismissedPaymentIds,
            )
            val didPersistDismissal = runSuspendCatching {
                presentationStore.saveSubscriptionState(identity, subscriptionState)
            }.onFailure {
                Logger.warn("Failed to persist dismissed Paykit subscription payment", it, context = TAG)
            }.isSuccess
            if (!didPersistDismissal) return@withLock false

            dismissedSubscriptionPaymentIds = updatedDismissedPaymentIds
            _pendingRequests.update { requests -> requests.filterNot { it.id == request.id } }
            presentedRequestIds = presentedRequestIds - request.id
            runSuspendCatching {
                presentationStore.save(identity, presentedRequestIds)
            }.onFailure { Logger.warn("Failed to persist dismissed Paykit subscription payment", it, context = TAG) }
            subscriptionNotificationScheduler.synchronize(
                subscriptions = _subscriptions.value,
                acceptedAt = { subscriptionAcceptedAt[it.id] },
                pendingRequestIds = _pendingRequests.value.mapTo(mutableSetOf()) { it.id },
                payerIdentity = identity,
                notificationsEnabled = settingsStore.data.first().notificationsGranted,
            )
            scheduleExpirationLocked()
            true
        }
    }

    suspend fun refresh(mode: PaykitPaymentRequestRefreshMode = PaykitPaymentRequestRefreshMode.FULL): Result<Unit> =
        refresh(mode, forceFresh = false)

    internal suspend fun refresh(mode: PaykitPaymentRequestRefreshMode, messagePriority: Priority): Result<Unit> =
        refresh(mode, forceFresh = false, messagePriority = messagePriority)

    suspend fun refreshAfterStateChange(
        mode: PaykitPaymentRequestRefreshMode = PaykitPaymentRequestRefreshMode.FULL,
    ): Result<Unit> = refresh(mode, forceFresh = true)

    internal suspend fun refreshAfterStateChange(
        mode: PaykitPaymentRequestRefreshMode,
        priority: Priority,
    ): Result<Unit> = refresh(mode, forceFresh = true, priority = priority)

    private suspend fun refresh(
        mode: PaykitPaymentRequestRefreshMode,
        forceFresh: Boolean,
        messagePriority: Priority = Priority.Background,
        priority: Priority = if (forceFresh) Priority.Ordered else Priority.Background,
    ): Result<Unit> {
        val generation = stateGeneration.get()
        val expectedIdentity = activeIdentity
        val refreshVersion = completedRefreshVersion.get()
        return withContext(ioDispatcher) {
            runSuspendCatching {
                refreshMutex.withLock refresh@{
                    val checkpoint = operationMutex.withLock operation@{
                        if (!isAvailable()) {
                            clearStateLocked()
                            return@operation null
                        }
                        if (!isCurrentState(generation, expectedIdentity)) return@operation null
                        val proofVersion = paymentProofVersion()
                        val hasFreshSnapshot = completedRefreshVersion.get() != refreshVersion &&
                            completedRefreshGeneration == generation && completedRefreshProofVersion == proofVersion &&
                            completedRefreshActionVersion == actionVersion
                        if (!forceFresh && hasFreshSnapshot && mode <= completedRefreshMode) return@operation null
                        completedRefreshGeneration = -1L
                        RefreshCheckpoint(actionVersion, proofVersion)
                    } ?: return@refresh
                    val snapshot = runSuspendCatching {
                        fetchRequestSnapshot(
                            expectedIdentity,
                            mode,
                            priority,
                            if (forceFresh) priority else messagePriority,
                            observationOnly = true,
                            combineReceiveObservation = !forceFresh,
                        )
                    }
                    operationMutex.withLock {
                        if (!isCurrentState(generation, expectedIdentity)) return@withLock
                        val proofVersion = paymentProofVersion()
                        runSuspendCatching {
                            val records = snapshot.getOrThrow()
                            if (checkpoint != RefreshCheckpoint(actionVersion, proofVersion)) {
                                synchronizeLocked(
                                    generation,
                                    expectedIdentity,
                                    PaykitPaymentRequestRefreshMode.STORED,
                                    priority,
                                )
                            } else {
                                applyRequestSnapshotLocked(records, generation, expectedIdentity, proofVersion)
                            }
                        }.onFailure { discardExpiredRequestsLocked() }.getOrThrow()
                        if (isCurrentState(generation, expectedIdentity)) {
                            completedRefreshMode = mode
                            completedRefreshGeneration = generation
                            completedRefreshProofVersion = proofVersion
                            completedRefreshActionVersion = actionVersion
                            completedRefreshVersion.incrementAndGet()
                        }
                    }
                }
            }.onFailure {
                if (it != PaykitPaymentRequestError.OperationInProgress) {
                    Logger.warn("Failed to refresh incoming Paykit payment requests", it, context = TAG)
                }
            }
        }
    }

    suspend fun refreshEligibleTargets(
        savedPublicKeys: List<String>,
        force: Boolean = false,
    ): Result<Unit> {
        val generation = stateGeneration.get()
        val expectedIdentity = activeIdentity
        val startTicket = targetRefreshTicket.get()
        var statusBeforeRefresh: PaykitPaymentRequestTargetsStatus? = null
        return withContext(ioDispatcher) {
            // The failure settles inside the lock, so a refresh queued behind this one cannot be overwritten by it.
            targetDiscoveryMutex.withLock {
                runSuspendCatching discovery@{
                    if (!isAvailable() || expectedIdentity == null) {
                        operationMutex.withLock operation@{
                            if (stateGeneration.get() != generation || activeIdentity != expectedIdentity) {
                                return@operation
                            }
                            cachedTargetContext = null
                            targetWriteTickets.clear()
                            _eligibleTargets.update { emptyList() }
                        }
                        return@discovery
                    }
                    val isCurrent = operationMutex.withLock {
                        if (!isCurrentState(generation, expectedIdentity)) return@withLock false
                        statusBeforeRefresh = _eligibleTargetsStatus.value
                        _eligibleTargetsStatus.update {
                            it.takeIf { it == PaykitPaymentRequestTargetsStatus.Loaded }
                                ?: PaykitPaymentRequestTargetsStatus.Loading
                        }
                        true
                    }
                    if (!isCurrent) return@discovery
                    val ticket = targetRefreshTicket.incrementAndGet()
                    val context = targetContext(savedPublicKeys, expectedIdentity, Priority.Background)
                    if (!force && context == cachedTargetContext) {
                        operationMutex.withLock {
                            if (isCurrentState(generation, expectedIdentity)) {
                                _eligibleTargetsStatus.update { PaykitPaymentRequestTargetsStatus.Loaded }
                            }
                        }
                        return@discovery
                    }
                    val previousTargets = _eligibleTargets.value.associateBy { it.publicKey }
                    val discovery = context?.let { eligibleTargets(it, previousTargets, PaykitReadLane.Bulk) }
                        ?: PaykitPaymentRequestTargetDiscovery(emptyList(), isComplete = true)
                    operationMutex.withLock operation@{
                        if (!isCurrentState(generation, expectedIdentity)) return@operation
                        cachedTargetContext = context.takeIf { discovery.isComplete }
                        val newerKeys = targetWriteTickets.filterValues { it > ticket }.keys
                        savedPublicKeys.mapNotNull(PubkyPublicKeyFormat::normalized)
                            .filterNot { it in newerKeys }
                            .forEach { targetWriteTickets[it] = ticket }
                        _eligibleTargets.update { current ->
                            discovery.targets.filterNot { it.publicKey in newerKeys } +
                                current.filter { it.publicKey in newerKeys }
                        }
                        _eligibleTargetsStatus.update {
                            if (discovery.failedPublicKeys.isEmpty()) {
                                PaykitPaymentRequestTargetsStatus.Loaded
                            } else {
                                PaykitPaymentRequestTargetsStatus.Failed
                            }
                        }
                    }
                }.onFailure {
                    if (it == PaykitPaymentRequestError.OperationInProgress) {
                        statusBeforeRefresh?.let { previous ->
                            operationMutex.withLock {
                                if (isCurrentState(generation, expectedIdentity)) {
                                    _eligibleTargetsStatus.update { previous.afterBlockedRefresh() }
                                }
                            }
                        }
                        return@onFailure
                    }
                    Logger.warn("Failed to refresh Paykit payment request recipients", it, context = TAG)
                    val savedKeys = savedPublicKeys.mapNotNull(PubkyPublicKeyFormat::normalized).toSet()
                    operationMutex.withLock {
                        if (!isCurrentState(generation, expectedIdentity)) return@withLock
                        _eligibleTargetsStatus.update { PaykitPaymentRequestTargetsStatus.Failed }
                        _eligibleTargets.update { targets ->
                            targets.filter {
                                it.publicKey in savedKeys || (targetWriteTickets[it.publicKey] ?: 0L) > startTicket
                            }
                        }
                    }
                }
            }
        }
    }

    /** Without a profile no saved contact can receive a request, which is a final answer rather than a failure. */
    suspend fun markNoEligibleTargets() = withContext(ioDispatcher) {
        operationMutex.withLock {
            if (activeIdentity != null) return@withLock
            _eligibleTargets.update { emptyList() }
            _eligibleTargetsStatus.update { PaykitPaymentRequestTargetsStatus.Loaded }
        }
    }

    /** Shows the spinner again while a failed check is retried. */
    suspend fun markEligibleTargetsLoading() = withContext(ioDispatcher) {
        operationMutex.withLock {
            _eligibleTargetsStatus.update {
                if (it == PaykitPaymentRequestTargetsStatus.Failed) PaykitPaymentRequestTargetsStatus.Loading else it
            }
        }
    }

    /** Saved contacts could not be loaded, so a first load cannot tell whether any of them can receive a request. */
    suspend fun markEligibleTargetsUnknown() = withContext(ioDispatcher) {
        operationMutex.withLock {
            _eligibleTargetsStatus.update {
                if (it == PaykitPaymentRequestTargetsStatus.Loading) PaykitPaymentRequestTargetsStatus.Failed else it
            }
        }
    }

    suspend fun refreshEligibleTarget(savedPublicKey: String): Result<PaykitPaymentRequestTargetCheck> {
        val generation = stateGeneration.get()
        val expectedIdentity = activeIdentity
        return withContext(ioDispatcher) {
            runSuspendCatching {
                val unavailable = PaykitPaymentRequestTargetCheck(target = null, isComplete = true)
                val publicKey = PubkyPublicKeyFormat.normalized(savedPublicKey) ?: return@runSuspendCatching unavailable
                if (!isAvailable() || expectedIdentity == null) return@runSuspendCatching unavailable
                val ticket = targetRefreshTicket.incrementAndGet()
                val previousTargets = _eligibleTargets.value.associateBy { it.publicKey }
                val discovery = targetContext(listOf(publicKey), expectedIdentity, Priority.Interactive)
                    ?.let { eligibleTargets(it, previousTargets) }
                    ?: PaykitPaymentRequestTargetDiscovery(emptyList(), isComplete = true)
                val target = discovery.targets.firstOrNull()
                operationMutex.withLock {
                    val current = _eligibleTargets.value.firstOrNull { it.publicKey == publicKey }
                    if (!isCurrentState(generation, expectedIdentity)) {
                        return@withLock PaykitPaymentRequestTargetCheck(target, isComplete = false)
                    }
                    if (publicKey in discovery.failedPublicKeys) {
                        return@withLock PaykitPaymentRequestTargetCheck(current, isComplete = false)
                    }
                    if ((targetWriteTickets[publicKey] ?: 0L) > ticket) {
                        return@withLock PaykitPaymentRequestTargetCheck(current, isComplete = true)
                    }
                    targetWriteTickets[publicKey] = ticket
                    _eligibleTargets.update { targets ->
                        targets.filterNot { it.publicKey == publicKey } + listOfNotNull(target)
                    }
                    PaykitPaymentRequestTargetCheck(target, isComplete = true)
                }
            }.onFailure {
                Logger.warn("Failed to refresh Paykit payment request recipient", it, context = TAG)
            }
        }
    }

    suspend fun propose(
        draft: PaykitPaymentRequestDraft,
        target: PaykitPaymentRequestTarget,
        savedPublicKeys: List<String>,
    ): Result<PaykitPaymentRequestCreation> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (!creationMutex.tryLock()) throw PaykitPaymentRequestError.OperationInProgress
            var endReview: (() -> Unit)? = null
            _isCreatingRequest.update { true }
            try {
                operationMutex.withLock {
                    val generation = stateGeneration.get()
                    val expectedIdentity = activeIdentity ?: throw PaykitPaymentRequestError.RequestUnavailable
                    val proposalDate = clock.now()
                    if (draft.amount.atomic == 0uL || !isAvailable()) throw PaykitPaymentRequestError.RequestUnavailable
                    if (draft.expiresAt <= proposalDate) throw PaykitPaymentRequestError.RequestExpired

                    endReview = paykitSdkService.beginPaymentReview()
                    val selectedSavedKey = savedPublicKeys.firstOrNull {
                        PubkyPublicKeyFormat.matches(it, target.publicKey)
                    }
                    val targets = selectedSavedKey?.let {
                        targetContext(listOf(it), expectedIdentity, Priority.Interactive)
                    }?.let { eligibleTargets(it).targets }.orEmpty()
                    if (target !in targets) throw PaykitPaymentRequestError.RequestUnavailable
                    val settings = settingsStore.data.first()
                    if (!settings.sharesPrivatePaykitEndpoints) throw PaykitPaymentRequestError.RequestUnavailable
                    val endpointIdentifiers = acceptedPaymentEndpointIdentifiers(settings).filter {
                        draft.acceptedPaymentEndpointIdentifiers?.contains(it) != false
                    }
                    if (endpointIdentifiers.isEmpty()) throw PaykitPaymentRequestError.RequestUnavailable

                    val note = draft.note.trim().take(256)
                    val proposal = buildPaymentRequestProposal(
                        draft.copy(note = note),
                        endpointIdentifiers,
                        proposalDate
                    )
                    actionVersion++
                    val record = proposeWithinMessageLimit(
                        counterparty = target.publicKey,
                        proposal = proposal,
                        expectedIdentity = expectedIdentity,
                        tooLong = PaykitPaymentRequestError.RequestTooLong,
                    )
                    val reports = processPendingMessages(target.publicKey)

                    val request = record.toCreatedPaykitPaymentRequest(
                        draft = draft.copy(note = note),
                        target = target,
                        endpointIdentifiers = endpointIdentifiers,
                        createdAt = proposalDate,
                        wasSent = proposalWasSent(record, reports, generation, expectedIdentity),
                    )
                    publishCreatedRequest(request, generation, expectedIdentity)
                }
            } finally {
                endReview?.invoke()
                _isCreatingRequest.update { false }
                creationMutex.unlock()
            }
        }.onFailure {
            Logger.warn("Failed to create Paykit payment request", it, context = TAG)
        }
    }

    private suspend fun proposeWithinMessageLimit(
        counterparty: String,
        proposal: PaykitPaymentRequestProposalTerms,
        expectedIdentity: String,
        tooLong: PaykitPaymentRequestError,
    ): PaymentRequestRecord = runSuspendCatching {
        paykitSdkService.proposePaymentRequest(
            counterparty = counterparty,
            proposal = proposal,
            expectedIdentity = expectedIdentity,
        )
    }.getOrElse { throw if (it.isPaykitMessageTooLarge()) tooLong else it }

    private fun buildPaymentRequestProposal(
        draft: PaykitPaymentRequestDraft,
        endpointIdentifiers: List<String>,
        proposalDate: Instant,
    ): PaykitPaymentRequestProposalTerms {
        val rates = PaykitRequestPricing.rates(
            draft.amount.asset,
            endpointIdentifiers,
            currencyRepo.currencyState.value.paykitRate,
            proposalDate
        )
        return PaykitPaymentRequestProposalTerms(
            amountValue = draft.amount.value,
            amountAsset = draft.amount.asset.code,
            conversion = rates.takeIf { it.isNotEmpty() }?.let(PaymentConversion::Fixed),
            paymentDeadline = PaymentDeadline.At(draft.expiresAt.toString()),
            paymentReference = "bitkit-${UUID.randomUUID()}",
            proposalExpiresAt = draft.expiresAt.toString(),
            acceptedPaymentEndpointIdentifiers = endpointIdentifiers,
            metadataJson = JsonObject(mapOf("note" to JsonPrimitive(draft.note))).toString(),
        )
    }

    suspend fun proposeSubscription(
        draft: PaykitSubscriptionDraft,
        target: PaykitPaymentRequestTarget,
        savedPublicKeys: List<String>,
    ): Result<PaykitSubscriptionCreation> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (!creationMutex.tryLock()) throw PaykitPaymentRequestError.OperationInProgress
            _isCreatingRequest.update { true }
            try {
                operationMutex.withLock {
                    createSubscriptionLocked(draft, target, savedPublicKeys)
                }
            } finally {
                _isCreatingRequest.update { false }
                creationMutex.unlock()
            }
        }.onFailure {
            Logger.warn("Failed to create Paykit subscription proposal", it, context = TAG)
        }
    }

    private suspend fun createSubscriptionLocked(
        draft: PaykitSubscriptionDraft,
        target: PaykitPaymentRequestTarget,
        savedPublicKeys: List<String>,
    ): PaykitSubscriptionCreation {
        val generation = stateGeneration.get()
        val expectedIdentity = activeIdentity ?: throw PaykitPaymentRequestError.RequestUnavailable
        val validationDate = subscriptionClock.now()
        val name = draft.name.trim()
        val description = draft.description.trim()
        validateSubscriptionDraft(draft, name, validationDate)

        val endpoints = subscriptionProposalEndpoints(draft, target, savedPublicKeys, expectedIdentity)
        val reservedIconUri = PaykitSubscriptionProposal.reservedIconUri.takeIf { draft.iconBytes != null }
        val preflight = buildSubscriptionProposal(draft, name, description, reservedIconUri, endpoints, clock.now())
        PaykitSubscriptionProposal.validate(preflight)
        val iconUri = draft.iconBytes?.let {
            paykitSdkService.uploadProfileAvatar(
                bytes = SubscriptionIcon.compress(it),
                contentType = "image/jpeg",
                expectedIdentity = expectedIdentity,
            )
        }
        validateProposalExpiration(draft.expiresAt, subscriptionClock.now())
        // The published recurrence start and anchor stay on real time, so the offset never leaves this device.
        val proposal = buildSubscriptionProposal(draft, name, description, iconUri, endpoints, clock.now())
        PaykitSubscriptionProposal.validate(proposal)
        actionVersion++
        val record = proposeWithinMessageLimit(
            counterparty = target.publicKey,
            proposal = proposal,
            expectedIdentity = expectedIdentity,
            tooLong = PaykitPaymentRequestError.SubscriptionTooLong,
        )
        val reports = processPendingMessages(target.publicKey)
        val deliveryStatus = if (proposalWasSent(record, reports, generation, expectedIdentity)) {
            PaykitPaymentRequestDeliveryStatus.Sent
        } else {
            PaykitPaymentRequestDeliveryStatus.Queued
        }
        val subscription = record.toPaykitSubscription(deliveryStatus)
            ?: throw PaykitPaymentRequestError.RequestUnavailable
        val wasPublished = publishCreatedSubscription(subscription, generation, expectedIdentity)
        return PaykitSubscriptionCreation(subscription, expectedIdentity, wasPublished)
    }

    private suspend fun validateSubscriptionDraft(
        draft: PaykitSubscriptionDraft,
        name: String,
        proposalDate: Instant,
    ) {
        val hasValidContent = draft.amount.atomic != 0uL && name.isNotEmpty()
        val canPropose = draft.frequency.isSupported && isAvailable()
        if (!hasValidContent || !canPropose) {
            throw PaykitPaymentRequestError.RequestUnavailable
        }
        validateProposalExpiration(draft.expiresAt, proposalDate)
    }

    private fun validateProposalExpiration(expiresAt: Instant, proposalDate: Instant) {
        if (expiresAt <= proposalDate) throw PaykitPaymentRequestError.RequestExpired
    }

    private suspend fun subscriptionProposalEndpoints(
        draft: PaykitSubscriptionDraft,
        target: PaykitPaymentRequestTarget,
        savedPublicKeys: List<String>,
        expectedIdentity: String,
    ): List<String> {
        val selectedSavedKey = savedPublicKeys.firstOrNull {
            PubkyPublicKeyFormat.matches(it, target.publicKey)
        }
        val targets = selectedSavedKey?.let { savedKey ->
            targetContext(listOf(savedKey), expectedIdentity, Priority.Interactive)?.let { eligibleTargets(it).targets }
        }
            .orEmpty()
        val settings = settingsStore.data.first()
        val endpoints = PaykitRequestPricing.subscriptionEndpoints(
            draft.amount.asset,
            acceptedPaymentEndpointIdentifiers(settings),
            draft.acceptedPaymentEndpointIdentifiers,
        )
        if (target !in targets || !settings.sharesPrivatePaykitEndpoints || endpoints.isEmpty()) {
            throw PaykitPaymentRequestError.RequestUnavailable
        }
        return endpoints
    }

    private fun buildSubscriptionProposal(
        draft: PaykitSubscriptionDraft,
        name: String,
        description: String,
        iconUri: String?,
        endpointIdentifiers: List<String>,
        startsAt: Instant,
    ): PaykitPaymentRequestProposalTerms {
        val subscriptionMetadata = mutableMapOf<String, JsonElement>(
            "version" to JsonPrimitive(1),
            "description" to JsonPrimitive(description),
            "benefits" to JsonArray(emptyList()),
        )
        iconUri?.let { subscriptionMetadata["icon_uri"] = JsonPrimitive(it) }
        val rates = PaykitRequestPricing.rates(draft.amount.asset, endpointIdentifiers, null, startsAt)
        val timestamp = Instant.fromEpochSeconds(startsAt.epochSeconds).toString()
        return PaykitPaymentRequestProposalTerms(
            amountValue = draft.amount.value,
            amountAsset = draft.amount.asset.code,
            conversion = rates.takeIf { it.isNotEmpty() }?.let(PaymentConversion::Fixed),
            paymentReference = "bitkit-${UUID.randomUUID()}",
            proposalExpiresAt = draft.expiresAt.toString(),
            acceptedPaymentEndpointIdentifiers = endpointIdentifiers,
            metadataJson = JsonObject(
                mapOf(
                    "note" to JsonPrimitive(name),
                    "subscription" to JsonObject(subscriptionMetadata),
                )
            ).toString(),
            recurrence = PaykitPaymentRequestRecurrenceTerms(
                every = 1u,
                unit = draft.frequency.rawValue,
                startsAt = timestamp,
                anchor = timestamp,
            ),
        )
    }

    private suspend fun proposalWasSent(
        record: PaymentRequestRecord,
        reports: List<OutboundPrivateCounterpartySendReport>,
        generation: Long,
        expectedIdentity: String,
    ): Boolean {
        if (record.proposalOutboundStatus == OutboundPrivateMessageStatus.SENT) return true
        val messageId = record.proposalOutboundMessageId ?: return false
        val sentByDrain = reports.any {
            PubkyPublicKeyFormat.matches(it.counterparty, record.counterparty) &&
                messageId in it.report?.sent.orEmpty()
        }
        if (sentByDrain) return true
        val failedByDrain = reports.any {
            PubkyPublicKeyFormat.matches(it.counterparty, record.counterparty) &&
                it.report?.failed.orEmpty().any { failure -> failure.outboundMessageId == messageId }
        }
        if (failedByDrain || !isCurrentState(generation, expectedIdentity)) return false
        return runSuspendCatching {
            paykitSdkService.allPaymentRequests(expectedIdentity, Priority.Interactive).any {
                PubkyPublicKeyFormat.matches(it.counterparty, record.counterparty) &&
                    it.paymentRequestId == record.paymentRequestId &&
                    it.localRole == PaymentRequestLocalRole.PAYEE &&
                    it.proposalOutboundMessageId == messageId &&
                    it.proposalOutboundStatus == OutboundPrivateMessageStatus.SENT
            }
        }.onFailure {
            Logger.warn("Failed to read Paykit proposal delivery status", it, context = TAG)
        }.getOrDefault(false)
    }

    private fun publishCreatedSubscription(
        subscription: PaykitSubscription,
        generation: Long,
        expectedIdentity: String,
    ): Boolean {
        val isCurrent = isCurrentState(generation, expectedIdentity)
        if (isCurrent) {
            _subscriptions.update { subscriptions ->
                subscriptions.filterNot { it.id == subscription.id } + subscription
            }
            scheduleExpirationLocked()
        }
        return isCurrent
    }

    private fun publishCreatedRequest(
        request: PaykitPaymentRequest,
        generation: Long,
        creatorIdentity: String,
    ): PaykitPaymentRequestCreation {
        val wasPublishedToActiveState = isCurrentState(generation, creatorIdentity)
        if (wasPublishedToActiveState) {
            _paymentRequestHistory.update { requests ->
                listOf(request) + requests.filterNot { it.id == request.id }
            }
            scheduleExpirationLocked()
        }
        return PaykitPaymentRequestCreation(request, creatorIdentity, wasPublishedToActiveState)
    }

    suspend fun ensurePaymentAllowed(request: PaykitPaymentRequest): Result<Unit> =
        ensurePaymentAllowed(request, forExecution = true)

    private suspend fun ensurePaymentAllowed(
        request: PaykitPaymentRequest,
        forExecution: Boolean,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            val identity = activeIdentity ?: throw PaykitPaymentRequestError.RequestUnavailable
            val generation = stateGeneration.get()
            if (request.isPaymentDeadlineExpired(clock.now())) throw PaykitPaymentRequestError.RequestExpired
            if (!isLocallyPayable(request)) throw PaykitPaymentRequestError.RequestUnavailable
            if (forExecution && !hasCurrentExecutionContext(request)) {
                throw PaykitPaymentRequestError.RequestUnavailable
            }
            if (isBlocked(request)) throw PaykitPaymentRequestError.RequestUnavailable
            if (!isCurrentState(generation, identity)) throw PaykitPaymentRequestError.RequestUnavailable
            if (forExecution && !hasCurrentExecutionContext(request)) {
                throw PaykitPaymentRequestError.RequestUnavailable
            }
            if (request.isPaymentDeadlineExpired(clock.now())) throw PaykitPaymentRequestError.RequestExpired
        }
    }

    /** Allows an allowance's automatic payment of [request] while it is unexpired and its contact is not blocked. */
    suspend fun ensureAutomaticPaymentAllowed(request: PaykitPaymentRequest): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (request.isPaymentDeadlineExpired(clock.now())) throw PaykitPaymentRequestError.RequestExpired
            if (isBlocked(request)) throw PaykitPaymentRequestError.RequestUnavailable
        }
    }

    /**
     * Allows sending the payment of [request] again after it closed, which can be after its proof was delivered:
     * while the request is accepted, proven or a period of an active subscription, its deadline has not passed and its
     * contact is not blocked. Any other state refuses.
     */
    suspend fun ensureClosedPaymentAllowed(request: PaykitPaymentRequest): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            val isPayable = when (request.lifecycleState) {
                PaymentRequestLifecycleState.ACCEPTED, PaymentRequestLifecycleState.PROOF_SUBMITTED -> true
                PaymentRequestLifecycleState.ACTIVE_RECURRING -> request.billingPeriod != null
                else -> false
            }
            if (!isPayable) throw PaykitPaymentRequestError.RequestUnavailable
            if (request.isPaymentDeadlineExpired(clock.now())) throw PaykitPaymentRequestError.RequestExpired
            if (isBlocked(request)) throw PaykitPaymentRequestError.RequestUnavailable
        }
    }

    private suspend fun isBlocked(request: PaykitPaymentRequest): Boolean = paykitSdkService.linkedPeers().any {
        it.state == LinkedPeerState.BLOCKED && PubkyPublicKeyFormat.matches(it.counterparty, request.counterparty)
    }

    suspend fun claimForPayment(request: PaykitPaymentRequest): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            ensurePaymentAllowed(request, forExecution = false).getOrThrow()
            val record = paykitSdkService.claimPaymentRequestForExecution(
                request.counterparty,
                request.paymentRequestId,
            )
            request.billingPeriod?.let { period ->
                val subscription = record.toPaykitSubscription() ?: throw PaykitPaymentRequestError.RequestUnavailable
                if (period in subscription.paidPeriods) throw PaykitPaymentRequestError.RequestUnavailable
            }
            Unit
        }
    }

    suspend fun accept(request: PaykitPaymentRequest): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (!request.requiresAcceptance) {
                operationMutex.withLock {
                    ensurePaymentAllowed(request, forExecution = false).getOrThrow()
                    if (_pendingRequests.value.none { it.id == request.id }) {
                        throw PaykitPaymentRequestError.RequestUnavailable
                    }
                }
            } else {
                val proposalStreamItemId = request.proposalStreamItemId
                    ?: throw PaykitPaymentRequestError.RequestUnavailable
                updateRequest(request, PaymentRequestLifecycleState.ACCEPTED) {
                    if (it.proposalStreamItemId != proposalStreamItemId) {
                        throw PaykitPaymentRequestError.RequestUnavailable
                    }
                    if (it.isExpired(clock.now())) throw PaykitPaymentRequestError.RequestExpired
                    if (!isLocallyPayable(it)) throw PaykitPaymentRequestError.RequestUnavailable
                    // The SDK checks the current peer while atomically claiming and queueing acceptance.
                    withAcceptanceIntent(it) {
                        paykitSdkService.acceptPaymentRequest(
                            counterparty = it.counterparty,
                            paymentRequestId = it.paymentRequestId,
                            expectedProposalStreamItemId = proposalStreamItemId,
                        )
                    }
                }.getOrThrow()
            }
        }.onFailure {
            Logger.warn("Failed to accept incoming Paykit payment request", it, context = TAG)
        }
    }

    /**
     * Accepts [request] through [accept] with this install as its owner, like [accept], for an acceptance that does not
     * come from the request sheet: the Allowance accepts an automatically paid request. The request stays payable on
     * this install if the payment that follows fails.
     */
    suspend fun <T> acceptOnThisInstall(
        request: PaykitPaymentRequest,
        accept: suspend () -> T,
    ): Result<T> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (!request.requiresAcceptance) throw PaykitPaymentRequestError.RequestUnavailable
            operationMutex.withLock {
                ensurePaymentAllowed(request, forExecution = false).getOrThrow()
                withAcceptanceIntent(request, accept)
            }
        }.onFailure {
            Logger.warn("Failed to accept an incoming Paykit payment request for this install", it, context = TAG)
        }
    }

    /** Saves this install as the owner of [request] before [operation] runs, and drops it on a definite failure. */
    private suspend fun <T> withAcceptanceIntent(request: PaykitPaymentRequest, operation: suspend () -> T): T {
        val identity = activeIdentity ?: throw PaykitPaymentRequestError.RequestUnavailable
        val generation = stateGeneration.get()
        val alreadySaved = request.id in presentationStore.loadAcceptedOneTimeIds(identity)
        val acceptedIds = presentationStore.addAcceptedOneTimeId(identity, request.id)
        requireCurrentState(generation, identity)
        acceptedOneTimeRequestIds = acceptedIds
        val result = runSuspendCatching { operation() }.onFailure { error ->
            // Acceptance may already be committed. Reconcile before discarding its owner.
            val uncertain = when (error) {
                is PaykitException.Transport,
                is PaykitException.Storage,
                is PaykitException.Identity,
                is PaykitException.ConcurrentUpdate,
                is PaykitException.SharedStateBusy -> true
                else -> false
            }
            if (!alreadySaved && !uncertain) {
                val remaining = presentationStore.removeAcceptedOneTimeIds(identity, setOf(request.id))
                if (isCurrentState(generation, identity)) acceptedOneTimeRequestIds = remaining
            }
        }.getOrThrow()
        requireCurrentState(generation, identity)
        return result
    }

    private fun requireCurrentState(generation: Long, identity: String) {
        if (!isCurrentState(generation, identity)) throw PaykitPaymentRequestError.RequestUnavailable
    }

    suspend fun reject(request: PaykitPaymentRequest): Result<Unit> = updateRequest(
        request = request,
        resultingState = PaymentRequestLifecycleState.REJECTED,
    ) {
        paykitSdkService.rejectPaymentRequest(
            counterparty = it.counterparty,
            paymentRequestId = it.paymentRequestId,
        )
    }.onFailure {
        Logger.warn("Failed to reject incoming Paykit payment request", it, context = TAG)
    }

    suspend fun dismiss(request: PaykitPaymentRequest): Result<Unit> {
        if (request.billingPeriod != null) {
            return runSuspendCatching {
                if (!dismissSubscriptionPayment(request)) throw PaykitPaymentRequestError.RequestUnavailable
            }
        }
        if (request.requiresAcceptance) return reject(request)
        if (request.lifecycleState != PaymentRequestLifecycleState.ACCEPTED) {
            return Result.failure(PaykitPaymentRequestError.RequestUnavailable)
        }
        return updateRequest(request, PaymentRequestLifecycleState.CANCELED) {
            paykitSdkService.cancelPaymentRequest(
                counterparty = it.counterparty,
                paymentRequestId = it.paymentRequestId,
            )
        }
    }

    fun acceptedAt(subscription: PaykitSubscription): Instant? = subscriptionAcceptedAt[subscription.id]

    suspend fun accept(subscription: PaykitSubscription): Result<PaykitPaymentRequest?> = withContext(ioDispatcher) {
        runSuspendCatching {
            operationMutex.withLock {
                val identity = activeIdentity ?: throw PaykitPaymentRequestError.RequestUnavailable
                val validationDate = subscriptionClock.now()
                val current = _subscriptions.value.firstOrNull { it.id == subscription.id }
                    ?.takeIf { it == subscription && it.isPayer && it.isProposalActionable(validationDate) }
                    ?: throw PaykitPaymentRequestError.RequestUnavailable
                val proposalStreamItemId = subscription.proposalStreamItemId
                    ?: throw PaykitPaymentRequestError.RequestUnavailable
                actionVersion++
                val record = paykitSdkService.acceptPaymentRequest(
                    current.counterparty,
                    current.paymentRequestId,
                    proposalStreamItemId,
                )
                // Stored on real time, so a period the offset made due is not dropped when it turns Off.
                val acceptanceDate = clock.now()
                subscriptionAcceptedAt = subscriptionAcceptedAt + (current.id to acceptanceDate)
                persistSubscriptionState(identity)
                applySubscriptionRecordLocked(record, subscriptionClock.now())
                synchronizeAfterSubscriptionAction(identity)
                scheduleAcceptedResponse(current.counterparty)
                _pendingRequests.value
                    .filter { it.belongsTo(current) }
                    .minByOrNull { it.billingPeriod?.startsAt ?: Instant.DISTANT_FUTURE }
            }
        }.onFailure { Logger.warn("Failed to accept Paykit subscription", it, context = TAG) }
    }

    suspend fun cancel(subscription: PaykitSubscription): Result<Unit> = updateSubscription(subscription) {
        if (!it.canCancel(subscriptionClock.now())) throw PaykitPaymentRequestError.RequestUnavailable
        if (it.isPayer) {
            val identity = activeIdentity ?: throw PaykitPaymentRequestError.RequestUnavailable
            val protectedRequestIds = paymentProofRepo.protectedRequestIdsForSubscriptionCancellation(
                identity = identity,
                subscriptionId = it.id,
            ).getOrThrow()
            val protectedUsdtRequestIds = usdtPayments.protectedRequestIdsForSubscriptionCancellation(
                identity = identity,
                subscriptionId = it.id,
            ).getOrThrow()
            if (protectedRequestIds.isNotEmpty() || protectedUsdtRequestIds.isNotEmpty()) {
                throw PaykitPaymentRequestError.OperationInProgress
            }
        }
        paykitSdkService.cancelPaymentRequest(it.counterparty, it.paymentRequestId)
    }

    fun isPending(request: PaykitPaymentRequest): Boolean =
        !request.isExpired(clock.now()) && _pendingRequests.value.any { it.id == request.id } &&
            locallyPaidRequestIds()?.contains(request.id) == false

    private fun locallyPaidRequestIds(): Set<PaykitPaymentRequestId>? {
        val identity = activeIdentity ?: return emptySet()
        val snapshot = paymentProofSnapshot.value
            ?.takeIf { it.version == paymentProofStore.backupStateVersion.value }
            ?: return null
        val proofs = snapshot.proofs ?: return null.also { reloadUnreadablePaymentProofs(snapshot.version) }
        val usdtRequestIds = currentUsdtAttemptSnapshot(identity)?.requestIds
            ?: return null.also { reloadUsdtAttempts() }
        return usdtRequestIds + proofs.filter { proof ->
            PubkyPublicKeyFormat.matches(proof.identity, identity) && (
                proof.paymentStarted && !proof.isReopenableHardwareReceipt(identity) ||
                    proof.proofData != null &&
                    (proof.kind != PaykitPaymentProofKind.Onchain || proof.onchainAcceptanceVerified)
                )
        }.mapTo(mutableSetOf()) { it.requestId }
    }

    fun isExpired(request: PaykitPaymentRequest): Boolean = request.isExpired(clock.now())

    fun isProcessing(request: PaykitPaymentRequest): Boolean = synchronized(processingLock) {
        request.id in processingRequestIds
    }

    suspend fun clear() {
        stateGeneration.incrementAndGet()
        withContext(ioDispatcher) {
            operationMutex.withLock {
                expirationJob?.cancel()
                expirationJob = null
                clearStateLocked()
                activeIdentity = null
                presentedRequestIds = emptySet()
                acceptedOneTimeRequestIds = emptySet()
                presentedSubscriptionProposalIds = emptySet()
                dismissedSubscriptionPaymentIds = emptySet()
            }
        }
    }

    private suspend fun synchronizeLocked(
        generation: Long,
        expectedIdentity: String?,
        mode: PaykitPaymentRequestRefreshMode = PaykitPaymentRequestRefreshMode.FULL,
        priority: Priority = Priority.Ordered,
    ) {
        val proofVersion = paymentProofVersion()
        val snapshot = fetchRequestSnapshot(expectedIdentity, mode, priority)
        applyRequestSnapshotLocked(snapshot, generation, expectedIdentity, proofVersion)
    }

    private suspend fun fetchRequestSnapshot(
        expectedIdentity: String?,
        mode: PaykitPaymentRequestRefreshMode,
        priority: Priority = Priority.Ordered,
        messagePriority: Priority = Priority.Ordered,
        observationOnly: Boolean = false,
        combineReceiveObservation: Boolean = false,
    ): RequestSnapshot {
        if (mode == PaykitPaymentRequestRefreshMode.FULL) processPendingMessages(priority = messagePriority)
        if (combineReceiveObservation && observationOnly && mode != PaykitPaymentRequestRefreshMode.STORED &&
            priority == Priority.Background && messagePriority == Priority.Background
        ) {
            val observation = paykitSdkService.receiveAndObserveState(
                requireNotNull(expectedIdentity),
                ::logIntakeFailures,
            )
            return RequestSnapshot(
                observation.paymentRequests,
                observation.linkedPeers.filter { it.state == LinkedPeerState.BLOCKED },
            )
        }
        if (mode != PaykitPaymentRequestRefreshMode.STORED) {
            paykitSdkService.receivePrivateMessagesFromLinkedPeers(messagePriority).also(::logIntakeFailures)
        }
        if (observationOnly) {
            val observation = paykitSdkService.observeState(requireNotNull(expectedIdentity), priority)
            return RequestSnapshot(
                observation.paymentRequests,
                observation.linkedPeers.filter { it.state == LinkedPeerState.BLOCKED },
            )
        }
        return RequestSnapshot(
            paykitSdkService.allPaymentRequests(expectedIdentity, priority),
            paykitSdkService.linkedPeers(priority).filter { it.state == LinkedPeerState.BLOCKED },
        )
    }

    private fun paymentProofVersion(): Pair<Long, Long> =
        paymentProofStore.backupStateVersion.value to usdtPayments.paymentRequestStateVersion.value

    private suspend fun applyRequestSnapshotLocked(
        snapshot: RequestSnapshot,
        generation: Long,
        expectedIdentity: String?,
        proofVersion: Pair<Long, Long>,
    ) {
        val now = clock.now()
        val subscriptionNow = subscriptionClock.now()
        val allRecords = snapshot.records
        val contacts = PaykitReceivedPaymentContacts.from(allRecords, Env.network)
        val records = allRecords.filter(::isBitkitPaymentRequest)
        val blockedPeers = snapshot.blockedPeers
        val availableRecords = records.filterNot { record ->
            blockedPeers.any {
                PubkyPublicKeyFormat.matches(it.counterparty, record.counterparty)
            }
        }
        val usdtAttempts = expectedIdentity?.let { usdtPayments.protectedPaymentAttempts(it).getOrThrow() }.orEmpty()
        val locallyCompletedProofKinds = expectedIdentity
            ?.let(paymentProofStore::completedRequestProofKindsAwaitingSubmission)
            .orEmpty() + usdtAttempts.filter { it.proof != null }
            .mapNotNull { it.requestId?.let { id -> id to PaykitPaymentProofKind.Usdt } }.toMap()
        val locallyCompletedRequestIds = locallyCompletedProofKinds.keys
        val locallyInFlightRequestIds = expectedIdentity
            ?.let(paymentProofStore::inFlightRequestIds)
            .orEmpty() + usdtAttempts.mapNotNull { it.requestId }
        val reopenableHardwareProofs = expectedIdentity?.let { identity ->
            paymentProofStore.load().filter { it.isReopenableHardwareReceipt(identity) }
        }.orEmpty()
        val receipts = expectedIdentity?.let { usdtPayments.verifiedReceipts(it).getOrThrow() }.orEmpty()
        val allSubscriptions = records.mapNotNull { it.toPaykitSubscription(verifiedUsdtReceipts = receipts) }
            .map { it.withExpiredLifecycle(subscriptionNow) }
        val blockedSubscriptionIds = allSubscriptions.mapNotNull { subscription ->
            subscription.id.takeIf {
                blockedPeers.any {
                    PubkyPublicKeyFormat.matches(it.counterparty, subscription.counterparty)
                }
            }
        }.toSet()
        val actionableSubscriptions = allSubscriptions.filterNot { it.id in blockedSubscriptionIds }
        val subscriptions = allSubscriptions.filterNot { subscription ->
            subscription.id in blockedSubscriptionIds && (
                subscription.paidPeriods.isEmpty() ||
                    subscription.isProposalVisible(subscriptionNow) ||
                    subscription.runsUntilPaidThrough(subscriptionNow)
                )
        }
        val restoredAcceptances = allSubscriptions
            .filter {
                it.isPayer &&
                    (it.lifecycleState == PaymentRequestLifecycleState.ACTIVE_RECURRING || it.paidPeriods.isNotEmpty())
            }
            .filterNot { it.id in subscriptionAcceptedAt }
            .associate { subscription ->
                val acceptedAt = subscription.paidPeriods.minOfOrNull { it.startsAt }
                    ?: subscription.createdAt
                    ?: now
                subscription.id to acceptedAt
            }
        val updatedSubscriptionAcceptedAt = subscriptionAcceptedAt + restoredAcceptances
        val recurringRequestsBySubscription = actionableSubscriptions.filter { it.isPayer }
            .associateWith { subscription ->
                updatedSubscriptionAcceptedAt[subscription.id]
                    ?.let { subscription.requestsThrough(subscriptionNow, it) }
                    .orEmpty()
            }
        val activeRecurringRequestIds = recurringRequestsBySubscription
            .filterKeys { it.lifecycleState == PaymentRequestLifecycleState.ACTIVE_RECURRING }
            .values
            .flatten()
            .mapTo(mutableSetOf()) { it.id }
        val updatedDismissedPaymentIds = dismissedSubscriptionPaymentIds.intersect(activeRecurringRequestIds)
        val dueRequests = recurringRequestsBySubscription
            .filterKeys { it.lifecycleState == PaymentRequestLifecycleState.ACTIVE_RECURRING }
            .values
            .flatten()
            .filter {
                it.lifecycleState != PaymentRequestLifecycleState.PROOF_SUBMITTED &&
                    !it.isExpired(now) &&
                    it.id !in locallyCompletedRequestIds &&
                    it.id !in locallyInFlightRequestIds &&
                    it.id !in updatedDismissedPaymentIds
            }
        val recurringHistory = allSubscriptions.filter { it.isPayer }.flatMap { subscription ->
            val requests = updatedSubscriptionAcceptedAt[subscription.id]
                ?.let { subscription.requestsThrough(subscriptionNow, it) }
                .orEmpty()
            subscriptionHistory(subscription, requests, now, locallyCompletedProofKinds)
        }
        val oneTimeIncoming = availableRecords.mapNotNull { record ->
            when (val result = record.parseIncomingPaykitPaymentRequest(now)) {
                is PaykitPaymentRequestParseResult.Parsed -> result.request
                is PaykitPaymentRequestParseResult.Rejected -> {
                    if (result.reason.shouldLogIncomingRejection) {
                        diagnostics.logParseRejection(record.counterparty, result.reason)
                    }
                    null
                }
            }
        }.filter {
            isLocallyPayable(it) && it.id !in locallyCompletedRequestIds &&
                (
                    it.id !in locallyInFlightRequestIds || reopenableHardwareProofs.any { proof ->
                        proof.matchesHardwareRetryRequest(it)
                    }
                    )
        }
        val incoming = (dueRequests + oneTimeIncoming)
            .map { it.copy(isPaymentInFlight = it.id in locallyInFlightRequestIds) }
            .sortedBy { it.createdAt }
        val oneTimeHistory = records.mapNotNull { it.toPaykitPaymentRequestHistory(now) }.map { request ->
            val proofKind = locallyCompletedProofKinds[request.id] ?: return@map request
            request.copy(
                lifecycleState = PaymentRequestLifecycleState.PROOF_SUBMITTED,
                paymentProofKind = proofKind,
            )
        }
        val history = (recurringHistory + oneTimeHistory)
            .map {
                it.copy(
                    isPaymentInFlight = it.direction == PaykitPaymentRequestDirection.Incoming &&
                        it.id in locallyInFlightRequestIds,
                )
            }
            .sortedByDescending { it.createdAt }
        if (!isCurrentState(generation, expectedIdentity) || expectedIdentity == null) return
        pruneAcceptedOneTimeRequestIds(records, expectedIdentity, generation)
        if (!isCurrentState(generation, expectedIdentity)) return
        val subscriptionStateChanged =
            subscriptionAcceptedAt != updatedSubscriptionAcceptedAt ||
                dismissedSubscriptionPaymentIds != updatedDismissedPaymentIds
        subscriptionAcceptedAt = updatedSubscriptionAcceptedAt
        dismissedSubscriptionPaymentIds = updatedDismissedPaymentIds
        if (subscriptionStateChanged) persistSubscriptionState(expectedIdentity)
        if (proofVersion != paymentProofVersion()) {
            throw PaykitPaymentRequestError.RequestUnavailable
        }
        rememberUsdtAttempts(proofVersion.second, expectedIdentity, usdtAttempts)
        receivedContacts = ReceivedContactsSnapshot(generation, expectedIdentity, contacts)
        replacePendingRequests(incoming)
        _paymentRequestHistory.update { history }
        _subscriptions.update { subscriptions }
        prunePresentedSubscriptionProposalIds(subscriptions)
        subscriptionNotificationScheduler.synchronize(
            subscriptions = subscriptions,
            acceptedAt = { subscriptionAcceptedAt[it.id] },
            pendingRequestIds = incoming.mapTo(mutableSetOf()) { it.id },
            payerIdentity = expectedIdentity,
            notificationsEnabled = settingsStore.data.first().notificationsGranted,
        )
        prunePresentedRequestIds(incoming)
        scheduleExpirationLocked()
    }

    private fun requestsThroughAcceptance(
        subscription: PaykitSubscription,
        now: Instant,
    ): List<PaykitPaymentRequest> {
        val acceptedAt = subscriptionAcceptedAt[subscription.id] ?: return emptyList()
        return subscription.requestsThrough(now, acceptedAt)
    }

    private fun subscriptionHistory(
        subscription: PaykitSubscription,
        requests: List<PaykitPaymentRequest>,
        now: Instant,
        completedProofKinds: Map<PaykitPaymentRequestId, PaykitPaymentProofKind> = emptyMap(),
    ): List<PaykitPaymentRequest> = requests.mapNotNull { request ->
        when {
            request.lifecycleState == PaymentRequestLifecycleState.PROOF_SUBMITTED -> request
            request.id in completedProofKinds -> request.copy(
                lifecycleState = PaymentRequestLifecycleState.PROOF_SUBMITTED,
                paymentProofKind = completedProofKinds[request.id],
            )
            subscription.lifecycleState == PaymentRequestLifecycleState.ACTIVE_RECURRING &&
                request.isExpired(now) -> request
            else -> null
        }
    }

    private fun isCurrentState(generation: Long, expectedIdentity: String?): Boolean =
        stateGeneration.get() == generation && PubkyPublicKeyFormat.matches(activeIdentity, expectedIdentity)

    private suspend fun targetContext(
        savedPublicKeys: List<String>,
        expectedIdentity: String,
        priority: Priority,
    ): PaykitPaymentRequestTargetContext? {
        val settings = settingsStore.data.first()
        val endpointIdentifiers = acceptedPaymentEndpointIdentifiers(settings)
        if (!settings.sharesPrivatePaykitEndpoints || endpointIdentifiers.isEmpty()) return null
        val savedKeys = savedPublicKeys.mapNotNull(PubkyPublicKeyFormat::normalized).distinct()
        val identityStatus = paykitSdkService.identityStatus(priority)
        if (
            savedKeys.isEmpty() ||
            identityStatus?.capability != PubkyIdentityCapability.PRIVATE_LINK_CAPABLE ||
            !PubkyPublicKeyFormat.matches(identityStatus.publicKey, expectedIdentity)
        ) {
            return null
        }
        val linkedPublicKeys = paykitSdkService.linkedPeers(priority)
            .filter { it.state == LinkedPeerState.LINKED }
            .mapNotNull { PubkyPublicKeyFormat.normalized(it.counterparty) }
            .toSet()

        return PaykitPaymentRequestTargetContext(
            savedPublicKeys = savedKeys,
            linkedPublicKeys = linkedPublicKeys,
        )
    }

    private suspend fun eligibleTargets(
        context: PaykitPaymentRequestTargetContext,
        previousTargets: Map<String, PaykitPaymentRequestTarget> = emptyMap(),
        lane: PaykitReadLane = PaykitReadLane.Interactive,
    ): PaykitPaymentRequestTargetDiscovery {
        var isComplete = true
        val failedPublicKeys = mutableSetOf<String>()
        val linkedKeys = context.savedPublicKeys.filter { it in context.linkedPublicKeys }
        val targets = paymentRequestCapabilities(linkedKeys, lane).mapNotNull { (publicKey, lookup) ->
            val capable = lookup
                .onFailure {
                    Logger.warn(
                        "Failed to inspect payment request support for '${PubkyPublicKeyFormat.redacted(publicKey)}'",
                        it,
                        context = TAG,
                    )
                }
                .getOrNull()
            if (capable == null) {
                isComplete = false
                failedPublicKeys += publicKey
                if (lookup.isSuccess) {
                    Logger.warn(
                        "Timed out inspecting request support for '${PubkyPublicKeyFormat.redacted(publicKey)}'",
                        context = TAG,
                    )
                }
                return@mapNotNull previousTargets[publicKey]
            }
            if (!capable) {
                isComplete = false
                return@mapNotNull null
            }
            PaykitPaymentRequestTarget(publicKey)
        }
        return PaykitPaymentRequestTargetDiscovery(
            targets = targets,
            isComplete = isComplete,
            failedPublicKeys = failedPublicKeys,
        )
    }

    private suspend fun paymentRequestCapabilities(publicKeys: List<String>, lane: PaykitReadLane) = coroutineScope {
        val permits = Semaphore(PAYMENT_REQUEST_DISCOVERY_CONCURRENCY)
        publicKeys.map { publicKey ->
            async {
                permits.withPermit {
                    publicKey to runSuspendCatching { paykitSdkService.canReceivePaymentRequests(publicKey, lane) }
                }
            }
        }.awaitAll()
    }

    fun acceptedPaymentEndpointIdentifiers(settings: SettingsData): List<String> = buildList {
        if (PublicPaykitRepo.isUsdtPaymentOptionEnabled(
                settings,
                usdtRepo.state.value
            )
        ) {
            add(MethodId.UsdtArbitrum.rawValue)
        }
        if (lightningRepo.canReceive() && PublicPaykitRepo.isLightningPaymentOptionEnabled(settings)) {
            add(
                MethodId.Bolt11.rawValue
            )
        }
        if (PublicPaykitRepo.isOnchainPaymentOptionEnabled(settings)) {
            addAll(MethodId.entries.filter { it.isOnchain }.map(MethodId::rawValue))
        }
    }

    private suspend fun isAvailable(): Boolean = activeIdentity != null &&
        PaykitFeatureFlags.isUiEnabled(settingsStore.isPaykitEnabled.first())

    private fun isLocallyPayable(request: PaykitPaymentRequest): Boolean =
        request.billingPeriod != null || request.lifecycleState != PaymentRequestLifecycleState.ACCEPTED ||
            hasLocalAcceptance(request)

    private fun hasLocalAcceptance(request: PaykitPaymentRequest): Boolean =
        activatedGeneration == stateGeneration.get() && request.id in acceptedOneTimeRequestIds

    private fun hasCurrentExecutionContext(request: PaykitPaymentRequest): Boolean {
        if (synchronized(processingLock) {
                PaykitSubscriptionId(request.paymentRequestId, request.counterparty) in processingSubscriptionIds
            }
        ) {
            return false
        }
        if (request.billingPeriod == null) {
            return hasLocalAcceptance(request) && _paymentRequestHistory.value.any {
                it.id == request.id && it.lifecycleState == PaymentRequestLifecycleState.ACCEPTED
            }
        }
        return activatedGeneration == stateGeneration.get() && _subscriptions.value.any {
            it.isPayer && it.lifecycleState == PaymentRequestLifecycleState.ACTIVE_RECURRING &&
                request.belongsTo(it) && request.billingPeriod !in it.paidPeriods
        }
    }

    private suspend fun updateRequest(
        request: PaykitPaymentRequest,
        resultingState: PaymentRequestLifecycleState,
        operation: suspend (PaykitPaymentRequest) -> Unit,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            val isNewAction = synchronized(processingLock) { processingRequestIds.add(request.id) }
            if (!isNewAction) throw PaykitPaymentRequestError.OperationInProgress
            try {
                operationMutex.withLock {
                    if (request.isExpired(clock.now())) {
                        discardExpiredRequestsLocked(handledRequestId = request.id)
                        throw PaykitPaymentRequestError.RequestExpired
                    }
                    val current = _pendingRequests.value.firstOrNull { it.id == request.id }
                        ?: throw PaykitPaymentRequestError.RequestUnavailable

                    if (resultingState in listOf(
                            PaymentRequestLifecycleState.CANCELED,
                            PaymentRequestLifecycleState.REJECTED,
                        ) && activeIdentity?.let { current.id in paymentProofStore.inFlightRequestIds(it) } == true
                    ) {
                        throw PaykitPaymentRequestError.OperationInProgress
                    }
                    actionVersion++
                    operation(current)
                    if (resultingState != PaymentRequestLifecycleState.ACCEPTED) processPendingMessages()
                    val updatedRequest = current.copy(lifecycleState = resultingState)
                    _paymentRequestHistory.update { requests ->
                        listOf(updatedRequest) + requests.filterNot { it.id == current.id }
                    }
                    _pendingRequests.update { requests -> requests.filterNot { it.id == current.id } }
                    if (resultingState in DECLINED_STATES) markPresentedLocked(current.id)
                    discardExpiredRequestsLocked()
                    if (resultingState == PaymentRequestLifecycleState.ACCEPTED) {
                        scheduleAcceptedResponse(current.counterparty)
                    }
                    Unit
                }
            } finally {
                synchronized(processingLock) { processingRequestIds.remove(request.id) }
            }
        }
    }

    private fun scheduleAcceptedResponse(counterparty: String) {
        val identity = activeIdentity ?: return
        val generation = stateGeneration.get()
        repoScope.launch {
            isPaymentSubmissionActive.first { !it }
            if (!isCurrentState(generation, identity)) return@launch
            runSuspendCatching {
                paykitSdkService.processOutboundPrivateMessages(counterparty, Priority.Background, identity)
            }.onFailure { Logger.warn("Failed to deliver accepted Paykit payment request", it, context = TAG) }
        }
    }

    private suspend fun updateSubscription(
        subscription: PaykitSubscription,
        operation: suspend (PaykitSubscription) -> PaymentRequestRecord,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            val isNewAction = synchronized(processingLock) { processingSubscriptionIds.add(subscription.id) }
            if (!isNewAction) throw PaykitPaymentRequestError.OperationInProgress
            try {
                operationMutex.withLock {
                    val current = _subscriptions.value.firstOrNull { it.id == subscription.id }
                        ?: throw PaykitPaymentRequestError.RequestUnavailable
                    actionVersion++
                    val record = operation(current)
                    processPendingMessages()
                    val identity = activeIdentity ?: throw PaykitPaymentRequestError.RequestUnavailable
                    applySubscriptionRecordLocked(record, subscriptionClock.now())
                    synchronizeAfterSubscriptionAction(identity)
                }
            } finally {
                synchronized(processingLock) { processingSubscriptionIds.remove(subscription.id) }
            }
        }.onFailure { Logger.warn("Failed to update Paykit subscription", it, context = TAG) }
    }

    private suspend fun synchronizeAfterSubscriptionAction(identity: String) {
        // This intake can bring an allowance's acceptance with a new request from its contact, so it is held too.
        val releaseCoverage = allowanceRepo.get().beginCoverageUpdate()
        try {
            runSuspendCatching { synchronizeLocked(stateGeneration.get(), identity) }
                .onSuccess { allowanceRepo.get().refresh() }
                .onFailure {
                    Logger.warn(
                        "Failed to refresh Paykit subscriptions after a committed action",
                        it,
                        context = TAG,
                    )
                }
        } finally {
            releaseCoverage()
        }
    }

    private suspend fun applySubscriptionRecordLocked(record: PaymentRequestRecord, now: Instant) {
        val receipts = activeIdentity?.let { usdtPayments.verifiedReceipts(it).getOrThrow() }.orEmpty()
        val subscription = record.toPaykitSubscription(verifiedUsdtReceipts = receipts)
            ?.withExpiredLifecycle(now) ?: return
        _subscriptions.update { subscriptions ->
            subscriptions.filterNot { it.id == subscription.id } + subscription
        }

        if (!subscription.isPayer) {
            prunePresentedSubscriptionProposalIds(_subscriptions.value)
            subscriptionNotificationScheduler.synchronize(
                subscriptions = _subscriptions.value,
                acceptedAt = { subscriptionAcceptedAt[it.id] },
                pendingRequestIds = _pendingRequests.value.mapTo(mutableSetOf()) { it.id },
                payerIdentity = activeIdentity ?: return,
                notificationsEnabled = settingsStore.data.first().notificationsGranted,
            )
            scheduleExpirationLocked()
            return
        }

        val recurringRequests = requestsThroughAcceptance(subscription, now)
        val paymentNow = clock.now()
        val unpaidRequests = if (
            subscription.lifecycleState == PaymentRequestLifecycleState.ACTIVE_RECURRING
        ) {
            recurringRequests.filter {
                it.lifecycleState != PaymentRequestLifecycleState.PROOF_SUBMITTED && !it.isExpired(paymentNow)
            }
        } else {
            emptyList()
        }
        val historyRequests = subscriptionHistory(subscription, recurringRequests, paymentNow)
        val existingPending = _pendingRequests.value.filterNot { it.belongsTo(subscription) }
        _pendingRequests.update {
            (unpaidRequests + existingPending).sortedBy { it.createdAt }
        }
        val existingHistory = _paymentRequestHistory.value.filterNot { it.belongsTo(subscription) }
        _paymentRequestHistory.update {
            (historyRequests + existingHistory).sortedByDescending { it.createdAt }
        }
        prunePresentedSubscriptionProposalIds(_subscriptions.value)
        subscriptionNotificationScheduler.synchronize(
            subscriptions = _subscriptions.value,
            acceptedAt = { subscriptionAcceptedAt[it.id] },
            pendingRequestIds = _pendingRequests.value.mapTo(mutableSetOf()) { it.id },
            payerIdentity = activeIdentity ?: return,
            notificationsEnabled = settingsStore.data.first().notificationsGranted,
        )
        prunePresentedRequestIds(_pendingRequests.value)
        scheduleExpirationLocked()
    }

    private suspend fun processPendingMessages(
        counterparty: String? = null,
        priority: Priority = Priority.Ordered,
    ): List<OutboundPrivateCounterpartySendReport> =
        runSuspendCatching {
            if (counterparty == null) {
                paykitSdkService.processPendingPrivateMessages(priority)
            } else {
                listOf(
                    OutboundPrivateCounterpartySendReport(
                        counterparty = counterparty,
                        report = paykitSdkService.processOutboundPrivateMessages(counterparty, Priority.Interactive),
                        error = null,
                    ),
                )
            }
        }
            .onSuccess(::logOutboundFailures)
            .onFailure {
                if (it == PaykitPaymentRequestError.OperationInProgress) throw it
                Logger.warn("Failed to deliver pending Paykit private messages", it, context = TAG)
            }
            .getOrDefault(emptyList())

    private fun logOutboundFailures(reports: List<OutboundPrivateCounterpartySendReport>) {
        reports.forEach { report ->
            report.error?.let {
                Logger.warn(
                    "Failed to deliver Paykit private messages to " +
                        "'${PubkyPublicKeyFormat.redacted(report.counterparty)}': '${it.redactedContext()}'",
                    context = TAG,
                )
            }
            report.report?.failed.orEmpty().forEach {
                Logger.warn(
                    "Failed to deliver Paykit private message '${it.outboundMessageId}' to " +
                        "'${PubkyPublicKeyFormat.redacted(report.counterparty)}': '${it.error.redactedContext()}'",
                    context = TAG,
                )
            }
        }
    }

    private fun logIntakeFailures(reports: List<PrivateStreamCounterpartyIntakeReport>) {
        reports.forEach {
            val error = it.error ?: return@forEach
            Logger.warn(
                "Failed to receive Paykit private messages from '${PubkyPublicKeyFormat.redacted(it.counterparty)}': " +
                    "'${error.redactedContext()}'",
                context = TAG,
            )
        }
    }

    private fun replacePendingRequests(incoming: List<PaykitPaymentRequest>) {
        // Parsing already dropped expired proposals; report only those, not ones the snapshot keeps.
        val keptIds = incoming.mapTo(mutableSetOf()) { it.id }
        val expired = expiredProposals(clock.now()).filterNot { it.id in keptIds }
        _pendingRequests.update { incoming }
        if (expired.isNotEmpty()) _expiredProposals.tryEmit(expired)
    }

    private fun expiredProposals(now: Instant, handledRequestId: PaykitPaymentRequestId? = null) =
        _pendingRequests.value.filter {
            it.id != handledRequestId && it.direction == PaykitPaymentRequestDirection.Incoming &&
                it.billingPeriod == null && !it.isPaymentInFlight &&
                it.lifecycleState == PaymentRequestLifecycleState.PROPOSED && it.isExpired(now)
        }

    private suspend fun discardExpiredRequestsLocked(handledRequestId: PaykitPaymentRequestId? = null) {
        val now = clock.now()
        val subscriptionNow = subscriptionClock.now()
        val expiredProposals = expiredProposals(now, handledRequestId)
        val expiredPeriods = _pendingRequests.value.filter { it.billingPeriod != null && it.isExpired(now) }
        _paymentRequestHistory.update { requests ->
            (requests + expiredPeriods)
                .distinctBy { it.id }
                .withExpiredLifecycle(now)
                .sortedByDescending { it.createdAt }
        }
        _pendingRequests.update { requests -> requests.filterNot { it.isExpired(now) } }
        if (expiredProposals.isNotEmpty()) _expiredProposals.tryEmit(expiredProposals)
        _subscriptions.update { subscriptions -> subscriptions.map { it.withExpiredLifecycle(subscriptionNow) } }
        prunePresentedRequestIds(_pendingRequests.value)
        prunePresentedSubscriptionProposalIds(_subscriptions.value)
        scheduleExpirationLocked()
    }

    private suspend fun pruneAcceptedOneTimeRequestIds(
        records: List<PaymentRequestRecord>,
        identity: String,
        generation: Long,
    ) {
        val finishedIds = records.filter {
            it.localRole == PaymentRequestLocalRole.PAYER && it.terms?.recurrence == null &&
                it.state in setOf(
                    PaymentRequestLifecycleState.PROOF_SUBMITTED,
                    PaymentRequestLifecycleState.CANCELED,
                    PaymentRequestLifecycleState.REJECTED,
                )
        }.mapTo(mutableSetOf()) { PaykitPaymentRequestId(it.paymentRequestId, it.counterparty) }
            .intersect(acceptedOneTimeRequestIds)
        if (finishedIds.isEmpty()) return
        runSuspendCatching { presentationStore.removeAcceptedOneTimeIds(identity, finishedIds) }
            .onSuccess { if (isCurrentState(generation, identity)) acceptedOneTimeRequestIds = it }
            .onFailure { Logger.warn("Failed to prune accepted Paykit payment requests", it, context = TAG) }
    }

    private suspend fun markPresentedLocked(id: PaykitPaymentRequestId) {
        if (id in presentedRequestIds) return
        presentedRequestIds = presentedRequestIds + id
        val identity = activeIdentity ?: return
        runSuspendCatching { presentationStore.save(identity, presentedRequestIds) }
            .onFailure { Logger.warn("Failed to persist surfaced Paykit payment requests", it, context = TAG) }
    }

    // A request the user declined stays marked while the SDK still lists it,
    // so it never pops up again if a later read reports it as proposed.
    private suspend fun prunePresentedRequestIds(requests: List<PaykitPaymentRequest>) {
        val declinedIds = _paymentRequestHistory.value
            .filter { it.direction == PaykitPaymentRequestDirection.Incoming && it.lifecycleState in DECLINED_STATES }
            .map { it.id }
        val requestIds = requests.mapTo(mutableSetOf()) { it.id } + declinedIds
        val prunedIds = presentedRequestIds.intersect(requestIds)
        if (prunedIds == presentedRequestIds) return
        presentedRequestIds = prunedIds
        val identity = activeIdentity ?: return
        runSuspendCatching { presentationStore.save(identity, prunedIds) }
            .onFailure { Logger.warn("Failed to persist surfaced Paykit payment requests", it, context = TAG) }
    }

    private suspend fun prunePresentedSubscriptionProposalIds(subscriptions: List<PaykitSubscription>) {
        val proposalIds = subscriptions
            .filter { it.isPayer && it.isProposalVisible(subscriptionClock.now()) }
            .mapTo(mutableSetOf()) { it.id }
        val prunedIds = presentedSubscriptionProposalIds.intersect(proposalIds)
        if (prunedIds == presentedSubscriptionProposalIds) return
        presentedSubscriptionProposalIds = prunedIds
        val identity = activeIdentity ?: return
        persistSubscriptionState(identity)
    }

    private fun currentSubscriptionState() = PaykitSubscriptionPresentationState(
        acceptedAt = subscriptionAcceptedAt,
        presentedProposalIds = presentedSubscriptionProposalIds,
        dismissedPaymentIds = dismissedSubscriptionPaymentIds,
    )

    private suspend fun persistSubscriptionState(identity: String) {
        runSuspendCatching { presentationStore.saveSubscriptionState(identity, currentSubscriptionState()) }
            .onFailure { Logger.warn("Failed to persist Paykit subscription state", it, context = TAG) }
    }

    private fun clearStateLocked() {
        completedRefreshGeneration = -1L
        receivedContacts = null
        expirationJob?.cancel()
        expirationJob = null
        _pendingRequests.update { emptyList() }
        _paymentRequestHistory.update { emptyList() }
        _subscriptions.update { emptyList() }
        _eligibleTargets.update { emptyList() }
        _eligibleTargetsStatus.update { PaykitPaymentRequestTargetsStatus.Loading }
        cachedTargetContext = null
        targetWriteTickets.clear()
        subscriptionNotificationScheduler.cancel()
    }

    private fun scheduleExpirationLocked() {
        expirationJob?.cancel()
        expirationJob = null

        val now = clock.now()
        val subscriptionNow = subscriptionClock.now()
        val requestDelays = (_pendingRequests.value + _paymentRequestHistory.value)
            .filter { it.lifecycleState == PaymentRequestLifecycleState.PROPOSED }
            .mapNotNull { it.expiresAt }
            .map { it - now }
        val paymentDeadlineDelays = _pendingRequests.value
            .mapNotNull { it.paymentDeadlineAt }
            .map { it - now + 1.nanoseconds }
        // Subscription dates run on the subscription clock, which the offset can move ahead of real time.
        val subscriptionDelays = _subscriptions.value
            .filter {
                it.lifecycleState == PaymentRequestLifecycleState.PROPOSED ||
                    it.lifecycleState == PaymentRequestLifecycleState.ACTIVE_RECURRING
            }
            .flatMap { listOfNotNull(it.proposalExpiresAt, it.recurrence.endsAt) }
            .filter { it > subscriptionNow }
            .map { it - subscriptionNow }
        val delayDuration = (requestDelays + paymentDeadlineDelays + subscriptionDelays)
            .minOrNull()?.coerceAtLeast(Duration.ZERO)
            ?: return
        expirationJob = repoScope.launch {
            delay(delayDuration)
            operationMutex.withLock {
                expirationJob = null
                discardExpiredRequestsLocked()
            }
        }
    }
}

private fun List<PaykitPaymentRequest>.withExpiredLifecycle(now: Instant): List<PaykitPaymentRequest> = map { request ->
    if (request.isProposalExpired(now)) {
        request.copy(lifecycleState = PaymentRequestLifecycleState.PROPOSAL_EXPIRED)
    } else {
        request
    }
}

private val bitcoinAmountPattern = Regex("(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)")

internal fun PaymentRequestRecord.parseIncomingPaykitPaymentRequest(
    now: Instant,
): PaykitPaymentRequestParseResult = parsePaykitPaymentRequest(
    expectedRole = PaymentRequestLocalRole.PAYER,
    now = now,
    requiresActionableRequest = true,
)

internal fun PaymentRequestRecord.toPaykitPaymentRequest(
    expectedRole: PaymentRequestLocalRole,
    now: Instant,
    requiresActionableRequest: Boolean = true,
    network: Network = Env.network,
): PaykitPaymentRequest? = when (
    val result = parsePaykitPaymentRequest(expectedRole, now, requiresActionableRequest, network)
) {
    is PaykitPaymentRequestParseResult.Parsed -> result.request
    is PaykitPaymentRequestParseResult.Rejected -> null
}

@Suppress("CyclomaticComplexMethod")
private fun PaymentRequestRecord.parsePaykitPaymentRequest(
    expectedRole: PaymentRequestLocalRole,
    now: Instant,
    requiresActionableRequest: Boolean = true,
    network: Network = Env.network,
): PaykitPaymentRequestParseResult {
    val role = localRole
        ?: return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.MissingLocalRole)
    if (role != expectedRole) {
        return PaykitPaymentRequestParseResult.Rejected(
            if (expectedRole == PaymentRequestLocalRole.PAYER && role == PaymentRequestLocalRole.PAYEE) {
                PaykitPaymentRequest.ParseFailure.OutgoingRequest
            } else {
                PaykitPaymentRequest.ParseFailure.UnsupportedLocalRole
            },
        )
    }
    if (
        requiresActionableRequest &&
        state != PaymentRequestLifecycleState.PROPOSED &&
        state != PaymentRequestLifecycleState.ACCEPTED
    ) {
        return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.NonActionableState)
    }
    if (state == PaymentRequestLifecycleState.ACTIVE_RECURRING) {
        return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.RecurringRequest)
    }
    val requestTerms = terms
        ?: return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.MissingTerms)
    if (requestTerms.recurrence != null) {
        return PaykitPaymentRequestParseResult.Rejected(
            if (toPaykitSubscription() != null) {
                PaykitPaymentRequest.ParseFailure.RecurringRequest
            } else {
                PaykitPaymentRequest.ParseFailure.UnsupportedRecurrence
            },
        )
    }
    val paymentDeadlineAt = (requestTerms.paymentDeadline as? PaymentDeadline.At)?.timestamp
        ?.takeIf { it.endsWith('Z') }
        ?.let { runCatching { Instant.parse(it) }.getOrNull() }
    if (requiresActionableRequest && requestTerms.paymentDeadline != null && paymentDeadlineAt == null) {
        return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.UnsupportedPaymentDeadline)
    }
    if (requiresActionableRequest && paymentDeadlineAt?.let { now > it } == true) {
        return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.Expired)
    }
    val supportedEndpoints = PaykitIssuerInterop.supportedEndpointIdentifiers(
        requestTerms.acceptedPaymentEndpointIdentifiers,
        network,
    )
    val asset = PaykitAsset.entries.firstOrNull { it.code == requestTerms.amount.asset }
    val bitcoinPayment = if (asset == null) {
        PaykitBitcoinRequestPricing.bitcoinPayment(requestTerms, supportedEndpoints.filter { it.startsWith("btc-") })
            ?: return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.UnsupportedAsset)
    } else {
        null
    }
    val amount = bitcoinPayment?.let { PaykitAmount(PaykitAsset.BTC, it.amountSats) }
        ?: runCatching { PaykitAmount.parse(requireNotNull(asset), requestTerms.amount.value) }.getOrNull()
        ?: return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.InvalidAmount)
    if (amount.asset == PaykitAsset.BTC && amount.atomic > ULong.MAX_VALUE / 1000uL) {
        return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.AmountOutOfRange)
    }
    val endpoints = bitcoinPayment?.endpointIdentifiers ?: supportedEndpoints
    if (requiresActionableRequest && endpoints.isEmpty()) {
        return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.NoSupportedEndpoint)
    }

    val expiresAt = requestTerms.proposalExpiresAt?.let {
        runCatching { Instant.parse(it) }.getOrNull()
            ?: return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.InvalidExpiration)
    }
    val isExpiredProposal = state == PaymentRequestLifecycleState.PROPOSED && expiresAt?.let { it <= now } == true
    if (requiresActionableRequest && isExpiredProposal) {
        return PaykitPaymentRequestParseResult.Rejected(PaykitPaymentRequest.ParseFailure.Expired)
    }

    val parsedTerms = ParsedPaykitPaymentRequestTerms(
        requestTerms,
        amount,
        endpoints,
        expiresAt,
        paymentDeadlineAt,
        bitcoinPayment != null,
    )
    return PaykitPaymentRequestParseResult.Parsed(toPaykitPaymentRequest(expectedRole, parsedTerms, now))
}

private fun PaymentRequestRecord.toPaykitPaymentRequest(
    expectedRole: PaymentRequestLocalRole,
    parsedTerms: ParsedPaykitPaymentRequestTerms,
    now: Instant,
) = PaykitPaymentRequest(
    paymentRequestId = paymentRequestId,
    proposalStreamItemId = proposalStreamItemId,
    counterparty = counterparty,
    amount = parsedTerms.amount,
    paymentReference = parsedTerms.terms.paymentReference.exportText(),
    pricing = PaykitRequestPricing(
        parsedTerms.terms.conversion.takeUnless { parsedTerms.convertedToBitcoin },
        parsedTerms.terms.paymentDeadline,
        conversionQuotes,
    ),
    note = parsedTerms.terms.metadata.note(),
    createdAt = lastEventAt?.let { runCatching { Instant.parse(it) }.getOrNull() },
    expiresAt = parsedTerms.expiresAt,
    paymentDeadlineAt = parsedTerms.paymentDeadlineAt,
    acceptedPaymentEndpointIdentifiers = parsedTerms.endpoints,
    deliveryStatus = if (expectedRole == PaymentRequestLocalRole.PAYEE) {
        if (proposalOutboundStatus == OutboundPrivateMessageStatus.SENT) {
            PaykitPaymentRequestDeliveryStatus.Sent
        } else {
            PaykitPaymentRequestDeliveryStatus.Queued
        }
    } else {
        null
    },
    direction = if (expectedRole == PaymentRequestLocalRole.PAYER) {
        PaykitPaymentRequestDirection.Incoming
    } else {
        PaykitPaymentRequestDirection.Outgoing
    },
    lifecycleState = if (
        state == PaymentRequestLifecycleState.PROPOSED && parsedTerms.expiresAt?.let { it <= now } == true
    ) {
        PaymentRequestLifecycleState.PROPOSAL_EXPIRED
    } else {
        state
    },
    paymentProofEventId = paymentProofs.lastOrNull()?.eventId,
    paymentProofKind = paymentProofs.lastOrNull()?.let {
        PaykitPaymentProofKind.fromPaymentEndpointIdentifier(it.paymentEndpointIdentifier)
    },
    isMerchantRequest = expectedRole == PaymentRequestLocalRole.PAYER && proposalAppId == PAYKIT_SERVER_APP_ID,
)

/** The app id a Paykit server stamps on requests it creates for merchants. */
private const val PAYKIT_SERVER_APP_ID = "paykit-server"

internal fun PaymentRequestRecord.toPaykitPaymentRequestHistory(now: Instant): PaykitPaymentRequest? {
    val role = localRole ?: return null
    if (role == PaymentRequestLocalRole.UNKNOWN) return null
    return when (val result = parsePaykitPaymentRequest(role, now, requiresActionableRequest = false)) {
        is PaykitPaymentRequestParseResult.Parsed -> result.request
        is PaykitPaymentRequestParseResult.Rejected -> null
    }
}

private fun PaymentRequestRecord.toCreatedPaykitPaymentRequest(
    draft: PaykitPaymentRequestDraft,
    target: PaykitPaymentRequestTarget,
    endpointIdentifiers: List<String>,
    createdAt: Instant,
    wasSent: Boolean,
): PaykitPaymentRequest {
    return PaykitPaymentRequest(
        paymentRequestId = paymentRequestId,
        counterparty = target.publicKey,
        amount = draft.amount,
        paymentReference = terms?.paymentReference?.exportText().orEmpty(),
        pricing = PaykitRequestPricing(terms?.conversion, terms?.paymentDeadline, conversionQuotes),
        paymentDeadlineAt = PaykitRequestPricing(deadline = terms?.paymentDeadline).paymentDeadline(null),
        note = draft.note.takeIf(String::isNotBlank),
        createdAt = lastEventAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: createdAt,
        expiresAt = draft.expiresAt,
        acceptedPaymentEndpointIdentifiers = endpointIdentifiers,
        deliveryStatus = if (wasSent) {
            PaykitPaymentRequestDeliveryStatus.Sent
        } else {
            PaykitPaymentRequestDeliveryStatus.Queued
        },
        direction = PaykitPaymentRequestDirection.Outgoing,
        lifecycleState = PaymentRequestLifecycleState.PROPOSED,
    )
}

internal fun PrivateJsonObject.note(): String? = runCatching {
    Json.parseToJsonElement(exportText())
        .jsonObject["note"]
        ?.jsonPrimitive
        ?.contentOrNull
        ?.trim()
        ?.takeIf(String::isNotEmpty)
}.getOrNull()

internal fun String.toPaykitSats(): ULong? {
    if (!bitcoinAmountPattern.matches(this)) return null
    return runCatching {
        BigDecimal(this).movePointRight(8).toBigIntegerExact().toString().toULong()
    }.getOrNull()?.takeIf { it > 0uL }
}
