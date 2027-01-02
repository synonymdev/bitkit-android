package to.bitkit.ui.screens.wallets.send

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.R
import to.bitkit.ext.isBroadcastConnectivityFailure
import to.bitkit.ext.isHardwareBroadcastNotSubmitted
import to.bitkit.ext.isHardwareBroadcastRefusalForNavigation
import to.bitkit.ext.isHwDeviceBusy
import to.bitkit.ext.isHwFirmwareError
import to.bitkit.ext.isHwSessionFailure
import to.bitkit.ext.isHwUserCancellation
import to.bitkit.ext.isJadeDeviceLocked
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.HwFundingBroadcastResult
import to.bitkit.models.HwFundingSignedTx
import to.bitkit.models.HwFundingTransaction
import to.bitkit.models.HwWallet
import to.bitkit.models.Toast
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.HwPassphraseMismatchError
import to.bitkit.repositories.HwPassphraseRequiredError
import to.bitkit.repositories.HwRestoreOutcome
import to.bitkit.repositories.HwRetainOutcome
import to.bitkit.repositories.HwRetainedSend
import to.bitkit.repositories.HwRetainedSendReplacement
import to.bitkit.repositories.HwRetainedSendRepo
import to.bitkit.repositories.HwWalletMismatchError
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.PreActivityMetadataRepo
import to.bitkit.services.CoreService
import to.bitkit.services.HardwarePaymentOwnership
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import to.bitkit.utils.HwErrorPresenter
import to.bitkit.utils.Logger
import to.bitkit.utils.SignedTransactionId
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class HwSendViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val hwWalletRepo: HwWalletRepo,
    private val preActivityMetadataRepo: PreActivityMetadataRepo,
    private val coreService: CoreService,
    private val activityRepo: ActivityRepo,
    private val hwRetainedSendRepo: HwRetainedSendRepo,
    private val hardwarePaymentOwnership: HardwarePaymentOwnership,
) : ViewModel() {
    private companion object {
        const val TAG = "HwSendViewModel"
        val COMPOSE_TIMEOUT = 45.seconds
        val SIGN_TIMEOUT = 120.seconds
        val BROADCAST_TIMEOUT = 120.seconds
        val OBSERVE_TIMEOUT = 30.seconds
        val DISCONNECT_TIMEOUT = 30.seconds
    }

    val wallets: StateFlow<ImmutableList<HwWallet>>
        get() = hwWalletRepo.wallets

    private val _uiState = MutableStateFlow(HwSendUiState())
    val uiState = _uiState.asStateFlow()

    private val pendingResult = MutableStateFlow<HwSendResult?>(null)
    val results = pendingResult.filterNotNull()

    private var pendingBroadcast: PendingHwSendBroadcast? = null
    private var signingWalletId: String? = null
    private var signingSession: Long? = null
    private var signingJob: Job? = null
    private var signingAttempt = 0
    private var passphraseJob: Job? = null
    private var retainedSendConsent: RetainedSendConsent? = null
    private var isRetainedSendConsentEnded = false

    private val isOperationInFlight: Boolean
        get() = pendingResult.value != null || _uiState.value.isSigning || signingJob?.isActive == true

    fun warmUp(walletId: String) {
        hwWalletRepo.warmUpKnownDevice(walletId)
    }

    /**
     * Signs [request] and sends it. A new signature needs [maySign], asked before the device is connected and again
     * right before it signs, as connecting can take minutes. One there is already doesn't.
     */
    fun signAndBroadcast(
        request: HwSendRequest,
        payRequest: suspend (HwFundingSignedTx) -> HwRequestPayment = { HwRequestPayment.NotSent },
        beginPaymentSubmission: () -> (() -> Unit) = { {} },
        session: Long? = null,
        maySign: suspend () -> Boolean = { true },
    ) {
        if (isOperationInFlight) return
        // A different request ends it. Otherwise it lasts until a new transaction is signed and retained.
        val consent = retainedSendConsent?.takeIf { request.paymentRequestId == null && it.matches(request) }
        retainedSendConsent = consent
        signingWalletId = request.walletId
        signingSession = session
        _uiState.update { it.copy(isSigning = true) }
        val attempt = ++signingAttempt
        signingJob = viewModelScope.launch {
            val finishSubmission = beginPaymentSubmission()
            try {
                val isAlone = hardwarePaymentOwnership.runExclusively(request.walletId) {
                    signAndSend(request, payRequest, consent, maySign, attempt)
                }
                if (!isAlone) {
                    // The session belongs to the payment that runs, so cancel() must leave it connected.
                    signingWalletId = null
                    showOperationInProgress()
                }
            } finally {
                finishSubmission()
                // A cancelled job can outlive cancel() while a device call returns, and must not
                // reset the state of a signing attempt started after it.
                if (signingAttempt == attempt) {
                    _uiState.update { it.copy(isSigning = false, isConnectingDevice = false) }
                    signingJob = null
                }
            }
        }
    }

    private suspend fun signAndSend(
        request: HwSendRequest,
        payRequest: suspend (HwFundingSignedTx) -> HwRequestPayment,
        consent: RetainedSendConsent?,
        maySign: suspend () -> Boolean,
        attempt: Int,
    ) {
        runCatching {
            if (pendingBroadcast?.blocks(request) == true) {
                showOperationInProgress()
                return@runCatching
            }
            val replacement = when (request.paymentRequestId) {
                null -> prepareRetainedSend(request, consent) ?: return@runCatching
                else -> HwRetainedSendReplacement.None
            }
            var pending = pendingBroadcast?.takeIf { it.matches(request) }
            if (pending == null && hwWalletRepo.needsPassphrase(request.walletId)) {
                _uiState.update { it.copy(isPassphraseRequired = true) }
                return@runCatching
            }
            if (pending == null) {
                if (!isAllowed(maySign)) return@runCatching
                val signedTx = prepareSignedTransaction(
                    walletId = request.walletId,
                    address = request.address,
                    amountSats = request.amountSats,
                    satsPerVByte = request.satsPerVByte,
                    maySign = maySign,
                ) ?: return@runCatching
                pending = PendingHwSendBroadcast(request, signedTx, replacement = replacement)
                pendingBroadcast = pending
                _uiState.update { it.copy(hasPendingBroadcast = true) }
            }
            if (request.paymentRequestId != null) {
                handOver(pending, payRequest, attempt)
            } else {
                completeSend(request, broadcast(pending), attempt)
            }
        }.onFailure {
            if (it is CancellationException && it !is TimeoutCancellationException) throw it
            settleFailure(it, request, attempt)
        }
    }

    private suspend fun showOperationInProgress() = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = HwErrorPresenter.userMessage(context, HwSendInProgressError()),
    )

    private fun clearPendingBroadcast() {
        pendingBroadcast = null
        _uiState.update { it.copy(hasPendingBroadcast = false) }
    }

    private suspend fun prepareRetainedSend(
        request: HwSendRequest,
        consent: RetainedSendConsent?,
    ): HwRetainedSendReplacement? {
        // Deletes nothing, so an attempt that signs nothing leaves the original guarded by its record.
        // Bytes already signed under that decision and held in this sheet need no new warning.
        pendingBroadcast?.takeIf { it.matches(request) && !it.hasAttemptedBroadcast }?.replacement
            ?.takeIf { it != HwRetainedSendReplacement.None }
            ?.let { return it }
        // Not read here: an entry that cannot be read is overwritten at retain time, once there are new bytes.
        if (consent != null) return HwRetainedSendReplacement.Consented
        val record = hwRetainedSendRepo.record(request.walletId).getOrThrow()
        if (record?.isSamePayment(request.address, request.amountSats) == true) {
            pendingBroadcast = PendingHwSendBroadcast(
                request,
                record.signedTx,
                hasAttemptedBroadcast = true,
            )
            _uiState.update { it.copy(hasPendingBroadcast = true) }
            return HwRetainedSendReplacement.None
        }
        if (record?.observed == false) {
            ToastEventBus.send(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.hardware__send_broadcast_uncertain_title),
                description = context.getString(R.string.hardware__send_broadcast_uncertain_text),
            )
            return null
        }
        _uiState.update { it.copy(hasPendingBroadcast = pendingBroadcast != null) }
        // An observed record for another payment is resolved, so these new bytes may replace it.
        return if (record != null) HwRetainedSendReplacement.ObservedRecord else HwRetainedSendReplacement.None
    }

    private suspend fun releaseRetainedSend(walletId: String) {
        hwRetainedSendRepo.release(walletId)
            .onFailure { Logger.warn("Failed to release retained hardware send for '$walletId'", it, context = TAG) }
    }

    /** Returns what the restore did, or null when none ran or it failed. */
    private suspend fun undoRetainBeforeDispatch(
        payment: PendingHwSendBroadcast,
        outcome: HwRetainOutcome?,
    ): HwRestoreOutcome? = when (outcome) {
        HwRetainOutcome.Stored -> {
            releaseRetainedSend(payment.request.walletId)
            null
        }
        is HwRetainOutcome.Replaced -> restoreRetainedSend(outcome.previous, payment.signedTx)
        // A record from an earlier attempt still guards it, and an unreadable one has nothing to put back.
        HwRetainOutcome.AlreadyHeld, HwRetainOutcome.ReplacedUnreadableEntry, null -> null
    }

    /** Returns what the restore did, or null when none ran or it failed. */
    private suspend fun releaseOrRestoreRetainedSend(payment: PendingHwSendBroadcast): HwRestoreOutcome? {
        val outcome = payment.retainOutcome
        // The payment an older record guards is still unknown, so it comes back rather than leaving nothing.
        if (outcome is HwRetainOutcome.Replaced) return restoreRetainedSend(outcome.previous, payment.signedTx)
        releaseRetainedSend(payment.request.walletId)
        return null
    }

    private suspend fun restoreRetainedSend(previous: HwRetainedSend, signedTx: HwFundingSignedTx): HwRestoreOutcome? =
        // A failed restore only leaves the new bytes as the record, so the next attempt rebroadcasts or warns.
        hwRetainedSendRepo.restore(previous, signedTx.serializedTx)
            .onFailure {
                Logger.warn("Failed to restore retained hardware send for '${previous.walletId}'", it, context = TAG)
            }
            .getOrNull()

    private suspend fun completeSend(
        request: HwSendRequest,
        result: HwFundingBroadcastResult,
        attempt: Int,
        isPending: Boolean = false,
    ) {
        if (request.paymentRequestId == null) releaseRetainedSend(request.walletId)
        if (signingAttempt != attempt) return
        runSuspendCatching { persistResult(request, result, isPending) }
            .onFailure { Logger.error("Failed to persist hardware send result", it, context = TAG) }
        if (signingAttempt != attempt) return
        pendingResult.update {
            HwSendResult(
                request.walletId,
                result.txId,
                request.amountSats,
                isPending,
                signingSession,
            )
        }
    }

    /** Paykit keeps what it was handed and broadcasts it, so a request's transaction is never retained here. */
    private suspend fun handOver(
        payment: PendingHwSendBroadcast,
        payRequest: suspend (HwFundingSignedTx) -> HwRequestPayment,
        attempt: Int,
    ) {
        _uiState.update { it.copy(isBroadcastUnresolved = true) }
        val signedTx = payment.signedTx
        when (val paid = payRequest(signedTx)) {
            is HwRequestPayment.Sent -> completeSend(
                payment.request,
                HwFundingBroadcastResult(paid.txId, signedTx.miningFeeSats, signedTx.feeRate, signedTx.totalSpent),
                attempt,
                paid.isPending,
            )

            HwRequestPayment.NotSent -> _uiState.update { it.copy(isBroadcastUnresolved = false) }
            HwRequestPayment.Changed -> {
                clearPendingBroadcast()
                _uiState.update { it.copy(isBroadcastUnresolved = false) }
            }
        }
    }

    private suspend fun broadcast(payment: PendingHwSendBroadcast): HwFundingBroadcastResult {
        _uiState.update { it.copy(isBroadcastUnresolved = true) }
        val retainOutcome = retainBeforeDispatch(payment)
        return withTimeout(BROADCAST_TIMEOUT) {
            pendingBroadcast = payment.copy(
                hasAttemptedBroadcast = true,
                // Signing anew can give bytes identical to the held record, and those may already be out.
                dispatch = if (payment.hasAttemptedBroadcast || retainOutcome == HwRetainOutcome.AlreadyHeld) {
                    HwSendDispatch.Retry
                } else {
                    HwSendDispatch.FirstAttempt
                },
                retainOutcome = retainOutcome,
            )
            hwWalletRepo.broadcastFunding(payment.signedTx)
        }.getOrThrow()
    }

    private suspend fun retainBeforeDispatch(payment: PendingHwSendBroadcast): HwRetainOutcome {
        val request = payment.request
        val sendContext = currentCoroutineContext()
        // Not cancellable, so a replacement that was written is known and is undone if the send stopped meanwhile.
        val outcome = withContext(NonCancellable) {
            hwRetainedSendRepo.retain(
                request.walletId,
                request.address,
                request.amountSats,
                payment.signedTx,
                payment.replacement,
            ).getOrThrow().also { if (!sendContext.isActive) undoRetainBeforeDispatch(payment, it) }
        }
        sendContext.ensureActive()
        // The new bytes hold the record now, so a Retry refers to them. Only restoring the old record gives it back.
        retainedSendConsent = null
        return outcome
    }

    fun submitPassphrase(
        walletId: String,
        passphrase: String,
        onReady: () -> Unit,
    ) {
        if (passphrase.isEmpty()) return
        val state = _uiState.value
        if (!state.isPassphraseRequired) return
        if (state.isVerifyingPassphrase) return
        if (passphraseJob?.isActive == true) return

        _uiState.update { it.copy(isVerifyingPassphrase = true) }
        passphraseJob = viewModelScope.launch {
            try {
                hwWalletRepo.reconnectWithPassphrase(walletId, passphrase)
                    .onSuccess {
                        if (!_uiState.value.isPassphraseRequired) return@onSuccess
                        _uiState.update { it.copy(isPassphraseRequired = false) }
                        onReady()
                    }
                    .onFailure { error ->
                        if (error is HwPassphraseMismatchError) {
                            ToastEventBus.send(
                                type = Toast.ToastType.ERROR,
                                title = context.getString(R.string.common__error),
                                description = context.getString(R.string.hardware__passphrase_mismatch),
                            )
                        } else {
                            handleFailure(error, walletId)
                        }
                    }
            } finally {
                _uiState.update { it.copy(isVerifyingPassphrase = false) }
                passphraseJob = null
            }
        }
    }

    fun dismissPassphrase() {
        // The sign screen stays open, so consent stands: without it the next tap would rebroadcast the old bytes.
        passphraseJob?.cancel()
        passphraseJob = null
        _uiState.update { it.copy(isPassphraseRequired = false, isVerifyingPassphrase = false) }
    }

    fun cancel() {
        endRetainedSendConsent()
        passphraseJob?.cancel()
        passphraseJob = null
        _uiState.update { it.copy(isPassphraseRequired = false, isVerifyingPassphrase = false) }
        if (_uiState.value.isBroadcastUnresolved) return

        signingJob?.cancel()
        signingJob = null
        signingAttempt++
        pendingBroadcast = null
        _uiState.update { it.copy(isSigning = false, isConnectingDevice = false, hasPendingBroadcast = false) }
        val walletId = signingWalletId ?: return
        signingWalletId = null
        disconnectStaleSession(walletId)
    }

    /**
     * Keeps the wallet from paying until its old session is closed, which would close the next payment's session too.
     * One that isn't closed within [DISCONNECT_TIMEOUT] no longer does.
     */
    private fun disconnectStaleSession(walletId: String): Job = viewModelScope.launch {
        val disconnect = viewModelScope.launch { hwWalletRepo.disconnectStaleSession(walletId) }
        hardwarePaymentOwnership.holdWhile(walletId) {
            // The disconnect goes on when the screen is gone, and a timeout around it would wait for its end.
            withContext(NonCancellable) { withTimeoutOrNull(DISCONNECT_TIMEOUT) { disconnect.join() } }
        }
    }

    fun completeBroadcast() {
        pendingBroadcast = null
        signingWalletId = null
        pendingResult.update { null }
        _uiState.update {
            it.copy(
                hasPendingBroadcast = false,
                isBroadcastUnresolved = false,
            )
        }
    }

    /**
     * What the sign sheet should offer before any device contact. [hasIncomingRequest] is required so a Shop caller
     * cannot skip it: Paykit keeps the transactions of requests, which never read this record.
     */
    suspend fun retainedSendStatus(
        address: String,
        amountSats: ULong,
        walletId: String,
        hasIncomingRequest: Boolean,
    ): HwRetainedSendStatus {
        if (hasIncomingRequest) return HwRetainedSendStatus.None
        if (holdsRetainedSendConsent(walletId, address, amountSats)) return HwRetainedSendStatus.None
        val record = hwRetainedSendRepo.record(walletId).getOrElse {
            Logger.warn("Failed to read retained hardware send for '$walletId'", it, context = TAG)
            return HwRetainedSendStatus.Blocking
        } ?: return HwRetainedSendStatus.None
        val isSamePayment = record.isSamePayment(address, amountSats)
        return when {
            // The first payment is on the network: repeating it needs consent, and another payment needs none.
            record.observed -> if (isSamePayment) HwRetainedSendStatus.Blocking else HwRetainedSendStatus.None
            record.retryWasRefused || !isSamePayment -> HwRetainedSendStatus.Blocking
            else -> HwRetainedSendStatus.Retry(record.feeRate, record.miningFeeSats)
        }
    }

    /**
     * Signs [request] for a screen with no review of its own, such as transfer to Spending. Returns false with no
     * device contact when a retained send needs the user's consent first: the caller shows the send review's warning,
     * and Yes, Send calls [consentToNewSignature] then [signAndBroadcast].
     */
    suspend fun signUnlessRetainedSendWarns(request: HwSendRequest): Boolean {
        val status = retainedSendStatus(
            request.address,
            request.amountSats,
            request.walletId,
            hasIncomingRequest = request.paymentRequestId != null,
        )
        if (status == HwRetainedSendStatus.Blocking) return false
        signAndBroadcast(request)
        return true
    }

    /**
     * Whether the sign button offers a retry of [request]. Contacts no device, so a reopened sheet can ask.
     * An observed record still offers one: the review warns before a reopened send gets here, so it is this sheet's.
     * A payment holding consent signs anew.
     */
    suspend fun offersRetry(request: HwSendRequest): Boolean {
        if (request.paymentRequestId != null) return pendingBroadcast?.matches(request) == true
        if (holdsRetainedSendConsent(request.walletId, request.address, request.amountSats)) return false
        if (pendingBroadcast?.matches(request) == true) return true
        val record = hwRetainedSendRepo.record(request.walletId).getOrElse {
            Logger.warn("Failed to read retained hardware send for '${request.walletId}'", it, context = TAG)
            return false
        } ?: return false
        return record.isSamePayment(request.address, request.amountSats) && (record.observed || !record.retryWasRefused)
    }

    /**
     * Lets exactly this payment sign anew over the wallet's retained send, until a new transaction is signed and
     * retained. Only for a user who accepted a possible second payment. Held in memory only and ended by [cancel], so a
     * restart or leaving the sign flow requires a new warning. Deletes nothing, so an attempt that signs nothing leaves
     * the original guarded by its record and can ask the device again. A consented payment that settles without going
     * out and puts the old record back gets the same consent again. Does nothing while an operation is in flight.
     */
    fun consentToNewSignature(walletId: String, address: String, amountSats: ULong) {
        if (isOperationInFlight) return
        retainedSendConsent = RetainedSendConsent(walletId, address, amountSats)
        isRetainedSendConsentEnded = false
        clearPendingBroadcast()
    }

    private fun endRetainedSendConsent() {
        retainedSendConsent = null
        isRetainedSendConsentEnded = true
    }

    /**
     * Follows what this attempt's restore reported rather than a further read, which can fail and lose the consent
     * while the old record is back. New bytes the watcher saw, or a failed restore, stay as the record, and a Retry
     * refers to them.
     */
    private fun regrantConsentIfRestored(payment: PendingHwSendBroadcast, restoreOutcome: HwRestoreOutcome?): Boolean {
        if (payment.replacement != HwRetainedSendReplacement.Consented) return false
        if (restoreOutcome != HwRestoreOutcome.WroteOldRecord) return false
        if (isRetainedSendConsentEnded) return false
        val request = payment.request
        retainedSendConsent = RetainedSendConsent(request.walletId, request.address, request.amountSats)
        return true
    }

    private fun holdsRetainedSendConsent(walletId: String, address: String, amountSats: ULong): Boolean {
        val consent = retainedSendConsent ?: return false
        // A different payment ends the consent, so changing back warns again.
        if (consent.walletId == walletId && consent.address == address && consent.amountSats == amountSats) return true
        retainedSendConsent = null
        return false
    }

    /** Null when [maySign] no longer allows it. */
    private suspend fun prepareSignedTransaction(
        walletId: String,
        address: String,
        amountSats: ULong,
        satsPerVByte: ULong,
        maySign: suspend () -> Boolean,
    ): HwFundingSignedTx? {
        suspend fun compose() = withTimeout(COMPOSE_TIMEOUT) {
            hwWalletRepo.composeFundingTransaction(
                walletId = walletId,
                address = address,
                sats = amountSats,
                satsPerVByte = satsPerVByte,
            ).getOrThrow()
        }

        ensureConnected(walletId)
        val firstAttempt = runSuspendCatching { compose() }
        val error = firstAttempt.exceptionOrNull()
        val funding = if (error == null) {
            firstAttempt.getOrThrow()
        } else {
            // A Jade logged out on the device asks for its PIN here, where the sheet can still be left.
            if (!error.isJadeDeviceLocked()) throw error
            ensureConnected(walletId)
            compose()
        }
        return sign(walletId, funding, maySign)
    }

    private suspend fun sign(
        walletId: String,
        funding: HwFundingTransaction,
        maySign: suspend () -> Boolean,
    ): HwFundingSignedTx? {
        if (!isAllowed(maySign)) return null
        val firstAttempt = runSuspendCatching { signWithTimeoutCleanup(walletId, funding) }
        val error = firstAttempt.exceptionOrNull() ?: return firstAttempt.getOrThrow()
        if (!error.isHwSessionFailure() && !error.isJadeDeviceLocked()) throw error

        ensureConnected(walletId)
        if (!isAllowed(maySign)) return null
        return signWithTimeoutCleanup(walletId, funding)
    }

    /** Asks [maySign] while the device isn't asked to sign anything, so the sheet may be left meanwhile. */
    private suspend fun isAllowed(maySign: suspend () -> Boolean): Boolean {
        val attempt = signingAttempt
        _uiState.update { it.copy(isConnectingDevice = true) }
        return try {
            maySign()
        } finally {
            if (signingAttempt == attempt) _uiState.update { it.copy(isConnectingDevice = false) }
        }
    }

    private suspend fun ensureConnected(walletId: String) {
        // Nothing has been sent to the device for signing yet, so the sheet may be left while this
        // waits; a Jade may sit here for minutes waiting for its PIN.
        val attempt = signingAttempt
        _uiState.update { it.copy(isConnectingDevice = true) }
        try {
            // A Jade reconnect may include entering the PIN on the device, so the budget is per vendor.
            withTimeout(hwWalletRepo.reconnectTimeout(walletId)) {
                hwWalletRepo.ensureConnected(walletId).getOrThrow()
            }
        } finally {
            if (signingAttempt == attempt) _uiState.update { it.copy(isConnectingDevice = false) }
        }
    }

    private suspend fun signWithTimeoutCleanup(
        walletId: String,
        funding: HwFundingTransaction,
    ): HwFundingSignedTx = try {
        signOnce(walletId, funding)
    } catch (error: TimeoutCancellationException) {
        disconnectStaleSession(walletId).join()
        throw error
    }

    private suspend fun signOnce(walletId: String, funding: HwFundingTransaction): HwFundingSignedTx {
        // A QR wallet signs while the user moves QR codes between phone and device, at their own pace.
        if (hwWalletRepo.isQrWallet(walletId)) return hwWalletRepo.signFunding(walletId, funding).getOrThrow()
        return withTimeout(SIGN_TIMEOUT) {
            hwWalletRepo.signFunding(walletId, funding).getOrThrow()
        }
    }

    private suspend fun persistResult(request: HwSendRequest, result: HwFundingBroadcastResult, isPending: Boolean) {
        if (request.tags.isNotEmpty()) {
            preActivityMetadataRepo.savePreActivityMetadata(
                id = result.txId,
                txId = result.txId,
                address = request.address,
                isReceive = false,
                tags = request.tags,
                feeRate = result.feeRate,
                walletId = request.walletId,
            )
        }
        // It may not be out: the wallet's own watcher records it once the network knows it.
        if (isPending) return
        coreService.activity.createSentOnchainActivityFromSendResult(
            txid = result.txId,
            address = request.address,
            amount = request.amountSats,
            fee = result.miningFeeSats,
            feeRate = result.feeRate,
            isTransfer = request.isTransfer,
            channelId = null,
            walletId = request.walletId,
        )
        if (request.tags.isNotEmpty()) {
            activityRepo.addTagsToActivity(result.txId, request.tags, request.walletId)
        }
        activityRepo.notifyPaymentActivityChanged()
    }

    private suspend fun settleFailure(error: Throwable, request: HwSendRequest, attempt: Int) {
        val walletId = request.walletId
        val payment = pendingBroadcast
        val dispatch = payment?.dispatch ?: return handleFailure(error, walletId)
        val settled = payment.copy(dispatch = null)
        pendingBroadcast = settled
        val txId = runCatching { SignedTransactionId.fromHex(settled.signedTx.serializedTx) }.getOrNull()
        // A transaction already seen on the network is out, whatever the server replied, so this is a success.
        val record = hwRetainedSendRepo.record(walletId).getOrNull()
        if (txId != null && record?.observed == true &&
            record.serializedTx.equals(settled.signedTx.serializedTx, ignoreCase = true)
        ) {
            return completeRetainedSend(settled, txId, attempt)
        }
        val isFirstAttempt = dispatch == HwSendDispatch.FirstAttempt
        when {
            error.isHardwareBroadcastRefusalForNavigation() && isFirstAttempt -> {
                regrantConsentIfRestored(settled, releaseOrRestoreRetainedSend(settled))
                clearPendingBroadcast()
                handleFailure(error, walletId)
            }
            error.isHardwareBroadcastRefusalForNavigation() -> settleRetryRefusal(error, settled, txId, attempt)
            error.isHardwareBroadcastNotSubmitted() -> {
                if (isFirstAttempt) {
                    // A Retry of these bytes replaces the restored record again, under the same decision.
                    val replacement = if (releaseOrRestoreRetainedSend(settled) != null) {
                        settled.replacement
                    } else {
                        HwRetainedSendReplacement.None
                    }
                    pendingBroadcast = settled.copy(hasAttemptedBroadcast = false, replacement = replacement)
                }
                handleFailure(error, walletId)
                if (!isFirstAttempt) pendingBroadcast = null
            }
            else -> {
                pendingBroadcast = null
                handleFailure(error, walletId, mayHaveBeenSent = true)
            }
        }
    }

    private suspend fun settleRetryRefusal(
        error: Throwable,
        payment: PendingHwSendBroadcast,
        txId: String?,
        attempt: Int,
    ) {
        val walletId = payment.request.walletId
        hwRetainedSendRepo.markRetryRefused(walletId)
            .onFailure { Logger.warn("Failed to mark retained hardware send for '$walletId'", it, context = TAG) }
        if (txId != null && isTransactionObserved(walletId, txId)) {
            completeRetainedSend(payment, txId, attempt)
        } else {
            handleFailure(error, walletId, mayHaveBeenSent = true)
        }
    }

    private suspend fun completeRetainedSend(payment: PendingHwSendBroadcast, txId: String, attempt: Int) {
        val signedTx = payment.signedTx
        val result = HwFundingBroadcastResult(txId, signedTx.miningFeeSats, signedTx.feeRate, signedTx.totalSpent)
        completeSend(payment.request, result, attempt)
    }

    private suspend fun isTransactionObserved(walletId: String, txId: String): Boolean =
        withTimeoutOrNull(OBSERVE_TIMEOUT) {
            hwWalletRepo.observeExactTransaction(walletId, txId).getOrDefault(false)
        } == true

    private suspend fun handleFailure(error: Throwable, walletId: String, mayHaveBeenSent: Boolean = false) {
        _uiState.update { it.copy(isBroadcastUnresolved = false) }
        when {
            mayHaveBeenSent -> ToastEventBus.send(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.hardware__send_broadcast_uncertain_title),
                description = context.getString(R.string.hardware__send_broadcast_uncertain_text),
            )
            error.isHwUserCancellation() -> {
                Logger.info("Hardware send cancelled on device for '$walletId'", context = TAG)
            }
            error.needsPassphrase() -> {
                _uiState.update { it.copy(isPassphraseRequired = true) }
            }
            generateSequence(error) { it.cause }.any { it is HwWalletMismatchError } -> ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.common__error),
                description = context.getString(R.string.hardware__wallet_mismatch),
            )
            error.isHwDeviceBusy() -> ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = HwErrorPresenter.userMessage(context, error),
            )
            error.isHwFirmwareError() -> ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.lightning__transfer_hw__reconnect_error_title),
                description = context.getString(R.string.lightning__transfer_hw__reconnect_error_description),
            )
            pendingBroadcast != null &&
                (error.isBroadcastConnectivityFailure() || error is TimeoutCancellationException) -> ToastEventBus.send(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.hardware__send_broadcast_failed_title),
                description = context.getString(R.string.hardware__send_broadcast_failed_text),
            )
            error is TimeoutCancellationException -> ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.common__error),
                description = context.getString(R.string.wallet__payment_timeout),
            )
            else -> {
                if (pendingBroadcast != null) clearPendingBroadcast()
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.common__error),
                    description = HwErrorPresenter.userMessage(
                        context = context,
                        error = error,
                        fallback = context.getString(R.string.hardware__connect_error),
                    ),
                )
            }
        }
    }
}

