package to.bitkit.repositories

import androidx.compose.runtime.Immutable
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlPayData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchGuardState
import to.bitkit.data.requiresPaymentAuth
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.callbackAmountMsats
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.supportPaymentRequest
import to.bitkit.models.QuickPayLedger
import to.bitkit.models.QuickPayLedgerRecord
import to.bitkit.models.QuickPayRecordPhase
import to.bitkit.models.USD
import to.bitkit.models.msatFloorOf
import to.bitkit.models.safe
import to.bitkit.services.SparkError
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.asNodeException
import to.bitkit.utils.isStoppedAtSubmission
import to.bitkit.wearlink.LinkGuards
import java.io.IOException
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock

@Singleton
class QuickPayRepo @Inject constructor(
    cacheStore: CacheStore,
    private val settingsStore: SettingsStore,
    private val currencyRepo: CurrencyRepo,
    private val lightningRepo: LightningRepo,
    private val pendingPaymentRepo: PendingPaymentRepo,
    private val invoiceParser: QuickPayInvoiceParser,
    private val paymentLookup: QuickPayPaymentLookup,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    clock: Clock,
    private val watchGuards: WatchGuardState,
) {
    companion object {
        private const val TAG = "QuickPayRepo"
    }

    /** The daily limit is the wallet's: what a paired watch spent under QuickPay on the phone's day counts too. */
    private val spend = QuickPaySpendStore(cacheStore, clock) { day -> watchCents(day) }
    private val scope = appScope(ioDispatcher, TAG)
    private val mutex = Mutex()
    private val opsByKey = mutableMapOf<String, InFlightOp>()

    /** The latest payment, open or ended, so its request never gets another one. */
    private var latestOp: InFlightOp? = null

    /** The invoice of the latest LNURL request, asked for or received, so all its screens pay the same one. */
    private var latestInvoice: RequestedInvoice? = null
    private val unsentRefunds = mutableMapOf<String, UnsentRefund>()

    /** The invoices whose payment a sync told as failed before its event came, until that or their next payment. */
    private val endedBeforeEvent = mutableSetOf<String>()
    private val sessionFlows = ConcurrentHashMap<String, MutableSharedFlow<QuickPaySessionEvent>>()
    private val unackedFailures = ConcurrentHashMap<String, Throwable>()
    private val settingsCommands = Channel<SettingsCommand>(Channel.UNLIMITED)

    private val _unhandledFailures = MutableSharedFlow<Throwable>(extraBufferCapacity = 8)

    /** Failures delivered to a session but never handled by its UI before detach. */
    val unhandledFailures: SharedFlow<Throwable> = _unhandledFailures.asSharedFlow()

    private val _pendingSettingsChange = MutableStateFlow<QuickPayAuthorization?>(null)

    /** The PIN or biometric check a QuickPay settings change waits on, or null when no check is open. */
    val pendingSettingsChange: StateFlow<QuickPayAuthorization?> = _pendingSettingsChange.asStateFlow()

    init {
        scope.launch {
            lightningRepo.lightningState
                .map { it.nodeLifecycleState.isRunning() to it.isSyncHealthy }
                .distinctUntilChanged()
                .collect { (running, _) ->
                    if (running) reconcileAgainstLdk()
                }
        }
        // The lookup waits for Spark's history, and a later sync can show more of it, also while the node is stopped.
        scope.launch { lightningRepo.sparkSyncs.collect { reconcileAgainstLdk() } }
        scope.launch { for (command in settingsCommands) handleSettingsCommand(command) }
    }

    /**
     * Opens [session] and returns what its screen shows. One built anew follows the payment of its request at once, so
     * it also tells how that ended while the node is stopped, before [pay] is called.
     */
    fun attach(session: QuickPaySession): Flow<QuickPaySessionEvent> {
        val flow = MutableSharedFlow<QuickPaySessionEvent>(extraBufferCapacity = 8)
        sessionFlows[session.id] = flow
        return flow.onSubscription {
            mutex.withLock { if (sessionFlows[session.id] != null) rejoinRequestLocked(session) }
        }
    }

    fun detach(session: QuickPaySession) {
        // Remove synchronously so a racing completion cannot claim delivery to a disposed UI
        sessionFlows.remove(session.id)
        scope.launch { detachSession(session.id) }
    }

    fun detachAll() {
        val ids = sessionFlows.keys.toList()
        ids.forEach { sessionFlows.remove(it) }
        scope.launch {
            ids.forEach { detachSession(it) }
        }
    }

    /** Ends and forgets every payment and an open settings check, for a wallet that is wiped. */
    suspend fun resetForWipe() {
        cancelSettingsChange()
        mutex.withLock {
            opsByKey.values.forEach { it.job?.cancel() }
            opsByKey.clear()
            latestOp = null
            latestInvoice?.answer?.cancel()
            latestInvoice = null
            unsentRefunds.clear()
            endedBeforeEvent.clear()
            unackedFailures.clear()
            sessionFlows.clear()
        }
    }

    fun acknowledge(session: QuickPaySession) {
        unackedFailures.remove(session.id)
    }

    /**
     * Pays [request] for [session]. [canDispatch] is checked right before the payment is first submitted; when it is
     * false (for example the wallet locked while the invoice was prepared), nothing is sent and the session falls back
     * to the swipe review. A payment already submitted keeps being tracked.
     */
    fun pay(session: QuickPaySession, request: QuickPayPayRequest, canDispatch: () -> Boolean = { true }) {
        scope.launch { payNow(session, request, canDispatch) }
    }

    suspend fun canApply(amountSats: ULong): Result<Boolean> = withContext(ioDispatcher) {
        runSuspendCatching {
            val decision = evaluateReserve(amountSats, settingsStore.data.first())
            val prepared = (decision as? ReserveDecision.Allowed)?.prepared ?: return@runSuspendCatching false
            val snapshot = mutex.withLock {
                unsentRefunds.keys.toList().forEach { retryUnsentRefundLocked(it) }
                spend.snapshot()
            }
            if (!snapshot.supported) return@runSuspendCatching false
            if (snapshot.spentCents + prepared.amountCents <= prepared.capCents) return@runSuspendCatching true

            Logger.info(
                "Skipping QuickPay: daily spend '${snapshot.spentCents}' + '${prepared.amountCents}' " +
                    "exceeds cap '${prepared.capCents}'",
                context = TAG,
            )
            false
        }
    }

    /**
     * Queues [change] behind every earlier settings call, so changes are decided in call order. When payments need a
     * PIN and [change] enables QuickPay or raises one of its limits against the settings current at that point, it
     * saves nothing and opens a check in [pendingSettingsChange], or is ignored while a check is already open. Any
     * other change saves at once and closes an open check. The result completes once the change is decided.
     */
    fun requestSettingsChange(change: QuickPayChange): Deferred<Result<Unit>> =
        enqueueSettingsCommand { SettingsCommand.Request(change, it) }

    /** Saves the change behind [authorization] once its check passed, only if it is the open check, and closes it. */
    suspend fun applyAuthorizedSettingsChange(authorization: QuickPayAuthorization): Result<Unit> =
        withContext(ioDispatcher) {
            enqueueSettingsCommand { SettingsCommand.Apply(authorization, it) }.await()
        }

    /** Closes the open check once every earlier settings call is decided, so none of them opens a check after it. */
    fun cancelSettingsChange() {
        settingsCommands.trySend(SettingsCommand.Cancel)
    }

    private fun enqueueSettingsCommand(
        command: (CompletableDeferred<Result<Unit>>) -> SettingsCommand,
    ): Deferred<Result<Unit>> {
        val result = CompletableDeferred<Result<Unit>>()
        settingsCommands.trySend(command(result))
        return result
    }

    private suspend fun handleSettingsCommand(command: SettingsCommand) {
        when (command) {
            is SettingsCommand.Request -> command.result.complete(
                runSuspendCatching { decideSettingsChange(command.change) },
            )
            is SettingsCommand.Apply -> command.result.complete(
                runSuspendCatching { saveAuthorizedSettingsChange(command.authorization) },
            )
            SettingsCommand.Cancel -> _pendingSettingsChange.update { null }
        }
    }

    private suspend fun decideSettingsChange(change: QuickPayChange) {
        val open = _pendingSettingsChange.value
        var next = open
        settingsStore.update { settings ->
            when {
                !settings.requiresPaymentAuth || !change.isRaise(settings) -> {
                    next = null
                    change.applyTo(settings)
                }
                open == null -> {
                    next = QuickPayAuthorization(change, settings.isBiometricEnabled)
                    settings
                }
                else -> settings
            }
        }
        _pendingSettingsChange.update { next }
    }

    private suspend fun saveAuthorizedSettingsChange(authorization: QuickPayAuthorization) {
        if (_pendingSettingsChange.value !== authorization) throw QuickPayChangeNotPendingError()
        _pendingSettingsChange.update { null }
        settingsStore.update(authorization.change::applyTo)
    }

    internal suspend fun reserveBound(
        paymentHash: String,
        amountSats: ULong,
    ): Result<QuickPayLedgerRecord?> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (paymentHash.isBlank()) return@runSuspendCatching null
            val prepared = when (val decision = evaluateReserve(amountSats, settingsStore.data.first())) {
                is ReserveDecision.Allowed -> decision.prepared
                is ReserveDecision.Rejected -> return@runSuspendCatching null
                ReserveDecision.ConversionFailed -> throw QuickPayConversionError()
            }
            mutex.withLock {
                spend.reserve(
                    paymentHash,
                    prepared.amountCents,
                    prepared.capCents,
                    opsByKey.values.map { it.invoiceHash }.toSet(),
                )
            }
        }
    }

    suspend fun signalCompletion(
        paymentId: String?,
        paymentHash: String?,
        success: Boolean,
        feePaidMsat: ULong? = null,
        failureReason: PaymentFailureReason? = null,
    ): QuickPayCompletionOutcome = withContext(ioDispatcher) {
        val keys = listOfNotNull(paymentId, paymentHash).filter { it.isNotBlank() }
        val failed = if (success) null else mutex.withLock { openPaymentLocked(keys) }
        val rows = failed?.let { rowsOf(it.invoiceHash) }
        mutex.withLock {
            // A look at the payments told it before, also one that ended it while they were read here.
            if (!success && keys.any { endedBeforeEvent.remove(it) }) {
                return@withLock QuickPayCompletionOutcome(sessionNotified = true)
            }
            // It can end while the payments are read, and its failure says nothing of the next payment of its invoice.
            if (!success && openPaymentLocked(keys) != failed) {
                return@withLock QuickPayCompletionOutcome(
                    requestId = keys.firstNotNullOfOrNull { opsByKey[it] }?.requestId,
                )
            }
            signalCompletionLocked(
                paymentId = paymentId,
                paymentHash = paymentHash,
                success = success,
                feePaidMsat = feePaidMsat,
                failureReason = failureReason,
                rows = rows,
            )
        }
    }

    /** The payment that is open under one of [keys]. */
    private suspend fun openPaymentLocked(keys: List<String>): OpenPayment? {
        val record = keys.firstNotNullOfOrNull { spend.matching(it) } ?: return null
        val isDispatched = opsByKey[record.invoicePaymentHash]?.dispatched != false
        return OpenPayment(record.id, record.invoicePaymentHash, isDispatched)
    }

    /**
     * Settles the payments kept from before and ends those left pending that the rails can tell failed.
     * Asks the rails nothing while no payment is open.
     */
    internal suspend fun reconcileAgainstLdk() {
        runSuspendCatching {
            val open = spend.snapshot().ledger?.records.orEmpty()
            if (open.isEmpty()) return@runSuspendCatching
            // Taken before the payments are read, as those can lack one that is sent meanwhile.
            val left = mutex.withLock {
                opsByKey.values.filter { it.job?.isActive != true }.distinctBy { it.invoiceHash }
            }
            val listing = loadListing(open.map { it.invoicePaymentHash }.toSet())
            val ended = mutex.withLock {
                // One whose end can't be saved stays open, and doesn't keep the others from being told.
                runSuspendCatching { reconcileLocked(listing) }
                    .onFailure { Logger.warn("Failed to settle QuickPay payments from before", it, context = TAG) }
                left.mapNotNull { op ->
                    runSuspendCatching { endLocked(op, open, listing) }
                        .onFailure { Logger.warn("Failed to end QuickPay '${op.invoiceHash}'", it, context = TAG) }
                        .getOrNull()
                }
            }
            ended.forEach { tellEnd(it) }
        }.onFailure { Logger.warn("Failed to settle open QuickPay payments", it, context = TAG) }
    }

    /**
     * Ends [op], which was left pending, if it still holds one of the reservations [open] and [listing] shows that it
     * failed, or not it at all after a failure was told. Returns the end for [tellEnd], null unless it ended here.
     */
    private suspend fun endLocked(
        op: InFlightOp,
        open: List<QuickPayLedgerRecord>,
        listing: QuickPayListing,
    ): EndedPayment? {
        if (opsByKey[op.invoiceHash] !== op) return null
        val record = spend.matching(op.invoiceHash)?.takeIf { match -> open.any { it.id == match.id } } ?: return null
        val match = settlingRow(record, listing.rows)
        val hasFailed = if (match == null) op.isFailureTold else match.status == QuickPayReconcileRow.Status.FAILED
        if (!hasFailed || op.invoiceHash in listing.unread) return null
        val outcome = signalCompletionLocked(
            paymentId = record.paymentId,
            paymentHash = op.invoiceHash,
            success = false,
            failureReason = op.failureReason,
            rows = listing.rows,
        )
        if (outcome.kind != QuickPayCompletionKind.SETTLED_FAILURE) return null
        if (!op.isFailureTold) endedBeforeEvent += op.invoiceHash
        return EndedPayment(
            resolution = PendingPaymentResolution.Failure(op.invoiceHash, op.failureReason),
            untoldFailure = QuickPayPaymentFailedError(op.invoiceHash, op.failureReason, op.paymentRequest)
                .takeUnless { outcome.sessionNotified },
        )
    }

    /** Ends the pending screen of a payment that failed without an event, or tells it where no screen shows it. */
    private suspend fun tellEnd(ended: EndedPayment) {
        val hash = ended.resolution.paymentHash
        val isShown = pendingPaymentRepo.isActive(hash)
        // What is pending by now can be the next payment of its invoice.
        if (pendingPaymentRepo.isPending(hash) && mutex.withLock { hash !in opsByKey }) {
            pendingPaymentRepo.resolve(ended.resolution)
        }
        if (!isShown) ended.untoldFailure?.let { _unhandledFailures.tryEmit(it) }
    }

    internal suspend fun payNow(
        session: QuickPaySession,
        request: QuickPayPayRequest,
        canDispatch: () -> Boolean = { true },
    ) {
        if (mutex.withLock { sessionFlows[session.id] == null || rejoinRequestLocked(session) }) return
        if (request is QuickPayPayRequest.LnurlPay && !admitsLnurlFetch(session, request, canDispatch)) return
        val invoice = resolveInvoice(session, request) ?: return
        val invoiceHash = invoiceHashOrEmit(session, invoice) ?: return
        when (preparePay(session, invoice, invoiceHash, canDispatch)) {
            PreparePayResult.LIVE -> return
            PreparePayResult.REJECTED -> return
            PreparePayResult.RECOVERED -> settleRecovered(invoiceHash)
            PreparePayResult.FRESH -> {
                val job = currentCoroutineContext()[Job]
                val op = mutex.withLock { opsByKey[invoiceHash]?.takeIf { it.job === job } } ?: return
                dispatchBolt11(invoice, op, canDispatch)
                awaitCompletionOrPending(op)
            }
        }
    }

    internal suspend fun hasOpen(paymentHash: String): Boolean = mutex.withLock {
        if (opsByKey[paymentHash] != null) return@withLock true
        val refund = retryUnsentRefundLocked(paymentHash) ?: return@withLock spend.matching(paymentHash) != null
        val record = runSuspendCatching { spend.matching(paymentHash) }.getOrNull()
        record != null && record != refund.reservation
    }

    private fun invoiceHashOrEmit(session: QuickPaySession, invoice: ResolvedInvoice): String? {
        val invoiceHash = invoiceParser.parse(invoice.bolt11)
        if (invoiceHash != null) return invoiceHash
        emitToSession(
            session.id,
            QuickPaySessionEvent.Error(
                invoice.parseError ?: QuickPayConversionError(),
                invoice.bolt11,
            ),
        )
        return null
    }

    private suspend fun admitsLnurlFetch(
        session: QuickPaySession,
        request: QuickPayPayRequest.LnurlPay,
        canDispatch: () -> Boolean,
    ): Boolean {
        if (!canDispatch()) {
            emitToSession(session.id, QuickPaySessionEvent.FallBackToConfirm)
            return false
        }
        val rejection = settingsRejection(readSettings(), request.amountSats) ?: return true
        reject(session.id, request.amountSats, rejection)
        return false
    }

    private suspend fun preparePay(
        session: QuickPaySession,
        invoice: ResolvedInvoice,
        invoiceHash: String,
        canDispatch: () -> Boolean,
    ): PreparePayResult {
        mutex.withLock { joinExistingLocked(session, invoice, invoiceHash) }?.let { return it }
        // Checked before the payment is prepared, which can wait for the node only to be refused at submission
        if (!canDispatch()) {
            emitToSession(session.id, QuickPaySessionEvent.FallBackToConfirm)
            return PreparePayResult.REJECTED
        }
        val decision = runSuspendCatching {
            readSettings()?.let { evaluateReserve(invoice.amountSats, it) }
                ?: ReserveDecision.Rejected(QuickPayRejection.SETTINGS_UNREADABLE)
        }.getOrElse {
            emitToSession(session.id, QuickPaySessionEvent.Error(it, invoice.bolt11))
            return PreparePayResult.REJECTED
        }
        return mutex.withLock {
            joinExistingLocked(session, invoice, invoiceHash)
                ?: reserveFreshLocked(session, invoice, invoiceHash, decision)
        }
    }

    /** Follows the payment that the request of [session] already has, as its screen can open again. */
    private fun rejoinRequestLocked(session: QuickPaySession): Boolean {
        val op = latestOp?.takeIf { it.requestId == session.requestId } ?: return false
        if (op.sessionId == session.id) return true
        val outcome = op.outcome
        if (outcome == null) {
            followLocked(op, session)
        } else {
            op.sessionId = session.id
            emitToSession(session.id, outcome)
        }
        return true
    }

    private fun followLocked(op: InFlightOp, session: QuickPaySession) {
        latestOp = op
        op.requestId = session.requestId
        op.sessionId = session.id
        when {
            op.emitted -> emitToSession(session.id, toldSuccessOf(op) ?: pendingOf(op))
            op.job?.isActive != true -> emitSentOrPendingLocked(op)
        }
    }

    private suspend fun joinExistingLocked(
        session: QuickPaySession,
        invoice: ResolvedInvoice,
        invoiceHash: String,
    ): PreparePayResult? {
        // A closed screen leaves the payment to the one that is open
        if (sessionFlows[session.id] == null) return PreparePayResult.REJECTED
        // The request can have got its payment on another screen while this invoice was fetched
        if (rejoinRequestLocked(session)) return PreparePayResult.LIVE
        val existing = opsByKey[invoiceHash]
        if (existing != null) {
            followLocked(existing, session)
            return PreparePayResult.LIVE
        }
        val refund = retryUnsentRefundLocked(invoiceHash)
        val open = if (refund == null) {
            spend.matching(invoiceHash) ?: return null
        } else {
            runSuspendCatching { spend.matching(invoiceHash) }.getOrNull()
                ?.takeUnless { it == refund.reservation }
                ?: run {
                    val event = when (val outcome = refund.outcome) {
                        is QuickPaySessionEvent.Error -> outcome.copy(paymentRequest = invoice.bolt11)
                        else -> outcome
                    }
                    emitToSession(session.id, event)
                    return PreparePayResult.REJECTED
                }
        }
        registerOpLocked(recoveredOp(session, invoice, invoiceHash, open))
        return PreparePayResult.RECOVERED
    }

    private suspend fun reserveFreshLocked(
        session: QuickPaySession,
        invoice: ResolvedInvoice,
        invoiceHash: String,
        decision: ReserveDecision,
    ): PreparePayResult {
        val prepared = when (decision) {
            is ReserveDecision.Allowed -> decision.prepared
            is ReserveDecision.Rejected -> {
                reject(session.id, invoice.amountSats, decision.reason)
                return PreparePayResult.REJECTED
            }
            ReserveDecision.ConversionFailed -> {
                emitToSession(session.id, QuickPaySessionEvent.Error(QuickPayConversionError(), invoice.bolt11))
                return PreparePayResult.REJECTED
            }
        }
        // An earlier payment of the invoice went through, which Spark's list can still lack.
        if (lightningRepo.toldSparkSuccess(invoiceHash) != null) {
            emitToSession(session.id, QuickPaySessionEvent.Error(QuickPayAlreadyPaidError(), invoice.bolt11))
            return PreparePayResult.REJECTED
        }
        val keepHashes = opsByKey.values.map { it.invoiceHash }.toSet()
        val reservation = spend.reserve(invoiceHash, prepared.amountCents, prepared.capCents, keepHashes)
        if (reservation == null) {
            reject(session.id, invoice.amountSats, QuickPayRejection.RESERVE_FAILED)
            return PreparePayResult.REJECTED
        }
        if (sessionFlows[session.id] == null) {
            spend.release(invoiceHash)
            return PreparePayResult.REJECTED
        }
        registerOpLocked(
            InFlightOp(
                invoiceHash = invoiceHash,
                displaySats = invoice.amountSats,
                reservation = reservation,
                valueCents = prepared.valueCents,
                paymentRequest = invoice.bolt11,
                dispatched = false,
                requestId = session.requestId,
                sessionId = session.id,
                job = currentCoroutineContext()[Job],
                paymentId = null,
            ),
        )
        return PreparePayResult.FRESH
    }

    private suspend fun settleRecovered(invoiceHash: String) {
        // A recovered payment has no job here. One that has is a new payment of the invoice, made since that one ended.
        val op = mutex.withLock { opsByKey[invoiceHash]?.takeIf { it.job == null } } ?: return
        val rows = rowsOf(invoiceHash)
        mutex.withLock {
            // It can end while the payments are read, and they say nothing of the next payment of its invoice.
            if (opsByKey[invoiceHash] !== op) return@withLock
            val record = spend.matching(invoiceHash) ?: run {
                emitSentOrPendingLocked(op)
                return@withLock
            }
            val match = settlingRow(record, rows)
            val feePaidMsat = match?.feePaidMsat
            when (match?.status) {
                QuickPayReconcileRow.Status.SUCCEEDED -> {
                    signalCompletionLocked(
                        paymentId = record.paymentId,
                        paymentHash = invoiceHash,
                        success = true,
                        feePaidMsat = feePaidMsat,
                    )
                }
                QuickPayReconcileRow.Status.FAILED -> {
                    val outcome = signalCompletionLocked(
                        paymentId = record.paymentId,
                        paymentHash = invoiceHash,
                        success = false,
                        rows = rows,
                    )
                    if (outcome.kind == QuickPayCompletionKind.NONE) {
                        emitSentOrPendingLocked(op)
                    }
                }
                else -> emitSentOrPendingLocked(op)
            }
        }
    }

    private suspend fun dispatchBolt11(invoice: ResolvedInvoice, op: InFlightOp, canDispatch: () -> Boolean) {
        var isAuthorizationLapsed = false
        // The payment can wait for long before it is submitted, and its screen can close meanwhile.
        val canSubmit = { canDispatch() && hasScreen(op) }
        lightningRepo.payInvoiceAuthorizedAtSubmission(invoice.bolt11, sats = null, canSubmit) {
            isAuthorizationLapsed = !canDispatch()
            !isAuthorizationLapsed && tryMarkDispatched(op)
        }.fold(
            onSuccess = { onInvoiceAccepted(op, invoice.bolt11, it) },
            onFailure = {
                when {
                    isAuthorizationLapsed -> fallBackBeforeDispatch(op)
                    // Stopped on the node's queue, after it was marked dispatched but before anything was submitted.
                    it.isStoppedAtSubmission() -> fallBackBeforeDispatch(op, isMarkedDispatched = true)
                    else -> onInvoiceRejected(op, invoice.bolt11, it)
                }
            },
        )
    }

    /** Releases a payment that was never submitted and sends its session to the swipe review. */
    private suspend fun fallBackBeforeDispatch(op: InFlightOp, isMarkedDispatched: Boolean = false) {
        mutex.withLock {
            if (opsByKey[op.invoiceHash] !== op || op.dispatched != isMarkedDispatched) return@withLock
            val outcome = QuickPaySessionEvent.FallBackToConfirm
            refundUnsentLocked(op, outcome)
            removeOpLocked(op)
            emitToSession(op.sessionId, outcome)
        }
    }

    private fun hasScreen(op: InFlightOp): Boolean = op.sessionId?.let { sessionFlows[it] } != null

    /**
     * Whether [op] goes out now. For one whose screen closed it doesn't, and it is given up, so that the next screen of
     * its request pays instead.
     */
    private suspend fun tryMarkDispatched(op: InFlightOp): Boolean {
        val settings = readSettings()
        return mutex.withLock {
            val current = opsByKey[op.invoiceHash]?.takeIf { it === op } ?: return@withLock false
            if (current.rejection != null) return@withLock false
            val rejection = sendRejectionLocked(current, settings)
            if (rejection != null) {
                current.rejection = rejection
                return@withLock false
            }
            if (!hasScreen(current)) {
                refundUnsentLocked(current, QuickPaySessionEvent.FallBackToConfirm)
                removeOpLocked(current)
                return@withLock false
            }
            current.sparkMark = lightningRepo.sparkSendMark()
            current.dispatched = true
            true
        }
    }

    private suspend fun sendRejectionLocked(op: InFlightOp, settings: SettingsData?): QuickPayRejection? {
        val current = settings ?: return QuickPayRejection.SETTINGS_UNREADABLE
        settingsRejection(current, op.displaySats)?.let { return it }
        if (op.valueCents > BigDecimal.valueOf(quickPayThresholdCents(current.quickPayAmount))) {
            return QuickPayRejection.OVER_THRESHOLD
        }
        val capCents = quickPayCapCents(current.quickPayAmount, current.quickPayDailyLimitMultiplier)
        if (spend.snapshot().spentCents > capCents) return QuickPayRejection.DAILY_CAP
        return null
    }

    private suspend fun onInvoiceAccepted(op: InFlightOp, paymentRequest: String, paymentId: String) {
        val invoiceHash = op.invoiceHash
        mutex.withLock {
            if (isSupersededLocked(op)) return@withLock
            val undispatched = opsByKey[invoiceHash]?.takeIf { !it.dispatched }
            if (undispatched != null) {
                // Accepted without a dispatch, so an earlier send of the invoice paid it and nothing new went out.
                spend.release(invoiceHash)
                emitErrorLocked(undispatched, QuickPayAlreadyPaidError(), paymentRequest)
                removeOpLocked(undispatched)
                return@withLock
            }
            spend.markSubmitted(invoiceHash, paymentId)
            val current = opsByKey[invoiceHash] ?: return@withLock
            current.paymentId = paymentId
            if (paymentId.isNotBlank() && paymentId != invoiceHash) {
                opsByKey[paymentId] = current
            }
        }
    }

    private suspend fun onInvoiceRejected(
        op: InFlightOp,
        paymentRequest: String,
        error: Throwable,
    ) {
        if (error is PaymentAbortedBeforeSend) {
            releaseIfNotDispatched(op)
            return
        }
        handleDispatchError(op, paymentRequest, error)
    }

    private suspend fun awaitCompletionOrPending(op: InFlightOp) {
        if (mutex.withLock { opsByKey[op.invoiceHash] !== op }) return
        withTimeoutOrNull(LightningRepo.SEND_LN_TIMEOUT) {
            op.settled.await()
        }
        // No look ends it while it is waited for here, so one that was told as failed meanwhile needs one now.
        val isFailureTold = mutex.withLock {
            op.job = null
            op.isFailureTold
        }
        if (isFailureTold) reconcileAgainstLdk()
        mutex.withLock {
            if (opsByKey[op.invoiceHash] === op) emitSentOrPendingLocked(op)
        }
    }

    private suspend fun releaseIfNotDispatched(op: InFlightOp) {
        mutex.withLock {
            if (opsByKey[op.invoiceHash] !== op || op.dispatched) return@withLock
            refundUnsentLocked(op, QuickPaySessionEvent.FallBackToConfirm)
            removeOpLocked(op)
            op.rejection?.let { reject(op.sessionId, op.displaySats, it) }
        }
    }

    private suspend fun resolveInvoice(
        session: QuickPaySession,
        request: QuickPayPayRequest,
    ): ResolvedInvoice? {
        return when (request) {
            is QuickPayPayRequest.Bolt11 -> ResolvedInvoice(
                bolt11 = request.bolt11,
                amountSats = request.amountSats,
                parseError = null,
            )
            is QuickPayPayRequest.LnurlPay -> {
                requestInvoice(session, request)?.fold(
                    onSuccess = { ResolvedInvoice(it.bolt11, request.amountSats, null) },
                    onFailure = {
                        if (sessionFlows[session.id] != null) {
                            emitToSession(
                                session.id,
                                QuickPaySessionEvent.Error(it, request.data.supportPaymentRequest()),
                            )
                        }
                        null
                    },
                )
            }
        }
    }

    /**
     * Asks for the invoice of the request of [session] once, for all screens of it. One that fails is asked for again.
     * Null once the screen is closed, which leaves the invoice of the open one alone.
     */
    private suspend fun requestInvoice(
        session: QuickPaySession,
        request: QuickPayPayRequest.LnurlPay,
    ): Result<LightningInvoice>? = mutex.withLock {
        if (sessionFlows[session.id] == null) return@withLock null
        latestInvoice?.takeIf { it.requestId == session.requestId } ?: RequestedInvoice(
            requestId = session.requestId,
            answer = scope.async {
                val fetch = currentCoroutineContext()[Job]
                lightningRepo.fetchLnurlInvoice(
                    data = request.data,
                    amountMsats = request.data.callbackAmountMsats(request.amountSats),
                ).onFailure {
                    mutex.withLock { if (latestInvoice?.answer === fetch) latestInvoice = null }
                }
            },
        ).also { latestInvoice = it }
    }?.answer?.await()

    private suspend fun handleDispatchError(
        op: InFlightOp,
        paymentRequest: String,
        error: Throwable,
    ) {
        val invoiceHash = op.invoiceHash
        when (val kind = classifyDispatchError(error)) {
            QuickPayDispatchClass.PRE_DISPATCH_REJECTION -> {
                mutex.withLock { settleRefusalLocked(op, error) }
            }
            QuickPayDispatchClass.DUPLICATE_PAYMENT,
            QuickPayDispatchClass.AMBIGUOUS,
            -> {
                // The node refuses a repeat before anything leaves, so a success from here on is another send's.
                if (kind == QuickPayDispatchClass.DUPLICATE_PAYMENT) mutex.withLock { op.refusedAsDuplicate = true }
                val rows = loadPaymentRows()
                val isEarlierSendTracked = mutex.withLock {
                    if (isSupersededLocked(op)) return@withLock false
                    settleAmbiguousLocked(
                        invoiceHash = invoiceHash,
                        paymentRequest = paymentRequest,
                        error = error,
                        rows = rows,
                        duplicate = kind == QuickPayDispatchClass.DUPLICATE_PAYMENT,
                    )
                }
                if (isEarlierSendTracked) resolveSettledEarlierSend(invoiceHash)
            }
        }
    }

    private suspend fun settleRefusalLocked(op: InFlightOp, error: Throwable) {
        val invoiceHash = op.invoiceHash
        if (opsByKey[invoiceHash] !== op) return
        val terminalError = if (op.dispatched) {
            QuickPayPaymentFailedError(invoiceHash, reason = null, paymentRequest = op.paymentRequest)
        } else {
            error
        }
        refundUnsentLocked(op, QuickPaySessionEvent.Error(terminalError, op.paymentRequest))
        emitErrorLocked(op, terminalError, op.paymentRequest)
        removeOpLocked(op)
    }

    private suspend fun refundUnsentLocked(op: InFlightOp, outcome: QuickPaySessionEvent) {
        if (!releaseUnsentReservationLocked(op.reservation, retryIoFailure = true)) {
            unsentRefunds[op.invoiceHash] = UnsentRefund(op.reservation, outcome)
        }
    }

    private suspend fun retryUnsentRefundLocked(invoiceHash: String): UnsentRefund? {
        val refund = unsentRefunds[invoiceHash] ?: return null
        if (!releaseUnsentReservationLocked(refund.reservation)) return refund
        unsentRefunds.remove(invoiceHash)
        return null
    }

    private suspend fun releaseUnsentReservationLocked(
        reservation: QuickPayLedgerRecord,
        retryIoFailure: Boolean = false,
    ): Boolean {
        val first = runSuspendCatching { spend.releaseReservation(reservation) }
        val release = if (retryIoFailure && first.exceptionOrNull() is IOException) {
            runSuspendCatching { spend.releaseReservation(reservation) }
        } else {
            first
        }
        return release.onFailure {
            Logger.warn(
                "Failed to release QuickPay reservation for '${reservation.invoicePaymentHash}'",
                it,
                context = TAG,
            )
        }.getOrDefault(false)
    }

    /** Settles a dispatch error, true when it tracked an earlier send of the invoice that QuickPay didn't make. */
    private suspend fun settleAmbiguousLocked(
        invoiceHash: String,
        paymentRequest: String,
        error: Throwable,
        rows: List<QuickPayReconcileRow>?,
        duplicate: Boolean,
    ): Boolean {
        val op = opsByKey[invoiceHash]
        // Marked dispatched right before the node would have got it, one that another phone's send stopped never left.
        val isUnsent = op?.dispatched == false || error is PaymentPendingException && error.isUnsent
        if (!duplicate && op != null && isUnsent) {
            if (error !is PaymentPendingException) {
                refundUnsentLocked(op, QuickPaySessionEvent.Error(error, paymentRequest))
                emitErrorLocked(op, error, paymentRequest)
                removeOpLocked(op)
                return false
            }
            // Refused for an earlier send of the invoice, which may have been paid since. A failed row proves nothing,
            // as the refusal can be for a retry of it still in flight, so anything else is tracked as pending.
            if (isEarlierSendPaid(invoiceHash, rows)) {
                val alreadyPaid = QuickPayAlreadyPaidError()
                refundUnsentLocked(op, QuickPaySessionEvent.Error(alreadyPaid, paymentRequest))
                emitErrorLocked(op, alreadyPaid, paymentRequest)
                removeOpLocked(op)
                return false
            }
            refundUnsentLocked(op, pendingOf(op))
            removeOpLocked(op)
            emitPendingLocked(op)
            return true
        }
        val record = spend.matching(invoiceHash)
        val match = record?.let { settlingRow(it, rows) }
        val applied = if (record != null && match != null) {
            applyAmbiguousLookupLocked(record, match, duplicate)
        } else {
            AmbiguousApply.UNCHANGED
        }
        val remaining = spend.matching(invoiceHash)
        if (remaining != null) {
            op?.dispatched = true
            op?.let { emitSentOrPendingLocked(it) }
            return false
        }
        if (op == null) return false
        when (applied) {
            AmbiguousApply.SUCCEEDED -> emitSuccessLocked(op, feePaidMsat = match?.feePaidMsat)
            AmbiguousApply.ALREADY_PAID -> emitErrorLocked(op, QuickPayAlreadyPaidError(), paymentRequest)
            AmbiguousApply.FAILED,
            AmbiguousApply.UNCHANGED,
            -> emitErrorLocked(op, error, paymentRequest)
        }
        removeOpLocked(op)
        return false
    }

    /**
     * Resolves the tracked earlier send of [invoiceHash] when its rail shows it settled, as its event may have been
     * handled before it was tracked, which no later event resolves.
     */
    private suspend fun resolveSettledEarlierSend(invoiceHash: String) {
        // Settled only when confirmed: once it succeeded, or once it failed with no attempt of it live on either rail.
        val event = runSuspendCatching { lightningRepo.settledSparkSendEvent(invoiceHash) }.getOrNull()
        val resolution = when (event) {
            is Event.PaymentSuccessful if event.paymentHash == invoiceHash ->
                PendingPaymentResolution.Success(invoiceHash)
            is Event.PaymentFailed if event.paymentHash == invoiceHash ->
                PendingPaymentResolution.Failure(invoiceHash, event.reason)
            else -> return
        }
        if (pendingPaymentRepo.isPending(invoiceHash)) pendingPaymentRepo.resolve(resolution)
    }

    // Spark tells a send as paid before its list, and so [rows], does.
    private fun isEarlierSendPaid(invoiceHash: String, rows: List<QuickPayReconcileRow>?): Boolean =
        lightningRepo.toldSparkSuccess(invoiceHash) != null || rows.orEmpty().any {
            it.isOutboundBolt11 && it.status == QuickPayReconcileRow.Status.SUCCEEDED &&
                it.invoicePaymentHash.equals(invoiceHash, ignoreCase = true)
        }

    private suspend fun detachSession(sessionId: String) {
        mutex.withLock {
            sessionFlows.remove(sessionId)
            unackedFailures.remove(sessionId)?.let { _unhandledFailures.tryEmit(it) }
            val op = opsByKey.values.firstOrNull { it.sessionId == sessionId } ?: return@withLock
            if (op.sessionId != sessionId) return@withLock
            op.sessionId = null
            if (op.dispatched) return@withLock
            op.job?.cancel()
            spend.release(op.invoiceHash)
            removeOpLocked(op)
        }
    }

    private suspend fun signalCompletionLocked(
        paymentId: String?,
        paymentHash: String?,
        success: Boolean,
        feePaidMsat: ULong? = null,
        failureReason: PaymentFailureReason? = null,
        rows: List<QuickPayReconcileRow>? = null,
    ): QuickPayCompletionOutcome {
        val keys = listOfNotNull(paymentId, paymentHash).filter { it.isNotBlank() }
        if (keys.isEmpty()) return QuickPayCompletionOutcome.None

        val snapshot = spend.snapshot()
        if (!snapshot.supported) return QuickPayCompletionOutcome.None
        val ledger = snapshot.ledger ?: return QuickPayCompletionOutcome.None
        val index = keys.firstNotNullOfOrNull { ledger.recordIndex(it) } ?: return QuickPayCompletionOutcome.None
        val record = ledger.records[index]
        if (unsentRefunds[record.invoicePaymentHash]?.reservation == record) return QuickPayCompletionOutcome.None
        val op = opsByKey[record.invoicePaymentHash] ?: record.paymentId?.let { opsByKey[it] }
        if (!success && !isAttributedFailure(record, op, paymentId, paymentHash)) {
            return QuickPayCompletionOutcome(requestId = op?.requestId)
        }
        if (!success && isFailureContradicted(record, rows)) {
            op?.isFailureTold = true
            op?.failureReason = failureReason
            return QuickPayCompletionOutcome(requestId = op?.requestId, isHeld = op != null)
        }
        if (success && op != null && !op.dispatched) {
            // QuickPay sent nothing yet, so the success is an earlier send's: the invoice is paid, and not by QuickPay.
            spend.release(record.invoicePaymentHash)
            emitErrorLocked(op, QuickPayAlreadyPaidError(), op.paymentRequest)
            removeOpLocked(op)
            return QuickPayCompletionOutcome.None
        }

        // Another send's payment doesn't count against the limit, while the screen still shows how it ended.
        val isUncounted = success && op != null && isPaidByEarlierSend(op)
        if (isUncounted) spend.release(record.invoicePaymentHash) else spend.settle(keys, success)

        val kind = if (isUncounted) {
            QuickPayCompletionKind.NONE
        } else if (success) {
            QuickPayCompletionKind.SETTLED_SUCCESS
        } else {
            QuickPayCompletionKind.SETTLED_FAILURE
        }
        var sessionNotified = false
        if (op != null) {
            sessionNotified = if (success) {
                emitSuccessLocked(op, feePaidMsat)
            } else {
                emitErrorLocked(
                    op,
                    QuickPayPaymentFailedError(
                        paymentHash = record.invoicePaymentHash,
                        reason = failureReason,
                        paymentRequest = op.paymentRequest,
                    ),
                    op.paymentRequest,
                )
            }
            removeOpLocked(op)
        }
        return QuickPayCompletionOutcome(
            kind = kind,
            invoicePaymentHash = record.invoicePaymentHash,
            sessionNotified = sessionNotified,
            requestId = op?.requestId,
        )
    }

    /** Whether another send paid the invoice of [op]: the node refused it as a repeat, or Spark was never given it. */
    private fun isPaidByEarlierSend(op: InFlightOp): Boolean = op.refusedAsDuplicate || isPaidByEarlierSparkSend(op)

    private fun isPaidByEarlierSparkSend(op: InFlightOp): Boolean =
        op.sparkMark?.let { lightningRepo.isPaidByEarlierSparkSend(op.invoiceHash, it) } == true

    /**
     * The payment that settles [record], as paid once Spark told so and else as [rows] have it. Asked after [rows] were
     * read, as they can still show only an earlier try that failed.
     */
    private fun settlingRow(record: QuickPayLedgerRecord, rows: List<QuickPayReconcileRow>?): QuickPayReconcileRow? {
        val paid = lightningRepo.toldSparkSuccess(record.invoicePaymentHash)
            ?: return rows?.let { pickLedgerMatch(record, it) }
        return QuickPayReconcileRow(
            paymentId = record.invoicePaymentHash,
            invoicePaymentHash = record.invoicePaymentHash,
            isOutboundBolt11 = true,
            status = QuickPayReconcileRow.Status.SUCCEEDED,
            feePaidMsat = paid.feePaidMsat,
        )
    }

    private fun isFailureContradicted(
        record: QuickPayLedgerRecord,
        rows: List<QuickPayReconcileRow>?,
    ): Boolean {
        // ldk-node keys outbound bolt11 payments by invoice hash, so a delayed failure event from an
        // older same-hash attempt is indistinguishable by payload. Trust the current LDK row instead:
        // if it is pending or succeeded, this failure signal is stale and must not settle the record.
        // Without rows the payment can still go through, so it doesn't settle the record either.
        val match = settlingRow(record, rows) ?: return rows == null
        return match.status != QuickPayReconcileRow.Status.FAILED
    }

    private fun isAttributedFailure(
        record: QuickPayLedgerRecord,
        op: InFlightOp?,
        paymentId: String?,
        paymentHash: String?,
    ): Boolean {
        if (record.paymentId != null && (record.paymentId == paymentId || record.paymentId == paymentHash)) {
            return true
        }
        if (op?.dispatched == true &&
            (paymentHash == record.invoicePaymentHash || paymentId == record.invoicePaymentHash)
        ) {
            return true
        }
        if (record.phase == QuickPayRecordPhase.SUBMITTED &&
            (paymentHash == record.invoicePaymentHash || paymentId == record.invoicePaymentHash)
        ) {
            return true
        }
        return false
    }

    private suspend fun applyAmbiguousLookupLocked(
        record: QuickPayLedgerRecord,
        match: QuickPayReconcileRow,
        duplicate: Boolean,
    ): AmbiguousApply {
        return when (match.status) {
            QuickPayReconcileRow.Status.PENDING -> AmbiguousApply.UNCHANGED
            QuickPayReconcileRow.Status.SUCCEEDED -> {
                val isFreshDuplicate = duplicate &&
                    record.phase == QuickPayRecordPhase.SUBMITTING &&
                    record.paymentId == null
                // Any other repeat that the node refused is of QuickPay's own send, which counts whatever Spark tells.
                val isEarlierSend = !duplicate &&
                    opsByKey[record.invoicePaymentHash]?.let { isPaidByEarlierSparkSend(it) } == true
                if (isFreshDuplicate || isEarlierSend) {
                    spend.release(record.invoicePaymentHash)
                } else {
                    spend.drop(record.invoicePaymentHash)
                }
                if (isFreshDuplicate) AmbiguousApply.ALREADY_PAID else AmbiguousApply.SUCCEEDED
            }
            QuickPayReconcileRow.Status.FAILED -> {
                val attributed = isAttributedFailure(
                    record,
                    opsByKey[record.invoicePaymentHash],
                    match.paymentId,
                    match.invoicePaymentHash,
                )
                if (!attributed) {
                    return AmbiguousApply.UNCHANGED
                }
                // ldk-node inserts the row as FAILED and returns PaymentSendingFailed without
                // enqueueing a public PaymentFailed event, so release right away: no follow-up
                // event will ever settle this record.
                spend.release(record.invoicePaymentHash)
                AmbiguousApply.FAILED
            }
        }
    }

    private suspend fun reconcileLocked(listing: QuickPayListing) {
        val kept = opsByKey.values.map { it.invoiceHash }.toSet() + listing.unread
        val unsent = unsentRefunds.values.map { it.reservation }.toSet()
        spend.applyReconcile(listing.rows, kept, unsent) { record, match ->
            !isFailureContradicted(record, listing.rows) &&
                isAttributedFailure(
                    record,
                    opsByKey[record.invoicePaymentHash],
                    match.paymentId,
                    match.invoicePaymentHash,
                )
        }
    }

    private fun recoveredOp(
        session: QuickPaySession,
        invoice: ResolvedInvoice,
        invoiceHash: String,
        open: QuickPayLedgerRecord,
    ) = InFlightOp(
        invoiceHash = invoiceHash,
        displaySats = invoice.amountSats,
        reservation = open,
        valueCents = BigDecimal.valueOf(open.amountCents),
        paymentRequest = invoice.bolt11,
        dispatched = true,
        requestId = session.requestId,
        sessionId = session.id,
        job = null,
        paymentId = open.paymentId,
    )

    private fun reject(sessionId: String?, amountSats: ULong, reason: QuickPayRejection) {
        Logger.info("Skipping QuickPay pay of '$amountSats' sats for '$reason'", context = TAG)
        emitToSession(sessionId, QuickPaySessionEvent.FallBackToConfirm)
    }

    private fun registerOpLocked(op: InFlightOp) {
        latestOp = op
        endedBeforeEvent -= op.invoiceHash
        opsByKey[op.invoiceHash] = op
        op.paymentId?.takeIf { it.isNotBlank() && it != op.invoiceHash }?.let { opsByKey[it] = op }
    }

    /** True when a later pay registered its own op for this op's invoice, which this op's dispatch must not touch. */
    private fun isSupersededLocked(op: InFlightOp): Boolean = opsByKey[op.invoiceHash].let { it != null && it !== op }

    private fun removeOpLocked(op: InFlightOp) {
        opsByKey.entries.removeAll { it.value === op }
        if (latestOp === op && op.outcome == null) latestOp = null
    }

    private fun emitPendingLocked(op: InFlightOp) {
        if (op.settled.isCompleted || op.emitted) return
        val sessionId = op.sessionId ?: return
        op.emitted = true
        pendingPaymentRepo.track(op.invoiceHash)
        emitToSession(sessionId, pendingOf(op))
        op.settled.complete(Unit)
    }

    // Only shows it: what settles the payment is its event, which can still wait for its turn.
    private fun emitSentOrPendingLocked(op: InFlightOp) {
        val paid = lightningRepo.toldSparkSuccess(op.invoiceHash)
        if (paid == null || op.emitted) emitPendingLocked(op) else emitSuccessLocked(op, paid.feePaidMsat)
    }

    private fun pendingOf(op: InFlightOp) = QuickPaySessionEvent.Pending(
        paymentHash = op.invoiceHash,
        amount = op.displaySats.toLong(),
        paymentRequest = op.paymentRequest,
    )

    /** What [op] shows once Spark told it as paid, null until then. */
    private fun toldSuccessOf(op: InFlightOp): QuickPaySessionEvent.Success? =
        lightningRepo.toldSparkSuccess(op.invoiceHash)?.let { successOf(op, it.feePaidMsat) }

    private fun successOf(op: InFlightOp, feePaidMsat: ULong?) = QuickPaySessionEvent.Success(
        paymentHash = op.invoiceHash,
        amountWithFee = (op.displaySats.safe() + msatFloorOf(feePaidMsat ?: 0u).safe()).toLong(),
    )

    private fun emitSuccessLocked(op: InFlightOp, feePaidMsat: ULong?): Boolean {
        val success = successOf(op, feePaidMsat)
        op.outcome = success
        if (op.emitted) {
            op.settled.complete(Unit)
            return false
        }
        op.emitted = true
        val notified = emitToSession(op.sessionId, success)
        op.settled.complete(Unit)
        return notified
    }

    private fun emitErrorLocked(op: InFlightOp, error: Throwable, paymentRequest: String?): Boolean {
        val failure = QuickPaySessionEvent.Error(error, paymentRequest)
        op.outcome = failure
        if (op.emitted) {
            op.settled.complete(Unit)
            return false
        }
        op.emitted = true
        val sessionId = op.sessionId
        // Register before delivery so a collector resumed inside tryEmit cannot acknowledge
        // ahead of the insertion, which would leave a stale entry flushing a duplicate toast.
        if (sessionId != null) {
            unackedFailures[sessionId] = error
        }
        val notified = emitToSession(sessionId, failure)
        if (!notified && sessionId != null) {
            unackedFailures.remove(sessionId)
        }
        op.settled.complete(Unit)
        return notified
    }

    /**
     * What the paired watch spent on [day]; a count that cannot be read, or that a paired watch has not sent yet,
     * fills the day, so the user swipes.
     */
    private suspend fun watchCents(day: String): Long = runSuspendCatching {
        LinkGuards.pairedPeerCents(watchGuards.isWatchPaired(), watchGuards.watchQuickPay(), day)
    }.onFailure { Logger.warn("Failed to read the watch's QuickPay count", it, context = TAG) }
        .getOrDefault(LinkGuards.MAX_CENTS)

    private suspend fun readSettings(): SettingsData? = runSuspendCatching { settingsStore.data.first() }
        .onFailure { Logger.warn("Failed to read QuickPay settings", it, context = TAG) }
        .getOrNull()

    private fun settingsRejection(settings: SettingsData?, amountSats: ULong): QuickPayRejection? = when {
        settings == null -> QuickPayRejection.SETTINGS_UNREADABLE
        !settings.isQuickPayEnabled -> QuickPayRejection.DISABLED
        amountSats == 0uL -> QuickPayRejection.ZERO_AMOUNT
        else -> null
    }

    private fun evaluateReserve(amountSats: ULong, settings: SettingsData): ReserveDecision {
        settingsRejection(settings, amountSats)?.let { return ReserveDecision.Rejected(it) }
        val thresholdSats = currencyRepo.convertFiatToSats(settings.quickPayAmount.toDouble(), USD).getOrNull()
        if (thresholdSats == null || thresholdSats == 0uL) {
            return ReserveDecision.Rejected(QuickPayRejection.NO_THRESHOLD)
        }
        if (amountSats > thresholdSats) return ReserveDecision.Rejected(QuickPayRejection.OVER_THRESHOLD)
        val converted = currencyRepo.convertSatsToFiat(amountSats.toLong(), USD).getOrNull()
            ?: return ReserveDecision.ConversionFailed
        return ReserveDecision.Allowed(
            PreparedReserve(
                amountCents = quickPayReserveCents(converted.toUsdCents(), settings.quickPayAmount, amountSats),
                capCents = quickPayCapCents(settings.quickPayAmount, settings.quickPayDailyLimitMultiplier),
                valueCents = converted.value.movePointRight(2),
            ),
        )
    }

    private suspend fun loadPaymentRows(): List<QuickPayReconcileRow>? =
        runSuspendCatching { paymentLookup.rows() }.getOrNull()

    private suspend fun loadListing(paymentHashes: Set<String>): QuickPayListing =
        runSuspendCatching { paymentLookup.listing(paymentHashes) }
            .getOrElse { QuickPayListing(rows = emptyList(), unread = paymentHashes) }

    /** The payments that can tell how the one of [invoiceHash] ended, null while one that can't be read may be its. */
    private suspend fun rowsOf(invoiceHash: String): List<QuickPayReconcileRow>? =
        loadListing(setOf(invoiceHash)).takeUnless { invoiceHash in it.unread }?.rows

    private fun emitToSession(sessionId: String?, event: QuickPaySessionEvent): Boolean {
        if (sessionId == null) return false
        val flow = sessionFlows[sessionId] ?: return false
        return flow.subscriptionCount.value > 0 && flow.tryEmit(event)
    }

    private data class InFlightOp(
        val invoiceHash: String,
        val displaySats: ULong,
        val reservation: QuickPayLedgerRecord,
        val valueCents: BigDecimal,
        val paymentRequest: String,
        var dispatched: Boolean,
        var requestId: String,
        @Volatile var sessionId: String?,
        var job: Job?,
        var paymentId: String?,
        var rejection: QuickPayRejection? = null,
        var refusedAsDuplicate: Boolean = false,
        /** The [LightningRepo.sparkSendMark] as it was authorized, null for one this launch didn't send. */
        var sparkMark: Long? = null,
        /** Whether a failure was told while the payment could still go through, with its [failureReason]. */
        var isFailureTold: Boolean = false,
        var failureReason: PaymentFailureReason? = null,
        var emitted: Boolean = false,
        var outcome: QuickPaySessionEvent? = null,
        val settled: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private class RequestedInvoice(val requestId: String, val answer: Deferred<Result<LightningInvoice>>)

    private data class OpenPayment(val recordId: String, val invoiceHash: String, val isDispatched: Boolean)

    private class EndedPayment(
        val resolution: PendingPaymentResolution,
        val untoldFailure: QuickPayPaymentFailedError?,
    )

    private data class UnsentRefund(val reservation: QuickPayLedgerRecord, val outcome: QuickPaySessionEvent)

    private data class ResolvedInvoice(
        val bolt11: String,
        val amountSats: ULong,
        val parseError: Throwable?,
    )

    private data class PreparedReserve(
        val amountCents: Long,
        val capCents: Long,
        val valueCents: BigDecimal,
    )

    private sealed interface ReserveDecision {
        data class Allowed(val prepared: PreparedReserve) : ReserveDecision
        data class Rejected(val reason: QuickPayRejection) : ReserveDecision
        data object ConversionFailed : ReserveDecision
    }

    private enum class QuickPayRejection {
        DISABLED,
        ZERO_AMOUNT,
        NO_THRESHOLD,
        OVER_THRESHOLD,
        DAILY_CAP,
        RESERVE_FAILED,
        SETTINGS_UNREADABLE,
    }

    private enum class PreparePayResult { LIVE, RECOVERED, FRESH, REJECTED }

    private enum class AmbiguousApply { UNCHANGED, SUCCEEDED, ALREADY_PAID, FAILED }

    private sealed interface SettingsCommand {
        data class Request(val change: QuickPayChange, val result: CompletableDeferred<Result<Unit>>) : SettingsCommand
        data class Apply(
            val authorization: QuickPayAuthorization,
            val result: CompletableDeferred<Result<Unit>>,
        ) : SettingsCommand
        data object Cancel : SettingsCommand
    }
}

