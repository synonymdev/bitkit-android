package to.bitkit.ui.screens.subscriptions

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.data.SettingsStore
import to.bitkit.data.requiresPaymentAuth
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyProfile
import to.bitkit.models.USat
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/** Sets an Allowance with a contact, answers one proposed to this identity, or ends one. */
@HiltViewModel
class AllowanceSheetViewModel @Inject constructor(
    private val allowances: PaykitWalletAllowances,
    private val currencyRepo: CurrencyRepo,
    private val settingsStore: SettingsStore,
    pubkyRepo: PubkyRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "AllowanceSheetViewModel"
        private const val USD = "USD"

        /** The per-payment limits Bitkit offers, in US dollars. */
        val PER_PAYMENT_STOPS_USD = listOf(1, 5, 10, 20, 50)

        /** The monthly limits Bitkit offers, in US dollars. */
        val MONTHLY_STOPS_USD = listOf(10, 50, 100, 200, 500)

        /** A single payment never exceeds the month: the per-payment limit drops to the highest stop under it. */
        fun clampPerPayment(perPaymentUsd: Int, monthlyUsd: Int): Int =
            perPaymentUsd.coerceAtMost(PER_PAYMENT_STOPS_USD.last { it <= monthlyUsd })
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.contacts

    private val _uiState = MutableStateFlow(AllowanceSheetUiState())
    val uiState: StateFlow<AllowanceSheetUiState> = _uiState.asStateFlow()

    /** What runs once the user passes the PIN or biometric check. */
    private var authorized: (suspend () -> Unit)? = null

    // Kept until read: the sheet outlives a rotation, so an effect sent while it is recreated still reaches it.
    private val _effects = Channel<AllowanceSheetEffect>(Channel.BUFFERED)
    val effects: Flow<AllowanceSheetEffect> = _effects.receiveAsFlow()

    /** Each load's number: a load that finishes after a later one began is dropped. */
    private val generation = AtomicLong()

    init {
        viewModelScope.launch {
            // Subscribed before the first load, so a change while it runs loads again.
            merge(flowOf(Unit), allowances.updates).collect { load() }
        }
    }

    private suspend fun load() {
        val current = generation.incrementAndGet()
        runSuspendCatching { allowances.allowances() }
            .onSuccess { list ->
                if (current == generation.get()) _uiState.update { it.copy(allowances = list.toImmutableList()) }
            }
            .onFailure {
                val isCurrent = current == generation.get()
                if (it is PaykitWalletClosedError && isCurrent) {
                    _uiState.update { state -> state.copy(allowances = persistentListOf()) }
                }
                if (it !is PaykitWalletClosedError) Logger.warn("Failed to load allowances", it, context = TAG)
            }
        if (current == generation.get()) _uiState.update { it.copy(hasLoaded = true) }
    }

    /** The user confirmed the contact and the limits: the US dollar stops are priced in sats at today's rate. */
    fun propose(publicKey: String, perPaymentUsd: Int, monthlyUsd: Int) = authorize(AllowanceAction.PROPOSE) {
        // Priced at one rate: the per-payment limit is the month's share, so it never exceeds the month.
        val monthly = currencyRepo.convertFiatToSats(monthlyUsd.toDouble(), USD).getOrThrow()
        val perPaymentUsdClamped = clampPerPayment(perPaymentUsd, monthlyUsd).toULong()
        val perPayment = USat(monthly) * USat(perPaymentUsdClamped) / monthlyUsd.toULong()
        allowances.propose(publicKey, perPayment, monthly)
    }

    fun accept(allowance: PaykitAllowance) = authorize(AllowanceAction.ACCEPT) { allowances.accept(allowance) }

    fun decline(allowance: PaykitAllowance) = act(AllowanceAction.DECLINE) { allowances.reject(allowance) }

    fun end(allowance: PaykitAllowance) = act(AllowanceAction.END) { allowances.end(allowance) }

    fun confirmExecutor(allowance: PaykitAllowance) =
        authorize(AllowanceAction.CONFIRM) { allowances.confirmExecutor(allowance) }

    fun onAuthorized() {
        val action = authorized ?: return
        authorized = null
        _uiState.update { it.copy(authorization = null) }
        viewModelScope.launch { action() }
    }

    fun onAuthorizationCancelled() {
        if (authorized == null) return
        authorized = null
        _uiState.update { it.copy(authorization = null, busy = null) }
    }

    /** Granting or confirming an executor lets this wallet pay, so it takes the user's yes as a payment does. */
    private fun authorize(name: AllowanceAction, action: suspend () -> Unit) {
        if (_uiState.value.isWorking) return
        _uiState.update { it.copy(busy = name) }
        viewModelScope.launch {
            val settings = settingsStore.data.first()
            val run: suspend () -> Unit = { perform(name, action) }
            if (settings.requiresPaymentAuth) {
                authorized = run
                _uiState.update { it.copy(authorization = settings.isBiometricEnabled) }
            } else {
                run()
            }
        }
    }

    private fun act(name: AllowanceAction, action: suspend () -> Unit) {
        if (_uiState.value.isWorking) return
        _uiState.update { it.copy(busy = name) }
        viewModelScope.launch { perform(name, action) }
    }

    private suspend fun perform(name: AllowanceAction, action: suspend () -> Unit) {
        runSuspendCatching { action() }
            .onSuccess {
                _effects.send(AllowanceSheetEffect.Close)
                _uiState.update { it.copy(busy = null) }
            }
            .onFailure { e ->
                Logger.error("Failed to ${name.name.lowercase()} allowance", e, context = TAG)
                ToastEventBus.send(e)
                _uiState.update { it.copy(busy = null, failures = it.failures + 1) }
            }
    }
}

@Stable
data class AllowanceSheetUiState(
    val allowances: ImmutableList<PaykitAllowance> = persistentListOf(),
    val hasLoaded: Boolean = false,
    /** The action under way, so only its control shows it. */
    val busy: AllowanceAction? = null,
    /** Failed actions so far: a swipe starts over on each, however fast it failed. */
    val failures: Int = 0,
    /** The PIN or biometric check is open: true for biometrics. */
    val authorization: Boolean? = null,
) {
    val isWorking: Boolean get() = busy != null
}

enum class AllowanceAction { PROPOSE, ACCEPT, DECLINE, END, CONFIRM }

sealed interface AllowanceSheetEffect {
    data object Close : AllowanceSheetEffect
}

sealed interface AllowanceRoute {
    data object Set : AllowanceRoute

    /** An Allowance by its record, as hex. */
    data class Detail(val key: String) : AllowanceRoute
}
