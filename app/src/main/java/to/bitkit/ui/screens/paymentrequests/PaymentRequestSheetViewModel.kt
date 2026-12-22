package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import org.lightningdevkit.ldknode.OutPoint
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.data.requiresPaymentAuth
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.models.TransactionSpeed
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitLivePaymentRails
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitOutcomeRank
import to.bitkit.services.paykit.PaykitPayResult
import to.bitkit.services.paykit.PaykitPaymentConfirmation
import to.bitkit.services.paykit.PaykitPaymentPlan
import to.bitkit.services.paykit.PaykitSavingsFee
import to.bitkit.services.paykit.PaykitSpendingQuote
import to.bitkit.services.paykit.PaykitUsdtLiveRail
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject

/** Reviews an incoming request and pays it from the balance the user picks, with that choice staged for Paykit. */
@HiltViewModel
class PaymentRequestSheetViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val requests: PaykitWalletRequests,
    private val walletRepo: WalletRepo,
    private val lightningRepo: LightningRepo,
    private val settingsStore: SettingsStore,
    private val usdtRail: PaykitUsdtLiveRail,
    private val rails: PaykitLivePaymentRails,
    private val usdtPreferences: UsdtPreferencesRepo,
    private val usdtRepo: UsdtRepo,
    pubkyRepo: PubkyRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "PaymentRequestSheetViewModel"

        /**
         * The fee is quoted to this fixed empty address: bitkit-core refuses a quote to the wallet's own address, and
         * a recipient holding no USDT costs the most, so the cap covers any payee.
         */
        const val USDT_FEE_QUOTE_ADDRESS = "0x7a3f09c51d2e4b86a0c3e5f7d9b1a2c4e6f80913"

        fun defaultOption(request: PaykitIncomingRequest, spendingSats: ULong): PaymentRequestPayOption {
            if (request.isUsdt) return PaymentRequestPayOption.USDT
            val sats = request.sats ?: return PaymentRequestPayOption.SPENDING
            return if (spendingSats >= sats) PaymentRequestPayOption.SPENDING else PaymentRequestPayOption.SAVINGS
        }
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.contacts

    private val _uiState = MutableStateFlow(PaymentRequestSheetUiState())
    val uiState: StateFlow<PaymentRequestSheetUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<PaymentRequestSheetEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    /** The refusals the user said yes to for the payment being made; Paykit may ask several in a row. */
    private val confirmed = mutableListOf<PaykitPaymentConfirmation>()

    /** The plan the user reviewed when tapping Pay, which is paid even if a fee quote lands while the PIN is open. */
    private var reviewed: PaykitPaymentPlan? = null

    private var loadJob: Job? = null
    private var savingsJob: Job? = null
    private var usdtFeeJob: Job? = null

    fun load(request: PaykitIncomingRequest) {
        if (_uiState.value.request?.key == request.key) return
        val option = defaultOption(request, walletRepo.balanceState.value.maxSendLightningSats)
        reviewed = null
        _uiState.update { PaymentRequestSheetUiState(request = request, option = option) }
        // A load for another request ends this one, so none of its quotes lands on the next request.
        loadJob?.cancel()
        savingsJob?.cancel()
        usdtFeeJob?.cancel()
        if (!request.isUsdt) savingsJob = viewModelScope.launch { loadSavingsFee(request) }
        loadJob = viewModelScope.launch {
            if (request.isUsdt) {
                val isEnabled = usdtPreferences.enabled.first()
                _uiState.update { it.copy(isUsdtEnabled = isEnabled) }
                if (isEnabled) launchUsdtFee(request)
            } else {
                loadSpendingOnchainFee(request)
            }
        }
    }

    /**
     * What paying the request on-chain from spending costs now, quoted to an output as large as any payee's since the
     * payee's address is known only once Paykit picks the endpoint: a Spark withdrawal, else a Pubky Swap; none while
     * neither quotes.
     */
    private suspend fun loadSpendingOnchainFee(request: PaykitIncomingRequest) {
        val sats = request.payableSats ?: return
        // An output as large as any payee's, whose address is known only once Paykit picks the endpoint.
        val quote = rails.spendingOnchainQuote(PaykitSavingsFee.placeholderAddress(Env.network), sats)
        val fee = (quote as? PaykitSpendingQuote.Fee)?.sats ?: return
        _uiState.update { if (it.request?.key == request.key) it.copy(spendingOnchainFeeSats = fee) else it }
    }

    // The fee the inputs coin selection picks would pay, so the reviewed fee is the one the send is held to.
    private suspend fun loadSavingsFee(request: PaykitIncomingRequest) {
        val rate = loadSavingsRate(request) ?: return
        quoteSavingsFee(request, rate)
    }

    private suspend fun loadSavingsRate(request: PaykitIncomingRequest): ULong? {
        val speed = settingsStore.data.first().defaultTransactionSpeed
        val fetched = lightningRepo.getFeeRateForSpeed(speed).getOrNull() ?: return null
        // A rate already shown is kept, and the fee quoted at it.
        return _uiState.updateAndGet {
            val isUnrated = it.request?.key == request.key && it.satsPerVbyte == null
            if (isUnrated) it.copy(speed = speed, satsPerVbyte = fetched.toUInt()) else it
        }.satsPerVbyte?.toULong() ?: fetched
    }

    // Shows the quoted savings fee for review; false, with a retryable error shown, when it can't be quoted now.
    private suspend fun quoteSavingsFee(
        request: PaykitIncomingRequest,
        rate: ULong,
        showsError: Boolean = false,
    ): Boolean {
        val sats = request.sats ?: return false
        val quote = PaykitSavingsFee.quote(lightningRepo, sats, rate)
        if (quote == null) {
            if (showsError) showFeeQuoteFailed()
            return false
        }
        _uiState.update {
            val isUnquoted = it.request?.key == request.key && it.savingsFeeSats == null
            if (isUnquoted) it.copy(savingsFeeSats = quote.feeSats, savingsCoins = quote.coins) else it
        }
        return true
    }

    private suspend fun showFeeQuoteFailed() = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = context.getString(R.string.wallet__payment_fee_quote_failed),
    )

    // One USDT fee quote runs at a time, so an earlier one never lands over a later one.
    private fun launchUsdtFee(request: PaykitIncomingRequest, showsError: Boolean = false, onEnd: () -> Unit = {}) {
        usdtFeeJob?.cancel()
        usdtFeeJob = viewModelScope.launch {
            // Also when a later quote stops this one, so a busy flag it holds is always cleared.
            try {
                loadUsdtFee(request, showsError)
            } finally {
                onEnd()
            }
        }
    }

    // A fee that can't be quoted is quoted again on Pay, with a retryable error shown then.
    private suspend fun loadUsdtFee(request: PaykitIncomingRequest, showsError: Boolean = false) {
        val units = request.usdtUnits ?: return
        // The request names no endpoint before Paykit picks one, so the fee is quoted to a stand-in address.
        runSuspendCatching { usdtRail.quote(USDT_FEE_QUOTE_ADDRESS, units) }
            .onSuccess { quote ->
                _uiState.update {
                    val isUnquoted = it.request?.key == request.key && it.usdtFeeCap == null
                    if (isUnquoted) it.copy(usdtFeeCap = quote.maximumFee) else it
                }
            }
            .onFailure {
                Logger.warn("Failed to quote a USDT payment request", it, context = TAG)
                if (showsError) showFeeQuoteFailed()
            }
    }

    /**
     * Turns USDT on from a USDT request, and shows the review only once a USDT refresh has completed, so the balance
     * and fee it shows are read with USDT on.
     */
    fun enableUsdt() {
        val state = _uiState.value
        val request = state.request?.takeIf { it.isUsdt } ?: return
        if (state.isEnablingUsdt || state.isUsdtEnabled) return
        _uiState.update { it.copy(isEnablingUsdt = true) }
        // The open's read of the setting stops, so it never shows the review before the refresh below completes.
        loadJob?.cancel()
        viewModelScope.launch {
            runSuspendCatching {
                usdtPreferences.setEnabled(true).getOrThrow()
                usdtRepo.refresh(history = false, force = true).getOrThrow()
            }.onSuccess {
                if (_uiState.value.request?.key == request.key) {
                    _uiState.update { it.copy(isUsdtEnabled = true) }
                    launchUsdtFee(request)
                }
            }.onFailure {
                Logger.error("Failed to enable USDT for a payment request", it, context = TAG)
                ToastEventBus.send(it)
            }
            _uiState.update { it.copy(isEnablingUsdt = false) }
        }
    }

    /** Kept while a payment or decline runs, so the balance shown is the one the reviewed plan pays from. */
    fun selectOption(option: PaymentRequestPayOption) = _uiState.update {
        if (it.isPaying || it.isDeclining) it else it.copy(option = option)
    }

    /** Pays after the PIN or biometric check when the user asks for one on payments, as Send does. */
    fun pay() {
        val state = _uiState.value
        if (state.isPaying || state.isDeclining || state.request == null) return
        if (state.option == PaymentRequestPayOption.SAVINGS && state.savingsFeeSats == null) {
            return quoteUnquotedSavingsFee(state)
        }
        if (state.option == PaymentRequestPayOption.USDT && state.usdtFeeCap == null) {
            return quoteUnquotedUsdtFee(state)
        }
        val plan = state.plan ?: return
        reviewed = plan
        confirmed.clear()
        // Busy from the tap, so neither a second tap nor Decline runs beside the payment check.
        _uiState.update { it.copy(isPaying = true) }
        viewModelScope.launch {
            val settings = settingsStore.data.first()
            if (!settings.requiresPaymentAuth) return@launch payWithConfirmed()
            // Checked before the PIN too, so a fee that rose is shown before the user authorizes it.
            reviewed = withSavingsCoins(state.request, plan) ?: run {
                _uiState.update { it.copy(isPaying = false) }
                return@launch
            }
            _uiState.update { it.copy(authorization = settings.isBiometricEnabled) }
        }
    }

    // A savings fee the sheet couldn't quote when it opened, as while the node started, is quoted now (with the fee
    // rate, if that failed too) and shown for review before anything is paid. The open-time quote stops, so it never
    // lands over what Pay quotes.
    private fun quoteUnquotedSavingsFee(state: PaymentRequestSheetUiState) {
        val request = state.request ?: return
        savingsJob?.cancel()
        _uiState.update { it.copy(isPaying = true) }
        savingsJob = viewModelScope.launch {
            val rate = state.satsPerVbyte?.toULong() ?: loadSavingsRate(request)
            if (rate == null) {
                showFeeQuoteFailed()
            } else {
                quoteSavingsFee(request, rate, showsError = true)
            }
            _uiState.update { it.copy(isPaying = false) }
        }
    }

    // A USDT fee the sheet couldn't quote when it opened is quoted now and shown for review before anything is paid.
    // A quote still running from the open or from turning USDT on stops, so only this one writes the fee.
    private fun quoteUnquotedUsdtFee(state: PaymentRequestSheetUiState) {
        val request = state.request ?: return
        _uiState.update { it.copy(isPaying = true) }
        launchUsdtFee(request, showsError = true) {
            _uiState.update { if (it.request?.key == request.key) it.copy(isPaying = false) else it }
        }
    }

    fun onAuthorized() {
        if (_uiState.value.authorization == null) return
        _uiState.update { it.copy(authorization = null) }
        payWithConfirmed()
    }

    // Only while the check is open, so a late cancel never frees Pay during the payment it authorized.
    fun onAuthorizationCancelled() {
        if (_uiState.value.authorization == null) return
        _uiState.update { it.copy(authorization = null, isPaying = false) }
    }

    fun confirmPay() {
        if (_uiState.value.isPaying) return
        val confirmation = _uiState.value.confirmation ?: return
        confirmed += confirmation
        _uiState.update { it.copy(confirmation = null) }
        payWithConfirmed()
    }

    fun dismissConfirmation() {
        confirmed.clear()
        _uiState.update { it.copy(confirmation = null) }
    }

    private fun payWithConfirmed() {
        val request = _uiState.value.request ?: return
        val reviewedPlan = reviewed ?: return
        _uiState.update { it.copy(isPaying = true) }
        viewModelScope.launch {
            val plan = withSavingsCoins(request, reviewedPlan) ?: run {
                _uiState.update { it.copy(isPaying = false) }
                return@launch
            }
            runSuspendCatching { requests.pay(request.id, plan, confirmed.map { it.refusal }) }
                .onSuccess { onPayResult(it) }
                .onFailure {
                    confirmed.clear()
                    Logger.error("Failed to pay a payment request", it, context = TAG)
                    ToastEventBus.send(it)
                }
            _uiState.update { it.copy(isPaying = false) }
        }
    }

    // A savings payment is paid from the coins whose fee the user saw. Once one of them was spent, others pay it for no
    // higher fee; a higher one is shown for a new review instead, and nothing is paid.
    private suspend fun withSavingsCoins(request: PaykitIncomingRequest, plan: PaykitPaymentPlan): PaykitPaymentPlan? {
        val cap = plan.savingsFeeCapSats ?: return plan
        val quote = PaykitSavingsFee.requote(lightningRepo, plan)
        if (quote == null) {
            // Unquoted now, as while the node restarts: the reviewed fee stays, and Pay can be tried again.
            confirmed.clear()
            showFeeQuoteFailed()
            return null
        }
        if (quote.feeSats <= cap) return plan.copy(coins = quote.coins)
        confirmed.clear()
        reviewed = null
        _uiState.update {
            if (it.request?.key != request.key) return@update it
            it.copy(savingsFeeSats = quote.feeSats, savingsCoins = quote.coins)
        }
        ToastEventBus.send(
            type = Toast.ToastType.WARNING,
            title = context.getString(R.string.lightning__spending_confirm__fees_changed_title),
            description = context.getString(R.string.wallet__send_fee_changed_not_sent),
        )
        return null
    }

    private suspend fun onPayResult(result: PaykitPayResult) = when (result) {
        is PaykitPayResult.Outcome -> {
            // A paid or failed outcome is shown by the app's outcome effects; one still open is on its way.
            if (PaykitOutcomeRank.of(result.outcome) == PaykitOutcomeRank.OPEN) {
                toast(Toast.ToastType.INFO, R.string.wallet__payment_request_on_its_way)
            }
            _effects.emit(PaymentRequestSheetEffect.Close)
        }

        is PaykitPayResult.NeedsConfirmation -> _uiState.update { it.copy(confirmation = result.confirmation) }

        is PaykitPayResult.Pending -> {
            confirmed.clear()
            toast(Toast.ToastType.INFO, R.string.wallet__payment_request_on_its_way)
            _effects.emit(PaymentRequestSheetEffect.Close)
        }

        is PaykitPayResult.Refused -> {
            confirmed.clear()
            toast(Toast.ToastType.ERROR, R.string.wallet__payment_request_refused)
        }
    }

    fun decline() {
        val request = _uiState.value.request ?: return
        if (_uiState.value.isDeclining || _uiState.value.isPaying) return
        _uiState.update { it.copy(isDeclining = true) }
        viewModelScope.launch {
            runSuspendCatching { requests.decline(request.id) }
                .onSuccess { _effects.emit(PaymentRequestSheetEffect.Close) }
                .onFailure {
                    Logger.error("Failed to decline a payment request", it, context = TAG)
                    ToastEventBus.send(it)
                }
            _uiState.update { it.copy(isDeclining = false) }
        }
    }

    private suspend fun toast(type: Toast.ToastType, description: Int) = ToastEventBus.send(
        type = type,
        title = context.getString(R.string.wallet__payment_request),
        description = context.getString(description),
    )
}

