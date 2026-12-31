package to.bitkit.repositories

import com.synonym.bitkitcore.PaymentState
import com.synonym.paykit.AccountingAmount
import com.synonym.paykit.AccountingBillingPeriod
import com.synonym.paykit.AllowanceAccountingBlock
import com.synonym.paykit.AllowanceAccountingHistory
import com.synonym.paykit.AllowanceAccountingReconciliation
import com.synonym.paykit.AllowanceAccountingState
import com.synonym.paykit.AllowanceAssociationRecord
import com.synonym.paykit.AllowanceLifecycleState
import com.synonym.paykit.AllowanceSelectionInput
import com.synonym.paykit.PaymentAttemptDecision
import com.synonym.paykit.PaymentAttemptRecord
import com.synonym.paykit.PaymentDisposition
import com.synonym.paykit.PaymentExecutionChecks
import com.synonym.paykit.PaymentExecutionMode
import com.synonym.paykit.PaymentExecutionStatus
import com.synonym.paykit.PaymentOccurrence
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentOutcomeReport
import com.synonym.paykit.PaymentRequestLifecycleState
import com.synonym.paykit.PaymentRequestScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.data.CacheStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.safe
import to.bitkit.onchain.redacted
import to.bitkit.repositories.PaykitAllowanceLocalState.JournalEntry
import to.bitkit.repositories.PaykitAllowanceLocalState.Stage
import to.bitkit.services.PaykitSdkService
import to.bitkit.utils.Logger
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** The side effects of paying one request, kept apart so the admission logic is testable without a node. */
@Singleton
@Suppress("TooManyFunctions")
class PaykitAllowancePayer @Inject constructor(
    private val privatePaykitRepo: PrivatePaykitRepo,
    private val paymentProofRepo: PaykitPaymentProofRepo,
    private val lightningRepo: LightningRepo,
    private val paymentRequestRepo: PaykitPaymentRequestRepo,
    private val cacheStore: CacheStore,
    private val backupRepo: Provider<BackupRepo>,
    private val clock: Clock,
) {
    private companion object {
        const val TAG = "PaykitAllowancePayer"
    }

    suspend fun resolve(
        request: PaykitPaymentRequest,
        eligibleIdentifiers: List<String>,
    ): Result<PrivatePaykitAllowancePayment?> = privatePaykitRepo.resolveAllowancePayment(request, eligibleIdentifiers)

    /** Whether Spark can send [amountSats] now. */
    fun canPay(amountSats: ULong): Boolean = lightningRepo.canSend(amountSats)

    suspend fun consumePaymentList(
        publicKey: String,
        context: PrivatePaykitPaymentContext,
        attemptId: String,
    ): Result<Unit> = privatePaykitRepo.consumePrivatePaymentList(publicKey, context, owner = attemptId)

    /** Gives back a payment list the attempt consumed, so the request's manual fallback can still use it. */
    suspend fun releasePaymentList(
        publicKey: String,
        context: PrivatePaykitPaymentContext,
        attemptId: String,
    ): Result<Unit> = privatePaykitRepo.releasePrivatePaymentList(publicKey, context, owner = attemptId)

    /** Accepts through [accept] with this install as the request's owner, so a failed payment stays payable here. */
    suspend fun <T> acceptOnThisInstall(request: PaykitPaymentRequest, accept: suspend () -> T): Result<T> =
        paymentRequestRepo.acceptOnThisInstall(request, accept)

    suspend fun prepareProof(
        request: PaykitPaymentRequest,
        paymentEndpointIdentifier: String,
        paymentAppId: String,
        allowanceId: String?,
    ): Result<Unit> {
        val kind = PaykitPaymentProofKind.fromPaymentEndpointIdentifier(paymentEndpointIdentifier)
            ?: return Result.failure(PaykitPaymentRequestError.RequestUnavailable)
        return paymentProofRepo.prepare(
            request,
            paymentEndpointIdentifier,
            paymentAppId,
            kind,
            allowanceId = allowanceId
        )
    }

    suspend fun associateLightningPayment(
        request: PaykitPaymentRequest,
        paymentHash: String,
        paymentEndpointIdentifier: String,
        paymentAppId: String,
    ): Result<Unit> =
        paymentProofRepo.associateLightningPayment(request, paymentHash, paymentEndpointIdentifier, paymentAppId)

    /** Pays [bolt11], checking again right before submission that [request]'s contact is not blocked. */
    suspend fun payLightning(
        request: PaykitPaymentRequest,
        bolt11: String,
        sats: ULong?,
        paymentDeadlineAt: Instant?,
        maxTotalRoutingFeeMsat: ULong,
    ): Result<String> = lightningRepo.payInvoiceRecheckedAtSubmission(
        bolt11,
        sats,
        paymentDeadlineAt,
        maxTotalRoutingFeeMsat,
    ) { paymentRequestRepo.ensureAutomaticPaymentAllowed(request).isSuccess }

    /** Clears the proof when [error] proves the payment never left; returns whether it did. */
    suspend fun failLightningPayment(
        paymentHash: String,
        error: Throwable,
        requestId: PaykitPaymentRequestId,
    ): Boolean = paymentProofRepo.failLightningPayment(paymentHash, error, requestId)

    /** Whether [error] proves the payment never left. */
    fun submissionSentNothing(error: Throwable): Boolean = paymentProofRepo.submissionSentNothing(error)

    suspend fun discardLightningProof(paymentHash: String, requestId: PaykitPaymentRequestId) =
        paymentProofRepo.failLightningPayment(paymentHash, requestId)

    suspend fun cancelProofPreparation(request: PaykitPaymentRequest) = paymentProofRepo.cancelPreparation(request)

    /**
     * SUCCEEDED once the wallet holds positive evidence that [txid] paid [requestId], else null: a refused or unknown
     * broadcast stays unresolved until the wallet's recovery of the send attempt settles it.
     */
    suspend fun onchainPaymentOutcome(requestId: PaykitPaymentRequestId, txid: String): PaymentOutcome? {
        val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
        val isAttemptAccepted = attempt != null && attempt.requestId == requestId && attempt.hasPositiveEvidence &&
            (attempt.txid.equals(txid, ignoreCase = true) || txid.lowercase() in attempt.candidateTxids)
        if (isAttemptAccepted) return PaymentOutcome.SUCCEEDED
        val hasProof = runSuspendCatching {
            paymentProofRepo.hasVerifiedOnchainProof(
                requestId,
                txid
            )
        }.getOrDefault(false)
        return PaymentOutcome.SUCCEEDED.takeIf { hasProof }
    }

    /** True once the stored payments and Spark's are complete: Spark can list its own, and no restore runs. */
    suspend fun canListLightningPayments(): Boolean = runSuspendCatching {
        lightningRepo.canListSparkPayments() && !backupRepo.get().restoreInProgress.first()
    }.getOrDefault(false)

    /** Keeps when this version first ran, before it makes a payment. See [isUnknownSendUnsent]. */
    suspend fun markFirstStart() {
        runSuspendCatching {
            if (cacheStore.data.first().sparkOnlySince == null) {
                cacheStore.update { it.copy(sparkOnlySince = it.sparkOnlySince ?: clock.now().epochSeconds) }
            }
        }.onFailure { Logger.warn("Failed to save the first start of this version", it, context = TAG) }
    }

    /**
     * Whether a send started at [startedAt] that nothing knows was never made, so its request can be paid again. When
     * it would not be on record, the payee's next invoice would pay it once more.
     */
    suspend fun isUnknownSendUnsent(startedAt: Instant): Boolean =
        runSuspendCatching { cacheStore.data.first().recordsSends(startedAt.epochSeconds) }.getOrDefault(false)

    /**
     * The state of an outbound payment, null when nothing knows it. Pending while Spark cannot list its payments, so
     * a send is never read as never sent.
     */
    suspend fun lightningPaymentState(paymentHash: String): PaymentState? =
        runSuspendCatching { lightningRepo.lightningSend(paymentHash).state }.getOrDefault(PaymentState.PENDING)
}

/**
 * Runs Allowance admission for incoming requests through the SDK: evaluate, capacity preflight, automatic
 * Acceptance, reserve, begin, pay, record the outcome. Every attempt is journaled before its handoff, so a restart
 * resolves it from the node instead of paying again.
 */