@Immutable
data class HwSendUiState(
    val isSigning: Boolean = false,
    val isConnectingDevice: Boolean = false,
    val hasPendingBroadcast: Boolean = false,
    val isBroadcastUnresolved: Boolean = false,
    val isPassphraseRequired: Boolean = false,
    val isVerifyingPassphrase: Boolean = false,
) {
    /**
     * Whether the sign sheet may be dismissed. Connecting or unlocking can be abandoned, and leaving
     * cancels it. Active signing and uncertain broadcasts prevent dismissal.
     */
    val canLeave: Boolean
        get() = (!isSigning || isConnectingDevice) && !isBroadcastUnresolved
}

sealed interface HwRetainedSendStatus {
    data object None : HwRetainedSendStatus
    data class Retry(val feeRate: ULong, val miningFeeSats: ULong) : HwRetainedSendStatus
    data object Blocking : HwRetainedSendStatus
}

data class HwSendResult(
    val walletId: String,
    val txId: String,
    val amountSats: ULong,
    /** Whether it isn't known yet that the network took it. */
    val isPending: Boolean = false,
    /** The send it was signed for, see [SendUiState.session]. */
    val session: Long? = null,
)

/** How handing the signed transaction to a contact's request went. */
sealed interface HwRequestPayment {
    data class Sent(val txId: String, val isPending: Boolean) : HwRequestPayment

