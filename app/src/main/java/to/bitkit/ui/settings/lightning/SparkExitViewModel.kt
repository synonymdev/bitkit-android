package to.bitkit.ui.settings.lightning

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.env.Env
import to.bitkit.models.FeeRate
import to.bitkit.models.Toast
import to.bitkit.models.safe
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.refusalText
import to.bitkit.onchain.waitForUser
import to.bitkit.repositories.OnchainSendChangedError
import to.bitkit.repositories.SavingsLimit
import to.bitkit.repositories.SparkExitBackgroundLimits
import to.bitkit.repositories.SparkExitCancel
import to.bitkit.repositories.SparkExitCancelUnreadable
import to.bitkit.repositories.SparkExitFeeBumpLeavesBehind
import to.bitkit.repositories.SparkExitFeeBumpOption
import to.bitkit.repositories.SparkExitFundingKey
import to.bitkit.repositories.SparkExitFundingState
import to.bitkit.repositories.SparkExitMath
import to.bitkit.repositories.SparkExitNetworkFees
import to.bitkit.repositories.SparkExitPrestartFunding
import to.bitkit.repositories.SparkExitQuote
import to.bitkit.repositories.SparkExitRecord
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkExitReturned
import to.bitkit.repositories.SparkExitSavingsRetry
import to.bitkit.repositories.SparkExitStartCancelled
import to.bitkit.repositories.SparkExitState
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.surfacedRejection
import to.bitkit.ui.shared.toast.ToastEventBus
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