@Singleton
@Suppress("TooManyFunctions")
class PaykitAllowanceExecutor @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val paykitSdkService: PaykitSdkService,
    private val store: PaykitAllowanceStore,
    private val payer: PaykitAllowancePayer,
    private val openPayments: OnchainOpenPaymentsRepo,
    private val clock: Clock,
) {
    companion object {
        private const val TAG = "PaykitAllowanceExecutor"
        private const val MAX_JOURNAL_ENTRIES = 200

        /** 1% of each paid sat (1 000 msat) may go to routing fees on an automatic payment. */
        private const val MAX_ROUTING_FEE_MSAT_PER_SAT = 10uL
        private val SETTLEABLE_STAGES = setOf(Stage.SUBMITTED, Stage.SENDING, Stage.SENT, Stage.UNKNOWN)
        private val SENT_STAGES = SETTLEABLE_STAGES + Stage.SUCCEEDED

        /** Spends kept for the monthly limit: two of the longest windows. */
        private val SPEND_RETENTION = 62.days
        private val ENDED_STATES = setOf(AllowanceLifecycleState.ENDED, AllowanceLifecycleState.REJECTED)
    }

    private var accountingAmount: (String, String) -> AccountingAmount = ::AccountingAmount
    private val stateMutex = Mutex()
    private val settleMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /** Held from an automatic payment's ended check to its handoff, and from saving an End to the SDK's End. */
    private val handoffMutex = Mutex()
    private val _inFlightRequestIds = MutableStateFlow<Set<PaykitPaymentRequestId>>(emptySet())

    /** Requests an automatic payment is handling now, from its first check until it is handed to the node. */
    val inFlightRequestIds: StateFlow<Set<PaykitPaymentRequestId>> = _inFlightRequestIds.asStateFlow()
    private val liveAttemptIds = ConcurrentHashMap.newKeySet<String>()

    /** Live manual Lightning attempts whose send could not be saved: the journal calls them never sent. */
    private val unsavedSendIds = ConcurrentHashMap.newKeySet<String>()

    /** Held from a reservation until its attempt is in [liveAttemptIds], so [attemptsView] never misses one. */
    private val admissionMutex = Mutex()

    /** Requests whose live attempt already sent its acceptance on failure, so autoPay does not send it again. */
    private val acceptanceSentRequestIds = ConcurrentHashMap.newKeySet<PaykitPaymentRequestId>()
    private val _events = MutableSharedFlow<PaykitAllowanceEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<PaykitAllowanceEvent> = _events.asSharedFlow()
    private val _spendBackups = Channel<Unit>(Channel.CONFLATED)

    /** Fires when an automatic payment is about to leave the wallet. Conflated, so a busy collector never loses one. */
    val spendBackups: Flow<Unit> = _spendBackups.receiveAsFlow()

    @Volatile
    var activeIdentity: String? = null
        private set

    internal constructor(
        ioDispatcher: CoroutineDispatcher,
        paykitSdkService: PaykitSdkService,
        store: PaykitAllowanceStore,
        payer: PaykitAllowancePayer,
        openPayments: OnchainOpenPaymentsRepo,
        clock: Clock,
        accountingAmount: (String, String) -> AccountingAmount,
    ) : this(ioDispatcher, paykitSdkService, store, payer, openPayments, clock) {
        this.accountingAmount = accountingAmount
    }

    /** False while allowances are off: no new automatic payment starts, but sent ones still settle. */
    @Volatile
    private var isAdmitting = true

    fun activate(identity: String?) {
        activeIdentity = identity
        isAdmitting = true
    }

    fun stopAdmitting() = run { isAdmitting = false }

    /** Stops new automatic payments for [identity] and settles the ones already sent, or left open by a kill. */
    suspend fun pause(identity: String) {
        stopAdmitting()
        if (activeIdentity == identity) return
        activeIdentity = identity
        recover(identity)
    }

    private fun admits(activation: String?) = isAdmitting && activeIdentity == activation

    // region Local state

    fun localState(identity: String): PaykitAllowanceLocalState = store.load(identity)

    suspend fun updateLocalState(
        identity: String,
        change: (PaykitAllowanceLocalState) -> PaykitAllowanceLocalState,
    ): PaykitAllowanceLocalState = stateMutex.withLock {
        val updated = change(localState(identity))
        runSuspendCatching { store.save(identity, updated) }
            .onFailure { Logger.warn("Failed to save Paykit allowance state: ${redacted(it)}", context = TAG) }
        updated
    }

    /** Like [updateLocalState], but a failed save throws instead of being logged. */
    suspend fun updateLocalStateDurably(
        identity: String,
        change: (PaykitAllowanceLocalState) -> PaykitAllowanceLocalState,
    ): PaykitAllowanceLocalState = stateMutex.withLock {
        change(localState(identity)).also { store.save(identity, it) }
    }

    private fun startHandling(requestId: PaykitPaymentRequestId): Boolean {
        var started = false
        _inFlightRequestIds.update { ids ->
            started = requestId !in ids
            if (started) ids + requestId else ids
        }
        return started
    }

    fun isHandling(requestId: PaykitPaymentRequestId): Boolean = requestId in _inFlightRequestIds.value

    /**
     * Trusted time for eligibility: the real clock, never earlier than the last value given to the SDK, because the
     * SDK refuses a watermark that moves backwards.
     */
    suspend fun trustedTime(identity: String): String {
        var millis = clock.now().toEpochMilliseconds()
        updateLocalState(identity) { state ->
            state.lastTrustedTimeMillis?.let { millis = maxOf(millis, it) }
            state.copy(lastTrustedTimeMillis = millis)
        }
        return PaykitAllowanceTime.format(Instant.fromEpochMilliseconds(millis))
    }

    /**
     * Whether [paymentHash] is an automatic Allowance payment, so no foreground send flow should claim it. The newest
     * entry for the hash decides: a manual retry of a failed automatic invoice is journaled later and is the user's.
     */
    fun isAutomaticPayment(paymentHash: String): Boolean {
        val identity = activeIdentity ?: return false
        return localState(identity).journal
            .lastOrNull { it.paymentHash.equals(paymentHash, ignoreCase = true) }
            ?.isAutomatic == true
    }

    fun succeededAutomaticPayments(identity: String): List<JournalEntry> =
        localState(identity).journal.filter { it.isAutomatic && it.stage == Stage.SUCCEEDED }

    /** Remembers every ended or declined allowance in [allowances], so it never pays automatically again. */
    suspend fun rememberEndedAllowances(identity: String, allowances: List<PaykitAllowance>) {
        val ended = allowances
            .filter { it.lifecycleState in ENDED_STATES }
            .map { it.key }
            .toSet()
        if (ended.isEmpty() || localState(identity).endedAllowanceIds.containsAll(ended)) return
        updateLocalState(identity) { it.copy(endedAllowanceIds = it.endedAllowanceIds + ended) }
    }

    /**
     * Like [rememberEndedAllowances], then [send] hands the End to the SDK, while no automatic payment sits between its
     * ended check and its handoff. A failed save throws, so the End is not sent.
     */
    suspend fun rememberEnding(identity: String, allowances: List<PaykitAllowance>, send: suspend () -> Unit) {
        handoffMutex.withLock {
            updateLocalStateDurably(identity) { state ->
                state.copy(endedAllowanceIds = state.endedAllowanceIds + allowances.map { it.key })
            }
            send()
        }
    }

    /**
     * False when [ledger] is older than one this wallet has read, or missing after one was read; otherwise raises the
     * floor to it. A floor that cannot be saved throws, so nothing acts on that ledger.
     */
    private suspend fun acceptsLedger(ledger: AllowanceAccountingState?, identity: String): Boolean {
        val floor = localState(identity).ledgerRevisionFloor
        if (ledger == null) return floor == null
        if (floor != null && ledger.revision <= floor) return ledger.revision == floor
        updateLocalStateDurably(identity) { state ->
            state.copy(ledgerRevisionFloor = maxOf(state.ledgerRevisionFloor ?: 0uL, ledger.revision))
        }
        return true
    }

    /** True while the ledger read is older than one this wallet has read, which keeps automatic payments paused. */
    suspend fun isLedgerBehind(identity: String): Boolean = withContext(ioDispatcher) {
        runSuspendCatching { isLedgerBehindOrThrow(identity) }.getOrDefault(false)
    }

    /** Like [isLedgerBehind], but a ledger that cannot be read throws instead of counting as current. */
    suspend fun isLedgerBehindOrThrow(identity: String): Boolean = withContext(ioDispatcher) {
        val floor = localState(identity).ledgerRevisionFloor ?: return@withContext false
        val ledger = paykitSdkService.allowanceAccountingState()
        ledger == null || ledger.revision < floor
    }

    /**
     * Takes the ledger read now as current, so automatic payments resume from it. This wallet's own spends, paid
     * requests and ended allowances still apply, so the limits it already used stay used.
     */
    suspend fun acceptCurrentLedger(identity: String): Unit = withContext(ioDispatcher) {
        val ledger = paykitSdkService.allowanceAccountingState()
        updateLocalStateDurably(identity) { it.copy(ledgerRevisionFloor = ledger?.revision) }
    }

    /** True after a wallet restore until [resumeAfterRestore]; every request asks for approval meanwhile. */
    fun isPausedAfterRestore(): Boolean = store.isPausedAfterRestore()

    /** Lets automatic payments run again after a wallet restore. The restored spends still count toward the limits. */
    suspend fun resumeAfterRestore(): Unit = withContext(ioDispatcher) { store.resumeAfterRestore() }

    // endregion

    // region Ledger

    /**
     * Brings the SDK ledger to a reconciled state. A wallet with no ledger attests an empty history: it has never paid
     * through an Allowance. After a restore, outcomes come from the journal and the node. Fails with
     * [PaykitAllowanceError.LedgerBehind], writing nothing, when the ledger is behind one this wallet has read.
     */
    suspend fun ensureReconciled(identity: String): AllowanceAccountingState = withContext(ioDispatcher) {
        val current = paykitSdkService.allowanceAccountingState()
        if (!acceptsLedger(current, identity)) throw PaykitAllowanceError.LedgerBehind
        if (current != null && !current.requiresReconciliation) return@withContext current

        val history = current?.history ?: AllowanceAccountingHistory(emptyList(), emptyList(), emptyList())
        val attempts = history.occurrences.flatMap { it.attempts }
        val view = attemptsView(identity)
        val outcomes = attempts.mapNotNull { attempt ->
            verifiedOutcome(attempt, view)?.let { PaymentOutcomeReport(attempt.attemptId, it) }
        }
        val reconciled = paykitSdkService.reconcileAllowanceAccounting(
            AllowanceAccountingReconciliation(
                expectedRevision = current?.revision,
                history = history,
                outcomes = outcomes,
                trustedTime = trustedTime(identity),
            ),
        )
        Logger.info("Reconciled Paykit allowance accounting with '${outcomes.size}' verified outcomes", context = TAG)
        if (!acceptsLedger(reconciled, identity)) throw PaykitAllowanceError.LedgerBehind
        reconciled
    }

    /**
     * Resolves attempts a crash or kill left open. Prepared attempts never got a handoff and are released; submitted
     * ones are settled from the journal and the node. Nothing is paid again, and attempts this process is still
     * executing are left alone.
     */
    suspend fun recover(identity: String) {
        withContext(ioDispatcher) { recoverOpenAttempts(identity) }
    }

    private suspend fun recoverOpenAttempts(identity: String) {
        runSuspendCatching {
            // No ledger means nothing was ever admitted, so there is nothing to recover.
            paykitSdkService.allowanceAccountingState() ?: return@runSuspendCatching
            val state = ensureReconciled(identity)
            // A failed attempt paid nothing, so it stops counting, also when the journal no longer holds it.
            val failedIds = state.history.occurrences.flatMap { it.attempts }
                .filter { it.status == PaymentExecutionStatus.FAILED }
                .mapTo(mutableSetOf()) { it.attemptId }
            if (localState(identity).automaticSpends.any { it.attemptId in failedIds }) {
                updateLocalState(identity) { local ->
                    local.copy(automaticSpends = local.automaticSpends.filterNot { it.attemptId in failedIds })
                }
            }
            // The ledger keeps every attempt, while the journal is trimmed and an iOS backup carries no totals.
            updateLocalState(identity) { it.withLedgerAutoPaid(state.history) }
            val view = attemptsView(identity)
            for (attempt in state.history.occurrences.flatMap { it.attempts }) {
                if (attempt.attemptId in view.liveIds) continue
                val entry = view.journal[attempt.attemptId]
                when (attempt.status) {
                    PaymentExecutionStatus.PREPARED -> {
                        // A ledger saved before the handoff still says prepared; the journal knows it was sent.
                        val isSent = entry?.stage in SENT_STAGES
                        if (attempt.epoch == state.epoch && !isSent) {
                            record(attempt.attemptId, PaymentOutcome.FAILED, identity)
                        }
                    }
                    PaymentExecutionStatus.SUBMITTED, PaymentExecutionStatus.UNKNOWN -> {
                        val outcome = if (entry != null && awaitsPaymentList(entry)) {
                            null
                        } else {
                            entry?.let { journalOutcome(it) }
                                ?: PaymentOutcome.UNKNOWN.takeIf { attempt.status == PaymentExecutionStatus.SUBMITTED }
                        }
                        // Left open when the proof could not be discarded, so the next recovery tries again.
                        val settles = outcome != PaymentOutcome.FAILED ||
                            discardUnsentLightningProof(attempt.attemptId, identity)
                        if (settles) outcome?.let { record(attempt.attemptId, it, identity) }
                        // One that paid nothing gives the payee's list back, as a live failure does.
                        if (settles && outcome == PaymentOutcome.FAILED && entry?.isAutomatic == true) {
                            releasePaymentList(entry, identity)
                        }
                    }
                    // Reconciliation can settle an attempt in the ledger before its journal entry follows.
                    PaymentExecutionStatus.SUCCEEDED -> syncSettledJournal(attempt.attemptId, Stage.SUCCEEDED, identity)
                    PaymentExecutionStatus.FAILED -> syncSettledJournal(attempt.attemptId, Stage.FAILED, identity)
                }
            }
        }.onFailure { Logger.warn("Failed to recover Paykit allowance attempts: ${redacted(it)}", context = TAG) }
    }

    private suspend fun syncSettledJournal(attemptId: String, stage: Stage, identity: String) {
        val current = localState(identity).journal.firstOrNull { it.attemptId == attemptId } ?: return
        if (current.stage == Stage.SUCCEEDED) return
        if (current.stage == Stage.FAILED) {
            // A failed automatic attempt still holding its list could not save the cleared claim; give it back now.
            if (stage == Stage.FAILED && current.isAutomatic && current.paymentListVersion != null) {
                releasePaymentList(current, identity)
            }
            return
        }
        val before = applyJournalStage(attemptId, stage, identity) ?: return
        if (stage == Stage.FAILED && before.isAutomatic) {
            sendQueuedAcceptance(before)
            releasePaymentList(before, identity)
        }
    }

    /**
     * True when [request] cannot pay automatically, checked locally while the node cannot pay yet; such a request asks
     * at once instead of waiting for channels. It waits only while an Allowance it may pay through fits it: one this
     * wallet has not seen ended, without unchecked limits, within the per-payment cap and the monthly amount. Limit
     * Reached is raised only when no Allowance this wallet has not seen ended fits at all, never while every covering
     * Allowance has ended, automatic payments are paused or the ledger is behind this wallet.
     */
    suspend fun classifyAboveLimit(
        request: PaykitPaymentRequest,
        allowances: List<PaykitAllowance>,
        identity: String,
    ): Boolean = withContext(ioDispatcher) {
        val amountSats = request.allowanceSats() ?: return@withContext false
        val now = clock.now()
        val local = localState(identity)
        val covering = activeAllowances(request, allowances, now)
        if (covering.isEmpty()) return@withContext false
        val matching = covering.filterNot { it.key in local.endedAllowanceIds }
        // Allowances seen ended never pay again, so the request asks without waiting and without Limit Reached.
        if (matching.isEmpty()) return@withContext true
        // Paused automatic payments keep the request manual, without waiting for the node.
        if (isPausedAfterRestore()) return@withContext true
        val read = runSuspendCatching { paykitSdkService.allowanceAccountingState() }
        // A ledger behind this wallet keeps the request manual, without waiting for the node.
        if (read.isSuccess && runSuspendCatching { !acceptsLedger(read.getOrNull(), identity) }.getOrDefault(true)) {
            return@withContext true
        }
        val fitting = fittingAllowances(amountSats, matching, read.getOrNull(), local, now)
        if (fitting.any { !it.hasUncheckedLimits }) return@withContext false
        if (fitting.isEmpty()) notifyLimitReached(request, identity)
        true
    }

    private fun activeAllowances(
        request: PaykitPaymentRequest,
        allowances: List<PaykitAllowance>,
        now: Instant,
    ): List<PaykitAllowance> = allowances.filter {
        it.isAllower && it.status(now) == PaykitAllowance.Status.ACTIVE &&
            PubkyPublicKeyFormat.matches(it.counterparty, request.counterparty)
    }

    private fun fittingAllowances(
        amountSats: ULong,
        matching: List<PaykitAllowance>,
        ledger: AllowanceAccountingState?,
        local: PaykitAllowanceLocalState,
        now: Instant,
    ): List<PaykitAllowance> {
        val attempts = ledger?.let { PaykitAllowanceCapacity.attempts(it.history) }.orEmpty()
        val localAttempts = PaykitAllowanceCapacity.attempts(local.automaticSpends)
        return matching.filter { PaykitAllowanceCapacity.fits(amountSats, it, attempts, now, localAttempts) }
    }

    suspend fun markFirstStart() = payer.markFirstStart()

    /** Settles journaled Lightning attempts whose outcome the node already knows, for events missed while inactive. */
    suspend fun settleOpenLightningAttempts(): Unit = withContext(ioDispatcher) {
        val identity = activeIdentity ?: return@withContext
        val paymentHashes = localState(identity).journal
            .filter { it.stage in SETTLEABLE_STAGES }
            .mapNotNull { it.paymentHash }
            .distinct()
        for (paymentHash in paymentHashes) {
            when (payer.lightningPaymentState(paymentHash)) {
                PaymentState.SUCCEEDED -> lightningPaymentSettled(paymentHash, succeeded = true)
                PaymentState.FAILED -> lightningPaymentSettled(paymentHash, succeeded = false)
                PaymentState.PENDING, null -> Unit
            }
        }
    }

    /**
     * The attempts as one pass over the ledger sees them. Only its own end or the payment's event settles one of
     * [liveIds], which this process is executing.
     */
    private class AttemptsView(val liveIds: Set<String>, val journal: Map<String, JournalEntry>)

    /**
     * To be taken after the ledger was read, so each attempt in it that still runs is live here. The journal is read
     * last: an attempt is saved as sent before it stops being live, and an older reading would call it never sent.
     */
    private suspend fun attemptsView(identity: String): AttemptsView {
        val liveIds = admissionMutex.withLock { liveAttemptIds.toSet() }
        return AttemptsView(liveIds, localState(identity).journal.associateBy { it.attemptId })
    }

    private suspend fun verifiedOutcome(attempt: PaymentAttemptRecord, view: AttemptsView): PaymentOutcome? {
        if (attempt.status == PaymentExecutionStatus.SUCCEEDED || attempt.status == PaymentExecutionStatus.FAILED) {
            return null
        }
        val isLive = attempt.attemptId in view.liveIds
        val entry = view.journal[attempt.attemptId]
        return when {
            // It can be about to leave the wallet, so no outcome is known: reported as failed it would be paid again
            isLive && entry?.stage !in ENDED_STAGES -> null
            entry != null -> journalOutcome(entry)
            // A ledger restored from a backup can be older than the send that its journal entry knows of
            attempt.status == PaymentExecutionStatus.PREPARED -> PaymentOutcome.FAILED
            else -> null
        }
    }

    private suspend fun journalOutcome(entry: JournalEntry): PaymentOutcome? = when (entry.stage) {
        Stage.FAILED -> PaymentOutcome.FAILED
        // The live journal is written before the node call, but a restored snapshot may predate the send,
        // so a node that knows the payment decides.
        Stage.PREPARED, Stage.SUBMITTED -> if (awaitsPaymentList(entry)) {
            null
        } else {
            when (entry.paymentHash?.let { payer.lightningPaymentState(it) }) {
                PaymentState.SUCCEEDED -> PaymentOutcome.SUCCEEDED
                PaymentState.PENDING -> null
                PaymentState.FAILED -> PaymentOutcome.FAILED
                null -> PaymentOutcome.FAILED.takeIf { entry.isNeverSent() }
            }
        }
        Stage.SUCCEEDED -> PaymentOutcome.SUCCEEDED
        Stage.SENDING, Stage.SENT, Stage.UNKNOWN -> {
            val paymentHash = entry.paymentHash
            if (paymentHash == null) {
                entry.transactionId?.let { payer.onchainPaymentOutcome(entry.requestId, it) }
            } else {
                when (payer.lightningPaymentState(paymentHash)) {
                    PaymentState.SUCCEEDED -> PaymentOutcome.SUCCEEDED
                    PaymentState.FAILED -> PaymentOutcome.FAILED
                    PaymentState.PENDING, null -> null
                }
            }
        }
    }

    /** Whether this attempt, whose payment nothing knows, sent nothing: it stopped before it had a payment to make. */
    private suspend fun JournalEntry.isNeverSent(): Boolean {
        if (paymentHash == null) return true
        val isUnsent = payer.isUnknownSendUnsent(Instant.fromEpochMilliseconds(createdAtMillis))
        if (!isUnsent) Logger.info("Kept attempt '$attemptId' open, an earlier version can have paid it", context = TAG)
        return isUnsent
    }

    // Before the payments are known (a restore starts Pubky first) an empty list would read as never sent.
    private suspend fun awaitsPaymentList(entry: JournalEntry): Boolean =
        (entry.stage == Stage.PREPARED || entry.stage == Stage.SUBMITTED) &&
            entry.paymentHash != null &&
            !payer.canListLightningPayments()

    /**
     * A failed payment has no proof to deliver, and a started proof left in place hides its request from the pending
     * list. Discarded before the outcome is saved, so a kill in between leaves the attempt open for the next recovery.
     */
    private suspend fun discardUnsentLightningProof(attemptId: String, identity: String): Boolean {
        val entry = localState(identity).journal.firstOrNull { it.attemptId == attemptId } ?: return true
        if (entry.stage == Stage.SUCCEEDED || entry.stage == Stage.FAILED) return true
        val paymentHash = entry.paymentHash ?: return true
        return payer.discardLightningProof(paymentHash, entry.requestId).isSuccess
    }

    private suspend fun record(attemptId: String, outcome: PaymentOutcome, identity: String) {
        paykitSdkService.recordPaymentOutcome(PaymentOutcomeReport(attemptId, outcome))
        val stage = when (outcome) {
            PaymentOutcome.SUCCEEDED -> Stage.SUCCEEDED
            PaymentOutcome.FAILED -> Stage.FAILED
            PaymentOutcome.UNKNOWN -> Stage.UNKNOWN
        }
        val before = applyJournalStage(attemptId, stage, identity)
        _events.tryEmit(PaykitAllowanceEvent.LedgerChanged)
        if (outcome == PaymentOutcome.FAILED && before?.isAutomatic == true) {
            sendQueuedAcceptance(before)
            if (attemptId in liveAttemptIds) acceptanceSentRequestIds.add(before.requestId)
        }
    }

    /**
     * No proof follows a failed automatic payment, so its queued acceptance is sent now, whichever path recorded the
     * failure, without holding up the settlement or recovery that recorded it.
     */
    private fun sendQueuedAcceptance(entry: JournalEntry?) {
        if (entry?.isAutomatic != true) return
        val counterparty = entry.requestId.counterparty
        scope.launch { sendQueuedMessages(counterparty) }
    }

    /**
     * Moves an attempt's journal entry to [stage]. The one place that announces an automatic payment as paid: only the
     * update that moves it to SUCCEEDED does, so settlement and recovery never announce it twice.
     */
    private suspend fun applyJournalStage(attemptId: String, stage: Stage, identity: String): JournalEntry? {
        var before: JournalEntry? = null
        updateLocalState(identity) { state ->
            val current = state.journal.firstOrNull { it.attemptId == attemptId }
            before = current
            val updated = state.copy(
                journal = state.journal.map { if (it.attemptId == attemptId) it.copy(stage = stage) else it },
                // A failed attempt paid nothing, so it no longer counts against its limit.
                automaticSpends = if (stage == Stage.FAILED) {
                    state.automaticSpends.filterNot { it.attemptId == attemptId }
                } else {
                    state.automaticSpends
                },
            )
            if (current?.isPaidAutomaticallyBy(stage) == true) {
                updated.withAutoPaid(current.requestId, current.allowanceId, current.amountSats)
            } else {
                updated
            }
        }
        val entry = before ?: return null
        if (entry.isPaidAutomaticallyBy(stage)) {
            val paymentId = entry.paymentHash?.lowercase() ?: entry.transactionId
            if (paymentId != null) {
                _events.tryEmit(
                    PaykitAllowanceEvent.PaidAutomatically(entry.requestId.counterparty, entry.amountSats, paymentId),
                )
            }
        }
        return entry
    }

    // endregion

    // region Automatic payment

    suspend fun autoPay(
        request: PaykitPaymentRequest,
        allowances: List<PaykitAllowance>,
        identity: String,
    ): PaykitAllowanceAutoPayResult = withContext(ioDispatcher) {
        val isCovered = request.direction == PaykitPaymentRequestDirection.Incoming &&
            request.billingPeriod == null &&
            request.lifecycleState == PaymentRequestLifecycleState.PROPOSED &&
            allowances.any {
                it.isAllower &&
                    it.lifecycleState == AllowanceLifecycleState.ACCEPTED &&
                    PubkyPublicKeyFormat.matches(it.counterparty, request.counterparty)
            }
        if (!isCovered || !startHandling(request.id)) {
            return@withContext PaykitAllowanceAutoPayResult.NOT_COVERED
        }

        val activation = activeIdentity
        try {
            if (isPausedAfterRestore()) {
                Logger.info("Kept an incoming request manual: paused after a wallet restore", context = TAG)
                return@withContext PaykitAllowanceAutoPayResult.MANUAL
            }
            runSuspendCatching { ensureReconciled(identity) }.onFailure {
                Logger.warn("Kept an incoming request, the ledger is not usable now: ${redacted(it)}", context = TAG)
                // What cannot be read now is asked again in a later pass. A ledger behind this wallet was read
                val isRead = it is PaykitAllowanceError.LedgerBehind
                return@withContext if (isRead) {
                    PaykitAllowanceAutoPayResult.MANUAL
                } else {
                    PaykitAllowanceAutoPayResult.DEFERRED
                }
            }
            runSuspendCatching {
                // Survive a cancelled caller: stopping after the acceptance would leave the request unpaid.
                withContext(NonCancellable) { admitAndPay(request, allowances, identity, activation) }
            }.getOrElse {
                Logger.warn(
                    "Kept an incoming request on the manual flow after an allowance error: ${redacted(it)}",
                    context = TAG,
                )
                PaykitAllowanceAutoPayResult.MANUAL
            }
        } finally {
            _inFlightRequestIds.update { it - request.id }
        }
    }

    @Suppress("ReturnCount", "LongMethod")
    private suspend fun admitAndPay(
        request: PaykitPaymentRequest,
        allowances: List<PaykitAllowance>,
        identity: String,
        activation: String?,
    ): PaykitAllowanceAutoPayResult {
        val amountSats = request.allowanceSats()
        if (amountSats == null) {
            Logger.info("Kept an incoming request manual: allowances pay only bitcoin amounts", context = TAG)
            return PaykitAllowanceAutoPayResult.MANUAL
        }
        if (localState(identity).hasPaid(request.id)) {
            Logger.info("Kept an incoming request manual: this wallet already paid it", context = TAG)
            return PaykitAllowanceAutoPayResult.MANUAL
        }
        holdForOpenPayment(request)?.let { return it }
        val scope = request.scope()
        val selectionTime = trustedTime(identity)
        val candidates = runSuspendCatching { paykitSdkService.evaluateAllowanceCandidates(scope, selectionTime) }
            .getOrElse { return deferUnreadable(it) }
        val local = localState(identity)
        val now = clock.now()
        val matching = activeAllowances(request, allowances, now).filterNot { it.key in local.endedAllowanceIds }
        if (matching.isEmpty()) {
            Logger.info("Kept an incoming request manual: no active allowance, or it has ended", context = TAG)
            return PaykitAllowanceAutoPayResult.MANUAL
        }

        val (ledger, isCurrent) = runSuspendCatching {
            paykitSdkService.allowanceAccountingState().let { it to acceptsLedger(it, identity) }
        }.getOrElse { return deferUnreadable(it) }
        if (!isCurrent) {
            Logger.info("Kept an incoming request manual: the ledger is behind this wallet", context = TAG)
            return PaykitAllowanceAutoPayResult.MANUAL
        }
        val fitting = fittingAllowances(amountSats, matching, ledger, local, now)
        val checked = fitting.filterNot { it.hasUncheckedLimits }
        val candidate = candidates.firstOrNull { eligible ->
            eligible.blocked == null && checked.any { it.allowanceId == eligible.allowanceId }
        }
        if (candidate == null) {
            val reasons = candidates.mapNotNull { it.blocked }
            when {
                fitting.isEmpty() -> {
                    Logger.info("Kept an incoming request manual: the allowance limit is reached", context = TAG)
                    notifyLimitReached(request, identity)
                }
                checked.isEmpty() -> Logger.info(
                    "Kept an incoming request manual: it fits only allowances with unchecked limits",
                    context = TAG,
                )
                else -> Logger.info(
                    "Kept an incoming request manual: no eligible allowance, blocked by '$reasons'",
                    context = TAG,
                )
            }
            return PaykitAllowanceAutoPayResult.MANUAL
        }

        val payment = payer.resolve(request, candidate.eligiblePaymentEndpointIdentifiers).getOrElse {
            if (it !is PaykitAllowanceError.PaymentListPending) throw it
            Logger.info("Deferred an incoming request until the payee publishes a new payment list", context = TAG)
            return PaykitAllowanceAutoPayResult.DEFERRED
        }
        if (payment == null) {
            Logger.info("Kept an incoming request manual: no payable private endpoint", context = TAG)
            return PaykitAllowanceAutoPayResult.MANUAL
        }
        if (payment.lightningPaymentHash == null) {
            // An on-chain fee falls outside every allowance limit, so only Lightning pays automatically.
            Logger.info("Kept an incoming request manual: the payee offers no Lightning invoice", context = TAG)
            return PaykitAllowanceAutoPayResult.MANUAL
        }
        // Measured before the acceptance, so a proof that can never be delivered is never accepted on the payee's side.
        val proofFits = runSuspendCatching {
            paykitSdkService.requirePaymentProofFits(
                paymentReference = request.paymentReference,
                paymentAppId = payment.appId,
                paymentEndpointIdentifier = payment.endpoint.methodId.rawValue,
                kind = PaykitPaymentProofKind.Lightning,
                billingPeriod = request.billingPeriod,
                conversionQuoteId = null,
                allowanceId = candidate.allowanceId,
            )
        }.isSuccess
        if (!proofFits) {
            Logger.info("Kept an incoming request manual: its payment proof would not fit one message", context = TAG)
            return PaykitAllowanceAutoPayResult.MANUAL
        }
        // Checked before the acceptance, so a request the wallet can't fund is never accepted on the payee's side.
        if (!payer.canPay(amountSats)) {
            Logger.info("Kept an incoming request manual: no balance covers its amount", context = TAG)
            return PaykitAllowanceAutoPayResult.MANUAL
        }

        if (!admits(activation)) {
            Logger.info("Kept an incoming request manual: allowances turned off before acceptance", context = TAG)
            return PaykitAllowanceAutoPayResult.DEFERRED
        }

        val endpointIdentifier = payment.endpoint.methodId.rawValue
        val association = payer.acceptOnThisInstall(request) {
            // Allowances may have turned off while the acceptance waited; failing here drops its intent.
            if (!admits(activation)) throw PaykitAllowanceError.Unavailable
            // Every identity-wide execution step needs this app to own the request's execution claim first.
            paykitSdkService.claimPaymentRequestForExecution(request.counterparty, request.paymentRequestId)
            paykitSdkService.acceptPaymentRequestAutomatically(
                scope = scope,
                selection = AllowanceSelectionInput(
                    allowanceId = candidate.allowanceId,
                    expectedRevision = null,
                    trustedTime = selectionTime,
                ),
                checks = checks(request, endpointIdentifier, selectionTime),
                // The claim and the acceptance can wait for the SDK lock, so check again under it.
                admit = { if (!admits(activation)) throw PaykitAllowanceError.Unavailable },
            )
        }.getOrThrow()
        // A paid request's proof delivery sends the queued acceptance with it, so only a request left unpaid sends now.
        val result = runSuspendCatching { reserveAndPay(request, amountSats, payment, association, identity) }
        val isAcceptanceSent = acceptanceSentRequestIds.remove(request.id)
        if (result.getOrNull() != PaykitAllowanceAutoPayResult.STARTED && !isAcceptanceSent) {
            sendQueuedMessages(request.counterparty)
        }
        return result.getOrThrow()
    }

    // Nothing is accepted yet, so a later pass asks again
    private fun deferUnreadable(error: Throwable): PaykitAllowanceAutoPayResult {
        Logger.warn("Deferred an incoming request, the ledger cannot be read: ${redacted(error)}", context = TAG)
        return PaykitAllowanceAutoPayResult.DEFERRED
    }

    /**
     * Leaves [request] to the user for good while a payment from Savings that may be for the same thing is open: nobody
     * sees an automatic payment. Null when nothing speaks against paying it.
     */
    private suspend fun holdForOpenPayment(request: PaykitPaymentRequest): PaykitAllowanceAutoPayResult? {
        val ledger = runSuspendCatching { paykitSdkService.allowanceAccountingState() }
            .getOrElse { return deferUnreadable(it) }
        if (ledger?.occurrenceOf(request)?.disposition == PaymentDisposition.ManualOnly) {
            Logger.info("Kept an incoming request manual: it is left to the user", context = TAG)
            return PaykitAllowanceAutoPayResult.MANUAL
        }
        val isUnmarked = runSuspendCatching { openPayments.isUnmarkedRequest(request.id) }
            .getOrElse { return deferUnreadable(it) }
        if (isUnmarked) return leaveToUser(request, ledger)
        val new = OnchainPaymentEvidence(contactPublicKey = request.counterparty, requestId = request.id)
        val conflict = openPayments.unattendedPaymentConflict(new).getOrElse {
            Logger.warn(
                "Deferred an incoming request, the open payments cannot be read: ${redacted(it)}",
                context = TAG,
            )
            return PaykitAllowanceAutoPayResult.DEFERRED
        }
        val earlier = when (conflict) {
            OnchainOpenPaymentConflict.None, OnchainOpenPaymentConflict.Other -> return null
            is OnchainOpenPaymentConflict.Same -> conflict.payment
            is OnchainOpenPaymentConflict.Unknown -> conflict.payment
        }
        return leaveToUser(request, ledger) {
            runSuspendCatching { openPayments.noteHeldRequest(request.id, earlier) }
                .onFailure { Logger.warn("Failed to note why a request is manual: ${redacted(it)}", context = TAG) }
            Logger.info("Kept an incoming request manual: an earlier payment may be for the same", context = TAG)
        }
    }

    private suspend fun leaveToUser(
        request: PaykitPaymentRequest,
        ledger: AllowanceAccountingState?,
        onMarked: suspend () -> Unit = {},
    ): PaykitAllowanceAutoPayResult {
        markManualOnly(request, ledger).onFailure {
            // A payment of it that runs or is done stops an automatic one too
            if (it is PaykitAllowanceError.PaymentAlreadyRecorded) return PaykitAllowanceAutoPayResult.MANUAL
            Logger.warn(
                "Deferred an incoming request, it could not be left to the user: ${redacted(it)}",
                context = TAG,
            )
            return PaykitAllowanceAutoPayResult.DEFERRED
        }
        onMarked()
        return PaykitAllowanceAutoPayResult.MANUAL
    }

    /**
     * Leaves [request] to the user for good, on every device: no allowance pays it afterwards. Of a subscription only
     * the period of [request] is left to the user: the SDK reads a mark without a period as one for all. Fails with
     * [PaykitAllowanceError.PaymentAlreadyRecorded] when a payment of it runs or is done, and otherwise when the mark
     * could not be stored. It needs no allowance for [request]. The SDK marks only in a ledger, and with allowances on
     * one that is missing is made first. Whenever the mark cannot be set, a note on this phone keeps [request] from an
     * allowance until it is, see [holdForOpenPayment]. Without a ledger and with allowances off the note is enough.
     */
    suspend fun markManualOnly(request: PaykitPaymentRequest): Result<Unit> = withContext(ioDispatcher) {
        val identity = activeIdentity
        val hasPaid = identity != null && localState(identity).hasSentPayment(request.id)
        if (hasPaid) return@withContext Result.failure(PaykitAllowanceError.PaymentAlreadyRecorded)
        runSuspendCatching {
            val ledger = paykitSdkService.allowanceAccountingState() ?: identity?.let { ensureReconciled(it) }
            if (ledger != null) markManualOnly(request, ledger).getOrThrow() else noteUnmarked(request)
        }.onFailure {
            if (it is PaykitAllowanceError.PaymentAlreadyRecorded) return@onFailure
            runSuspendCatching { noteUnmarked(request) }
                .onFailure { e -> Logger.warn("Failed to note a request: ${redacted(e)}", context = TAG) }
        }
    }

    private suspend fun noteUnmarked(request: PaykitPaymentRequest) {
        openPayments.noteUnmarkedRequest(request.id)
        Logger.info("Noted a request as left to the user, as Paykit could not mark it", context = TAG)
    }

    private suspend fun markManualOnly(
        request: PaykitPaymentRequest,
        ledger: AllowanceAccountingState?,
    ): Result<Unit> = runSuspendCatching {
        val known = ledger?.occurrenceOf(request)
        if (known?.attempts.orEmpty().any { it.status != PaymentExecutionStatus.FAILED }) {
            throw PaykitAllowanceError.PaymentAlreadyRecorded
        }
        if (known?.disposition == PaymentDisposition.ManualOnly) return@runSuspendCatching
        paykitSdkService.markPaymentManualOnly(PaymentOccurrence(request.scope(), request.billingPeriod?.sdkValue))
    }

    private fun AllowanceAccountingState.occurrenceOf(request: PaykitPaymentRequest) = history.occurrences.find {
        it.key.billingPeriod.isSameAs(request.billingPeriod) &&
            it.key.request.paymentRequestId == request.paymentRequestId &&
            PubkyPublicKeyFormat.matches(it.key.request.counterparty, request.counterparty)
    }

    // The SDK writes the times of a period in its own way, so they are compared as times
    private fun AccountingBillingPeriod?.isSameAs(period: PaykitBillingPeriod?): Boolean {
        if (this == null || period == null) return this == null && period == null
        return PaykitAllowanceTime.parse(startsAt) == period.startsAt &&
            PaykitAllowanceTime.parse(endsAt) == period.endsAt
    }

    private suspend fun reserveAndPay(
        request: PaykitPaymentRequest,
        amountSats: ULong,
        payment: PrivatePaykitAllowancePayment,
        association: AllowanceAssociationRecord,
        identity: String,
    ): PaykitAllowanceAutoPayResult {
        val endpointIdentifier = payment.endpoint.methodId.rawValue
        val occurrence = PaymentOccurrence(request.scope(), billingPeriod = null)
        val reservation = reserveLive {
            paykitSdkService.reserveAutomaticPayment(
                occurrence = occurrence,
                expectedAssociationRevision = association.revisions.lastOrNull()?.revision ?: 1uL,
                checks = checks(request, endpointIdentifier, trustedTime(identity)),
            )
        }
        val prepared = (reservation as? PaymentAttemptDecision.Ready)?.attempt
        if (prepared == null) {
            val reason = (reservation as? PaymentAttemptDecision.Blocked)?.reason
            Logger.info("Kept an incoming request manual: the reservation is blocked by '$reason'", context = TAG)
            runSuspendCatching { paykitSdkService.markPaymentManualOnly(occurrence) }
                .onFailure {
                    Logger.warn(
                        "Failed to mark an allowance payment manual only: ${redacted(it)}",
                        context = TAG,
                    )
                }
            // Only a capacity block means the request is above the allowance; other blocks just keep it manual.
            if (reason.isCapacityBlock()) notifyLimitReached(request, identity)
            return PaykitAllowanceAutoPayResult.MANUAL
        }

        try {
            return executeAutomaticAttempt(request, amountSats, payment, prepared, identity)
        } finally {
            liveAttemptIds.remove(prepared.attemptId)
        }
    }

    /** From here on recovery leaves the attempt that [reserve] made alone, until it is taken out of the live ones. */
    private suspend fun reserveLive(reserve: suspend () -> PaymentAttemptDecision): PaymentAttemptDecision =
        admissionMutex.withLock {
            reserve().also { if (it is PaymentAttemptDecision.Ready) liveAttemptIds.add(it.attempt.attemptId) }
        }

    private suspend fun executeAutomaticAttempt(
        request: PaykitPaymentRequest,
        amountSats: ULong,
        payment: PrivatePaykitAllowancePayment,
        prepared: PaymentAttemptRecord,
        identity: String,
    ): PaykitAllowanceAutoPayResult {
        val endpointIdentifier = payment.endpoint.methodId.rawValue
        runSuspendCatching {
            journal(
                JournalEntry(
                    attemptId = prepared.attemptId,
                    isAutomatic = true,
                    requestId = request.id,
                    allowanceId = prepared.allowanceId,
                    amountSats = amountSats,
                    paymentEndpointIdentifier = endpointIdentifier,
                    paymentHash = payment.lightningPaymentHash,
                    onchainAddress = payment.endpoint.value.takeIf { payment.endpoint.methodId.isOnchain },
                    stage = Stage.PREPARED,
                    createdAtMillis = clock.now().toEpochMilliseconds(),
                    paymentListVersion = payment.context.paymentListVersion,
                    previousPaymentListVersion = payment.context.previousPaymentListVersion,
                ),
                identity,
                PaykitAllowanceLocalState.AutomaticSpend(
                    attemptId = prepared.attemptId,
                    counterparty = request.counterparty,
                    allowanceId = checkNotNull(prepared.allowanceId) { "An automatic attempt names its allowance" },
                    amountSats = amountSats,
                    admittedAtMillis = (PaykitAllowanceTime.parse(prepared.admittedAt) ?: clock.now())
                        .toEpochMilliseconds(),
                ),
            )
        }.onFailure {
            record(prepared.attemptId, PaymentOutcome.FAILED, identity)
            throw it
        }

        // Begin fetches nothing, so pull the link first: an End or a cancellation must be seen before the handoff.
        runSuspendCatching {
            paykitSdkService.receivePrivateMessages(request.counterparty)
        }.onFailure {
            Logger.warn(
                "Failed to receive private messages before an allowance payment: ${redacted(it)}",
                context = TAG,
            )
        }
        // An End saved while this attempt was admitted stops it; one saved later reaches the SDK after this handoff.
        val allowanceKey = PaykitAllowance.key(request.counterparty, prepared.allowanceId)
        val handoff = handoffMutex.withLock {
            if (allowanceKey in localState(identity).endedAllowanceIds) {
                Logger.info("Kept an incoming request manual: its allowance has ended", context = TAG)
                record(prepared.attemptId, PaymentOutcome.FAILED, identity)
                return PaykitAllowanceAutoPayResult.MANUAL
            }
            runSuspendCatching {
                paykitSdkService.beginPaymentExecution(
                    attemptId = prepared.attemptId,
                    checks = checks(request, endpointIdentifier, trustedTime(identity)),
                )
            }.getOrElse {
                // Nothing was sent, so the reservation is released instead of blocking the manual payment.
                record(prepared.attemptId, PaymentOutcome.FAILED, identity)
                throw it
            }
        }
        val submitted = (handoff as? PaymentAttemptDecision.Ready)?.attempt
        if (submitted == null) {
            val reason = (handoff as? PaymentAttemptDecision.Blocked)?.reason
            Logger.info("Kept an incoming request manual: the allowance handoff is blocked by '$reason'", context = TAG)
            record(prepared.attemptId, PaymentOutcome.FAILED, identity)
            return PaykitAllowanceAutoPayResult.MANUAL
        }
        runSuspendCatching { setStage(Stage.SUBMITTED, submitted.attemptId, identity) }.onFailure {
            if (it !is PaykitAllowanceError.AttemptEnded) {
                record(submitted.attemptId, PaymentOutcome.FAILED, identity)
            }
            throw it
        }

        payer.consumePaymentList(request.counterparty, payment.context, submitted.attemptId).onFailure {
            record(submitted.attemptId, PaymentOutcome.FAILED, identity)
            throw it
        }
        payer.prepareProof(request, endpointIdentifier, payment.appId, submitted.allowanceId).onFailure {
            payer.cancelProofPreparation(request)
            failUnsent(submitted.attemptId, identity)
            throw it
        }

        val paymentHash = checkNotNull(payment.lightningPaymentHash) { "Allowances pay only Lightning invoices" }
        return payLightning(request, amountSats, payment, paymentHash, submitted.attemptId, identity)
    }

    private suspend fun payLightning(
        request: PaykitPaymentRequest,
        amountSats: ULong,
        payment: PrivatePaykitAllowancePayment,
        paymentHash: String,
        attemptId: String,
        identity: String,
    ): PaykitAllowanceAutoPayResult {
        payer.associateLightningPayment(
            request,
            paymentHash,
            payment.endpoint.methodId.rawValue,
            payment.appId,
        ).onFailure {
            payer.cancelProofPreparation(request)
            failUnsent(attemptId, identity)
            throw it
        }

        runSuspendCatching { setStage(Stage.SENDING, attemptId, identity) }.onFailure {
            // An attempt that ended keeps its outcome, and one that paid its proof too
            val stage = stageOf(attemptId, identity)
            if (stage != Stage.SUCCEEDED) payer.discardLightningProof(paymentHash, request.id)
            if (stage !in ENDED_STAGES) failUnsent(attemptId, identity)
            throw it
        }
        // Back up the spend now, so a wallet restored later still counts it.
        _spendBackups.trySend(Unit)
        val sats = amountSats.takeUnless { payment.lightningInvoiceHasAmount }
        // Routing fees fall outside the allowance's accounting, so they are capped at 1% of the requested amount.
        val maxRoutingFeeMsat = amountSats.safe() * MAX_ROUTING_FEE_MSAT_PER_SAT.safe()
        payer.payLightning(
            request,
            payment.endpoint.value,
            sats,
            request.submissionDeadline(null),
            maxRoutingFeeMsat
        ).onFailure {
            // Only an error that proves the payment never left releases the reservation; anything else stays open,
            // and the node's payment event records its outcome.
            if (payer.submissionSentNothing(it)) {
                // Saved before the cleanup, so recovery after a kill in between ends the attempt as unsent.
                updateJournalEntry(attemptId, identity) {
                    val settled = it.stage == Stage.SUCCEEDED || it.stage == Stage.FAILED
                    if (settled) it else it.copy(stage = Stage.SUBMITTED)
                }
            }
            if (payer.failLightningPayment(paymentHash, it, request.id)) {
                failUnsent(attemptId, identity)
                throw it
            }
            Logger.warn(
                "Left an allowance payment with an uncertain send result to the node: ${redacted(it)}",
                context = TAG,
            )
            record(attemptId, PaymentOutcome.UNKNOWN, identity)
            return PaykitAllowanceAutoPayResult.STARTED
        }
        // The node's payment event can settle the attempt before the send call returns; keep that outcome.
        updateJournalEntry(attemptId, identity) { if (it.stage == Stage.SENDING) it.copy(stage = Stage.SENT) else it }
        Logger.info("Handed an allowance payment to the node", context = TAG)
        return PaykitAllowanceAutoPayResult.STARTED
    }

    /** Called for every settled outbound Lightning payment; only journaled ones are Allowance work. */
    suspend fun lightningPaymentSettled(paymentHash: String, succeeded: Boolean): Unit = withContext(ioDispatcher) {
        settleMutex.withLock {
            val identity = activeIdentity ?: return@withLock
            val entries = localState(identity).journal.filter {
                it.paymentHash.equals(paymentHash, ignoreCase = true) && it.stage in SETTLEABLE_STAGES
            }
            for (entry in entries) {
                runSuspendCatching {
                    val outcome = if (succeeded) PaymentOutcome.SUCCEEDED else PaymentOutcome.FAILED
                    record(entry.attemptId, outcome, identity)
                    // A payment the node gave up on paid nothing, so the payee's list stays usable for the manual one.
                    if (!succeeded && entry.isAutomatic) releasePaymentList(entry, identity)
                }.onFailure {
                    Logger.warn(
                        "Failed to record an allowance payment outcome: ${redacted(it)}",
                        context = TAG,
                    )
                }
            }
        }
    }

    // endregion

    // region Manual payments

    /**
     * Reports a user-approved payment of an incoming request to the shared ledger before it leaves the wallet.
     * Fails with [PaykitAllowanceError.PaymentAlreadyRecorded] when another live attempt exists for the request,
     * or this wallet's records show it already paid the request, so the same request is never paid twice, and with
     * [PaykitAllowanceError.AttemptEnded] when the attempt was settled before it could be sent.
     * Any other problem leaves the payment unreported and returns null.
     * A Lightning payment passes its [paymentHash], so a backup taken before the send still lets the node settle it.
     */
    suspend fun beginManualPayment(
        request: PaykitPaymentRequest,
        paymentEndpointIdentifier: String,
        paymentHash: String? = null,
    ): Result<String?> {
        val identity = activeIdentity
        var reserved: String? = null
        try {
            return withContext(ioDispatcher) {
                startManualPayment(request, paymentEndpointIdentifier, paymentHash, identity) { reserved = it }
            }
        } catch (error: CancellationException) {
            // Whoever asked never learns of the attempt, so nothing is sent for it
            withContext(ioDispatcher + NonCancellable) {
                reserved?.let { if (identity != null) failUnsentManualPayment(it, identity) }
            }
            throw error
        }
    }

    private suspend fun startManualPayment(
        request: PaykitPaymentRequest,
        paymentEndpointIdentifier: String,
        paymentHash: String?,
        identity: String?,
        onReserved: (attemptId: String) -> Unit,
    ): Result<String?> {
        val amountSats = request.allowanceSats()
        if (
            identity == null ||
            amountSats == null ||
            request.billingPeriod != null ||
            request.direction != PaykitPaymentRequestDirection.Incoming
        ) {
            return Result.success(null)
        }
        // A ledger read back older than this wallet's records may offer the request again; it is never paid twice.
        if (localState(identity).hasSentPayment(request.id)) {
            Logger.info("Stopped a manual payment: this wallet already paid the request", context = TAG)
            return Result.failure(PaykitAllowanceError.PaymentAlreadyRecorded)
        }
        val result = runSuspendCatching {
            reportManualPayment(
                request,
                amountSats,
                paymentEndpointIdentifier,
                paymentHash,
                identity,
                onReserved,
            )
        }
        val error = result.exceptionOrNull() ?: return result
        if (error is PaykitAllowanceError.PaymentAlreadyRecorded || error is PaykitAllowanceError.AttemptEnded) {
            return result
        }
        Logger.warn("Failed to report a manual payment to the allowance ledger: ${redacted(error)}", context = TAG)
        return Result.success(null)
    }

    private suspend fun reportManualPayment(
        request: PaykitPaymentRequest,
        amountSats: ULong,
        paymentEndpointIdentifier: String,
        paymentHash: String?,
        identity: String,
        onReserved: (attemptId: String) -> Unit,
    ): String? {
        ensureReconciled(identity)
        // Recovery leaves the attempt alone until finishManualPayment reports its outcome.
        val decision = reserveLive {
            paykitSdkService.reserveManualPayment(
                occurrence = PaymentOccurrence(request.scope(), billingPeriod = null),
                checks = checks(request, paymentEndpointIdentifier, trustedTime(identity)),
            )
        }
        val prepared = when (decision) {
            is PaymentAttemptDecision.Ready -> decision.attempt
            is PaymentAttemptDecision.Blocked if decision.reason == AllowanceAccountingBlock.PaymentAlreadyRecorded ->
                throw PaykitAllowanceError.PaymentAlreadyRecorded
            is PaymentAttemptDecision.Blocked -> {
                Logger.info("Skipped reporting a manual payment: blocked by '${decision.reason}'", context = TAG)
                return null
            }
        }
        onReserved(prepared.attemptId)
        val attemptId = runSuspendCatching {
            beginManualAttempt(request, amountSats, paymentEndpointIdentifier, paymentHash, prepared, identity)
        }
        if (attemptId.getOrNull() == null) liveAttemptIds.remove(prepared.attemptId)
        attemptId.onFailure {
            if (it !is PaykitAllowanceError.AttemptEnded) failUnsentManualPayment(prepared.attemptId, identity)
        }
        return attemptId.getOrThrow()
    }

    /** Nothing was sent yet, so a failed journal write or a cancellation releases the attempt and blocks no retry. */
    private suspend fun failUnsentManualPayment(attemptId: String, identity: String) {
        liveAttemptIds.remove(attemptId)
        if (stageOf(attemptId, identity) in ENDED_STAGES) return
        runSuspendCatching { record(attemptId, PaymentOutcome.FAILED, identity) }
            .onFailure { Logger.warn("Failed to release a manual allowance attempt: ${redacted(it)}", context = TAG) }
    }

    private suspend fun beginManualAttempt(
        request: PaykitPaymentRequest,
        amountSats: ULong,
        paymentEndpointIdentifier: String,
        paymentHash: String?,
        prepared: PaymentAttemptRecord,
        identity: String,
    ): String? {
        journal(
            JournalEntry(
                attemptId = prepared.attemptId,
                isAutomatic = false,
                requestId = request.id,
                allowanceId = null,
                amountSats = amountSats,
                paymentEndpointIdentifier = paymentEndpointIdentifier,
                paymentHash = paymentHash?.lowercase(),
                stage = Stage.PREPARED,
                createdAtMillis = clock.now().toEpochMilliseconds(),
            ),
            identity,
        )
        val handoff = paykitSdkService.beginPaymentExecution(
            attemptId = prepared.attemptId,
            checks = checks(request, paymentEndpointIdentifier, trustedTime(identity)),
        )
        if (handoff !is PaymentAttemptDecision.Ready) {
            record(prepared.attemptId, PaymentOutcome.FAILED, identity)
            return null
        }
        // An on-chain send marks nothing before it broadcasts, so recovery must not read its attempt as never sent.
        val isOnchain = PaykitPaymentProofKind.fromPaymentEndpointIdentifier(paymentEndpointIdentifier) ==
            PaykitPaymentProofKind.Onchain
        setStage(if (isOnchain) Stage.SENDING else Stage.SUBMITTED, prepared.attemptId, identity)
        Logger.info("Reported a manual payment to the allowance ledger", context = TAG)
        return prepared.attemptId
    }

    /**
     * To be called right before a manual Lightning payment is sent. Returns true when the attempt was recorded as
     * failed meanwhile: then nothing may be sent for it.
     */
    suspend fun manualLightningPaymentSent(attemptId: String, paymentHash: String): Boolean {
        val identity = activeIdentity ?: run {
            unsavedSendIds.add(attemptId)
            return false
        }
        return withContext(ioDispatcher) {
            var hasFailed = false
            updateJournalEntry(attemptId, identity) {
                hasFailed = it.stage == Stage.FAILED
                if (it.stage in ENDED_STAGES) it else it.copy(paymentHash = paymentHash.lowercase(), stage = Stage.SENT)
            }
            // Read back, as a failed save is only logged
            if (stageOf(attemptId, identity) in UNSENT_STAGES) unsavedSendIds.add(attemptId)
            hasFailed
        }
    }

    /**
     * To be called once a manual Lightning payment was handed over, or its send was cut off. From then on recovery
     * settles the attempt by the hash that [manualLightningPaymentSent] saved, also when the payment's event never
     * comes. When nothing was saved the attempt stays live, as recovery would call it never sent.
     */
    fun releaseManualLightningPayment(attemptId: String) {
        if (attemptId !in unsavedSendIds) liveAttemptIds.remove(attemptId)
    }

    /**
     * Called when the recheck before submission refuses a manual Lightning payment, before its proof is cleared, so
     * recovery after a kill reads the attempt as unsent once the node has no payment for it.
     */
    suspend fun manualLightningPaymentRefused(attemptId: String) {
        val identity = activeIdentity ?: return
        withContext(ioDispatcher) {
            updateJournalEntry(attemptId, identity) {
                if (it.stage == Stage.SUCCEEDED || it.stage == Stage.FAILED) it else it.copy(stage = Stage.SUBMITTED)
            }
        }
    }

    suspend fun finishManualPayment(
        attemptId: String,
        outcome: PaymentOutcome,
        transactionId: String? = null,
    ) {
        liveAttemptIds.remove(attemptId)
        unsavedSendIds.remove(attemptId)
        val identity = activeIdentity ?: return
        withContext(ioDispatcher) {
            settleMutex.withLock {
                // The node's payment events may have settled a Lightning attempt already.
                val stage = localState(identity).journal.firstOrNull { it.attemptId == attemptId }?.stage
                if (stage == Stage.SUCCEEDED || stage == Stage.FAILED) return@withLock
                transactionId?.let { txid -> updateJournalEntry(attemptId, identity) { it.copy(transactionId = txid) } }
                runSuspendCatching { record(attemptId, outcome, identity) }
                    .onFailure {
                        Logger.warn(
                            "Failed to record a manual payment outcome: ${redacted(it)}",
                            context = TAG,
                        )
                    }
            }
        }
    }

    /**
     * Records a released manual on-chain send of [requestId] as failed: the release spends its coins back to the wallet
     * and removes the evidence recovery reads, so the attempt would otherwise stay unknown and hold capacity. Throws
     * when an outcome could not be recorded, so the release is not finished without it.
     */
    suspend fun onchainSendReleased(payerIdentity: String?, requestId: PaykitPaymentRequestId) {
        val identity = activeIdentity?.takeIf { PubkyPublicKeyFormat.matches(it, payerIdentity) } ?: return
        withContext(ioDispatcher) {
            settleMutex.withLock {
                val attempts = localState(identity).journal.filter {
                    it.requestId == requestId && !it.isAutomatic && it.paymentHash == null &&
                        it.stage in SETTLEABLE_STAGES
                }
                for (attempt in attempts) record(attempt.attemptId, PaymentOutcome.FAILED, identity)
            }
        }
    }

    /**
     * Records a manual on-chain send of [requestId] that Spark's list later shows sent as succeeded with its
     * [transactionId], so an attempt left unknown no longer holds the request. Throws when an outcome could not be
     * recorded, so the proof that found it stays for another pass.
     */
    suspend fun onchainSendSettled(payerIdentity: String?, requestId: PaykitPaymentRequestId, transactionId: String) {
        val identity = activeIdentity?.takeIf { PubkyPublicKeyFormat.matches(it, payerIdentity) } ?: return
        withContext(ioDispatcher) {
            settleMutex.withLock {
                val attempts = localState(identity).journal.filter {
                    it.requestId == requestId && !it.isAutomatic && it.paymentHash == null &&
                        it.stage in SETTLEABLE_STAGES
                }
                for (attempt in attempts) {
                    updateJournalEntry(attempt.attemptId, identity) { it.copy(transactionId = transactionId) }
                    record(attempt.attemptId, PaymentOutcome.SUCCEEDED, identity)
                }
            }
        }
    }

    // endregion

    // region Helpers

    private fun checks(
        request: PaykitPaymentRequest,
        endpointIdentifier: String,
        trustedTime: String,
    ) = PaymentExecutionChecks(
        trustedTime = trustedTime,
        paymentEndpointIdentifier = endpointIdentifier,
        actualAmount = accountingAmount(request.amountValue, PaykitIssuerInterop.BITCOIN_ASSET),
        endpointCurrent = true,
        localEnabled = true,
        recurrenceEligible = true,
    )

    private suspend fun sendQueuedMessages(counterparty: String) {
        runSuspendCatching {
            paykitSdkService.processOutboundPrivateMessages(counterparty)
        }.onFailure {
            Logger.warn(
                "Failed to send the automatic acceptance right away: ${redacted(it)}",
                context = TAG,
            )
        }
    }

    /**
     * Journal writes before a handoff must be durable: a failed save throws, so no money moves unjournaled. An
     * automatic attempt's [spend] is saved with it.
     */
    private suspend fun journal(
        entry: JournalEntry,
        identity: String,
        spend: PaykitAllowanceLocalState.AutomaticSpend? = null,
    ) {
        val retainedSince = (clock.now() - SPEND_RETENTION).toEpochMilliseconds()
        updateLocalStateDurably(identity) { state ->
            state.copy(
                journal = (state.journal.filterNot { it.attemptId == entry.attemptId } + entry)
                    .takeLast(MAX_JOURNAL_ENTRIES),
                automaticSpends = state.automaticSpends
                    .filter { it.admittedAtMillis >= retainedSince && it.attemptId != spend?.attemptId } +
                    listOfNotNull(spend),
            )
        }
    }

    private fun stageOf(attemptId: String, identity: String): Stage? =
        localState(identity).journal.firstOrNull { it.attemptId == attemptId }?.stage

    /**
     * Moves an attempt on before its next step. One that was settled meanwhile stays so and fails with
     * [PaykitAllowanceError.AttemptEnded], and nothing is sent for it.
     */
    private suspend fun setStage(stage: Stage, attemptId: String, identity: String) {
        updateLocalStateDurably(identity) { state ->
            if (state.journal.any { it.attemptId == attemptId && it.stage in ENDED_STAGES }) {
                throw PaykitAllowanceError.AttemptEnded
            }
            state.copy(journal = state.journal.map { if (it.attemptId == attemptId) it.copy(stage = stage) else it })
        }
    }

    private suspend fun failUnsent(attemptId: String, identity: String) {
        releasePaymentList(attemptId, identity)
        record(attemptId, PaymentOutcome.FAILED, identity)
    }

    private suspend fun updateJournalEntry(
        attemptId: String,
        identity: String,
        change: (JournalEntry) -> JournalEntry,
    ) {
        updateLocalState(identity) { state ->
            state.copy(journal = state.journal.map { if (it.attemptId == attemptId) change(it) else it })
        }
    }

    private suspend fun releasePaymentList(entry: JournalEntry, identity: String) =
        releasePaymentList(entry.attemptId, identity)

    /**
     * Gives back the payment list the attempt journaled, and clears the journaled version only once that succeeded, so
     * a failed release or a restart leaves it for the next recovery. Releasing is owner-checked, so a repeated release
     * never undoes another payment's claim.
     */
    private suspend fun releasePaymentList(attemptId: String, identity: String) {
        val entry = localState(identity).journal.firstOrNull { it.attemptId == attemptId } ?: return
        val version = entry.paymentListVersion ?: return
        val context = PrivatePaykitPaymentContext(
            paymentAppsByEndpoint = emptyMap(),
            paymentListVersion = version,
            previousPaymentListVersion = entry.previousPaymentListVersion,
        )
        payer.releasePaymentList(entry.requestId.counterparty, context, attemptId).onSuccess {
            updateJournalEntry(attemptId, identity) {
                it.copy(paymentListVersion = null, previousPaymentListVersion = null)
            }
        }
    }

    private suspend fun notifyLimitReached(request: PaykitPaymentRequest, identity: String) {
        var isNew = false
        updateLocalState(identity) { state ->
            isNew = request.paymentRequestId !in state.notifiedRequestIds
            state.copy(notifiedRequestIds = state.notifiedRequestIds + request.paymentRequestId)
        }
        if (isNew) _events.tryEmit(PaykitAllowanceEvent.LimitReached(request.counterparty, request.amount.atomic))
    }

    // endregion
}

