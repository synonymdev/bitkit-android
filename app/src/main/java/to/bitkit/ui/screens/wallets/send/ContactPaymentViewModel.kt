package to.bitkit.ui.screens.wallets.send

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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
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
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitLivePaymentRails
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitOutcomeRank
import to.bitkit.services.paykit.PaykitPayResult
import to.bitkit.services.paykit.PaykitPaymentConfirmation
import to.bitkit.services.paykit.PaykitPaymentPlan
import to.bitkit.services.paykit.PaykitPublicEndpoint
import to.bitkit.services.paykit.PaykitSavingsFee
import to.bitkit.services.paykit.PaykitSpendingQuote
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPayOption
import to.bitkit.ui.screens.paymentrequests.contactFor
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject

/**
 * Pays a contact without a request: the amount, then spending or savings (with a reviewed fee rate), then Paykit pays
 * the contact's private list. When the contact has none for this wallet, the user may pick one of its public endpoints.
 */
@HiltViewModel
class ContactPaymentViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val requests: PaykitWalletRequests,
    private val walletRepo: WalletRepo,
    private val lightningRepo: LightningRepo,
    private val settingsStore: SettingsStore,
    private val rails: PaykitLivePaymentRails,
    pubkyRepo: PubkyRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "ContactPaymentViewModel"
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.contacts

    private val _uiState = MutableStateFlow(ContactPaymentUiState())
    val uiState: StateFlow<ContactPaymentUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<ContactPaymentEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    /** The refusals the user said yes to for the payment being made; Paykit may ask several in a row. */
    private val confirmed = mutableListOf<PaykitPaymentConfirmation>()

    /** What the user reviewed when tapping Pay, which is paid even if a fee quote lands while the PIN is open. */
    private var reviewed: ContactPaymentUiState? = null

    // The latest load and fee quote only: an earlier one that lands later never shows over it.
    private var loadJob: Job? = null
    private var quoteJob: Job? = null
    private var savingsQuoteJob: Job? = null

    fun load(publicKey: String) {
        if (_uiState.value.publicKey == publicKey) return
        reviewed = null
        _uiState.update { ContactPaymentUiState(publicKey = publicKey) }
        loadJob?.cancel()
        quoteJob?.cancel()
        savingsQuoteJob?.cancel()
        loadJob = viewModelScope.launch {
            val speed = settingsStore.data.first().defaultTransactionSpeed
            lightningRepo.getFeeRateForSpeed(speed).onSuccess { rate ->
                // A rate Pay already quoted at is kept.
                _uiState.update {
                    val isUnrated = it.publicKey == publicKey && it.satsPerVbyte == null
                    if (isUnrated) it.copy(speed = speed, satsPerVbyte = rate.toUInt()) else it
                }
            }
        }
    }

    fun setAmount(sats: ULong) {
        val spending = walletRepo.balanceState.value.maxSendLightningSats
        val option = if (spending >= sats) PaymentRequestPayOption.SPENDING else PaymentRequestPayOption.SAVINGS
        _uiState.update {
            it.copy(
                sats = sats,
                option = option,
                publicEndpoint = null,
                spendingOnchainFeeSats = null,
                savingsFeeSats = null,
                savingsCoins = null,
                step = ContactPaymentStep.REVIEW,
            )
        }
        quoteJob?.cancel()
        quoteJob = viewModelScope.launch { loadSpendingOnchainFee(sats) }
        savingsQuoteJob?.cancel()
        savingsQuoteJob = viewModelScope.launch { loadSavingsFee(sats) }
    }

    // Quoted once the amount is confirmed, so the review shows the fee of the inputs coin selection picks, and Pay
    // holds the payment to it.
    private suspend fun loadSavingsFee(sats: ULong) {
        val rate = _uiState.mapNotNull { it.satsPerVbyte }.first()
        val quote = PaykitSavingsFee.quote(lightningRepo, sats, rate.toULong()) ?: return
        _uiState.update {
            val isUnquoted = it.sats == sats && it.savingsFeeSats == null
            if (isUnquoted) it.copy(savingsFeeSats = quote.feeSats, savingsCoins = quote.coins) else it
        }
    }

    /** What paying an on-chain endpoint from spending costs now: a Spark withdrawal, else a Pubky Swap. */
    private suspend fun loadSpendingOnchainFee(sats: ULong) {
        // An output as large as any payee's, whose address is known only once Paykit picks the endpoint.
        val quote = rails.spendingOnchainQuote(PaykitSavingsFee.placeholderAddress(Env.network), sats)
        val fee = (quote as? PaykitSpendingQuote.Fee)?.sats ?: return
        // A public Lightning endpoint chosen meanwhile is paid from spending with no on-chain fee.
        _uiState.update {
            if (it.sats == sats && it.publicEndpoint == null) it.copy(spendingOnchainFeeSats = fee) else it
        }
    }

    /** Kept while a payment runs, so the balance shown is the one the reviewed plan pays from. */
    fun selectOption(option: PaymentRequestPayOption) = _uiState.update {
        if (it.isPaying) it else it.copy(option = option)
    }

    /** The rail follows the endpoint; the user reviews it, and the fee for an on-chain one, before paying. */
    fun selectPublicEndpoint(endpoint: PaykitPublicEndpoint) {
        val option = ContactPaymentRefusal.option(endpoint) ?: return
        quoteJob?.cancel()
        _uiState.update {
            it.copy(
                publicEndpoint = endpoint,
                option = option,
                spendingOnchainFeeSats = null,
                step = ContactPaymentStep.REVIEW,
            )
        }
    }

    /** Goes one step back, false on the first step. */
    fun back(): Boolean {
        val state = _uiState.value
        if (state.isPaying) return true
        val previous = when (state.step) {
            ContactPaymentStep.AMOUNT -> return false
            ContactPaymentStep.REVIEW -> ContactPaymentStep.AMOUNT
            ContactPaymentStep.PUBLIC_ENDPOINTS -> ContactPaymentStep.REVIEW
        }
        _uiState.update { it.copy(step = previous) }
        return true
    }

    /** Pays after the PIN or biometric check when the user asks for one on payments, as Send does. */
    fun pay() {
        val state = _uiState.value
        if (state.isPaying || state.step != ContactPaymentStep.REVIEW || state.publicKey == null) return
        if (state.option == PaymentRequestPayOption.SAVINGS && state.savingsFeeSats == null) {
            return quoteUnquotedSavingsFee(state)
        }
        if (state.plan == null) return
        confirmed.clear()
        // Busy from the tap, so neither a second tap nor Back runs beside the payment check.
        _uiState.update { it.copy(isPaying = true) }
        viewModelScope.launch {
            val settings = settingsStore.data.first()
            if (!settings.requiresPaymentAuth) {
                reviewed = state
                return@launch payWithConfirmed()
            }
            // Checked before the PIN too, so a fee that rose is shown before the user authorizes it.
            reviewed = withSavingsFee(state) ?: run {
                _uiState.update { it.copy(isPaying = false) }
                return@launch
            }
            _uiState.update { it.copy(authorization = settings.isBiometricEnabled) }
        }
    }

    // A savings fee that couldn't be quoted when the review opened, as while the node started, is quoted now (with the
    // fee rate, if that failed too) and shown for review; the next Pay pays it. The open-time rate load stops, so it
    // never lands over what Pay quotes.
    private fun quoteUnquotedSavingsFee(state: ContactPaymentUiState) {
        loadJob?.cancel()
        savingsQuoteJob?.cancel()
        _uiState.update { it.copy(isPaying = true) }
        savingsQuoteJob = viewModelScope.launch {
            val quote = state.satsPerVbyte?.toULong()?.let { PaykitSavingsFee.quote(lightningRepo, state.sats, it) }
                ?: quoteWithFreshRate(state)
            if (quote == null) showFeeQuoteFailed()
            _uiState.update {
                if (it.sats == state.sats && it.savingsFeeSats == null && quote != null) {
                    it.copy(savingsFeeSats = quote.feeSats, savingsCoins = quote.coins, isPaying = false)
                } else {
                    it.copy(isPaying = false)
                }
            }
        }
    }

    private suspend fun quoteWithFreshRate(state: ContactPaymentUiState): PaykitSavingsFee.Quote? {
        if (state.satsPerVbyte != null) return null
        val speed = settingsStore.data.first().defaultTransactionSpeed
        val fetched = lightningRepo.getFeeRateForSpeed(speed).getOrNull() ?: return null
        // A rate already shown is kept, and the fee quoted at it.
        val rate = _uiState.updateAndGet {
            val isUnrated = it.publicKey == state.publicKey && it.satsPerVbyte == null
            if (isUnrated) it.copy(speed = speed, satsPerVbyte = fetched.toUInt()) else it
        }.satsPerVbyte?.toULong() ?: fetched
        return PaykitSavingsFee.quote(lightningRepo, state.sats, rate)
    }

    private suspend fun showFeeQuoteFailed() = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = context.getString(R.string.wallet__payment_fee_quote_failed),
    )

    /**
     * Pays a savings payment from the coins whose fee the user saw. Once one of them was spent, others pay it for no
     * higher fee; a higher one is shown instead, and nothing is paid.
     */
    private suspend fun withSavingsFee(state: ContactPaymentUiState): ContactPaymentUiState? {
        val plan = state.plan ?: return null
        if (plan.rail != PaykitMethodAttempt.Rail.ONCHAIN || plan.viaSpending) return state
        val shown = state.estimatedFeeSats ?: return null
        val quote = PaykitSavingsFee.requote(lightningRepo, plan)
        if (quote == null) {
            // Unquoted now, as while the node restarts: the fee shown stays, and Pay can be tried again.
            showFeeQuoteFailed()
            return null
        }
        // Held to the fee shown, never a lower quote, so a re-check after the PIN still allows up to what was shown.
        if (quote.feeSats <= shown) return state.copy(savingsCoins = quote.coins)
        _uiState.update {
            if (it.sats != state.sats) return@update it
            it.copy(savingsFeeSats = quote.feeSats, savingsCoins = quote.coins)
        }
        ToastEventBus.send(
            type = Toast.ToastType.WARNING,
            title = context.getString(R.string.lightning__spending_confirm__fees_changed_title),
            description = context.getString(R.string.wallet__send_fee_changed_not_sent),
        )
        return null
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
        val reviewedState = reviewed ?: return
        val publicKey = reviewedState.publicKey ?: return
        _uiState.update { it.copy(isPaying = true) }
        viewModelScope.launch {
            // Checked again right before paying, as the PIN or a confirmation can keep the review open for a while.
            val state = withSavingsFee(reviewedState) ?: run {
                confirmed.clear()
                _uiState.update { it.copy(isPaying = false) }
                return@launch
            }
            val plan = state.plan ?: return@launch _uiState.update { it.copy(isPaying = false) }
            reviewed = state
            runSuspendCatching {
                requests.payContact(publicKey, plan, state.publicEndpoint, confirmed.map { it.refusal })
            }.onSuccess {
                onPayResult(it, publicKey, isPublic = state.publicEndpoint != null)
            }.onFailure {
                confirmed.clear()
                Logger.error("Failed to pay a contact", it, context = TAG)
                ToastEventBus.send(it)
            }
            _uiState.update { it.copy(isPaying = false) }
        }
    }

    private suspend fun onPayResult(result: PaykitPayResult, publicKey: String, isPublic: Boolean) = when (result) {
        is PaykitPayResult.Outcome -> {
            // A paid or failed outcome is shown by the app's outcome effects; one still open is on its way.
            if (PaykitOutcomeRank.of(result.outcome) == PaykitOutcomeRank.OPEN) {
                ToastEventBus.send(
                    type = Toast.ToastType.INFO,
                    title = contacts.value.contactFor(publicKey).name,
                    description = context.getString(R.string.wallet__payment_request_on_its_way),
                )
            }
            _effects.emit(ContactPaymentEffect.Close)
        }

        is PaykitPayResult.NeedsConfirmation -> _uiState.update { it.copy(confirmation = result.confirmation) }

        is PaykitPayResult.Pending -> {
            confirmed.clear()
            ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = contacts.value.contactFor(publicKey).name,
                description = context.getString(R.string.wallet__payment_request_on_its_way),
            )
            _effects.emit(ContactPaymentEffect.Close)
        }

        is PaykitPayResult.Refused -> {
            confirmed.clear()
            if (!isPublic && ContactPaymentRefusal.offersPublicEndpoints(result.code)) {
                offerPublicEndpoints(publicKey, isClockBehind = result.code == ContactPaymentRefusal.CLOCK_BEHIND)
            } else {
                toast(Toast.ToastType.ERROR, R.string.wallet__contact_pay_refused)
            }
        }
    }

    private suspend fun offerPublicEndpoints(publicKey: String, isClockBehind: Boolean) {
        runSuspendCatching { ContactPaymentRefusal.payable(requests.publicEndpoints(publicKey)) }
            .onSuccess { endpoints ->
                if (endpoints.isEmpty()) {
                    toast(
                        Toast.ToastType.WARNING,
                        if (isClockBehind) {
                            R.string.wallet__contact_pay_clock_behind
                        } else {
                            R.string.slashtags__error_pay_not_opened_msg
                        },
                    )
                    return@onSuccess
                }
                _uiState.update {
                    it.copy(
                        publicEndpoints = endpoints.toImmutableList(),
                        isClockBehind = isClockBehind,
                        step = ContactPaymentStep.PUBLIC_ENDPOINTS,
                    )
                }
            }
            .onFailure {
                Logger.error("Failed to read a contact's public endpoints", it, context = TAG)
                ToastEventBus.send(it)
            }
    }

    private suspend fun toast(type: Toast.ToastType, description: Int) = ToastEventBus.send(
        type = type,
        title = context.getString(R.string.slashtags__error_pay_title),
        description = context.getString(description),
    )
}