/** Which balance pays a request. */
enum class PaymentRequestPayOption { SPENDING, SAVINGS, USDT }

@Stable
data class PaymentRequestSheetUiState(
    val request: PaykitIncomingRequest? = null,
    val option: PaymentRequestPayOption? = null,
    val speed: TransactionSpeed = TransactionSpeed.default(),
    val satsPerVbyte: UInt? = null,
    /** The network fee paying from savings costs, quoted from the inputs coin selection picks. */
    val savingsFeeSats: ULong? = null,
    /** The coins [savingsFeeSats] is for, which pay the request; null when none were picked. */
    val savingsCoins: List<OutPoint>? = null,
    val usdtFeeCap: ULong? = null,
    /** The most paying from spending costs when the payee takes only on-chain, as shown for review. */
    val spendingOnchainFeeSats: ULong? = null,
    val isPaying: Boolean = false,
    val isDeclining: Boolean = false,
    val confirmation: PaykitPaymentConfirmation? = null,
    /** While the payment check is open: whether it offers biometrics. */
    val authorization: Boolean? = null,
    /**
     * The user's USDT setting, read for a USDT request; with it off the sheet offers to turn it on. Off until read, so
     * Pay isn't offered before the setting is known.
     */
    val isUsdtEnabled: Boolean = false,
    val isEnablingUsdt: Boolean = false,
    /** Whether this build pays USDT at all; without it a USDT request can only be dismissed. */
    val isUsdtAvailable: Boolean = Env.isUsdtEnabled,
) {
    /** While a pay, decline or payment check runs, so the sheet can't be dismissed under it. */
    val isLocked: Boolean get() = isPaying || isDeclining || authorization != null

    /** Whether Pay can be tapped: a savings or USDT fee still unquoted is quoted on the tap and shown before paying. */
    val canPay: Boolean
        get() = plan != null ||
            (option == PaymentRequestPayOption.SAVINGS && request?.sats != null) ||
            (option == PaymentRequestPayOption.USDT && request?.usdtUnits != null)

    /** The plan staged while Paykit pays, null until the choice it needs is known. */
    val plan: PaykitPaymentPlan?
        get() {
            val request = request ?: return null
            return when (option) {
                PaymentRequestPayOption.SPENDING -> request.payableSats?.let {
                    PaykitPaymentPlan.spending(sats = it, onchainFeeCapSats = spendingOnchainFeeSats)
                }

                // On-chain pays whole sats only, so a request for a fraction of one gets no savings plan.
                PaymentRequestPayOption.SAVINGS -> request.sats?.let { sats ->
                    val rate = satsPerVbyte ?: return null
                    val fee = savingsFeeSats ?: return null
                    PaykitPaymentPlan(
                        rail = PaykitMethodAttempt.Rail.ONCHAIN,
                        amountSats = sats,
                        satsPerVbyte = rate,
                        savingsFeeCapSats = fee,
                        coins = savingsCoins,
                    )
                }

                PaymentRequestPayOption.USDT -> request.usdtUnits?.let { units ->
                    usdtFeeCap?.let {
                        PaykitPaymentPlan(PaykitMethodAttempt.Rail.USDT, usdtUnits = units, usdtFeeCap = it)
                    }
                }

                null -> null
            }
        }

    /** The on-chain fee shown for review, the most the savings payment may pay. */
    val estimatedFeeSats: ULong?
        get() = savingsFeeSats
}

private val PaykitIncomingRequest.payableSats: ULong?
    get() = sats ?: amount.toPaykitAmount()?.takeUnless { isUsdt }?.atomic

sealed interface PaymentRequestSheetEffect {
    data object Close : PaymentRequestSheetEffect
}
