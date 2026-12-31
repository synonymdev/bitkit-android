package to.bitkit.ui.screens.transfer

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.FeeRates
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.R
import to.bitkit.ext.getSatsPerVByteFor
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.BITCOIN_SYMBOL
import to.bitkit.models.PrimaryDisplay
import to.bitkit.models.Toast
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.formatMoney
import to.bitkit.models.formatToModernDisplay
import to.bitkit.models.safe
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.refusalText
import to.bitkit.onchain.waitForUser
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.HwRetainedSend
import to.bitkit.repositories.HwRetainedSendRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendChangedError
import to.bitkit.repositories.OnchainSendPendingError
import to.bitkit.repositories.SavingsLimit
import to.bitkit.repositories.SparkClaimChoice
import to.bitkit.repositories.SparkClaimSpeed
import to.bitkit.repositories.SparkDepositClaim
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.savingsLimit
import to.bitkit.repositories.shownUnit
import to.bitkit.ui.screens.transfer.SparkFundingContract.Quote
import to.bitkit.ui.screens.transfer.SparkFundingContract.SideEffect
import to.bitkit.ui.screens.transfer.SparkFundingContract.UiState
import to.bitkit.ui.screens.wallets.send.HwSendRequest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.usecases.EarlierPaymentUseCase
import to.bitkit.usecases.EarlierTransfer
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.seconds

/**
 * Transfer to Spending through Spark: sends savings to the Spark deposit address at the speed the user picks, then
 * hands the deposit to [SparkRepo] to claim it Instant or Later.
 */