enum class ContactPaymentStep { AMOUNT, REVIEW, PUBLIC_ENDPOINTS }

@Stable
data class ContactPaymentUiState(
    val publicKey: String? = null,
    val step: ContactPaymentStep = ContactPaymentStep.AMOUNT,
    val sats: ULong = 0uL,
    val option: PaymentRequestPayOption? = null,
    val speed: TransactionSpeed = TransactionSpeed.default(),
    val satsPerVbyte: UInt? = null,
    /** The savings fee quoted from the inputs coin selection picks, once the review or Pay quoted it. */
    val savingsFeeSats: ULong? = null,
    /** The coins [savingsFeeSats] is for, which pay the contact; null when none were picked. */
    val savingsCoins: List<OutPoint>? = null,
    /** The most paying an on-chain endpoint from spending costs, as shown for review. */
    val spendingOnchainFeeSats: ULong? = null,
    val publicEndpoint: PaykitPublicEndpoint? = null,
    val publicEndpoints: ImmutableList<PaykitPublicEndpoint> = persistentListOf(),
    val isClockBehind: Boolean = false,
    val isPaying: Boolean = false,
    val confirmation: PaykitPaymentConfirmation? = null,
    /** While the payment check is open: whether it offers biometrics. */
    val authorization: Boolean? = null,
) {
    /** While a pay or payment check runs, so the sheet can't be dismissed under it. */
    val isLocked: Boolean get() = isPaying || authorization != null

    /** Whether Pay can be tapped: a savings payment whose fee or rate isn't quoted yet quotes them on Pay. */
    val canPay: Boolean get() = plan != null || (sats != 0uL && option == PaymentRequestPayOption.SAVINGS)

    /** The plan staged while Paykit pays, null until the choice it needs is known. */
    val plan: PaykitPaymentPlan?
        get() {
            if (sats == 0uL) return null
            return when (option) {
                PaymentRequestPayOption.SPENDING -> PaykitPaymentPlan.spending(sats, spendingOnchainFeeSats)
                PaymentRequestPayOption.SAVINGS -> {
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

                PaymentRequestPayOption.USDT, null -> null
            }
        }

    /** The on-chain fee shown for review, the most the savings payment may pay; none until it is quoted. */
    val estimatedFeeSats: ULong?
        get() = savingsFeeSats
}

sealed interface ContactPaymentEffect {
    data object Close : ContactPaymentEffect
}

/** How a refused contact payment goes on, and which of the contact's public endpoints this wallet can pay. */
object ContactPaymentRefusal {
    const val CLOCK_BEHIND = "waiting_for_list_clock_behind"
    private val OFFERS_PUBLIC_ENDPOINTS = setOf("waiting_for_list", CLOCK_BEHIND, "no_destination")

    /** Refusals that leave the contact's public endpoints as the user's other way to pay. */
    fun offersPublicEndpoints(code: String): Boolean = code in OFFERS_PUBLIC_ENDPOINTS

    /** The balance that pays [endpoint], null for one this wallet can't pay. */
    fun option(endpoint: PaykitPublicEndpoint): PaymentRequestPayOption? = when {
        PaykitBitcoin.isLightning(endpoint.identifier) -> PaymentRequestPayOption.SPENDING
        PaykitBitcoin.isOnchain(endpoint.identifier) -> PaymentRequestPayOption.SAVINGS
        else -> null
    }

    /** The public endpoints this wallet can pay, Lightning first. */
    fun payable(endpoints: List<PaykitPublicEndpoint>): List<PaykitPublicEndpoint> = endpoints
        .filter { option(it) != null }
        .sortedBy { if (PaykitBitcoin.isLightning(it.identifier)) 0 else 1 }
}