/**
 * A pending PIN or biometric check before [change] is saved. Compared by identity, so only the instance the repo
 * issued can save its change.
 */
@Immutable
class QuickPayAuthorization(
    val change: QuickPayChange,
    val useBiometrics: Boolean,
)

/** One QuickPay setting the user asked to change, with its new value. */
sealed interface QuickPayChange {
    fun isRaise(settings: SettingsData): Boolean
    fun applyTo(settings: SettingsData): SettingsData

    data class Enabled(val value: Boolean) : QuickPayChange {
        override fun isRaise(settings: SettingsData) = value && !settings.isQuickPayEnabled
        override fun applyTo(settings: SettingsData) = settings.copy(isQuickPayEnabled = value)
    }

    data class Amount(val value: Int) : QuickPayChange {
        override fun isRaise(settings: SettingsData) = value > settings.quickPayAmount
        override fun applyTo(settings: SettingsData) = settings.copy(quickPayAmount = value)
    }

    data class DailyLimitMultiplier(val value: Int) : QuickPayChange {
        override fun isRaise(settings: SettingsData) = value > settings.quickPayDailyLimitMultiplier
        override fun applyTo(settings: SettingsData) = settings.copy(quickPayDailyLimitMultiplier = value)
    }
}

fun interface QuickPayInvoiceParser {
    fun parse(bolt11: String): String?
}