    /** Nothing went out. The same transaction can be handed over again, so nothing is signed twice. */
    data object NotSent : HwRequestPayment

    /** Nothing went out, and the signed transaction pays what isn't asked any more. */
    data object Changed : HwRequestPayment
}

data class HwSendRequest(
    val walletId: String,
    val address: String,
    val amountSats: ULong,
    val satsPerVByte: ULong,
    val tags: List<String>,
    /** The contact's request it pays: Paykit broadcasts the signed transaction. */
    val paymentRequestId: String? = null,
    /** Marks the payment's activity as a transfer between the user's own balances. */
    val isTransfer: Boolean = false,
)

private enum class HwSendDispatch { FirstAttempt, Retry }

private fun Throwable.needsPassphrase() = generateSequence(this) { it.cause }.any { it is HwPassphraseRequiredError }

private data class RetainedSendConsent(val walletId: String, val address: String, val amountSats: ULong) {
    fun matches(request: HwSendRequest) =
        // Fee is not part of it: the user approved this payee and amount, at whatever fee the review shows.
        walletId == request.walletId && address == request.address && amountSats == request.amountSats
}

private data class PendingHwSendBroadcast(
    val request: HwSendRequest,
    val signedTx: HwFundingSignedTx,
    val hasAttemptedBroadcast: Boolean = false,
    val dispatch: HwSendDispatch? = null,
    val replacement: HwRetainedSendReplacement = HwRetainedSendReplacement.None,
    val retainOutcome: HwRetainOutcome? = null,
) {
    /** A request's transaction held here never went out, so another payment replaces it. */
    fun blocks(request: HwSendRequest): Boolean =
        !matches(request) && this.request.paymentRequestId == null && this.request.walletId == request.walletId

    fun matches(request: HwSendRequest): Boolean = this.request == request
}

private class HwSendInProgressError : AppError("Payment request operation is already in progress")
