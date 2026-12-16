package to.bitkit.ui.screens.paymentrequests

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitCreditQuestion
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentChecks
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.hasCheckFor
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject

/** The requests this identity received and sent, reloaded when they change. */
@HiltViewModel
class PaymentRequestsViewModel @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val requests: PaykitWalletRequests,
    private val checks: PaykitPaymentChecks,
    private val pubkyRepo: PubkyRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "PaymentRequestsViewModel"
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.contacts

    /** A received payment Paykit credits only once the user accepts the risk of counting it twice. */
    val creditQuestion: StateFlow<PaykitCreditQuestion?> = requests.creditQuestion

    private val _uiState = MutableStateFlow(PaymentRequestsUiState())
    val uiState: StateFlow<PaymentRequestsUiState> = _uiState.asStateFlow()

    // One load at a time, so one that read earlier never shows over one that read later. Above init, whose collector
    // can load before the constructor ends on an immediate dispatcher.
    private val loadMutex = Mutex()

    init {
        viewModelScope.launch {
            // Subscribed before the first load, so a change during it, as the wallet opening, still reloads; changes
            // during a load fold into one more. Not `merge`: its channel drops no change, conflated or not.
            requests.changes.onStart { emit(Unit) }.conflate().collect { load() }
        }
        viewModelScope.launch {
            // The identity is known only once the repository has initialized; before, every one reads as not Ring's.
            pubkyRepo.awaitInitialization()
            // Checked again on every sign-in change and after each teardown, as Home's bell is.
            combine(
                pubkyRepo.signIn,
                pubkyRepo.backupStateVersion,
                pubkyRepo.identityRefreshVersion,
            ) { _, _, _ -> pubkyRepo.isRingAdoptedIdentity() }.collect { isRing ->
                _uiState.update { it.copy(isUnavailable = isRing, isIdentityChecked = true) }
            }
        }
    }

    private suspend fun load() = loadMutex.withLock {
        runSuspendCatching {
            val incoming = requests.incomingRequests()
            // A subscription's due period is paid here too, as in 3.2.0; its card opens the subscription.
            val due = requests.recurringRequests().filter { it.period != null && it.canAct }
            // Subscriptions show only under Subscriptions.
            val sent = requests.sentRequests().filter { it.frequency == null }
            val checked = withContext(bgDispatcher) { checks.all().mapNotNull { it.key } }
            _uiState.update {
                it.copy(
                    incoming = incoming.toImmutableList(),
                    duePeriods = due.toImmutableList(),
                    sent = sent.toImmutableList(),
                    checkedHashes = checked.toImmutableSet(),
                )
            }
        }.onFailure { error ->
            // The wallet opens after the node; the next change notification loads it. A closed wallet, as after a
            // sign-out or an identity switch, shows none of the requests it had.
            if (error !is PaykitWalletClosedError) {
                Logger.warn("Failed to load payment requests", error, context = TAG)
                return@onFailure
            }
            _uiState.update {
                it.copy(
                    incoming = persistentListOf(),
                    duePeriods = persistentListOf(),
                    sent = persistentListOf(),
                    checkedHashes = persistentSetOf(),
                )
            }
        }
        _uiState.update { it.copy(hasLoaded = true) }
    }

    fun acceptCredit() {
        viewModelScope.launch {
            runSuspendCatching { requests.acceptCredit() }.onFailure {
                Logger.error("Failed to credit a received payment", it, context = TAG)
                ToastEventBus.send(it)
            }
        }
    }

    fun dismissCredit() = requests.dismissCredit()

    fun decline(request: PaykitIncomingRequest) = act(request.key) { requests.decline(request.id) }

    fun cancel(request: PaykitSentRequest) = act(request.id) { requests.cancelSentRequest(request.id) }

    private fun act(key: String, action: suspend () -> Unit) {
        if (key in _uiState.value.busyKeys) return
        _uiState.update { it.copy(busyKeys = (it.busyKeys + key).toImmutableSet()) }
        viewModelScope.launch {
            runSuspendCatching { action() }.onFailure {
                Logger.error("Failed to update a payment request", it, context = TAG)
                ToastEventBus.send(it)
            }
            load()
            _uiState.update { it.copy(busyKeys = (it.busyKeys - key).toImmutableSet()) }
        }
    }
}

@Stable
data class PaymentRequestsUiState(
    val incoming: ImmutableList<PaykitIncomingRequest> = persistentListOf(),
    val sent: ImmutableList<PaykitSentRequest> = persistentListOf(),
    /** Subscriptions with a Billing Period to pay now. */
    val duePeriods: ImmutableList<PaykitIncomingRequest> = persistentListOf(),
    val hasLoaded: Boolean = false,
    /** Requests with a decline or cancel in flight, by incoming key or sent ID. */
    val busyKeys: ImmutableSet<String> = persistentSetOf(),
    /** Incoming requests whose payment may already have been paid and needs checking, by [PaykitPaymentCheck.key]. */
    val checkedHashes: ImmutableSet<String> = persistentSetOf(),
    /** A profile linked from Pubky Ring, which can't approve payments or requests yet. */
    val isUnavailable: Boolean = false,
    /** Whether [isUnavailable] is known; until then no pay or request action shows. */
    val isIdentityChecked: Boolean = false,
) {
    fun needsCheck(request: PaykitIncomingRequest): Boolean = checkedHashes.hasCheckFor(request)
}