fun interface QuickPayPaymentLookup {
    /** The payments of both rails, null while either can't list its own. */
    suspend fun rows(): List<QuickPayReconcileRow>?

    /** The payments of the rails that can list theirs, to tell how those of [paymentHashes] ended. */
    suspend fun listing(paymentHashes: Set<String>): QuickPayListing =
        rows()?.let { QuickPayListing(it) } ?: QuickPayListing(rows = emptyList(), unread = paymentHashes)
}

/** Listed payments, and in [unread] the hashes that a rail which can't list its own may have a send of. */
data class QuickPayListing(val rows: List<QuickPayReconcileRow>, val unread: Set<String> = emptySet())

/** One showing of the QuickPay screen. [requestId] stays the same when the screen opens again for its request. */
data class QuickPaySession(val id: String = UUID.randomUUID().toString(), val requestId: String = id)

sealed interface QuickPayPayRequest {
    val amountSats: ULong

    data class Bolt11(
        val bolt11: String,
        override val amountSats: ULong,
    ) : QuickPayPayRequest

    data class LnurlPay(
        val data: LnurlPayData,
        override val amountSats: ULong,
    ) : QuickPayPayRequest
}

sealed interface QuickPaySessionEvent {
    data class Success(
        val paymentHash: String,
        val amountWithFee: Long,
    ) : QuickPaySessionEvent