/** Drives the emergency exit screens, from the quote to the progress of a running exit. */
@HiltViewModel
class SparkExitViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sparkExitRepo: SparkExitRepo,
    private val sparkRepo: SparkRepo,
    private val onchainReadiness: OnchainReadiness,
) : ViewModel() {
    companion object {
        /** How often the funding screen looks at the funding address while the user pays from another wallet. */
        private val FUNDING_POLL_INTERVAL = 15.seconds

        /** How often progress prices a refused savings payment again after a failed price, as before the node runs. */
        private val SAVINGS_RETRY_PRICE_INTERVAL = 15.seconds
    }

    /** Spark reads the node's chain, so savings can pay a higher fee's extra funding. */
    internal var sharesNodeChain: () -> Boolean = { Env.sparkSharesNodeChain }

    private val _uiState = MutableStateFlow(SparkExitUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<SparkExitEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    private var fundingWatch: Job? = null
    private var savingsRetryPricing: Job? = null

    /** Progress screens open, counted so a closing one never stops the pricing of one opened since. */
    private var savingsRetryScreens = 0

    /** The savings fee a higher-fee payment was refused for, by rate: the next confirm approves at least that. */
    private val feeBumpFeeFloors = mutableMapOf<ULong, ULong>()

    /** The savings fee a start's funding was refused for: the next funding prices and approves at least that. */
    private var savingsFeeFloorSats: ULong? = null

    init {
        viewModelScope.launch {
            // Spark's live balance, for what a stopped exit leaves on Spark after a relaunch too.
            combine(sparkExitRepo.state, sparkRepo.state) { exit, spark -> exit to spark.balanceSats }
                .collect { (exit, balanceSats) -> showExit(exit, balanceSats) }
        }
    }

    private fun showExit(exit: SparkExitState, balanceSats: ULong) {
        _uiState.update {
            it.copy(
                // A start no screen showed is forgotten once its exit ended, a cancel too: the next exit starts anew.
                isStarted = it.isStarted && exit.isExiting,
                record = exit.record,
                tipHeight = exit.tipHeight,
                fundingSeenSats = exit.fundingSeenSats,
                fundingSeenCount = exit.fundingSeenCount,
                fundingFeeRate = exit.pending?.feeRate,
                fundingState = exit.fundingState,
                fundingAddress = exit.fundingAddress,
                canCancel = sparkExitRepo.canCancel,
                isSavingsPaymentRefused = exit.isSavingsPaymentRefused,
                isSavingsSendUnresolved = exit.isSavingsSendUnresolved,
                staysOnSparkSats = SparkExitMath.staysOnSparkSats(balanceSats, exit.record),
                isSettling = exit.isSettling,
                networkFees = exit.networkFees,
                returned = exit.record?.let(::returned),
                fundingPath = exit.record?.let { record ->
                    SparkExitFundingKey.path(record.fundingIndex.toInt(), Env.network)
                },
            )
        }
    }

    private fun returned(record: SparkExitRecord): SparkExitReturned? {
        if (record.phase != SparkExitRecord.Phase.Done) return null
        return SparkExitMath.returned(record)?.takeIf { it.spendingSats > 0uL }
    }

    fun loadQuote() {
        viewModelScope.launch {
            // A new quote starts the funding choice over.
            stopWatchingFundingAddress()
            _uiState.update {
                it.copy(isQuoting = true, hasQuoteError = false, fundFromSavings = false, showsFundingAddress = false)
            }
            sparkExitRepo.loadQuote()
                .onSuccess { quote -> _uiState.update { it.copy(quote = quote, isQuoting = false) } }
                .onFailure { _uiState.update { it.copy(quote = null, isQuoting = false, hasQuoteError = true) } }
        }
    }

    fun loadSavingsFunding() {
        viewModelScope.launch {
            _uiState.update { it.copy(savingsFeeSats = null, hasSavingsFeeFailed = false) }
            sparkExitRepo.savingsFundingFee(savingsFeeFloorSats)
                .onSuccess { funding ->
                    _uiState.update { it.copy(savingsFeeSats = funding.feeSats, canFundFromSavings = funding.canPay) }
                }
                .onFailure { _uiState.update { it.copy(hasSavingsFeeFailed = true, canFundFromSavings = false) } }
        }
    }

    /**
     * Entering the funding step offers both choices again, unless the funding address already received a payment:
     * then it keeps showing the address and what reached it.
     */
    fun onFundingShown() {
        stopWatchingFundingAddress()
        _uiState.update {
            it.copy(fundFromSavings = false, showsFundingAddress = false, isReadingFundingAddress = true)
        }
        viewModelScope.launch {
            val seen = sparkExitRepo.refreshFundingAddress().getOrNull()
            _uiState.update {
                it.copy(showsFundingAddress = seen != null && seen > 0uL, isReadingFundingAddress = false)
            }
        }
    }

    fun onFundFromSavings() {
        _uiState.update { it.copy(fundFromSavings = true) }
    }

    /** Another wallet pays: Pay to confirm watches the funding address from here on. */
    fun onPayExternally() {
        _uiState.update { it.copy(fundFromSavings = false, showsFundingAddress = true) }
    }

    /** Pay to confirm watches the funding address while it shows, and starts the exit once a read finds it covered. */
    fun watchFundingAddress() {
        if (fundingWatch?.isActive == true) return
        fundingWatch = viewModelScope.launch {
            while (isActive) {
                sparkExitRepo.refreshFundingAddress().onSuccess {
                    _uiState.update { it.copy(hasPayReadFunding = true) }
                }
                delay(FUNDING_POLL_INTERVAL)
            }
        }
    }

    fun stopWatchingFundingAddress() {
        fundingWatch?.cancel()
        fundingWatch = null
        _uiState.update { it.copy(hasPayReadFunding = false, hasPayAutoStarted = false) }
    }

    /** Starts the exit once Pay to confirm finds its funding covered; a failed start waits for a tap on Try again. */
    fun startOnPayment() {
        if (!_uiState.value.canAutoStartFunding) return
        _uiState.update { it.copy(hasPayAutoStarted = true) }
        start()
    }

    /** Starts again from Pay to confirm's Try again, after a start that failed. */
    fun startFromPay() {
        _uiState.update { it.copy(hasPayAutoStarted = true) }
        start()
    }

    fun start() {
        if (_uiState.value.isStarting) return
        viewModelScope.launch {
            _uiState.update { it.copy(isStarting = true) }
            sparkExitRepo.start(_uiState.value.fundFromSavings)
                .onSuccess {
                    savingsFeeFloorSats = null
                    // A cancel during the start removed its record: nothing started for progress to show.
                    if (sparkExitRepo.state.value.isExiting) _uiState.update { it.copy(isStarted = true) }
                }
                .onFailure {
                    // Savings never pays more than the fee confirmed: the next funding asks for the refused one.
                    val changed = it.cause as? OnchainSendChangedError
                    if (changed != null) {
                        changed.preparedFeeSats?.let { fee -> savingsFeeFloorSats = fee }
                        ToastEventBus.send(
                            type = Toast.ToastType.INFO,
                            title = context.getString(R.string.lightning__spending_confirm__fees_changed_title),
                        )
                    } else if (it !is SparkExitStartCancelled) {
                        // A cancel during the start already said so on progress.
                        toastRefusedPayment(it)
                    }
                    // The exit started but paying its fee funding failed: progress shows where to fund it.
                    if (sparkExitRepo.state.value.isExiting) _uiState.update { state -> state.copy(isStarted = true) }
                }
            _uiState.update { it.copy(isStarting = false) }
        }
    }

    fun onStartShown() {
        _uiState.update { it.copy(isStarted = false) }
    }

    /** Prices the higher rates the running exit can move to, selecting the fastest. */
    fun loadFeeBump() {
        viewModelScope.launch {
            _uiState.update { it.copy(feeBump = SparkExitFeeBumpUiState(isLoading = true)) }
            val savings = sparkExitRepo.savingsLimit().getOrNull()
            sparkExitRepo.feeBumpOptions()
                .onSuccess { priced ->
                    val options = priced.map { it.withFeeFloor(feeBumpFeeFloors[it.rateSatPerVbyte]) }
                    val bump = SparkExitFeeBumpUiState(
                        options = options.toImmutableList(),
                        savings = savings,
                        sharesNodeChain = sharesNodeChain(),
                    )
                    // The fastest rate savings can pay for, or none when it covers no rate.
                    val selected = options.firstOrNull(bump::canPay)?.speed
                    _uiState.update { it.copy(feeBump = bump.copy(selected = selected)) }
                }
                .onFailure { error ->
                    val bump = if (error is SparkExitFeeBumpLeavesBehind) {
                        SparkExitFeeBumpUiState(isLeavingLeaves = true)
                    } else {
                        SparkExitFeeBumpUiState(hasError = true)
                    }
                    _uiState.update { it.copy(feeBump = bump) }
                }
        }
    }

    fun selectFeeBump(speed: FeeRate) {
        _uiState.update { it.copy(feeBump = it.feeBump.copy(selected = speed)) }
    }

    fun payHigherFee() {
        val option = _uiState.value.feeBump.selectedOption ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(feeBump = it.feeBump.copy(isPaying = true)) }
            sparkExitRepo.payHigherFee(option)
                .onSuccess { _effects.emit(SparkExitEffect.FeeBumped) }
                .onFailure {
                    // Savings never pays more than the fee confirmed: the rates are priced again for another confirm.
                    val changed = it.cause as? OnchainSendChangedError
                    if (changed != null) {
                        // Coin selection can need more fee than the estimate: the next confirm approves what it asked.
                        changed.preparedFeeSats?.let { fee -> feeBumpFeeFloors[option.rateSatPerVbyte] = fee }
                        ToastEventBus.send(
                            type = Toast.ToastType.INFO,
                            title = context.getString(R.string.lightning__spending_confirm__fees_changed_title),
                        )
                        _uiState.update { state -> state.copy(feeBump = state.feeBump.copy(isPaying = false)) }
                        loadFeeBump()
                        return@launch
                    }
                    toastRefusedPayment(it)
                }
            _uiState.update { it.copy(feeBump = it.feeBump.copy(isPaying = false)) }
        }
    }

    /** Progress showed the result of an ended exit, so a later Emergency exit can start a new one. */
    fun onResultShown() {
        viewModelScope.launch { sparkExitRepo.markResultSeen() }
    }

    /** Reloads the exit; only a user's pull shows the refresh indicator. */
    fun refresh(showIndicator: Boolean = true) {
        viewModelScope.launch {
            if (showIndicator) _uiState.update { it.copy(isRefreshing = true) }
            sparkExitRepo.load()
            sparkExitRepo.tick()
            _uiState.update { it.copy(isRefreshing = false, canCancel = sparkExitRepo.canCancel) }
            loadSavingsRetry()
        }
    }

    /**
     * Prices the start's savings payment that was refused before it went out for a higher fee, which progress offers
     * at the new fee; none when the start had no such refusal.
     */
    fun loadSavingsRetry() {
        if (savingsRetryScreens == 0) return
        val hasRefusal = _uiState.value.record?.savingsRefusal != null
        // Only the latest price shows; one below a fee refused since is never offered (savingsRetryOffer).
        savingsRetryPricing?.cancel()
        if (!hasRefusal) return _uiState.update { it.copy(savingsRetry = null) }
        savingsRetryPricing = viewModelScope.launch {
            // Priced again until it succeeds, while progress can still offer it.
            // A failed price keeps the last one, which is never offered below a fee refused since.
            while (isActive) {
                val retry = sparkExitRepo.priceSavingsRefusal().getOrNull()
                if (retry != null) return@launch _uiState.update { it.copy(savingsRetry = retry) }
                if (!_uiState.value.isSavingsRetryDue) return@launch
                delay(SAVINGS_RETRY_PRICE_INTERVAL)
            }
        }
    }

    /** Progress opened: its refused savings payment is priced from here on. */
    fun startSavingsRetryPricing() {
        savingsRetryScreens++
    }

    /** Progress closed: its refused savings payment is no longer priced, also by a refresh still running. */
    fun stopSavingsRetryPricing() {
        savingsRetryScreens = (savingsRetryScreens - 1).coerceAtLeast(0)
        if (savingsRetryScreens > 0) return
        savingsRetryPricing?.cancel()
        savingsRetryPricing = null
    }

    /**
     * Pays the refused savings payment again: one a node refused over the inputs it already spends, and one refused
     * before it went out at [shown], the new fee on screen when tapped.
     */
    fun retrySavingsPayment(shown: SparkExitSavingsRetry?) {
        val state = _uiState.value
        if (state.isRetryingSavingsPayment || !state.offersSavingsRetry) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRetryingSavingsPayment = true) }
            // Never a price published after the tap: one below a fee refused since is refused before it goes out.
            val retry = shown
            if (state.isSavingsPaymentRefused || retry == null) {
                sparkExitRepo.retrySavingsPayment().onFailure { toastRefusedPayment(it) }
            } else {
                sparkExitRepo.paySavingsRefusal(retry).onFailure {
                    // Savings never pays more than the fee shown: progress shows the higher one to confirm.
                    if (it.cause is OnchainSendChangedError) {
                        ToastEventBus.send(
                            type = Toast.ToastType.INFO,
                            title = context.getString(R.string.lightning__spending_confirm__fees_changed_title),
                        )
                    } else {
                        toastRefusedPayment(it)
                    }
                }
                loadSavingsRetry()
            }
            _uiState.update { it.copy(isRetryingSavingsPayment = false) }
        }
    }

    /** Says so when savings were not ready to pay. The start and a higher fee can fail for other reasons too. */
    private suspend fun toastRefusedPayment(error: Throwable) {
        val wait = onchainReadiness.waitForUser(error)
        if (wait?.isReason != true) return ToastEventBus.send(error)
        ToastEventBus.send(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.wallet__error_sending_title),
            description = context.refusalText("", wait),
        )
    }

    fun refreshBackgroundLimits() {
        _uiState.update { it.copy(backgroundLimits = sparkExitRepo.backgroundLimits()) }
    }

    fun cancel() {
        viewModelScope.launch {
            sparkExitRepo.cancel()
                // Funding that reached the address keeps the exit on screen while it is sent back to savings.
                .onSuccess { if (it == SparkExitCancel.Cancelled) _effects.emit(SparkExitEffect.Cancelled) }
                .onFailure {
                    if (it !is SparkExitCancelUnreadable) return@onFailure ToastEventBus.send(it)
                    ToastEventBus.send(
                        Toast.ToastType.ERROR,
                        context.getString(R.string.lightning__spark_exit__cancel_failed)
                    )
                }
        }
    }
}

