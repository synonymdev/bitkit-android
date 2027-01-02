package to.bitkit.ui.screens.wallets.send

import androidx.compose.runtime.Stable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.PaymentType
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.ext.rawId
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.WalletScope
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainPreparedReceipt
import to.bitkit.repositories.OnchainRecoveryFeeRate
import to.bitkit.repositories.OnchainSendAbandonPendingError
import to.bitkit.repositories.OnchainSendAbandonSyncError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.OnchainSendOutcome
import to.bitkit.repositories.OnchainSendReviewInterruptedError
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.repositories.PendingPaymentResolution
import to.bitkit.services.paykit.PaykitSavingsRetry
import to.bitkit.utils.Logger
import to.bitkit.viewmodels.SanityWarning
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class SendPendingViewModel @Inject constructor(
    private val pendingPaymentRepo: PendingPaymentRepo,
    private val activityRepo: ActivityRepo,
    private val lightningRepo: LightningRepo,
    private val paykitRetry: PaykitSavingsRetry,
) : ViewModel() {

    companion object {
        private const val TAG = "SendPendingViewModel"
        private val ABANDON_CHECK_INTERVAL = 30.seconds
        private val RETRY_CHECK_INTERVAL = 30.seconds
    }

    private val _uiState = MutableStateFlow(SendPendingUiState())
    val uiState = _uiState.asStateFlow()

    private var recoveryApproval: CompletableDeferred<Boolean>? = null
    private var recoveryPinOpened = false
    private var recoveryPinJob: Job? = null
    private var isNextApprovalDeclined = false
    private var isInitialized = false

    fun init(paymentHash: String, amount: Long) {
        if (isInitialized) return
        isInitialized = true
        pendingPaymentRepo.setActiveHash(paymentHash)
        _uiState.update { it.copy(amount = amount) }
        // Before the look at what is saved, so none that arrives in between is missed.
        observeResolution(paymentHash)
        pendingPaymentRepo.consumeResolution(paymentHash)?.let { resolution ->
            _uiState.update { it.copy(resolution = resolution) }
        }
        findActivity(paymentHash)
    }

    // Local activity is only a Details target; it cannot resolve or acknowledge an on-chain send.
    fun initOnchain(txid: String?, amount: Long, walletId: String = WalletScope.default) {
        if (isInitialized) return
        isInitialized = true
        _uiState.update { it.copy(amount = amount) }
        viewModelScope.launch {
            runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.onSuccess { attempt ->
                if (attempt?.walletId == walletId &&
                    (attempt.txid.equals(txid, true) || attempt.candidateTxids.any { it.equals(txid, true) })
                ) {
                    _uiState.update { it.copy(amount = attempt.amountSats.toLong()) }
                }
                val matchesOriginalWallet = walletId == WalletScope.default && attempt?.walletId == walletId
                val hasOriginalReceipt = !attempt?.originalInputs.isNullOrEmpty() &&
                    attempt.candidateTxids.any { it.equals(txid, true) }
                if (matchesOriginalWallet && hasOriginalReceipt) {
                    val isPaykitSend = paykitRetry.isPaykitSend(attempt)
                    val isExitFunding = !isPaykitSend && lightningRepo.isSparkExitFunding(attempt)
                    _uiState.update { it.copy(isPaykitSend = isPaykitSend, isSparkExitFunding = isExitFunding) }
                    if (attempt.isUnresolved) _uiState.update { it.copy(recoveryAttempt = attempt) }
                    observeOriginalCompletion(attempt)
                    offerAbandonIfRequestEnded(attempt)
                    if (isPaykitSend) offerPaykitRetry(attempt)
                }
            }
        }
        if (txid == null || !txid.matches(Regex("[0-9a-fA-F]{64}"))) return
        viewModelScope.launch {
            activityRepo.findActivityByPaymentId(txid, ActivityFilter.ONCHAIN, PaymentType.SENT, true, walletId)
                .onSuccess { activity -> _uiState.update { it.copy(activityId = activity.rawId()) } }
        }
    }

    private fun observeOriginalCompletion(original: OnchainSendAttempt) {
        if (original.isBlocktankFunding && original.transferContext == null) return
        viewModelScope.launch {
            lightningRepo.onchainSendAttemptUpdates.collect {
                runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.onSuccess { current ->
                    if (_uiState.value.isPaykitSend) showRefusal(original, current)
                    if (current == null || !current.hasPositiveEvidence || !current.localFollowupComplete) {
                        return@onSuccess
                    }
                    if (current.matchesOriginalRoute(original)) {
                        onEndShown(original, isPaid = true)
                        _uiState.update {
                            it.copy(
                                recoveredTxid = current.txid.takeUnless { current.isTransfer },
                                recoveredTransfer = current.takeIf { current.isTransfer },
                                currentTxid = current.txid,
                                recoveryAttempt = null,
                                recoveryError = null,
                            )
                        }
                    }
                }
            }
        }
    }

    // Paykit hears of this end later, and would tell it again.
    private fun onEndShown(attempt: OnchainSendAttempt, isPaid: Boolean) {
        attempt.paykitAttemptId?.let { pendingPaymentRepo.showedEnd(it, isPaid) }
    }

    private fun showRefusal(original: OnchainSendAttempt, current: OnchainSendAttempt?) {
        // Paykit pays a request by itself, so no send hands its refusal to this screen.
        val refused = current?.takeIf {
            it.attemptId == original.attemptId && it.evidence == OnchainSendEvidence.Rejected
        }
        _uiState.update { it.copy(refusalReason = refused?.refusalReason) }
    }

    private fun OnchainSendAttempt.matchesOriginalRoute(original: OnchainSendAttempt): Boolean {
        val sameOperation = attemptId == original.attemptId && amountSats == original.amountSats &&
            address == original.address && originalInputs == original.originalInputs
        val sameWallet = walletId == original.walletId && walletIndex == original.walletIndex
        val sameCandidateFamily = candidateTxids.any { it.equals(original.txid, true) } &&
            candidateTxids.any { it.equals(txid, true) }
        val samePurpose = requestId == original.requestId && isTransfer == original.isTransfer &&
            orderId == original.orderId && transferContext == original.transferContext
        return sameOperation && sameWallet && sameCandidateFamily && samePurpose
    }

    fun retryOriginal(
        feeRateSatsPerVByte: ULong,
        retry: suspend (OnchainSendAttempt, ULong) -> Result<OnchainSendOutcome>,
    ) {
        val original = _uiState.value.recoveryAttempt ?: return
        if (_uiState.value.isRecovering) return
        if (!OnchainRecoveryFeeRate.isValid(feeRateSatsPerVByte)) {
            _uiState.update { it.copy(invalidFeeRate = true, recoveryError = "invalid fee rate") }
            return
        }
        _uiState.update { it.copy(isRecovering = true, recoveryError = null, invalidFeeRate = false) }
        isNextApprovalDeclined = false
        viewModelScope.launch {
            try {
                val result = runSuspendCatching { retry(original, feeRateSatsPerVByte).getOrThrow() }
                result.onSuccess { outcome ->
                    val completed = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
                        ?.takeIf {
                            it.hasPositiveEvidence && it.localFollowupComplete && it.matchesOriginalRoute(original)
                        }
                    if (completed != null) onEndShown(original, isPaid = true)
                    _uiState.update {
                        if (it.recoveredTxid != null || it.recoveredTransfer != null) return@update it
                        it.copy(
                            recoveredTxid = completed?.txid.takeUnless { original.isTransfer },
                            recoveredTransfer = completed?.takeIf { original.isTransfer },
                            recoveryAttempt = if (completed != null) null else it.recoveryAttempt,
                            recoveryError = (outcome as? OnchainSendOutcome.Rejected)?.reason,
                            currentTxid = completed?.txid ?: outcome.txid,
                        )
                    }
                }.onFailure { error ->
                    _uiState.update {
                        if (it.recoveredTxid == null && it.recoveredTransfer == null) {
                            it.copy(recoveryError = error.message)
                        } else {
                            it
                        }
                    }
                }
            } finally {
                // The transaction may be out now, so a Paykit payment's retry waits for the next check.
                _uiState.update { it.copy(isRecovering = false, isPaykitRetryOffered = false) }
            }
        }
    }

    // The request can end, or the network drop the payment, while Payment Pending stays open.
    private fun offerPaykitRetry(attempt: OnchainSendAttempt) {
        viewModelScope.launch {
            while (_uiState.value.recoveryAttempt?.attemptId == attempt.attemptId) {
                if (!_uiState.value.isRecovering) {
                    val current = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
                    val isOffered = current?.attemptId == attempt.attemptId && paykitRetry.isOffered(current)
                    _uiState.update { it.copy(isPaykitRetryOffered = isOffered && !it.isRecovering) }
                }
                delay(RETRY_CHECK_INTERVAL)
            }
        }
    }

    // The request can end, or a failed check recover, while Payment Pending stays open.
    private fun offerAbandonIfRequestEnded(attempt: OnchainSendAttempt) {
        if (!attempt.canBeAbandoned) return
        // Only a Spark exit's funding is released among ordinary sends; a Paykit payment may be canceled at any time.
        val isPaykitSend = _uiState.value.isPaykitSend
        if (attempt.mayFundSparkExit && !isPaykitSend && !_uiState.value.isSparkExitFunding) return
        viewModelScope.launch {
            // Transfers do not come back once unavailable, so one check decides a Blocktank funding.
            if (attempt.isBlocktankFunding) {
                val hasEnded = runSuspendCatching { lightningRepo.onchainSendHasEnded(attempt) }.getOrNull() == true
                if (hasEnded) _uiState.update { it.copy(abandonableAttempt = attempt) }
                return@launch
            }
            var current = attempt
            while (_uiState.value.recoveryAttempt?.attemptId == attempt.attemptId &&
                _uiState.value.abandonableAttempt == null
            ) {
                // A retry from this screen can add a candidate; offer the attempt as it is stored now.
                current = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
                    ?.takeIf { it.attemptId == attempt.attemptId } ?: current
                val hasEnded = current.canBeAbandoned && (
                    isPaykitSend ||
                        runSuspendCatching { lightningRepo.onchainSendHasEnded(current) }.getOrDefault(false)
                    )
                if (hasEnded) {
                    _uiState.update { it.copy(abandonableAttempt = current) }
                    return@launch
                }
                delay(ABANDON_CHECK_INTERVAL)
            }
        }
    }

    fun abandonExpired(requiresPin: Boolean, useBiometrics: Boolean) {
        val attempt = _uiState.value.abandonableAttempt ?: return
        if (_uiState.value.isAbandoning) return
        _uiState.update { it.copy(isAbandoning = true, abandonError = null) }
        isNextApprovalDeclined = false
        viewModelScope.launch {
            try {
                releaseExpired(attempt, requiresPin, useBiometrics)
            } finally {
                _uiState.update { it.copy(isAbandoning = false) }
            }
        }
    }

    private suspend fun releaseExpired(shown: OnchainSendAttempt, requiresPin: Boolean, useBiometrics: Boolean) {
        // An earlier try may have saved its approval and release since the screen loaded the attempt.
        val attempt = savedAttempt(shown)
        lightningRepo.releaseEndedOnchainSend(
            attempt = attempt,
            approveRelease = { approveRelease(it, requiresPin, useBiometrics) },
            notePaykitRelease = paykitRetry::noteReleased.takeIf { _uiState.value.isPaykitSend },
        ).onSuccess {
            onEndShown(attempt, isPaid = false)
            _uiState.update {
                it.copy(isAbandoning = false, abandoned = true, abandonableAttempt = null, recoveryAttempt = null)
            }
        }.onFailure { error ->
            Logger.warn("Could not release on-chain payment '${attempt.txid}'", error, context = TAG)
            // An approval saved before it failed ends the retry now, not with its next check.
            val saved = savedAttempt(attempt)
            _uiState.update {
                it.copy(
                    isAbandoning = false,
                    abandonableAttempt = saved,
                    abandonError = when (error) {
                        is CancellationException -> null
                        is OnchainSendAbandonSyncError -> AbandonError.SyncUnavailable
                        // The node stopped at the fee, before anything was saved or sent.
                        is OnchainSendReviewInterruptedError -> AbandonError.SyncUnavailable
                        is OnchainSendAbandonPendingError -> AbandonError.ReleasePending
                        else -> AbandonError.MayStillConfirm
                    },
                )
            }
        }
    }

    private suspend fun savedAttempt(shown: OnchainSendAttempt): OnchainSendAttempt =
        runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
            ?.takeIf { it.attemptId == shown.attemptId } ?: shown

    private suspend fun approveRelease(receipt: OnchainPreparedReceipt, requiresPin: Boolean, useBiometrics: Boolean) =
        withContext(Dispatchers.Main.immediate) {
            requestRecoveryApproval(RecoveryApproval.Release(receipt))
            if (requiresPin) {
                requestRecoveryApproval(if (useBiometrics) RecoveryApproval.Biometrics else RecoveryApproval.Pin)
            }
        }

    suspend fun approveRecoveryFee(
        receipt: OnchainPreparedReceipt,
        warnings: List<SanityWarning>,
        requiresPin: Boolean,
        useBiometrics: Boolean,
    ) = withContext(Dispatchers.Main.immediate) {
        requireNotNull(receipt.miningFeeSats)
        requestRecoveryApproval(RecoveryApproval.Fee(receipt))
        warnings.forEach { requestRecoveryApproval(RecoveryApproval.Warning(it)) }
        if (requiresPin) {
            requestRecoveryApproval(if (useBiometrics) RecoveryApproval.Biometrics else RecoveryApproval.Pin)
        }
    }

    private suspend fun requestRecoveryApproval(step: RecoveryApproval) {
        val answer = CompletableDeferred<Boolean>()
        recoveryApproval = answer
        recoveryPinOpened = false
        _uiState.update { it.copy(recoveryApproval = step) }
        try {
            val isApproved = !isNextApprovalDeclined && answer.await()
            if (!isApproved) throw CancellationException("Original payment retry cancelled")
        } finally {
            if (recoveryApproval === answer) {
                recoveryApproval = null
                _uiState.update { it.copy(recoveryApproval = null) }
            }
        }
    }

    fun answerRecoveryApproval(approved: Boolean) {
        recoveryApproval?.complete(approved)
    }

    /** Takes the answers of the PIN screen from [results], also while another payment covers this one. */
    fun followRecoveryPin(results: SavedStateHandle) {
        if (recoveryPinJob != null) return
        recoveryPinJob = viewModelScope.launch {
            results.getStateFlow<Boolean?>(RECOVERY_PIN_CHECK_RESULT_KEY, null).filterNotNull().collect {
                // Removing the key would end this flow.
                results[RECOVERY_PIN_CHECK_RESULT_KEY] = null
                answerRecoveryPin(it)
            }
        }
    }

    /** Takes the PIN's answer. A decline ends the retry or release at any approval, also one it has yet to ask for. */
    fun answerRecoveryPin(approved: Boolean) {
        if (!approved) isNextApprovalDeclined = recoveryApproval == null
        if (!approved || _uiState.value.recoveryApproval == RecoveryApproval.Pin) answerRecoveryApproval(approved)
    }

    fun useRecoveryPin() {
        recoveryPinOpened = false
        _uiState.update { it.copy(recoveryApproval = RecoveryApproval.Pin) }
    }

    fun openRecoveryPin(): Boolean {
        if (_uiState.value.recoveryApproval != RecoveryApproval.Pin || recoveryPinOpened) return false
        recoveryPinOpened = true
        return true
    }

    override fun onCleared() {
        recoveryApproval?.cancel()
        pendingPaymentRepo.setActiveHash(null)
    }

    fun onResolutionHandled() = _uiState.update { it.copy(resolution = null) }

    private fun findActivity(paymentHash: String) {
        viewModelScope.launch {
            activityRepo.findActivityByPaymentId(
                paymentHashOrTxId = paymentHash,
                type = ActivityFilter.LIGHTNING,
                txType = PaymentType.SENT,
                retry = true,
            ).onSuccess {
                _uiState.update { state -> state.copy(activityId = it.rawId()) }
            }
        }
    }

    private fun observeResolution(paymentHash: String) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            pendingPaymentRepo.resolution
                .filter { it.paymentHash == paymentHash }
                .collect { resolution ->
                    pendingPaymentRepo.consumeResolution(paymentHash)
                    Logger.info(
                        "Received payment resolution '${resolution.logName}' for '$paymentHash'",
                        context = TAG,
                    )
                    _uiState.update { it.copy(resolution = resolution) }
                }
        }
    }
}