private fun PaykitPaymentRequest.scope() = PaymentRequestScope(counterparty, paymentRequestId)

private fun JournalEntry.isPaidAutomaticallyBy(stage: Stage): Boolean =
    isAutomatic && this.stage != Stage.SUCCEEDED && stage == Stage.SUCCEEDED

private fun PaykitAllowanceLocalState.withAutoPaid(
    requestId: PaykitPaymentRequestId,
    allowanceId: String?,
    amountSats: ULong,
): PaykitAllowanceLocalState {
    // Both the journal and the ledger report a payment; whichever comes first counts it.
    if (isAutoPaid(requestId)) return this
    // Allowance ids are unique per contact only, so payments count toward the contact's own allowance.
    val key = PaykitAllowance.key(requestId.counterparty, allowanceId)
    val total = (autoPaidSatsByAllowance[key] ?: 0uL).safe() + amountSats.safe()
    return copy(
        autoPaidSatsByAllowance = autoPaidSatsByAllowance + (key to total),
        autoPaidRequestIds = autoPaidRequestIds + requestId,
    )
}

private fun PaykitAllowanceLocalState.isAutoPaid(requestId: PaykitPaymentRequestId) = autoPaidRequestIds.any {
    it.paymentRequestId == requestId.paymentRequestId &&
        PubkyPublicKeyFormat.matches(it.counterparty, requestId.counterparty)
}

