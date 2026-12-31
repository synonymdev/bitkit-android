package to.bitkit.ui.sheets

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.data.requiresPaymentAuth
import to.bitkit.ext.BoostType
import to.bitkit.ext.boostType
import to.bitkit.ext.nowTimestamp
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.FeeRate
import to.bitkit.models.TransactionSpeed
import to.bitkit.onchain.OnchainError
import to.bitkit.onchain.OnchainRefusal
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.onchain.redacted
import to.bitkit.onchain.refusalOnBoost
import to.bitkit.onchain.refusalOnRaise
import to.bitkit.onchain.textOf
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainOpenPayment
import to.bitkit.repositories.RbfBoostRepo
import to.bitkit.usecases.OnchainPaymentStateChanged
import to.bitkit.usecases.RaiseOnchainFeeUseCase
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.math.BigDecimal
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@HiltViewModel
class BoostTransactionViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lightningRepo: LightningRepo,
    private val activityRepo: ActivityRepo,
    private val blocktankRepo: BlocktankRepo,
    private val rbfBoostRepo: RbfBoostRepo,
    private val onchainStarter: OnchainWalletStarter,
    private val timeSource: TimeSource,
    private val raiseFee: RaiseOnchainFeeUseCase,
    private val settingsStore: SettingsStore,
) : ViewModel() {

    private val _uiState = MutableStateFlow(BoostTransactionUiState())
    val uiState = _uiState.asStateFlow()

    private val _boostTransactionEffect = MutableSharedFlow<SheetEffect>(extraBufferCapacity = 1)
    val boostTransactionEffect = _boostTransactionEffect.asSharedFlow()

    companion object {
        const val TAG = "BoostTransactionViewModel"
        const val MAX_FEE_PERCENTAGE = 0.5
        const val MAX_FEE_RATE = 100UL
        const val FEE_RATE_STEP = 1UL
        const val RBF_MIN_INCREASE = 2UL
        const val MIN_FEE_RATE = 2UL

        /** How often one request follows a lowest rate that the wallet names. */
        private const val PREPARE_ROUNDS = 3

        /** How long the fee waits for one more tap on plus or minus before it is asked for. */
        val PREPARE_DELAY = 400.milliseconds

        /** The wallet forgets a prepared transaction after 10 minutes. */
        val PREPARED_LIFETIME = 9.minutes
    }

    private var maxTotalFee: ULong = 0U
    private var feeRateRecommended: ULong = 0U
    private var minFeeRate: ULong = MIN_FEE_RATE

    // What the payment pays now, null when nothing tells it
    private var paidFee: ULong? = null

    // The transaction whose fee is shown: the swipe sends this one, everything else releases it
    private var prepared: Prepared? = null
    private var released: PreparedOnchainSend? = null
    private var prepareJob: Job? = null
    private val prepareMutex = Mutex()
    private var activity: Activity.Onchain? = null
    private var walletGeneration: Long? = null

    // Set when no server is known to have the payment: the swipe asks for the PIN, and the checks run again
    private var raised: OnchainOpenPayment? = null

    // One swipe prepares again once at most
    private var isRenewed = false
    private var attemptObserver: Job? = null

    fun setupActivity(activity: Activity.Onchain): Activity.Onchain {
        clearActivity()
        walletGeneration = rbfBoostRepo.walletGeneration()
        Logger.debug("Setup activity $activity", context = TAG)
        val origin = Activity.Onchain(activity.v1)
        this.activity = origin

        _uiState.update {
            it.copy(
                loading = true,
                boosting = false,
                isRbf = activity.boostType() == BoostType.RBF,
                feeLocked = false,
                publicationSlow = false,
                isFeeReady = false,
                addedFeeSats = null,
                note = null,
                isRaise = false,
                isPaidOtherwise = false,
                blockingActivityId = null,
            )
        }

        val attempt = rbfBoostRepo.find(activity.v1, walletGeneration)
        if (attempt != null && activity.boostType() == BoostType.RBF) {
            val status = attempt.state.value
            if (status == RbfBoostRepo.Status.Published || status is RbfBoostRepo.Status.Pending) {
                viewModelScope.launch { followEnded(attempt, origin) }
            } else {
                observeAttempt(attempt, origin, reportFailure = false)
            }
        } else {
            initializeFeeEstimates()
        }
        return origin
    }

    // The boost that made this transaction is over once the network lost it: its fee can be raised in turn
    private suspend fun followEnded(attempt: RbfBoostRepo.Attempt, origin: Activity.Onchain) {
        val payment = runSuspendCatching { raiseFee.find(origin.v1) }.getOrNull()
        if (activity !== origin) return
        val isPublished = attempt.state.value == RbfBoostRepo.Status.Published
        val isOver = payment != null && (isPublished || payment.state == OnchainOpenPayment.State.DROPPED)
        when {
            isOver && rbfBoostRepo.forgetEnded(origin.v1, walletGeneration) -> initializeFeeEstimates()
            isPublished -> restoreQuote(attempt)
            else -> observeAttempt(attempt, origin, reportFailure = false)
        }
    }

    fun clearActivity(origin: Activity.Onchain? = activity) {
        if (activity !== origin) return
        activity = null
        raised = null
        attemptObserver?.cancel()
        attemptObserver = null
        prepareJob?.cancel()
        releasePrepared()
        _uiState.update { it.copy(isObsolete = false, isApprovalAsked = false) }
    }

    override fun onCleared() = clearActivity()

    fun canDeliver(event: SheetEffect, item: Activity.Onchain): Boolean =
        event.origin != null && activity === event.origin &&
            event.origin.v1.walletId == item.v1.walletId && event.origin.v1.txId == item.v1.txId &&
            rbfBoostRepo.isCurrentWallet(event.walletGeneration)

    private fun restoreQuote(attempt: RbfBoostRepo.Attempt) {
        val estimateTime = estimateTimeForFeeRate(attempt.quote.feeRate)
        _uiState.update {
            it.copy(
                feeRate = attempt.quote.feeRate,
                totalFeeSats = attempt.quote.totalFeeSats,
                isDefaultMode = !attempt.quote.isCustom,
                loading = false,
                feeLocked = true,
                isFeeReady = true,
                addedFeeSats = null,
                note = null,
                estimateTime = estimateTime,
            )
        }
    }

    private fun observeAttempt(attempt: RbfBoostRepo.Attempt, origin: Activity.Onchain, reportFailure: Boolean) {
        attemptObserver?.cancel()
        restoreQuote(attempt)
        val generation = walletGeneration
        attemptObserver = viewModelScope.launch {
            attempt.state.first { status ->
                if (activity !== origin || !rbfBoostRepo.isCurrentWallet(generation)) return@first true
                when (status) {
                    RbfBoostRepo.Status.Broadcasting -> {
                        _uiState.update { it.copy(boosting = true, publicationSlow = false) }
                        false
                    }

                    is RbfBoostRepo.Status.Publishing -> {
                        _uiState.update { it.copy(boosting = true, publicationSlow = status.slow) }
                        false
                    }

                    is RbfBoostRepo.Status.Pending -> {
                        _uiState.update { it.copy(boosting = false, publicationSlow = true) }
                        if (reportFailure && !status.cancelled) {
                            setBoostTransactionEffect(BoostTransactionEffects.OnBoostPending, origin)
                        }
                        true
                    }

                    RbfBoostRepo.Status.Published -> {
                        _uiState.update { it.copy(boosting = false, publicationSlow = false) }
                        setBoostTransactionEffect(BoostTransactionEffects.OnBoostSuccess, origin)
                        true
                    }

                    RbfBoostRepo.Status.Failed, RbfBoostRepo.Status.Cancelled -> {
                        _uiState.update {
                            it.copy(boosting = false, feeLocked = false, publicationSlow = false, isFeeReady = false)
                        }
                        // Lost by the network or found by it meanwhile: the sheet starts again as what it is now
                        val failure = attempt.failure
                        val isChanged = failure is OnchainPaymentStateChanged ||
                            failure?.cause is OnchainPaymentStateChanged
                        if (reportFailure && status == RbfBoostRepo.Status.Failed && !isChanged) {
                            setBoostTransactionEffect(BoostTransactionEffects.OnBoostFailed, origin)
                        } else {
                            initializeFeeEstimates()
                        }
                        true
                    }
                }
            }
        }
    }

    private fun initializeFeeEstimates() {
        val origin = activity
        if (origin == null) {
            handleError("Activity value is null")
            return
        }
        viewModelScope.launch {
            runSuspendCatching {
                val payment = origin.v1
                var paid: ULong? = null
                if (!loadRaise(origin)) return@runSuspendCatching

                // Calculate max fee (50% of transaction value)
                maxTotalFee = BigDecimal.valueOf(payment.value.toLong())
                    .multiply(BigDecimal.valueOf(MAX_FEE_PERCENTAGE))
                    .toLong()
                    .toULong()

                val rate = when (payment.txType) {
                    PaymentType.SENT -> {
                        // For RBF, use at least the original fee rate + 2 sat/vbyte, with a minimum of 2 sat/vbyte
                        minFeeRate = payment.feeRate + RBF_MIN_INCREASE
                        paid = lightningRepo.onchainFeePaidBy(payment.txId) ?: payment.fee.takeIf { it > 0uL }
                        lightningRepo.getFeeRateForSpeed(speed = TransactionSpeed.Fast)
                    }

                    PaymentType.RECEIVED -> {
                        minFeeRate = MIN_FEE_RATE
                        lightningRepo.calculateCpfpFeeRate(payment.txId)
                    }
                }.getOrThrow()

                if (activity !== origin) return@runSuspendCatching
                paidFee = paid
                feeRateRecommended = rate.coerceIn(minFeeRate, maxFeeRate())
                prepare(origin, feeRateRecommended, isSuggested = true)
            }.onFailure {
                handleError("Failed to get fee estimates", it, origin)
            }
        }
    }

    /** Finds out whether this is a raise or a boost. False when nothing may be prepared; the sheet says why. */
    private suspend fun loadRaise(origin: Activity.Onchain): Boolean {
        raised = null
        val payment = if (origin.v1.txType == PaymentType.SENT) raiseFee.find(origin.v1) else null
        if (activity !== origin) return false
        raised = payment
        _uiState.update { it.copy(isRaise = payment != null, isPaidOtherwise = payment?.isPaidOtherwise == true) }
        if (origin.v1.txType != PaymentType.SENT) return true
        val error = runSuspendCatching { raiseFee.authorize(origin.v1, isRaise = payment != null) }.exceptionOrNull()
        if (activity !== origin) return false
        if (error == null) return true
        val isChanged = error is OnchainPaymentStateChanged
        val text = if (isChanged) R.string.wallet__send_again_not_dropped else R.string.wallet__raise_fee_refused
        showNote(context.getString(text), error)
        // No rate can be chosen for a payment that may not be sent
        _uiState.update { it.copy(feeLocked = true) }
        return false
    }

    /**
     * Prepares the transaction at [rate] in the place of the one before and shows its fee. With [isTapped] it waits
     * for one more tap first. [onShown] is not called when there is no fee to show.
     */
    private fun prepare(
        origin: Activity.Onchain,
        rate: ULong,
        isSuggested: Boolean = false,
        isTapped: Boolean = false,
        onShown: (Prepared) -> Unit = {},
    ) {
        prepareJob?.cancel()
        releasePrepared()
        showRate(rate)
        prepareJob = viewModelScope.launch {
            if (isTapped) delay(PREPARE_DELAY)
            val outcome = prepareFrom(origin, rate, isSuggested) ?: return@launch
            when (outcome) {
                is Outcome.Ready -> if (showFee(outcome.prepared, outcome.note)) onShown(outcome.prepared)

                is Outcome.Refused -> showRefusal(outcome.error, origin)
            }
        }
    }

    private fun showRate(rate: ULong) {
        val estimateTime = estimateTimeForFeeRate(rate)
        _uiState.update {
            it.copy(
                feeRate = rate,
                totalFeeSats = 0uL,
                estimateTime = estimateTime,
                isFeeReady = false,
                addedFeeSats = null,
                note = null,
                blockingActivityId = null,
                increaseEnabled = rate < maxFeeRate(),
                decreaseEnabled = rate > minFeeRate,
            )
        }
    }

    /**
     * When the wallet names a higher rate as the lowest one, that becomes the minimum and is prepared instead. Null
     * when the sheet has moved on.
     */
    private suspend fun prepareFrom(origin: Activity.Onchain, rate: ULong, isSuggested: Boolean): Outcome? {
        var asked = rate
        var note: String? = null
        repeat(PREPARE_ROUNDS) { round ->
            val outcome = prepareOnce(origin, asked, note) ?: return null
            if (outcome !is Outcome.Refused) return outcome
            val refusal = refusalOf(outcome.error)
            val named = refusal?.minFeeRate?.takeIf { it > asked }
            if (named == null || round == PREPARE_ROUNDS - 1) return outcome
            minFeeRate = named
            asked = named
            if (isSuggested) feeRateRecommended = named else note = context.textOf(refusal)
            showRate(named)
        }
        return null
    }

    /** Null when the sheet has moved on meanwhile. What was prepared is released then. */
    private suspend fun prepareOnce(origin: Activity.Onchain, rate: ULong, note: String?) = prepareMutex.withLock {
        // One at a time: what the one before held is free again
        released?.releaseAndWait()
        val job = currentCoroutineContext().job
        // A cancelled caller would lose the transaction, and its coins would stay held
        withContext(NonCancellable) {
            val made = lightningRepo.prepareBoost(
                txid = origin.v1.txId,
                satsPerVByte = rate,
                isChild = origin.v1.txType == PaymentType.RECEIVED,
            )
            if (job.isCancelled || activity !== origin) {
                made.getOrNull()?.releaseAndWait()
                return@withContext null
            }
            made.fold(
                onSuccess = { send ->
                    val feeSats = send.receipt.miningFeeSats?.takeIf { it > 0uL }
                    if (feeSats == null) {
                        send.releaseAndWait()
                        return@withContext Outcome.Refused(BoostFeeUnknownError())
                    }
                    val current = Prepared(send, rate, feeSats, timeSource.markNow())
                    prepared = current
                    Outcome.Ready(current, note)
                },
                onFailure = { Outcome.Refused(it) },
            )
        }
    }

    private fun releasePrepared() {
        val send = prepared?.send ?: return
        prepared = null
        released = send
        send.release()
    }

    /** False when a boost of this payment exists already. Its fee is shown then. */
    private fun showFee(shown: Prepared, note: String?): Boolean {
        val attempt = activity?.v1?.let { rbfBoostRepo.find(it, walletGeneration) }
        if (attempt != null) {
            releasePrepared()
            restoreQuote(attempt)
            _uiState.update { it.copy(boosting = false) }
            return false
        }
        val isTooHigh = shown.feeSats > maxTotalFee
        val tooHigh = if (isTooHigh) context.getString(R.string.wallet__send_fee_error_max) else null
        _uiState.update {
            it.copy(
                totalFeeSats = shown.feeSats,
                addedFeeSats = paidFee?.takeIf { paid -> shown.feeSats > paid }?.let { paid -> shown.feeSats - paid },
                increaseEnabled = shown.feeSats < maxTotalFee && shown.rate < maxFeeRate(),
                decreaseEnabled = shown.rate > minFeeRate,
                loading = false,
                isFeeReady = !isTooHigh,
                note = tooHigh ?: note,
            )
        }
        return true
    }

    // A lowest rate above the limit is the one rate that can be chosen then
    private fun maxFeeRate(): ULong = maxOf(MAX_FEE_RATE, minFeeRate)

    private fun refusalOf(error: Throwable): OnchainRefusal? =
        OnchainError.of(error)?.let { if (raised == null) it.refusalOnBoost() else it.refusalOnRaise() }

    private suspend fun showRefusal(error: Throwable, origin: Activity.Onchain) {
        val refusal = refusalOf(error)
        if (refusal == null) {
            handleError("Failed to prepare a boost: ${redacted(error)}", origin = origin)
            return
        }
        // Only the payment that has to be sent first is one the user can do something about
        val blocking = (OnchainError.of(error) as? OnchainError.ParentDropped)?.let {
            runSuspendCatching { activityRepo.getOnchainActivityByTxId(it.txid) }.getOrNull()?.id
        }
        if (activity === origin) showNote(context.textOf(refusal), error, blocking)
    }

    /** Says why there is no fee to swipe for. */
    private fun showNote(text: String, error: Throwable, blockingActivityId: String? = null) {
        Logger.warn("Stopped a boost before it was prepared: ${redacted(error)}", context = TAG)
        _uiState.update {
            it.copy(
                loading = false,
                boosting = false,
                totalFeeSats = 0uL,
                isFeeReady = false,
                note = text,
                blockingActivityId = blockingActivityId,
            )
        }
    }

    private fun estimateTimeForFeeRate(feeRate: ULong): String {
        val feeRates = blocktankRepo.blocktankState.value.info?.onchain?.feeRates
        val tier = feeRates?.let { FeeRate.fromSatsPerVByte(feeRate, it) } ?: FeeRate.NORMAL
        return context.getString(tier.duration)
    }

    fun onClickEdit() {
        if (_uiState.value.feeLocked) return
        _uiState.update { it.copy(isDefaultMode = false) }
    }

    fun onClickUseSuggestedFee() {
        if (_uiState.value.feeLocked || _uiState.value.boosting) return
        _uiState.update { it.copy(isDefaultMode = true) }
        val origin = activity ?: return
        if (feeRateRecommended > 0uL && _uiState.value.feeRate != feeRateRecommended) {
            prepare(origin, feeRateRecommended, isSuggested = true)
        }
    }

    fun onConfirmBoost() {
        if (_uiState.value.boosting || _uiState.value.loading) return
        val currentActivity = activity
        if (currentActivity == null) {
            handleError("Cannot boost: activity is null")
            return
        }

        if (_uiState.value.feeLocked) {
            confirmReplacement(currentActivity, send = null)
            return
        }
        val shown = prepared?.takeIf { _uiState.value.isFeeReady } ?: return
        isRenewed = false
        _uiState.update { it.copy(boosting = true) }
        sendWithinShown(currentActivity, shown, ::approve)
    }

    /** Goes on with [next] once a usable transaction is there that costs no more than [shown]. */
    private fun sendWithinShown(origin: Activity.Onchain, shown: Prepared, next: (Activity.Onchain) -> Unit) {
        if (!rbfBoostRepo.isCurrentWallet(walletGeneration)) {
            closeForOtherWallet()
            return
        }
        if (shown.isUsable()) {
            next(origin)
            return
        }
        if (isRenewed) {
            // Expired again while the user approved it: a new fee for a new swipe
            _uiState.update { it.copy(boosting = false) }
            prepare(origin, shown.rate)
            return
        }
        // One new preparation for this swipe: it goes out when it costs no more than what was shown
        isRenewed = true
        prepare(origin, shown.rate) { renewed ->
            if (!rbfBoostRepo.isCurrentWallet(walletGeneration)) {
                closeForOtherWallet()
            } else if (_uiState.value.isFeeReady && renewed.isWithin(shown)) {
                next(origin)
            } else {
                val note = _uiState.value.note ?: context.getString(R.string.wallet__boost_fee_changed)
                _uiState.update { it.copy(boosting = false, note = note) }
            }
        }
    }

    // Raising the fee of a payment that is going nowhere starts it again, which is what the PIN guards
    private fun approve(origin: Activity.Onchain) {
        if (raised == null) {
            send(origin)
            return
        }
        viewModelScope.launch {
            val needsApproval = runSuspendCatching { settingsStore.data.first().requiresPaymentAuth }.getOrDefault(true)
            if (activity !== origin) return@launch
            if (needsApproval) _uiState.update { it.copy(isApprovalAsked = true) } else send(origin)
        }
    }

    /** The answer to [BoostTransactionUiState.isApprovalAsked]. Without the approval nothing is sent or saved. */
    fun onApproval(isApproved: Boolean) {
        if (!_uiState.value.isApprovalAsked) return
        _uiState.update { it.copy(isApprovalAsked = false) }
        val origin = activity
        val shown = prepared
        if (!isApproved || origin == null || shown == null) {
            _uiState.update { it.copy(boosting = false) }
            return
        }
        sendWithinShown(origin, shown, ::send)
    }

    private fun closeForOtherWallet() {
        Logger.warn("Stopped a boost: the wallet changed", context = TAG)
        releasePrepared()
        _uiState.update { it.copy(boosting = false, isFeeReady = false, isObsolete = true) }
    }

    private fun send(origin: Activity.Onchain) {
        // From here on the sheet does not release it any more
        val send = prepared?.send ?: return
        prepared = null
        if (origin.v1.txType == PaymentType.SENT) {
            confirmReplacement(origin, send)
            return
        }
        viewModelScope.launch {
            try {
                handleCpfpBoost(origin, send)
            } finally {
                // Does nothing once its broadcast was entered
                send.release()
            }
        }
    }

    private fun confirmReplacement(origin: Activity.Onchain, send: PreparedOnchainSend?) {
        val state = _uiState.value
        val quote = RbfBoostRepo.Quote(
            feeRate = state.feeRate,
            totalFeeSats = state.totalFeeSats,
            isCustom = !state.isDefaultMode,
        )
        val payment = raised
        val attempt = rbfBoostRepo.confirm(origin.v1, walletGeneration, quote, send, payment?.txids) {
            raiseFee.authorize(origin.v1, isRaise = payment != null)
        }
        if (attempt != null) {
            observeAttempt(attempt, origin, reportFailure = true)
        } else if (send != null) {
            handleError("The payment cannot be boosted any more", origin = origin)
        }
    }

    private suspend fun handleCpfpBoost(activity: Activity.Onchain, send: PreparedOnchainSend) {
        lightningRepo.sendBoost(activity.v1.txId, send).fold(
            onSuccess = { outcome ->
                when (outcome) {
                    is OnchainSendOutcome.Rejected ->
                        handleError("CPFP boost refused: ${outcome.reason}", origin = activity)

                    else -> handleCpfpSuccess(activity, outcome.txid, outcome is OnchainSendOutcome.Unknown)
                }
            },
            onFailure = { error ->
                handleError("CPFP boost failed", error, activity)
            }
        )
    }

    // A child whose outcome is not known is listed and spends its coins: the parent is marked, the sheet says pending.
    private suspend fun handleCpfpSuccess(origin: Activity.Onchain, newTxId: String, isUnknown: Boolean) {
        Logger.debug("Boost sent, outcome known: ${!isUnknown}. newTxId: $newTxId", context = TAG)
        val result = handleCPFPUpdate(origin.v1, newTxId)
        result.onFailure { error ->
            Logger.warn("Boost successful but activity update failed", error, context = TAG)
        }

        if (activity === origin) {
            _uiState.update { it.copy(boosting = false) }
            setBoostTransactionEffect(
                if (isUnknown) BoostTransactionEffects.OnBoostPending else BoostTransactionEffects.OnBoostSuccess,
                origin,
            )
        }

        // Last: it reads the wallet's events of the child, which nothing here waits for
        onchainStarter.afterOwnTransaction()
    }

    fun onChangeAmount(increase: Boolean) {
        if (_uiState.value.feeLocked || _uiState.value.boosting) return
        val origin = activity ?: return
        val currentFeeRate = _uiState.value.feeRate
        val newFeeRate = if (increase) {
            (currentFeeRate + FEE_RATE_STEP).coerceAtMost(maxFeeRate())
        } else {
            (currentFeeRate - FEE_RATE_STEP).coerceAtLeast(minFeeRate)
        }

        if (newFeeRate == currentFeeRate) {
            // Rate didn't change, we're at the limit
            val effect = if (increase) BoostTransactionEffects.OnMaxFee else BoostTransactionEffects.OnMinFee
            setBoostTransactionEffect(effect)
            return
        }

        prepare(origin, newFeeRate, isTapped = true)
    }

    /**
     * Handles CPFP (Child Pays For Parent) update by updating the current activity
     * and appending the child transaction ID to the parent's boostTxIds.
     */
    private suspend fun handleCPFPUpdate(currentActivity: OnchainActivity, childTxId: String): Result<Unit> {
        val updatedBoostTxIds = currentActivity.boostTxIds + childTxId
        val updatedActivity = Activity.Onchain(
            v1 = currentActivity.copy(
                isBoosted = true,
                boostTxIds = updatedBoostTxIds,
                updatedAt = nowTimestamp().toEpochMilli().toULong()
            )
        )

        return activityRepo.updateActivity(
            id = updatedActivity.v1.id,
            activity = updatedActivity
        )
    }

    private fun handleError(message: String, error: Throwable? = null, origin: Activity.Onchain? = null) {
        Logger.error(message, error, context = TAG)
        if (origin != null && activity !== origin) return
        _uiState.update {
            it.copy(
                boosting = false,
                loading = false,
                isFeeReady = false,
                feeLocked = activity?.v1?.let { rbfBoostRepo.find(it, walletGeneration) } != null,
            )
        }
        setBoostTransactionEffect(BoostTransactionEffects.OnBoostFailed, origin)
    }

    private fun setBoostTransactionEffect(effect: BoostTransactionEffects, origin: Activity.Onchain? = null) {
        val generation = walletGeneration
        val owner = origin ?: activity
        viewModelScope.launch {
            if (owner != null && (activity !== owner || !rbfBoostRepo.isCurrentWallet(generation))) return@launch
            _boostTransactionEffect.emit(SheetEffect(effect, owner, generation))
        }
    }

    /** [send] at [rate], which pays [feeSats], with the time it was made. */
    private class Prepared(
        val send: PreparedOnchainSend,
        val rate: ULong,
        val feeSats: ULong,
        private val madeAt: TimeMark,
    ) {
        fun isUsable() = send.isUsable && madeAt.elapsedNow() < PREPARED_LIFETIME

        fun isWithin(shown: Prepared) =
            feeSats <= shown.feeSats && send.receipt.amountSats == shown.send.receipt.amountSats && rate == shown.rate
    }

    private sealed interface Outcome {
        class Ready(val prepared: Prepared, val note: String?) : Outcome
        class Refused(val error: Throwable) : Outcome
    }

    data class SheetEffect(
        val effect: BoostTransactionEffects,
        internal val origin: Activity.Onchain?,
        internal val walletGeneration: Long?,
    )
}

