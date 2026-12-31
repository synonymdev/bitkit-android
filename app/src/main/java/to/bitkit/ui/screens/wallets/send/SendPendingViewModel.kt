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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.ext.rawId
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainError
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.OnchainRefusal
import to.bitkit.onchain.OnchainScanHold
import to.bitkit.onchain.OnchainScanRunning
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainWait
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.onchain.OnchainWalletScanOwed
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.onchain.redacted
import to.bitkit.onchain.refusalOnRetry
import to.bitkit.onchain.waitAfter
import to.bitkit.onchain.waitForUser
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainOpenPayment
import to.bitkit.repositories.OnchainOpenPaymentsRepo
import to.bitkit.repositories.OnchainRecoveryFeeRate
import to.bitkit.repositories.OnchainSendAbandonPendingError
import to.bitkit.repositories.OnchainSendAbandonSyncError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.repositories.PendingPaymentResolution
import to.bitkit.utils.Logger
import to.bitkit.viewmodels.SanityWarning
import javax.inject.Inject
import javax.inject.Provider
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class SendPendingViewModel @Inject constructor(
    private val pendingPaymentRepo: PendingPaymentRepo,
    private val activityRepo: ActivityRepo,
    private val lightningRepo: LightningRepo,
    private val paykitPaymentProofRepo: PaykitPaymentProofRepo,
    private val onchainReadiness: OnchainReadiness,
    private val onchainWalletStarter: Provider<OnchainWalletStarter>,
    private val openPayments: OnchainOpenPaymentsRepo,
) : ViewModel() {

    companion object {
        private const val TAG = "SendPendingViewModel"
        private val ABANDON_CHECK_INTERVAL = 30.seconds

        /** How long the retry waits for the wallet's lowest rate before it starts from the rate it knows. */
        private val RATE_WAIT = 3.seconds
    }

    private val _uiState = MutableStateFlow(SendPendingUiState())
    val uiState = _uiState.asStateFlow()

    private var recoveryApproval: CompletableDeferred<Boolean>? = null
    private var recoveryPinOpened = false
    private var recoveryPinJob: Job? = null
    private var isNextApprovalDeclined = false
    private var isInitialized = false
    private var requestEndJob: Job? = null
    private var scanHold: AutoCloseable? = null

    /** What was known when another payment refused the last retry. */
    private var refusedAt: Any? = null

    init {
        viewModelScope.launch {
            merge(openPayments.openPayments, lightningRepo.onchainSendAttemptUpdates).collect { forgetOldRefusal() }
        }
        viewModelScope.launch {
            combine(openPayments.openPayments, uiState.map { it.recoveryAttempt?.attemptId }) { payments, attemptId ->
                payments.find { attemptId != null && it.attempt?.attemptId == attemptId }
                    ?.takeIf { it.state == OnchainOpenPayment.State.DROPPED }
                    ?.let { it.attempt?.rateOf(it.txid) }
            }.distinctUntilChanged().collect { rate -> _uiState.update { it.copy(droppedFeeRate = rate) } }
        }
        viewModelScope.launch {
            // An owed scan would refuse the cancel for as long as it runs
            uiState.map { it.abandonableAttempt != null }.distinctUntilChanged().collect { offersCancel ->
                scanHold?.close()
                scanHold = null
                if (offersCancel) scanHold = onchainWalletStarter.get().holdScan(OnchainScanHold.OFFERED_CANCEL)
            }
        }
        viewModelScope.launch {
            onchainReadiness.state.map { it.waitAfter() == null }.distinctUntilChanged().drop(1).filter { it }
                .collect { forgetWait() }
        }
    }

    private fun knownOf(refusingTxid: String) = lightningRepo.onchainSendAttemptUpdates.value to
        openPayments.openPayments.value.find { payment -> payment.txids.any { it.equals(refusingTxid, true) } }
            ?.let { it.txids to it.state }

    // The list can be older than the refusal, so it is read again. One that is not open any more refuses no other try
    private suspend fun isOver(refusingTxid: String): Boolean {
        val isRead = runSuspendCatching { openPayments.refresh() }
            .onFailure { Logger.warn("Failed to refresh the open payments: ${redacted(it)}", context = TAG) }
            .getOrDefault(false)
        val known = knownOf(refusingTxid)
        refusedAt = known
        return isRead && known.second == null
    }

    // The payment that refused the retry can be settled by now, so another try can go ahead
    private fun forgetOldRefusal() {
        val refusingTxid = _uiState.value.coreRefusal?.earlierTxid ?: return
        if (knownOf(refusingTxid) == refusedAt) return
        _uiState.update {
            if (it.coreRefusal?.earlierTxid != refusingTxid) return@update it
            it.copy(coreRefusal = null, refusingActivityId = null, recoveryError = null)
        }
    }

    // What a refusal asked to wait for is over: another try can go ahead, and nothing asks to keep the app open
    private fun forgetWait() = _uiState.update {
        val isRetryOver = it.retryRefusal?.wait?.isReason == true
        it.copy(
            abandonError = it.abandonError?.takeIf { error -> error.wait == null },
            retryRefusal = if (isRetryOver) null else it.retryRefusal?.copy(wait = null),
            recoveryError = if (isRetryOver) null else it.recoveryError,
        )
    }

    fun init(paymentHash: String, amount: Long) {
        if (isInitialized) return
        isInitialized = true
        pendingPaymentRepo.setActiveHash(paymentHash)
        _uiState.update { it.copy(amount = amount) }
        pendingPaymentRepo.consumeResolution(paymentHash)?.let { resolution ->
            _uiState.update { it.copy(resolution = resolution) }
        }
        findActivity(paymentHash)
        observeResolution(paymentHash)
    }

    // Local activity is only a Details target; it cannot resolve or acknowledge an on-chain send.
    fun initOnchain(txid: String?, amount: Long, walletId: String = WalletScope.default) {
        if (isInitialized) return
        isInitialized = true
        _uiState.update { it.copy(amount = amount) }
        viewModelScope.launch {
            // The wallet is asked first what became of the payment, so the screen opens on what is known now.
            runSuspendCatching {
                runSuspendCatching { lightningRepo.settleOnchainSend() }.getOrNull()
                    ?: lightningRepo.currentOnchainSendAttempt()
            }.onSuccess { attempt ->
                if (attempt?.walletId == walletId &&
                    (attempt.txid.equals(txid, true) || attempt.candidateTxids.any { it.equals(txid, true) })
                ) {
                    _uiState.update { it.copy(amount = attempt.paidSats.toLong()) }
                }
                val matchesOriginalWallet = walletId == WalletScope.default && attempt?.walletId == walletId
                val hasOriginalReceipt = !attempt?.originalInputs.isNullOrEmpty() &&
                    attempt.candidateTxids.any { it.equals(txid, true) }
                if (matchesOriginalWallet && hasOriginalReceipt) {
                    val isExitFunding = paykitPaymentProofRepo.isSparkExitFunding(attempt)
                    _uiState.update { it.copy(isSparkExitFunding = isExitFunding) }
                    if (attempt.isUnresolved) _uiState.update { it.copy(recoveryAttempt = attempt) }
                    observeOriginalCompletion(attempt)
                    offerAbandonIfRequestEnded(attempt)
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
        // Shop completion has its own proof resolution route.
        if (original.requestId != null) return
        if (original.isBlocktankFunding && original.transferContext == null) return
        viewModelScope.launch {
            lightningRepo.onchainSendAttemptUpdates.collect {
                runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.onSuccess { current ->
                    if (current == null || !current.hasPositiveEvidence || !current.localFollowupComplete) {
                        return@onSuccess
                    }
                    if (current.matchesOriginalRoute(original)) {
                        _uiState.update {
                            it.copy(
                                recoveredTxid = current.txid.takeUnless { current.isTransfer },
                                recoveredTransfer = current.takeIf { current.isTransfer },
                                amount = current.paidSats.toLong(),
                                currentTxid = current.txid,
                                // Only when the cancel was out, not when it was refused or dropped
                                isCancelLost = it.isCancelLost || it.isCancelWaiting,
                                recoveryAttempt = null,
                                recoveryError = null,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun OnchainSendAttempt.matchesOriginalRoute(original: OnchainSendAttempt): Boolean {
        val sameOperation = attemptId == original.attemptId && amountSats == original.amountSats &&
            address == original.address && originalInputs == original.originalInputs
        val sameWallet = walletId == original.walletId && walletIndex == original.walletIndex
        val sameCandidateFamily = candidateTxids.any { it.equals(original.txid, true) } &&
            candidateTxids.any { it.equals(txid, true) }
        val samePurpose = requestId == null && isTransfer == original.isTransfer &&
            orderId == original.orderId && transferContext == original.transferContext
        return sameOperation && sameWallet && sameCandidateFamily && samePurpose
    }

    /**
     * The rate the retry is offered at: the wallet is asked first whether the one that is known is enough. Null when
     * nothing is to be offered, as for a second tap while the wallet is still asked.
     */
    suspend fun findRetryFeeRate(): ULong? {
        val state = _uiState.value
        val attempt = state.recoveryAttempt ?: return null
        val rate = state.retryFeeRate ?: return null
        if (_uiState.getAndUpdate { it.copy(isFindingRate = true) }.isFindingRate) return null
        try {
            // Goes on when the screen is left, as the wallet holds coins until it has answered
            val answer = viewModelScope.async { lightningRepo.namedRetryFeeRate(attempt, rate) }
            val named = withTimeoutOrNull(RATE_WAIT) { answer.await() }
            if (named != null) _uiState.update { it.copy(namedFeeRate = maxOf(it.namedFeeRate, named)) }
        } finally {
            _uiState.update { it.copy(isFindingRate = false) }
        }
        return _uiState.value.retryFeeRate
    }

    fun retryOriginal(
        feeRateSatsPerVByte: ULong,
        retry: suspend (OnchainSendAttempt, ULong) -> Result<OnchainSendOutcome>,
    ) {
        val original = _uiState.value.recoveryAttempt ?: return
        if (_uiState.value.isRecovering) return
        if (!OnchainRecoveryFeeRate.isValid(feeRateSatsPerVByte)) {
            _uiState.update {
                it.copy(
                    invalidFeeRate = true,
                    recoveryError = "invalid fee rate",
                    retryRefusal = null,
                    coreRefusal = null,
                )
            }
            return
        }
        val wait = onchainReadiness.waitForUser()
        if (wait?.isReason == true) {
            _uiState.update { it.copy(retryRefusal = RetryRefusal(wait), abandonError = null) }
            return
        }
        _uiState.update {
            it.copy(
                isRecovering = true,
                recoveryError = null,
                invalidFeeRate = false,
                retryRefusal = null,
                coreRefusal = null,
            )
        }
        isNextApprovalDeclined = false
        viewModelScope.launch {
            try {
                val result = runSuspendCatching { retry(original, feeRateSatsPerVByte).getOrThrow() }
                result.onSuccess { outcome ->
                    val completed = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
                        ?.takeIf {
                            it.hasPositiveEvidence && it.localFollowupComplete && it.matchesOriginalRoute(original)
                        }
                    val refusedFor = when (outcome) {
                        is OnchainSendOutcome.Rejected -> outcome.reason
                        is OnchainSendOutcome.Unknown -> outcome.refusal
                        is OnchainSendOutcome.Accepted -> null
                    }
                    _uiState.update {
                        if (it.recoveredTxid != null || it.recoveredTransfer != null) return@update it
                        it.copy(
                            recoveredTxid = completed?.txid.takeUnless { original.isTransfer },
                            recoveredTransfer = completed?.takeIf { original.isTransfer },
                            amount = completed?.paidSats?.toLong() ?: it.amount,
                            recoveryAttempt = if (completed != null) null else it.recoveryAttempt,
                            recoveryError = refusedFor,
                            coreRefusal = refusedFor?.let { reason -> OnchainError.Refused(reason).refusalOnRetry() },
                            currentTxid = completed?.txid ?: outcome.txid,
                            sentFeeRate = maxOf(it.sentFeeRate, feeRateSatsPerVByte),
                        )
                    }
                }.onFailure { error ->
                    val refusal = OnchainError.of(error)?.refusalOnRetry()
                    val isRefusingOver = refusal?.earlierTxid?.let { isOver(it) } == true
                    val earlierActivity = refusal?.earlierTxid?.let { txid ->
                        runSuspendCatching { activityRepo.getOnchainActivityByTxId(txid) }.getOrNull()
                    }
                    _uiState.update {
                        if (it.recoveredTxid == null && it.recoveredTransfer == null) {
                            it.copy(
                                recoveryError = error.message,
                                retryRefusal = refusalOf(error),
                                coreRefusal = refusal,
                                refusingActivityId = earlierActivity?.id,
                                isRefusingOver = isRefusingOver,
                                namedFeeRate = refusal?.minFeeRate ?: it.namedFeeRate,
                            )
                        } else {
                            it
                        }
                    }
                    forgetOldRefusal()
                }
            } finally {
                _uiState.update { it.copy(isRecovering = false) }
            }
        }
    }

    // Coins that cannot be spent say nothing about the payment: an earlier try can have paid already
    private fun refusalOf(error: Throwable): RetryRefusal? {
        val wait = onchainReadiness.waitForUser(error)
        return when {
            wait?.isReason == true -> RetryRefusal(wait)
            OnchainError.of(error) in setOf(OnchainError.CoinsChanged, OnchainError.CoinsSpent) -> RetryRefusal(wait)
            else -> null
        }
    }

    // The request can end, or a failed check recover, while Payment Pending stays open.
    private fun offerAbandonIfRequestEnded(attempt: OnchainSendAttempt) {
        followOffer(attempt)
        offerWhenRequestEnds(attempt)
    }

    // Only a Spark exit's funding is released among ordinary sends.
    private fun offersRelease(attempt: OnchainSendAttempt) =
        attempt.canBeAbandoned && (!attempt.mayFundSparkExit || _uiState.value.isSparkExitFunding)

    private suspend fun hasRequestEnded(attempt: OnchainSendAttempt) = offersRelease(attempt) &&
        runSuspendCatching { paykitPaymentProofRepo.onchainRequestHasEnded(attempt) }.getOrDefault(false)

    private fun offerWhenRequestEnds(attempt: OnchainSendAttempt) {
        requestEndJob?.cancel()
        if (!offersRelease(attempt)) return
        requestEndJob = viewModelScope.launch {
            // Transfers do not come back once unavailable, so one check decides a Blocktank funding.
            if (attempt.isBlocktankFunding) {
                val hasEnded = runSuspendCatching { paykitPaymentProofRepo.onchainRequestHasEnded(attempt) }
                    .getOrNull() == true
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
                val hasEnded = hasRequestEnded(current)
                if (_uiState.value.isCancelWaiting) return@launch
                if (hasEnded) {
                    _uiState.update { it.copy(abandonableAttempt = current) }
                    return@launch
                }
                delay(ABANDON_CHECK_INTERVAL)
            }
        }
    }

    // Looked for when the screen loads the attempt, and again when the wallet or the attempt changes
    private fun followOffer(attempt: OnchainSendAttempt) {
        if (!attempt.isUnresolved) return
        viewModelScope.launch {
            combine(
                onchainReadiness.state.map { it.lastSyncAt to it.isViewComplete },
                openPayments.openPayments,
                lightningRepo.onchainSendAttemptUpdates,
                uiState.map { it.isWorking || it.isAskingCancel },
            ) { sync, payments, updates, isBusy -> listOf(sync, payments, updates, isBusy) }
                .distinctUntilChanged()
                .first { isOfferFinal(attempt) }
        }
    }

    // A confirmed transaction that spent one of the payment's coins without paying its address ends it, for every kind
    // of send.
    private suspend fun isOfferFinal(shown: OnchainSendAttempt): Boolean {
        val state = _uiState.value
        if (state.recoveryAttempt?.attemptId != shown.attemptId || state.isCancelWaiting) return true
        // Its own work holds coins of the attempt
        if (state.isWorking || state.isAskingCancel) return false
        val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
            ?.takeIf { it.attemptId == shown.attemptId } ?: shown
        if (!attempt.isUnresolved) return true
        val isSpent = runSuspendCatching { paykitPaymentProofRepo.isSpentWithoutPayment(attempt) }
            .getOrDefault(false)
        // The cancel this phone sent is in a block: nothing is left to ask
        if (isSpent && attempt.releaseWaitsForBlock) {
            runSuspendCatching { paykitPaymentProofRepo.endConfirmedCancel() }
                .onSuccess { isEnded -> if (isEnded) showCancelled() }
            return true
        }
        if (isSpent) {
            if (isUserDeciding) return false
            offerEnd(attempt) { it.copy(isSpentElsewhere = true) }
            return true
        }
        // An incomplete view does not tell that the coins are back
        if (state.isSpentElsewhere && onchainReadiness.state.value.isViewComplete) {
            if (isUserDeciding) return false
            _uiState.update { it.copy(isSpentElsewhere = false, abandonableAttempt = null) }
            offerWhenRequestEnds(attempt)
        }
        val isWaiting = runSuspendCatching {
            paykitPaymentProofRepo.isCancelWaiting(attempt, lightningRepo.onchainSendWallet)
        }.getOrDefault(false)
        if (isWaiting) {
            waitForCancel(attempt)
            return true
        }
        updateCoinOffer(attempt)
        return false
    }

    // What the open dialog asks stays as it is. Closing it, or agreeing, reads the offer again
    private val isUserDeciding: Boolean get() = _uiState.value.let { it.isAskingCancel && !it.isAbandoning }

    /** Offers the cancel with the coins that are left while some are missing. True when that changed. */
    private suspend fun updateCoinOffer(attempt: OnchainSendAttempt): Boolean {
        val isMissing = paykitPaymentProofRepo.canCancelWithRemainingCoins(attempt)
        if (isUserDeciding) return false
        val wasMissing = _uiState.value.isCoinMissing
        if (isMissing) {
            offerEnd(attempt) { it.copy(isCoinMissing = true) }
            return !wasMissing
        }
        // An incomplete view does not tell that the coins are back
        if (!wasMissing || !onchainReadiness.state.value.isViewComplete) return false
        val hasEnded = hasRequestEnded(attempt)
        if (isUserDeciding) return false
        _uiState.update { it.copy(isCoinMissing = false, abandonableAttempt = attempt.takeIf { hasEnded }) }
        if (!hasEnded) offerWhenRequestEnds(attempt)
        return true
    }

    private fun offerEnd(attempt: OnchainSendAttempt, mark: (SendPendingUiState) -> SendPendingUiState) =
        _uiState.update {
            if (it.recoveryAttempt?.attemptId != attempt.attemptId) return@update it
            mark(it.copy(abandonableAttempt = attempt))
        }

    private fun showCancelled() = _uiState.update {
        it.copy(
            isAbandoning = false,
            isAskingCancel = false,
            abandoned = true,
            isCancelWaiting = false,
            abandonableAttempt = null,
            recoveryAttempt = null,
        )
    }

    // Until the cancel or the payment is in a block, which a sync tells while the screen may stay open
    private suspend fun waitForCancel(attempt: OnchainSendAttempt) {
        _uiState.update {
            it.copy(
                isAbandoning = false,
                isAskingCancel = false,
                isCancelWaiting = true,
                isCoinMissing = false,
                abandonableAttempt = null,
                recoveryAttempt = attempt,
            )
        }
        lightningRepo.onchainSendAttemptUpdates.first {
            val current = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }
                .getOrElse { return@first false }
            when {
                current?.attemptId != attempt.attemptId -> showCancelled()
                current.hasPositiveEvidence -> _uiState.update { it.copy(isCancelWaiting = false, isCancelLost = true) }
                else -> return@first false
            }
            true
        }
    }

    fun askCancel() = _uiState.update { it.copy(isAskingCancel = it.abandonableAttempt != null) }

    fun dismissCancel() = _uiState.update { it.copy(isAskingCancel = false) }

    fun abandonExpired(requiresPin: Boolean, useBiometrics: Boolean) {
        val attempt = _uiState.value.abandonableAttempt ?: return
        if (_uiState.value.isAbandoning) return
        val wait = onchainReadiness.waitForUser()
        if (wait != null && !_uiState.value.isSpentElsewhere) {
            _uiState.update { it.copy(isAskingCancel = false, abandonError = wait.toAbandonError()) }
            return
        }
        _uiState.update { it.copy(isAbandoning = true, isAskingCancel = false, abandonError = null) }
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
        val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
            ?.takeIf { it.attemptId == shown.attemptId } ?: shown
        // The user agreed to another cancel than the one that would be sent now
        if (!_uiState.value.isSpentElsewhere && updateCoinOffer(attempt)) {
            _uiState.update {
                val isOffered = it.abandonableAttempt != null
                it.copy(
                    isAbandoning = false,
                    isAskingCancel = isOffered,
                    abandonError = AbandonError.MayStillConfirm.takeUnless { isOffered },
                )
            }
            return
        }
        paykitPaymentProofRepo.abandonUnbroadcastOnchainPayment(attempt, lightningRepo.onchainSendWallet) { receipt ->
            withContext(Dispatchers.Main.immediate) {
                requestRecoveryApproval(RecoveryApproval.Release(receipt))
                if (requiresPin) {
                    requestRecoveryApproval(if (useBiometrics) RecoveryApproval.Biometrics else RecoveryApproval.Pin)
                }
            }
        }.onSuccess {
            // A cancel with the coins that were left ends nothing before it is in a block
            val waiting = waitingCancelOf(attempt)
            if (waiting == null) showCancelled() else viewModelScope.launch { waitForCancel(waiting) }
        }.onFailure { error ->
            // Its outcome is not known: it can win, so nothing else is offered until that is read
            val waiting = if (error is OnchainSendAbandonPendingError) waitingCancelOf(attempt) else null
            if (waiting != null) {
                viewModelScope.launch { waitForCancel(waiting) }
                return@onFailure
            }
            Logger.warn("Could not release on-chain payment", error, context = TAG)
            _uiState.update {
                it.copy(
                    isAbandoning = false,
                    abandonError = when (error) {
                        is CancellationException -> null
                        is OnchainSendAbandonSyncError -> AbandonError.SyncUnavailable
                        is OnchainSendAbandonPendingError -> AbandonError.ReleasePending
                        is OnchainScanRunning -> AbandonError.ScanRunning
                        is OnchainWalletScanOwed -> AbandonError.CatchingUp
                        is OnchainWalletNotOpen -> AbandonError.SavingsUnavailable
                        else -> AbandonError.MayStillConfirm
                    },
                )
            }
            // After a reorg the coins can be back, which the next look tells
            if (_uiState.value.isSpentElsewhere) followOffer(attempt)
        }
    }

    private suspend fun waitingCancelOf(attempt: OnchainSendAttempt): OnchainSendAttempt? =
        runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
            ?.takeIf { it.attemptId == attempt.attemptId && it.releaseWaitsForBlock }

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
        scanHold?.close()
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
        viewModelScope.launch {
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
    val isRecovering: Boolean = false,
    val recoveryApproval: RecoveryApproval? = null,
    val invalidFeeRate: Boolean = false,
    val recoveryError: String? = null,
    val retryRefusal: RetryRefusal? = null,
    /** Why bitkit-core or a server refused the last retry, where that has a text of its own. */
    val coreRefusal: OnchainRefusal? = null,
    /** The activity of the payment [coreRefusal] names. */
    val refusingActivityId: String? = null,
    /** The payment [coreRefusal] names was not open any more right after the refusal. */
    val isRefusingOver: Boolean = false,
    val currentTxid: String? = null,
    val recoveredTxid: String? = null,
    val recoveredTransfer: OnchainSendAttempt? = null,
    val abandonableAttempt: OnchainSendAttempt? = null,
    val isAbandoning: Boolean = false,
    val abandoned: Boolean = false,
    val abandonError: AbandonError? = null,
    /** The attempt pays a Spark exit's funding: paid again while the exit asks, released once it no longer does. */
    val isSparkExitFunding: Boolean = false,
    /** Another confirmed transaction spent the payment's coins: ending it sends nothing and costs no fee. */
    val isSpentElsewhere: Boolean = false,
    /** Some of the payment's coins are missing: the others can cancel it, for any kind of send. */
    val isCoinMissing: Boolean = false,
    /** The dialog that asks before the cancel is open. Asked again when the cancel changed after the user agreed. */
    val isAskingCancel: Boolean = false,
    /** Such a cancel was sent and is in no block yet, so the payment can still go through. */
    val isCancelWaiting: Boolean = false,
    /** The payment went through although a cancel was sent. */
    val isCancelLost: Boolean = false,
    /** The highest rate a retry from this screen went out at, 0 without one. [recoveryAttempt] can be older. */
    val sentFeeRate: ULong = 0uL,
    /** The lowest rate the wallet named for a retry, 0 when it named none. */
    val namedFeeRate: ULong = 0uL,
    /** The rate of the payment's newest transaction while the network has dropped it, else null. */
    val droppedFeeRate: ULong? = null,
    /** The wallet is asked for the rate a retry starts from. */
    val isFindingRate: Boolean = false,
) {
    /** The screen's own work holds coins of the payment, also while the wallet is asked for a rate. */
    val isWorking: Boolean get() = isAbandoning || isRecovering || isFindingRate

    /**
     * The rate a retry starts from: one the wallet does not refuse for paying too little. It must pay more than every
     * transaction of the payment, and at least what the wallet named. A payment of everything has no coins left for a
     * higher fee, so it starts from its own rate until a later version, which pays less, went out at a higher one. One
     * that was dropped is sent again as it is, at the rate it has.
     */
    val retryFeeRate: ULong?
        get() {
            val attempt = recoveryAttempt ?: return null
            val own = attempt.feeRateSatsPerVByte
            val highest = highestFeeRate(attempt)
            val next = droppedFeeRate ?: if (attempt.isMaxAmount && highest == own) own else highest + 1uL
            return maxOf(next, namedFeeRate).coerceAtMost(OnchainRecoveryFeeRate.maximum)
        }

    /** The highest rate of the earlier tries, when a retry starts above it, else null. */
    val raisedFeeRate: ULong?
        get() {
            val attempt = recoveryAttempt ?: return null
            val earlier = droppedFeeRate ?: highestFeeRate(attempt)
            return earlier.takeIf { (retryFeeRate ?: 0uL) > earlier }
        }

    private fun highestFeeRate(attempt: OnchainSendAttempt): ULong =
        maxOf(attempt.feeRateSatsPerVByte, attempt.candidateFeeRates.values.maxOrNull() ?: 0uL, sentFeeRate)

    val canRetry: Boolean
        get() {
            val attempt = recoveryAttempt ?: return false
            if (isCancelWaiting || isSpentElsewhere) return false
            // It fails again until the other payment is dealt with
            if (coreRefusal?.earlierTxid != null && !isRefusingOver) return false
            return !(isSparkExitFunding && (abandonableAttempt != null || attempt.releaseApproved))
        }
}

enum class AbandonError(val wait: OnchainWait? = null) {
    MayStillConfirm,
    SyncUnavailable,
    ReleasePending,
    ScanRunning(OnchainWait.SCANNING),
    CatchingUp(OnchainWait.CATCHING_UP),
    SavingsUnavailable(OnchainWait.UNAVAILABLE),
    SavingsUnavailableStorage(OnchainWait.UNAVAILABLE_STORAGE),
}

private fun OnchainWait.toAbandonError() = when (this) {
    OnchainWait.CATCHING_UP -> AbandonError.CatchingUp
    OnchainWait.SCANNING, OnchainWait.ADDRESS_OWED -> AbandonError.ScanRunning
    OnchainWait.UNAVAILABLE -> AbandonError.SavingsUnavailable
    OnchainWait.UNAVAILABLE_STORAGE -> AbandonError.SavingsUnavailableStorage
}

/** The wallet refused a retry before it was sent. [wait]: what the wallet is busy with. */
data class RetryRefusal(val wait: OnchainWait?)

sealed interface RecoveryApproval {
    data class Fee(val receipt: OnchainPreparedReceipt) : RecoveryApproval
    data class Warning(val warning: SanityWarning) : RecoveryApproval
    data object Biometrics : RecoveryApproval
    data object Pin : RecoveryApproval
    data class Release(val receipt: OnchainPreparedReceipt) : RecoveryApproval
}