    data class Pending(
        val paymentHash: String,
        val amount: Long,
        val paymentRequest: String,
    ) : QuickPaySessionEvent

    data object FallBackToConfirm : QuickPaySessionEvent

    data class Error(
        val error: Throwable,
        val paymentRequest: String?,
    ) : QuickPaySessionEvent
}

enum class QuickPayCompletionKind {
    NONE,
    SETTLED_SUCCESS,
    SETTLED_FAILURE,
}

data class QuickPayCompletionOutcome(
    val kind: QuickPayCompletionKind = QuickPayCompletionKind.NONE,
    val invoicePaymentHash: String? = null,
    /** Whether the user was told how it ended, so that nothing else has to. */
    val sessionNotified: Boolean = false,
    /** The request that the payment belongs to, if it's known here. See [isOfEarlierPayment]. */
    val requestId: String? = null,
    /** Whether the payment stays pending despite the failure, as it may still go through. QuickPay tells its end. */
    val isHeld: Boolean = false,
) {
    val wasQuickPay: Boolean get() = kind != QuickPayCompletionKind.NONE

    /** Whether QuickPay's screen shows how the payment ended, also when it isn't counted against the limit. */
    val isShownByQuickPay: Boolean get() = wasQuickPay || requestId != null

    /** Whether the failure was an earlier payment's of the invoice, which the payment of [requestId] still pays. */
    val isOfEarlierPayment: Boolean get() = !wasQuickPay && requestId != null

    companion object {
        val None = QuickPayCompletionOutcome()
    }
}