@HiltViewModel
class SparkFundingViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val walletRepo: WalletRepo,
    private val lightningRepo: LightningRepo,
    private val sparkRepo: SparkRepo,
    private val currencyRepo: CurrencyRepo,
    private val hwWalletRepo: HwWalletRepo,
    private val hwRetainedSendRepo: HwRetainedSendRepo,
    private val onchainReadiness: OnchainReadiness,
    private val earlierPayment: EarlierPaymentUseCase,
) : ViewModel() {
    companion object {
        private const val TAG = "SparkFundingViewModel"

        /** Share of the most Savings can send that the 25% button picks. */
        private const val QUARTER = 0.25

        /** Fast, so the deposit confirms soon whichever claim speed the user picks. */
        private val SPEED = TransactionSpeed.Fast

        /** How long the amount screen waits before it asks again for a maximum that got no quote. */
        private val MAX_RETRY_INTERVAL = 15.seconds
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<SideEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    private var maxJob: Job? = null
    private var quoteJob: Job? = null

    /** The earlier transfer the user chose to go on in spite of, by its txid. */
    private var acceptedEarlierTransfer: String? = null
    private var amountJob: Job? = null
    private var retainedFundingJob: Job? = null

    /** The kept funding this screen settles, held until the screen closes so its recovery never takes over. */
    private var ownedFundingAttemptId: String? = null

    /** The fee rates the shown quote was priced at, so the transfer pays exactly what the screen shows. */
    private var quotedFeeRates: FeeRates? = null

    /** The mining fee a refused fixed-amount funding needed, which this transfer's quotes show at least. */
    private var fixedFeeFloorSats: ULong? = null

    init {
        viewModelScope.launch {
            val maxSendable = walletRepo.balanceState.map { it.maxSendOnchainSats }
            // Nothing can be sent before savings are ready, whatever the balance says by then
            combine(maxSendable, onchainReadiness.state.map { it.canSend }, ::Pair).distinctUntilChanged()
                .collectLatest { refreshMax() }
        }
        viewModelScope.launch {
            combine(sparkRepo.depositClaims, sparkRepo.claimChoices) { claims, choices -> claims to choices }
                .collect { (claims, choices) ->
                    _uiState.update { state ->
                        val choice = state.txid?.let { choices[it] }
                        state.copy(
                            claim = state.txid?.let { claims[it] } ?: state.claim,
                            isFeeApproved = choice == SparkClaimChoice.Approved,
                            hasWaited = choice == SparkClaimChoice.Waited,
                        )
                    }
                }
        }
        viewModelScope.launch {
            // Spark drops a deposit from its list while claiming it, so a deposit once listed stays seen.
            var seenTxid: String? = null
            combine(_uiState.map { it.txid }, sparkRepo.state.map { it.deposits }) { txid, deposits ->
                if (txid != null && deposits.any { it.isListed && it.txid.equals(txid, ignoreCase = true) }) {
                    seenTxid = txid
                }
                txid != null && txid == seenTxid
            }.distinctUntilChanged().collect { isSeen -> _uiState.update { it.copy(isDepositSeen = isSeen) } }
        }
    }

    /**
     * Shows the progress of the deposit in [txid], as when the transfer banner opens it. A deposit no claim is followed
     * for, as after a relaunch, is added by Spark at 3 confirmations.
     */
    fun showDeposit(txid: String) {
        sparkRepo.followShownDeposit(txid)
        val choice = sparkRepo.claimChoices.value[txid]
        _uiState.update {
            it.copy(
                txid = txid,
                claim = sparkRepo.depositClaims.value[txid] ?: SparkDepositClaim.Later,
                isFeeApproved = choice == SparkClaimChoice.Approved,
                hasWaited = choice == SparkClaimChoice.Waited,
            )
        }
    }

    /** Sends from the hardware wallet [walletId] instead of Savings. */
    fun useHardwareWallet(walletId: String) {
        if (_uiState.value.hwWalletId == walletId) return
        fixedFeeFloorSats = null
        _uiState.update { it.copy(hwWalletId = walletId, isMaxLoading = true, txid = null, retainedRetrySats = null) }
        refreshMax()
    }

    /** Works out the most Savings can send to Spark after the network fee; shown as available and used by Max. */
    fun refreshMax() {
        maxJob?.cancel()
        maxJob = viewModelScope.launch {
            var retainedRetrySats: Long? = null
            var isMaxKnown = true
            val max = runSuspendCatching {
                val address = sparkRepo.depositAddress().getOrThrow()
                // Read before today's fee, so pricing today failing never hides the retry.
                retainedRetrySats = _uiState.value.hwWalletId
                    ?.let { retainedRetry(it, address)?.amountSats?.toLong() }
                val feeRates = lightningRepo.getFeeRates().getOrThrow()
                _uiState.value.hwWalletId?.let { walletId ->
                    return@runSuspendCatching hwWalletRepo.maxSpendableFunding(
                        walletId = walletId,
                        address = address,
                        satsPerVByte = feeRates.satsPerVByte(),
                    ).getOrThrow().toLong()
                }
                lightningRepo.quoteMaxSend(address = address, speed = SPEED, feeRates = feeRates, isTransfer = true)
                    .getOrThrow().recipientAmountSats.toLong()
            }.getOrElse {
                Logger.warn("Failed to estimate the most Spark funding can send", it, context = TAG)
                if (_uiState.value.hwWalletId != null || !onchainReadiness.state.value.canSend) {
                    0L
                } else {
                    // An entered amount needs no maximum: its own price decides
                    isMaxKnown = false
                    runSuspendCatching { spendableSats() }
                        .getOrElse { walletRepo.balanceState.value.maxSendOnchainSats }
                        .toLong()
                }
            }
            _uiState.update {
                it.copy(
                    maxSats = max,
                    isMaxKnown = isMaxKnown,
                    isMaxLoading = false,
                    retainedRetrySats = retainedRetrySats,
                )
            }
        }
    }

    /** Asks again for the maximum while it has no quote. Runs until cancelled, as when the amount screen leaves. */
    suspend fun retryUnknownMax() = _uiState.map { it.isMaxKnown }.distinctUntilChanged().collectLatest { isKnown ->
        while (!isKnown) {
            delay(MAX_RETRY_INTERVAL)
            refreshMax()
            maxJob?.join()
        }
    }

    fun onAmountChange(sats: Long) {
        val state = _uiState.value
        val isNewTransfer = sats != state.amountSats || state.isMaximum(sats) != state.isMax
        if (isNewTransfer) fixedFeeFloorSats = null
        _uiState.update {
            // A funding followed for the earlier amount never stands in for this one's.
            it.copy(
                amountSats = sats,
                isMax = it.isMaximum(sats),
                txid = it.txid.takeUnless { isNewTransfer },
            )
        }
    }

    fun quarterSats(): Long = _uiState.value.maxSats.let { max -> minOf((max * QUARTER).roundToLong(), max) }

    /** Savings that are not ready have nothing to move, and the amount screen says why. */
    fun onAmountAppear() {
        tellSavingsWait()
    }

    private fun tellSavingsWait(): Boolean {
        if (_uiState.value.hwWalletId != null) return false
        val wait = onchainReadiness.waitForUser()?.takeIf { it.isReason } ?: return false
        toast(title = R.string.wallet__error_sending_title, description = context.refusalText("", wait))
        return true
    }

    fun onMaxExceeded() {
        if (tellSavingsWait()) return
        toast(
            title = R.string.lightning__spending_amount__error_max__title,
            description = context.getString(R.string.lightning__spending_amount__error_max__description)
                .replace("{amount}", _uiState.value.inputCapSats.formatToModernDisplay()),
        )
    }

    /** Drops a pricing still running when the amount screen leaves, so its quote never opens confirm. */
    fun onAmountLeave() {
        amountJob?.cancel()
        _uiState.update { it.copy(isLoading = false) }
    }

    /** Prices the transfer and moves on to the confirm screen when Savings can cover it and Spark can add it. */
    fun onAmountContinue() {
        if (_uiState.value.isLoading) return
        // The maximum can have lost its quote since the amount was entered
        _uiState.update { it.copy(isLoading = true, isMax = it.isMax && it.isMaxKnown) }
        amountJob = viewModelScope.launch {
            val quote = quote().getOrElse {
                Logger.error("Failed to price Spark funding", it, context = TAG)
                toastQuoteError()
                _uiState.update { state -> state.copy(isLoading = false) }
                return@launch
            }
            _uiState.update { it.copy(isLoading = false) }
            when {
                !quote.isCovered -> toastSavingsRefused(
                    title = R.string.lightning__spending_amount__error_balance__title,
                    description = context.getString(R.string.lightning__spending_amount__error_balance__description),
                )

                quote.isBelowClaimFee -> toastBelowClaimFee(quote)

                else -> {
                    showQuote(quote)
                    _effects.emit(SideEffect.AmountReady)
                }
            }
        }
    }

    /** Names the smallest amount that passes, as an amount equal to the claim fee is refused. */
    private fun toastBelowClaimFee(quote: Quote) = toast(
        title = R.string.lightning__spending_amount__error_min__title,
        description = context.getString(R.string.lightning__spending_amount__error_min__description)
            .replace("{amount}", (quote.instantFeeSats + 1).formatToModernDisplay()),
    )

    /** Re-prices the confirm screen, so it never shows a stale quote. */
    fun onConfirmAppear() = requote()

    fun onSpeedChange(speed: SparkClaimSpeed) {
        if (_uiState.value.isSending) return
        _uiState.update { it.copy(speed = speed) }
        requote()
    }

    private fun requote() {
        quoteJob?.cancel()
        quoteJob = viewModelScope.launch {
            _uiState.update { it.copy(isQuoting = true) }
            quote()
                .onSuccess { showQuote(it) }
                .onFailure {
                    Logger.error("Failed to re-price Spark funding", it, context = TAG)
                    toastQuoteError()
                }
            _uiState.update { it.copy(isQuoting = false) }
        }
    }

    /** Prices again at swipe time, and asks for another swipe when the transfer got worse since it was shown. */
    fun onConfirm() {
        val shown = _uiState.value
        // A kept funding that completed while another screen showed missed its Sent, so it leaves now instead.
        if (shown.txid != null) {
            viewModelScope.launch { _effects.emit(SideEffect.Sent) }
            return
        }
        val shownQuote = shown.quote ?: return
        if (shown.isSending || shown.isQuoting) return
        quoteJob?.cancel()
        _uiState.update { it.copy(isSending = true) }
        viewModelScope.launch {
            val earlier = earlierPayment.earlierTransfer(isFromSavings = shown.hwWalletId == null)
            if (earlier != null && earlier.txid != acceptedEarlierTransfer) {
                Logger.info("Asking about an earlier transfer", context = TAG)
                _uiState.update { it.copy(isSending = false, earlierTransfer = earlier) }
                return@launch
            }
            val quote = quote().getOrElse {
                Logger.error("Failed to re-price Spark funding at swipe", it, context = TAG)
                toastQuoteError()
                _uiState.update { state -> state.copy(isSending = false) }
                return@launch
            }
            showQuote(quote)
            if (!quote.isCovered) {
                Logger.info("Refused transfer that savings no longer cover", context = TAG)
                toastSavingsRefused(
                    title = R.string.lightning__spending_amount__error_balance__title,
                    description = context.getString(R.string.lightning__spending_amount__error_balance__description),
                )
                _uiState.update { it.copy(isSending = false) }
                return@launch
            }
            if (quote.isBelowClaimFee) {
                Logger.info("Refused transfer that no longer covers its claim fee", context = TAG)
                toastBelowClaimFee(quote)
                _uiState.update { it.copy(isSending = false) }
                return@launch
            }
            val increase = quote.increaseOver(shownQuote, shown.speed)
            if (increase > 0) {
                // A max transfer sends what Savings can afford, so its amount moves with the fee rates and balance.
                if (shown.isMax && quote.amountSats != shownQuote.amountSats) {
                    Logger.info("Asking for another swipe, the max amount changed since shown", context = TAG)
                    toastMaxChanged(quote.toSpendingSats(shown.speed))
                } else {
                    Logger.info("Asking for another swipe, fees rose since shown", context = TAG)
                    toastFeesChanged(increase)
                }
                _uiState.update { it.copy(isSending = false) }
                return@launch
            }
            val walletId = shown.hwWalletId
            if (walletId == null) {
                // A max transfer can reach spending with a higher Instant claim fee than the one swiped, so the early
                // claim approves at most the fee shown, and asks first for more.
                send(quote.copy(instantFeeSats = minOf(quote.instantFeeSats, shownQuote.instantFeeSats)))
                return@launch
            }
            _uiState.update { it.copy(isSending = false) }
            _effects.emit(
                SideEffect.SignHw(
                    HwSendRequest(
                        walletId = walletId,
                        address = quote.address,
                        amountSats = quote.amountSats.toULong(),
                        satsPerVByte = quote.retainedFeeRate ?: quotedFeeRates?.satsPerVByte() ?: return@launch,
                        tags = emptyList(),
                        isTransfer = true,
                    )
                )
            )
        }
    }

    fun onTransferAnyway() {
        acceptedEarlierTransfer = _uiState.value.earlierTransfer?.txid ?: return
        _uiState.update { it.copy(earlierTransfer = null) }
        onConfirm()
    }

    fun onDismissEarlierTransfer() = _uiState.update { it.copy(earlierTransfer = null) }

    /** Hands the deposit the hardware wallet broadcast in [txid] to Spark, as [send] does for Savings. */
    fun onHwBroadcast(txid: String, amountSats: ULong) {
        val state = _uiState.value
        val quote = state.quote ?: return
        viewModelScope.launch {
            withContext(NonCancellable) {
                sparkRepo.onDepositBroadcast(txid, amountSats, walletId = state.hwWalletId)
                sparkRepo.followDepositClaim(txid, state.speed, quote.instantFeeSats.toULong())
            }
            Logger.info("Funded Spark from a hardware wallet with '$amountSats' sats", context = TAG)
            _uiState.update {
                it.copy(
                    txid = txid,
                    claim = sparkRepo.depositClaims.value[txid] ?: it.claim,
                    isFeeApproved = false,
                    hasWaited = false,
                )
            }
            _effects.emit(SideEffect.Sent)
        }
    }

    private suspend fun send(quote: Quote) {
        val state = _uiState.value
        runSuspendCatching {
            val outcome = lightningRepo.sendOnChain(
                address = quote.address,
                sats = quote.amountSats.toULong(),
                speed = SPEED,
                feeRates = quotedFeeRates,
                isTransfer = true,
                isMaxAmount = state.isMax,
                // Savings never pay more than the Total the user confirmed, so a higher fee asks for another swipe.
                approvedMiningFeeSats = quote.networkFeeSats?.toULong() ?: 0uL,
            ).getOrThrow()
            if (outcome !is OnchainSendOutcome.Accepted) {
                val name = outcome::class.simpleName
                Logger.warn("Spark funding was not accepted: '$name'", context = TAG)
                if (showRetainedFunding(quote, isThisSwipes = true)) return@runSuspendCatching
                error("Spark funding was not accepted: '$name'")
            }
            withContext(NonCancellable) {
                runSuspendCatching {
                    lightningRepo.completeAcceptedTransferFollowup(orderId = null, txid = outcome.txid)
                }.onFailure { Logger.warn("Failed to finish Spark funding locally", it, context = TAG) }
            }
            onFundingAccepted(outcome.txid, outcome.amountSats ?: quote.amountSats.toULong(), quote)
        }.onFailure {
            val changed = it.cause as? OnchainSendChangedError
            if (changed != null) {
                Logger.info("Asking for another swipe, the funding changed since approved", context = TAG)
                // A fixed amount's coin selection can need more fee than its quote,
                // so this transfer's quotes show at least that, and the next swipe approves it.
                if (!state.isMax) fixedFeeFloorSats = changed.preparedFeeSats
                quote().onSuccess { repriced ->
                    showQuote(repriced)
                    if (changed.newAmountSats != null) {
                        toastMaxChanged(repriced.toSpendingSats(state.speed))
                    } else {
                        toastFeesChanged(repriced.increaseOver(quote, state.speed))
                    }
                }.onFailure { toastQuoteError() }
                return@onFailure
            }
            Logger.error("Failed to fund Spark", it, context = TAG)
            // Its dispatch started but its outcome is unknown, so it may already be on the network.
            if (it is OnchainSendPendingError && showRetainedFunding(quote, isThisSwipes = true)) return@onFailure
            if (it is OnchainSendBlockedError && showRetainedFunding(quote, isThisSwipes = false)) return@onFailure
            toastSavingsRefused(
                title = R.string.lightning__close_error,
                description = context.getString(R.string.wallet__send_error_create_tx),
                error = it,
            )
        }
        _uiState.update { it.copy(isSending = false) }
    }

    /** With [ceilingSats] 0, as for a funding no swipe on this screen approved, an early claim asks first. */
    private suspend fun onFundingAccepted(
        txid: String,
        amountSats: ULong,
        quote: Quote,
        ceilingSats: ULong = quote.instantFeeSats.toULong(),
    ) {
        val speed = _uiState.value.speed
        withContext(NonCancellable) {
            sparkRepo.onDepositBroadcast(txid, amountSats)
            sparkRepo.followDepositClaim(txid, speed, ceilingSats)
        }
        Logger.info("Funded Spark with '$amountSats' sats", context = TAG)
        _uiState.update {
            it.copy(
                txid = txid,
                claim = sparkRepo.depositClaims.value[txid] ?: it.claim,
                isFeeApproved = false,
                hasWaited = false,
            )
        }
        _effects.emit(SideEffect.Sent)
    }

    // A signed funding that was not accepted is kept; Payment Pending shows it and retries it at a new fee. A swipe
    // refused for an earlier funding approved no claim fee for it: one this screen already follows keeps its own,
    // and one from before, as after a relaunch, asks before an early claim.
    private suspend fun showRetainedFunding(quote: Quote, isThisSwipes: Boolean): Boolean {
        val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
        if (attempt == null || !attempt.isTransfer || !attempt.blocksNextSend) return false
        when {
            isThisSwipes -> watchRetainedFunding(attempt, quote, quote.instantFeeSats.toULong())
            attempt.attemptId != ownedFundingAttemptId -> watchRetainedFunding(attempt, quote, ceilingSats = 0uL)
        }
        _effects.emit(SideEffect.FundingPending(attempt))
        return true
    }

    // Payment Pending can be dismissed, so the confirm screen leaves for Setting Up once the kept funding completes.
    private fun watchRetainedFunding(retained: OnchainSendAttempt, quote: Quote, ceilingSats: ULong) {
        retainedFundingJob?.cancel()
        ownedFundingAttemptId?.takeIf { it != retained.attemptId }
            ?.let { lightningRepo.followFundingOnScreen(it, isFollowed = false) }
        ownedFundingAttemptId = retained.attemptId
        lightningRepo.followFundingOnScreen(retained.attemptId, isFollowed = true)
        retainedFundingJob = viewModelScope.launch {
            val completed = lightningRepo.onchainSendAttemptUpdates
                .map { runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull() }
                .filterNotNull()
                .first {
                    it.attemptId == retained.attemptId && it.address == quote.address &&
                        it.hasPositiveEvidence && it.localFollowupComplete && it.txid != null
                }
            onFundingAccepted(requireNotNull(completed.txid), completed.paidSats, quote, ceilingSats)
        }
    }

    override fun onCleared() {
        ownedFundingAttemptId?.let { lightningRepo.followFundingOnScreen(it, isFollowed = false) }
    }

    fun onPayRepriced() {
        val txid = _uiState.value.txid ?: return
        sparkRepo.payRepricedClaim(txid)
    }

    fun onWait() {
        val txid = _uiState.value.txid ?: return
        sparkRepo.waitForMatureClaim(txid)
    }

    private suspend fun quote(): Result<Quote> = runSuspendCatching {
        val state = _uiState.value
        val address = sparkRepo.depositAddress().getOrThrow()
        state.hwWalletId?.let { return@runSuspendCatching hwQuote(it, address) }
        val feeRates = lightningRepo.getFeeRates().getOrThrow()
        val max = if (state.isMax) {
            lightningRepo.quoteMaxSend(address = address, speed = SPEED, feeRates = feeRates, isTransfer = true)
                .getOrThrow()
        } else {
            null
        }
        val networkFee = max?.feeSats ?: fixedNetworkFeeSats(state.amountSats.toULong(), address, feeRates)
        val amount = max?.recipientAmountSats ?: state.amountSats.toULong()
        val limit = max?.let { SavingsLimit(it.recipientAmountSats.safe() + it.feeSats.safe()) }
            ?: lightningRepo.savingsLimit(address, SPEED, feeRates)
        val instantFee = sparkRepo.estimateDepositClaimFeeSats(amount).getOrThrow()
        val laterFee = sparkRepo.estimateMatureClaimFeeSats().getOrThrow()
        quotedFeeRates = feeRates
        Quote(
            address = address,
            amountSats = amount.toLong(),
            networkFeeSats = networkFee?.toLong(),
            instantFeeSats = instantFee.toLong(),
            laterFeeSats = laterFee.toLong(),
            spendableSats = limit.spendableSats.toLong(),
            maxAmountSats = limit.maxAmountSats?.toLong(),
        )
    }

    /**
     * The fee of a fixed amount, null while it is not known: a guess could refuse an amount savings can pay. The swipe
     * then approves no fee, so the prepared one is shown for the next swipe.
     */
    private suspend fun fixedNetworkFeeSats(amountSats: ULong, address: String, feeRates: FeeRates): ULong? {
        val fee = lightningRepo.calculateTotalFee(
            amountSats = amountSats,
            address = address,
            speed = SPEED,
            feeRates = feeRates,
            allowFallback = false,
        ).getOrElse {
            if (it is CancellationException) throw it
            Logger.warn("Failed to price the network fee of Spark funding", it, context = TAG)
            null
        }
        return listOfNotNull(fee, fixedFeeFloorSats).maxOrNull()
    }

    private suspend fun hwQuote(walletId: String, address: String): Quote {
        val amount = _uiState.value.amountSats.toULong()
        retainedRetry(walletId, address)?.takeIf { it.amountSats == amount }?.let { return retainedRetryQuote(it) }
        val feeRates = lightningRepo.getFeeRates().getOrThrow()
        val satsPerVByte = feeRates.satsPerVByte()
        val max = hwWalletRepo.maxSpendableFunding(walletId, address, satsPerVByte).getOrThrow()
        val networkFee = hwWalletRepo.estimateFundingMiningFee(walletId, address, amount, satsPerVByte).getOrThrow()
        val instantFee = sparkRepo.estimateDepositClaimFeeSats(amount).getOrThrow()
        val laterFee = sparkRepo.estimateMatureClaimFeeSats().getOrThrow()
        quotedFeeRates = feeRates
        return Quote(
            address = address,
            amountSats = amount.toLong(),
            networkFeeSats = networkFee.toLong(),
            instantFeeSats = instantFee.toLong(),
            laterFeeSats = laterFee.toLong(),
            // Max is what the device can send once its own fee is paid, so it covers any amount up to it.
            spendableSats = (max.safe() + networkFee.safe()).toLong(),
        )
    }

    /**
     * A Retry sends the retained bytes again, at the fee they were signed with. They were fundable then, so today's fee
     * and maximum don't price them, and a fee rise can't take the Retry away. The claim is priced today, as it is new.
     */
    private suspend fun retainedRetryQuote(retained: HwRetainedSend): Quote {
        val instantFee = sparkRepo.estimateDepositClaimFeeSats(retained.amountSats).getOrThrow()
        val laterFee = sparkRepo.estimateMatureClaimFeeSats().getOrThrow()
        return Quote(
            address = retained.address,
            amountSats = retained.amountSats.toLong(),
            networkFeeSats = retained.miningFeeSats.toLong(),
            instantFeeSats = instantFee.toLong(),
            laterFeeSats = laterFee.toLong(),
            // The signed inputs pay for it, whatever the wallet could fund today.
            spendableSats = (retained.amountSats.safe() + retained.miningFeeSats.safe()).toLong(),
            retainedFeeRate = retained.feeRate,
        )
    }

    /** The wallet's retained send that a transfer to [address] may send again, or null when it signs anew. */
    private suspend fun retainedRetry(walletId: String, address: String): HwRetainedSend? =
        hwRetainedSendRepo.record(walletId).getOrElse {
            // Signing reads it again and warns before any device contact, so a failed read only loses the exemption.
            Logger.warn("Failed to read retained hardware send for '$walletId'", it, context = TAG)
            null
        }?.takeIf { it.offersRetryTo(address) }

    private fun FeeRates.satsPerVByte(): ULong = getSatsPerVByteFor(SPEED).toULong()

    private fun showQuote(quote: Quote) {
        _uiState.update { it.copy(quote = quote, amountSats = quote.amountSats) }
    }

    private suspend fun spendableSats(): ULong =
        lightningRepo.getOnchainBalance().getOrThrow().spendableSats

    private fun toastFeesChanged(increaseSats: Long) = toast(
        title = R.string.lightning__spending_confirm__fees_changed_title,
        description = context.getString(R.string.lightning__spending_confirm__fees_changed_network)
            .replace("{amount}", formatPrimaryAmount(increaseSats)),
        type = Toast.ToastType.INFO,
    )

    private fun toastMaxChanged(toSpendingSats: Long) = toast(
        title = R.string.lightning__spending_confirm__max_changed_title,
        description = context.getString(R.string.lightning__spending_confirm__max_changed)
            .replace("{amount}", formatPrimaryAmount(toSpendingSats)),
        type = Toast.ToastType.INFO,
    )

    private fun toastQuoteError() = toastSavingsRefused(
        title = R.string.lightning__spending_confirm__quote_error_title,
        description = context.getString(R.string.lightning__spending_confirm__quote_error_text),
    )

    /** Adds what savings that are not ready wait for. A hardware wallet does not wait for them. */
    private fun toastSavingsRefused(title: Int, description: String, error: Throwable? = null) {
        val wait = if (_uiState.value.hwWalletId == null) onchainReadiness.waitForUser(error) else null
        toast(
            title = if (wait?.isReason == true) R.string.wallet__error_sending_title else title,
            description = context.refusalText(description, wait),
        )
    }

    private fun toast(title: Int, description: String, type: Toast.ToastType = Toast.ToastType.WARNING) {
        viewModelScope.launch {
            ToastEventBus.send(
                type = type,
                title = context.getString(title),
                description = description,
                visibilityTime = Toast.VISIBILITY_TIME_SHORT,
            )
        }
    }

    private fun formatPrimaryAmount(sats: Long): String {
        val state = currencyRepo.currencyState.value
        // Like the fee grid, bitcoin while fiat has no usable rate, so a change never reads as zero.
        if (state.shownUnit == PrimaryDisplay.FIAT) {
            currencyRepo.convertSatsToFiat(sats).getOrNull()?.let { return it.formattedWithSymbol() }
        }
        return "$BITCOIN_SYMBOL ${sats.formatMoney(state.displayUnit)}"
    }
}

interface SparkFundingContract {
    @Immutable
    data class UiState(
        /** The hardware wallet the transfer sends from, or null for Savings. */
        val hwWalletId: String? = null,
        val isLoading: Boolean = false,
        val isMaxLoading: Boolean = true,
        /** The maximum, or all that savings can spend while [isMaxKnown] is false. */
        val maxSats: Long = 0,
        val isMaxKnown: Boolean = true,
        val amountSats: Long = 0,
        val isMax: Boolean = false,
        val speed: SparkClaimSpeed = SparkClaimSpeed.Instant,
        val quote: Quote? = null,
        val isQuoting: Boolean = false,
        val isSending: Boolean = false,
        val txid: String? = null,
        val claim: SparkDepositClaim = SparkDepositClaim.Looking,
        /** Whether Spark lists the deposit in [txid]. */
        val isDepositSeen: Boolean = false,
        /** Whether the user approved the changed fast transfer fee of the deposit in [txid]. */
        val isFeeApproved: Boolean = false,
        /** Whether the user chose Wait over the changed fast transfer fee of the deposit in [txid]. */
        val hasWaited: Boolean = false,
        /** The amount of the hardware wallet's retained transfer that a Retry would send again, or null. */
        val retainedRetrySats: Long? = null,
        /** The earlier transfer that waits for the user's answer before this one is sent. */
        val earlierTransfer: EarlierTransfer? = null,
    ) {
        /** The most the number pad takes: today's maximum, or a retained amount above it, fundable when signed. */
        val inputCapSats: Long get() = maxOf(maxSats, retainedRetrySats ?: 0L)

        fun isMaximum(sats: Long): Boolean = isMaxKnown && sats > 0 && sats == maxSats

        /** Whether Continue takes [sats]: up to today's maximum, or exactly the retained amount a Retry sends again. */
        fun acceptsAmount(sats: Long): Boolean = sats > 0 && (sats <= maxSats || sats == retainedRetrySats)
    }

    /** What the transfer costs, priced together so the confirm screen's tiles always agree. */
    @Immutable
    data class Quote(
        val address: String,
        val amountSats: Long,
        /** Null while it is not known. A swipe then approves none, and the prepared fee is shown for the next one. */
        val networkFeeSats: Long?,
        /** The most an Instant claim may cost: the ceiling the user accepts. */
        val instantFeeSats: Long,
        /** What the claim at 3 confirmations costs at the current half-hour fee rate. */
        val laterFeeSats: Long,
        val spendableSats: Long,
        /** The most savings can send to this address, or null while it is not known. */
        val maxAmountSats: Long? = null,
        /** The fee rate of the retained bytes a Retry sends again, or null for a transfer signed anew. */
        val retainedFeeRate: ULong? = null,
    ) {
        val isRetainedRetry: Boolean get() = retainedFeeRate != null

        /** Null while the network fee is not known. */
        val totalSats: Long? get() = networkFeeSats?.let { amountSats + it }

        private val leastTotalSats: Long get() = totalSats ?: amountSats

        /**
         * Whether the transfer stays below the claim minimum. A Retry passed that check when it was signed, and sending
         * its bytes again changes nothing on chain, so today's claim fee doesn't hold it up.
         */
        val isBelowClaimFee: Boolean get() = !isRetainedRetry && amountSats <= instantFeeSats

        /** How much more this asks than [approved]: the larger rise in the total or fall in what reaches spending. */
        fun increaseOver(approved: Quote, speed: SparkClaimSpeed): Long =
            maxOf(leastTotalSats - approved.leastTotalSats, approved.toSpendingSats(speed) - toSpendingSats(speed))

        /** Whether Savings can pay the amount and its network fee, or the amount alone while the fee is not known. */
        val isCovered: Boolean
            get() = leastTotalSats <= spendableSats && (maxAmountSats == null || amountSats <= maxAmountSats)

        fun claimFeeSats(speed: SparkClaimSpeed): Long = when (speed) {
            SparkClaimSpeed.Instant -> instantFeeSats
            SparkClaimSpeed.Later -> laterFeeSats
        }

        fun toSpendingSats(speed: SparkClaimSpeed): Long = (amountSats - claimFeeSats(speed)).coerceAtLeast(0)
    }

    sealed interface SideEffect {
        data object AmountReady : SideEffect
        data object Sent : SideEffect

        /** The funding transaction is signed but not accepted; its recovery opens on Payment Pending. */
        data class FundingPending(val attempt: OnchainSendAttempt) : SideEffect

        /** Priced and checked; the hardware wallet signs [request] next. */
        data class SignHw(val request: HwSendRequest) : SideEffect
    }
}