/** A prepared boost does not tell its fee, so there is nothing to show and nothing is sent. */
class BoostFeeUnknownError : AppError("The prepared boost names no fee")

sealed interface BoostTransactionEffects {
    data object OnBoostSuccess : BoostTransactionEffects
    data object OnBoostFailed : BoostTransactionEffects
    data object OnBoostPending : BoostTransactionEffects
    data object OnMaxFee : BoostTransactionEffects
    data object OnMinFee : BoostTransactionEffects
}

@Immutable
data class BoostTransactionUiState(
    val totalFeeSats: ULong = 0U,
    val feeRate: ULong = 0U,
    val isDefaultMode: Boolean = true,
    val decreaseEnabled: Boolean = true,
    val increaseEnabled: Boolean = true,
    val boosting: Boolean = false,
    val loading: Boolean = false,
    val estimateTime: String = "",
    val isRbf: Boolean = false,
    val feeLocked: Boolean = false,
    val publicationSlow: Boolean = false,
    /** [totalFeeSats] is the fee of what the swipe sends. Without it there is nothing to swipe for. */
    val isFeeReady: Boolean = false,
    /** What the replacement pays more than the payment pays now, null when that is not known. */
    val addedFeeSats: ULong? = null,
    /** Why nothing can be swiped, or why the fee is another one than asked for. */
    val note: String? = null,
    /** No server is known to have the payment, so the swipe starts it again at a higher fee. */
    val isRaise: Boolean = false,
    /** The user made another payment instead of this one, and both can go through. */
    val isPaidOtherwise: Boolean = false,
    /** The swipe waits for the PIN or biometrics. */
    val isApprovalAsked: Boolean = false,
    /** The dropped payment that has to be sent before this one. */
    val blockingActivityId: String? = null,
    /** The wallet changed under the sheet, which has to close. */
    val isObsolete: Boolean = false,
)