class QuickPayConversionError : AppError("Currency conversion failed")

class QuickPayAlreadyPaidError : AppError("Invoice already paid")

class QuickPayChangeNotPendingError : AppError("QuickPay change is not the pending check")

class QuickPayPaymentFailedError(
    val paymentHash: String,
    val reason: PaymentFailureReason?,
    val paymentRequest: String?,
) : AppError(reason?.name)

internal data class SpendSnapshot(
    val spentCents: Long,
    val supported: Boolean,
    val ledger: QuickPayLedger?,
)

internal fun classifyDispatchError(error: Throwable): QuickPayDispatchClass {
    // Spark refuses only before anything leaves the wallet.
    if (generateSequence(error) { it.cause }.any { it is SparkError.SendRefused }) {
        return QuickPayDispatchClass.PRE_DISPATCH_REJECTION
    }
    return when (error.asNodeException()) {
        is NodeException.InvalidInvoice,
        is NodeException.InvalidAmount,
        is NodeException.InvalidPaymentHash,
        is NodeException.InvalidPaymentId,
        is NodeException.InvalidNetwork,
        -> QuickPayDispatchClass.PRE_DISPATCH_REJECTION
        is NodeException.DuplicatePayment -> QuickPayDispatchClass.DUPLICATE_PAYMENT
        else -> QuickPayDispatchClass.AMBIGUOUS
    }
}