private fun PaykitAllowanceLocalState.hasPaid(requestId: PaykitPaymentRequestId) = isAutoPaid(requestId) ||
    journal.any {
        it.stage != Stage.FAILED && it.requestId.paymentRequestId == requestId.paymentRequestId &&
            PubkyPublicKeyFormat.matches(it.requestId.counterparty, requestId.counterparty)
    }

/** Whether the automatic payment of [requestId] failed and nothing else was sent for it, so it is the user's to pay. */
internal fun PaykitAllowanceLocalState.hasFailedAutomaticPayment(requestId: PaykitPaymentRequestId): Boolean {
    val entries = journal.filter {
        it.requestId.paymentRequestId == requestId.paymentRequestId &&
            PubkyPublicKeyFormat.matches(it.requestId.counterparty, requestId.counterparty)
    }
    return entries.any { it.isAutomatic && it.stage == Stage.FAILED } && entries.all { it.stage == Stage.FAILED }
}

/** Whether an automatic payment of [requestId] has left the wallet and not settled yet. */
internal fun PaykitAllowanceLocalState.isPayingAutomatically(requestId: PaykitPaymentRequestId) = journal.any {
    it.isAutomatic && it.stage in IN_FLIGHT_STAGES && it.requestId.paymentRequestId == requestId.paymentRequestId &&
        PubkyPublicKeyFormat.matches(it.requestId.counterparty, requestId.counterparty)
}