sealed interface SparkExitEffect {
    data object Cancelled : SparkExitEffect
    data object FeeBumped : SparkExitEffect
}

@Stable
data class SparkExitUiState(
    val quote: SparkExitQuote? = null,
    val isQuoting: Boolean = false,
    val hasQuoteError: Boolean = false,
    val savingsFeeSats: ULong? = null,
    val hasSavingsFeeFailed: Boolean = false,
    val canFundFromSavings: Boolean = false,
    val fundFromSavings: Boolean = false,
    val showsFundingAddress: Boolean = false,
    /** The funding step reads its address once on entry: a payment found there means another wallet pays. */
    val isReadingFundingAddress: Boolean = false,
    val isStarting: Boolean = false,
    /** The exit started: whichever exit screen shows, also one the user went back to meanwhile, opens its progress. */
    val isStarted: Boolean = false,
    val isRefreshing: Boolean = false,
    val record: SparkExitRecord? = null,
    val tipHeight: UInt? = null,
    val fundingSeenSats: ULong = 0uL,
    val fundingSeenCount: Int = 0,
    /** Pay to confirm read the funding address this visit, so what it holds is current. */
    val hasPayReadFunding: Boolean = false,
    /** Pay to confirm started the exit on its own this visit, so a failed start waits for a tap. */
    val hasPayAutoStarted: Boolean = false,
    /** The quote's fee rate, which prices each extra payment to the funding address. */
    val fundingFeeRate: ULong? = null,
    /** What progress shows while the exit needs fee funding. */
    val fundingState: SparkExitFundingState? = null,
    val fundingAddress: String? = null,
    val canCancel: Boolean = false,
    /** A node refused the savings payment of the fee funding: progress says so and offers to pay again. */
    val isSavingsPaymentRefused: Boolean = false,
    val isRetryingSavingsPayment: Boolean = false,
    /** A savings send to the funding address went out and is not known accepted or refused yet. */
    val isSavingsSendUnresolved: Boolean = false,
    /** The start's savings payment, refused before it went out for a higher fee, priced again for progress. */
    val savingsRetry: SparkExitSavingsRetry? = null,
    val backgroundLimits: SparkExitBackgroundLimits = SparkExitBackgroundLimits(),
    /** Spark's balance beyond the exit's leaves in any phase: what a stopped exit leaves on Spark. */
    val staysOnSparkSats: ULong? = null,
    /** The quote waits for Spark to finish moving leaves first. */
    val isSettling: Boolean = false,
    /**
     * What a finished exit returned to savings, as spending balance and unspent emergency fees; null when no spending
     * balance came back, as the note names it first.
     */
    val returned: SparkExitReturned? = null,
    /** The derivation path of the exit's funding key, where a leftover that could not be sent stays. */
    val fundingPath: String? = null,
    /** What the network asks now, for the fee bump and its hint. */
    val networkFees: SparkExitNetworkFees? = null,
    val feeBump: SparkExitFeeBumpUiState = SparkExitFeeBumpUiState(),
) {
    /** What savings pays to the funding address: the funding less what another wallet already sent there. */
    val savingsFundingSats: ULong
        get() = SparkExitMath.savingsFundingSats(fundingSats, fundingSeenCount, fundingSeenSats, fundingFeeRate ?: 0uL)

    /** What would leave savings to pay the fee funding: the funding and the fee of the payment that sends it. */
    val savingsCostSats: ULong?
        get() {
            val fundingSats = savingsFundingSats.takeIf { it > 0uL } ?: return null
            val feeSats = savingsFeeSats ?: return null
            return fundingSats.safe() + feeSats.safe()
        }

    /** What leaves savings once the user goes on with savings paying the fee funding. */
    val savingsTotalSats: ULong? get() = savingsCostSats.takeIf { fundFromSavings }

    /** The fees screen waits to know who pays: the address read on entry, then savings' price. */
    val isLoadingFees: Boolean get() = isReadingFundingAddress || (isPricingSavings && !showsFundingAddress)

    /** Savings is still being priced for the fee funding. */
    val isPricingSavings: Boolean get() = savingsFeeSats == null && !hasSavingsFeeFailed

    /**
     * Another wallet pays the emergency fees: once a payment reached the funding address, or when savings cannot
     * cover them.
     */
    val paysExternally: Boolean get() = showsFundingAddress || (!isPricingSavings && !canFundFromSavings)

    /**
     * The start's savings payment progress offers at its new fee, while the exit still waits for it and savings can
     * cover it.
     */
    val savingsRetryOffer: SparkExitSavingsRetry?
        get() {
            val refusal = savingsRefusal ?: return null
            return savingsRetry?.takeIf { it.canPay && it.sats == refusal.sats && it.feeSats >= refusal.feeSats }
        }

    /** The start's refused savings payment progress can still offer, priced or not. */
    val isSavingsRetryDue: Boolean get() = savingsRefusal != null

    private val savingsRefusal: SparkExitRecord.SavingsRefusal?
        get() {
            val record = record ?: return null
            val hasSavingsSend = isSavingsSendUnresolved || isSavingsPaymentRefused
            return SparkExitMath.savingsRefusal(record, fundingState, hasSavingsSend, fundingSeenSats)
        }

    /** Progress says the savings payment didn't go through and offers to pay it again. */
    val offersSavingsRetry: Boolean
        // Never once funding reached the address: paying again would send nothing.
        get() = (isSavingsPaymentRefused && fundingSeenSats == 0uL) || savingsRetryOffer != null

    /**
     * The exit waits for its own savings payment, which the send journal has not seen accepted yet: it may still land,
     * so progress says to wait for it before paying from another wallet.
     */
    val isSavingsSendLanding: Boolean
        get() = record?.isAwaitingOwnPayment == true && isSavingsSendUnresolved && !isSavingsPaymentRefused &&
            progressFunding == SparkExitFundingState.Paid

    /** Progress offers Pay a higher fee. */
    val canPayHigherFee: Boolean get() = record?.canPayHigherFee(tipHeight, networkFees) == true

    /** Progress hints that the network asks more than the exit pays, while it does not show the fee as too low. */
    val showsFeeRose: Boolean
        get() = canPayHigherFee && lowFeeRate == null && record?.isBelowNetwork(networkFees) == true

    val fundingSats: ULong get() = quote?.fundingSats ?: 0uL

    /** What the funding address holds against the quote before the exit starts. */
    val prestartFunding: SparkExitPrestartFunding
        get() = SparkExitMath.prestartFunding(fundingSats, fundingSeenCount, fundingSeenSats, fundingFeeRate ?: 0uL)

    /**
     * Continue after funding from another wallet: once the funding address holds what the quote asks for, plus the
     * input fee of each payment beyond the first.
     */
    val canContinueFunding: Boolean get() = prestartFunding.isCovered

    /** Pay to confirm finds the funding covered: the exit starts on its own, once a visit. */
    val canAutoStartFunding: Boolean
        get() = canContinueFunding && !isStarting && !hasPayAutoStarted && hasPayReadFunding

    /** Pay to confirm offers Try again: its start this visit failed. */
    val canTapStartFunding: Boolean get() = canContinueFunding && !isStarting && hasPayAutoStarted

    /** Why the quote cannot continue, or null when it can. */
    val quoteBlock: SparkExitQuoteBlock?
        get() {
            if (hasQuoteError) return SparkExitQuoteBlock.Error
            val quote = quote ?: return null
            if (quote.prepared.leaves.isEmpty()) return SparkExitQuoteBlock.Nothing
            if (!quote.isWorthExiting) return SparkExitQuoteBlock.Uneconomic
            return null
        }

    val rejection: String? get() = record?.surfacedRejection

    /** The exit's fee rate, while a step the network accepted does not confirm for longer than that rate needs. */
    val lowFeeRate: ULong?
        get() {
            // Not while a higher fee is paid and the exit waits to rebuild at it.
            val running = record?.takeIf { it.phase == SparkExitRecord.Phase.Running && !it.isRebuilding }
                ?: return null
            return running.feeRateSatPerVbyte.takeIf { running.underpricedStep(tipHeight) != null }
        }

    /**
     * The fee funding progress shows, asking for the whole shortfall, at least the funding output's dust, until the
     * funding address was read.
     */
    val progressFunding: SparkExitFundingState?
        get() {
            val current = record ?: return null
            val shortfall = current.fundingShortfallSats ?: return null
            // Before the first read, a payment the record keeps still holds the ask.
            return fundingState ?: SparkExitFundingState.Paid.takeIf { current.isAwaitingOwnPayment }
                ?: SparkExitFundingState.Ask(maxOf(shortfall, SparkExitMath.FUNDING_DUST_SATS))
        }
}