enum class QuickPayDispatchClass {
    PRE_DISPATCH_REJECTION,
    DUPLICATE_PAYMENT,
    AMBIGUOUS,
}

data class QuickPayReconcileRow(
    val paymentId: String,
    val invoicePaymentHash: String,
    val isOutboundBolt11: Boolean,
    val status: Status,
    /** What it cost, where the one that tells of it knows. */
    val feePaidMsat: ULong? = null,
) {
    enum class Status { SUCCEEDED, FAILED, PENDING }

    constructor(payment: PaymentDetails) : this(
        paymentId = payment.id,
        invoicePaymentHash = when (val kind = payment.kind) {
            is PaymentKind.Bolt11 -> kind.hash
            else -> payment.id
        },
        isOutboundBolt11 = payment.direction == PaymentDirection.OUTBOUND && payment.kind is PaymentKind.Bolt11,
        status = when (payment.status) {
            PaymentStatus.SUCCEEDED -> Status.SUCCEEDED
            PaymentStatus.FAILED -> Status.FAILED
            PaymentStatus.PENDING -> Status.PENDING
        },
        feePaidMsat = payment.feePaidMsat,
    )
}

private fun quickPayThresholdCents(thresholdUsd: Int): Long = thresholdUsd.toLong() * 100L

private fun quickPayCapCents(thresholdUsd: Int, multiplier: Int): Long =
    quickPayThresholdCents(thresholdUsd) * multiplier.toLong()

private fun quickPayReserveCents(
    convertedCents: Long,
    thresholdUsd: Int,
    amountSats: ULong,
): Long {
    val clamped = minOf(convertedCents, quickPayThresholdCents(thresholdUsd))
    if (amountSats == 0uL) return clamped
    return maxOf(clamped, 1L)
}