/** Stages of a payment that may have left the wallet and has not settled yet. */
private val IN_FLIGHT_STAGES = setOf(Stage.SENDING, Stage.SENT, Stage.UNKNOWN)

/** Stages after which the payment may have left the wallet. */
private val MONEY_LEFT_STAGES = setOf(Stage.SENDING, Stage.SENT, Stage.UNKNOWN, Stage.SUCCEEDED)

internal fun PaykitAllowanceLocalState.hasSentPayment(requestId: PaykitPaymentRequestId) = isAutoPaid(requestId) ||
    journal.any {
        it.stage in MONEY_LEFT_STAGES && it.requestId.paymentRequestId == requestId.paymentRequestId &&
            PubkyPublicKeyFormat.matches(it.requestId.counterparty, requestId.counterparty)
    }

private fun PaykitAllowanceLocalState.withLedgerAutoPaid(
    history: AllowanceAccountingHistory,
): PaykitAllowanceLocalState =
    history.occurrences.filter { it.key.billingPeriod == null }.fold(this) { state, occurrence ->
        val scope = occurrence.key.request
        val requestId = PaykitPaymentRequestId(scope.paymentRequestId, scope.counterparty)
        val paid = occurrence.attempts.firstOrNull {
            it.mode == PaymentExecutionMode.AUTOMATIC && it.status == PaymentExecutionStatus.SUCCEEDED
        }
        val amountSats = paid?.amount?.value()?.let(PaykitAllowance::satsFromBitcoinAmount)
        if (paid == null || amountSats == null) {
            state
        } else {
            state.withAutoPaid(requestId, paid.allowanceId, amountSats)
        }
    }

/**
 * Allowances pay only bitcoin-denominated requests; null for any other request. A conversion offered for other rails,
 * such as USDT, does not change the bitcoin amount a Lightning payment sends. When it prices a bitcoin rail too, the
 * SDK blocks the automatic payment and the request stays manual.
 */
internal fun PaykitPaymentRequest.allowanceSats(): ULong? = amount.atomic.takeIf { amount.asset == PaykitAsset.BTC }

/** SDK rule codes for a request above an allowance's per-payment, period or lifetime limit. */
private val CAPACITY_RULE_CODES = setOf(
    "amount_outside_range",
    "period_amount_limit",
    "period_count_limit",
    "lifetime_amount_limit",
)

private fun AllowanceAccountingBlock?.isCapacityBlock(): Boolean =
    this is AllowanceAccountingBlock.SharedRule && code in CAPACITY_RULE_CODES

/** Stages of an attempt whose outcome is known. */
private val ENDED_STAGES = setOf(Stage.SUCCEEDED, Stage.FAILED)

/** Stages of an attempt that no send is saved for. */
private val UNSENT_STAGES = setOf(Stage.PREPARED, Stage.SUBMITTED)