@Stable
data class SendPendingUiState(
    val amount: Long = 0L,
    val activityId: String? = null,
    val resolution: PendingPaymentResolution? = null,
    val recoveryAttempt: OnchainSendAttempt? = null,
    /** Why the network refused the Paykit payment, while that is the last answer to it. */
    val refusalReason: String? = null,
    val isRecovering: Boolean = false,
    val recoveryApproval: RecoveryApproval? = null,
    val invalidFeeRate: Boolean = false,
    val recoveryError: String? = null,
    val currentTxid: String? = null,
    val recoveredTxid: String? = null,
    val recoveredTransfer: OnchainSendAttempt? = null,
    val abandonableAttempt: OnchainSendAttempt? = null,
    val isAbandoning: Boolean = false,
    val abandoned: Boolean = false,
    val abandonError: AbandonError? = null,
    /** The attempt pays a Spark exit's funding: paid again while the exit asks, released once it no longer does. */
    val isSparkExitFunding: Boolean = false,
    /** The attempt pays a request or contact through Paykit, which is sent again only once that was checked. */
    val isPaykitSend: Boolean = false,
    val isPaykitRetryOffered: Boolean = false,
) {
    val canRetry: Boolean
        get() {
            val attempt = recoveryAttempt ?: return false
            if (isPaykitSend) return isPaykitRetryOffered && abandonableAttempt?.releaseApproved != true
            // A v0.1 request's send cannot be paid again; it resolves or is released instead.
            if (attempt.requestId != null) return false
            return !(isSparkExitFunding && (abandonableAttempt != null || attempt.releaseApproved))
        }
}

enum class AbandonError { MayStillConfirm, SyncUnavailable, ReleasePending }

sealed interface RecoveryApproval {
    data class Fee(val receipt: OnchainPreparedReceipt) : RecoveryApproval
    data class Warning(val warning: SanityWarning) : RecoveryApproval
    data object Biometrics : RecoveryApproval
    data object Pin : RecoveryApproval
    data class Release(val receipt: OnchainPreparedReceipt) : RecoveryApproval
}