enum class SparkExitQuoteBlock { Error, Nothing, Uneconomic }

/** The fee bump screen: the rates it offers, the one picked, and what savings can spend. */
@Stable
data class SparkExitFeeBumpUiState(
    val isLoading: Boolean = false,
    val hasError: Boolean = false,
    /** Every higher rate would leave part of the exit on Spark, so none is offered. */
    val isLeavingLeaves: Boolean = false,
    val options: ImmutableList<SparkExitFeeBumpOption> = persistentListOf(),
    val selected: FeeRate? = null,
    val savings: SavingsLimit? = null,
    /** Spark reads the node's chain, which a savings payment goes out on. */
    val sharesNodeChain: Boolean = false,
    val isPaying: Boolean = false,
) {
    val selectedOption: SparkExitFeeBumpOption? get() = options.firstOrNull { it.speed == selected }

    /** Savings covers none of the rates offered. */
    val isSavingsShort: Boolean get() = options.isNotEmpty() && options.none(::canPay)

    /** Savings covers [option]'s cost on a chain Spark reads, or there is nothing to pay. */
    fun canPay(option: SparkExitFeeBumpOption): Boolean =
        option.totalSats == 0uL || sharesNodeChain &&
            savings?.covers(option.extraSats, feeSats = option.totalSats.safe() - option.extraSats.safe()) == true
}

private fun SparkExitFeeBumpOption.withFeeFloor(floorSats: ULong?): SparkExitFeeBumpOption {
    if (floorSats == null || extraSats == 0uL || floorSats <= totalSats.safe() - extraSats.safe()) return this
    return copy(totalSats = extraSats.safe() + floorSats.safe())
}
