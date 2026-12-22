package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.R
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentChecks
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Clock

/** The requests this identity received and sent, reloaded when they change. */
@HiltViewModel
class PaymentRequestsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val requests: PaykitWalletRequests,
    private val checks: PaykitPaymentChecks,
    private val pubkyRepo: PubkyRepo,
    private val clock: Clock,
) : ViewModel() {
    companion object {
        private const val TAG = "PaymentRequestsViewModel"
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.contacts

    /** Whether there is nobody to ask yet; contacts still loading count as some. */
    val hasNoContacts: StateFlow<Boolean> = combine(
        pubkyRepo.publicKey,
        pubkyRepo.contactsLoadVersion,
        pubkyRepo.contacts,
    ) { publicKey, loadVersion, contacts ->
        publicKey == null || loadVersion > 0 && contacts.isEmpty()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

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
            // A load started now would wait for the payment to end, so its request changes here.
            requests.paying.collect { paying ->
                _uiState.update { it.copy(incoming = it.incoming.withPaying(paying).toImmutableList()) }
            }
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
            val sent = requests.sentRequests()
            val checked = withContext(bgDispatcher) { checks.all().mapNotNull { it.requestHash } }
            _uiState.update {
                it.copy(
                    incoming = incoming.withPaying(requests.paying.value).toImmutableList(),
                    sent = sent.toImmutableList(),
                    checkedHashes = checked.toImmutableSet(),
                    loadedAtMs = clock.nowMs(),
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
                it.copy(incoming = persistentListOf(), sent = persistentListOf(), checkedHashes = persistentSetOf())
            }
        }
        _uiState.update { it.copy(hasLoaded = true) }
    }

    // Paid from the tap on: neither paid again nor dismissed.
    private fun List<PaykitIncomingRequest>.withPaying(paying: Set<String>) = map {
        if (it.isPayable && it.key in paying) it.copy(status = PaykitIncomingRequest.Status.BEING_PAID) else it
    }

    fun decline(request: PaykitIncomingRequest) {
        viewModelScope.launch { dismiss(request) }
    }

    /** Declines the request, with an error shown when it can't be; returns whether it was declined. */
    suspend fun dismiss(request: PaykitIncomingRequest): Boolean {
        val key = request.key
        if (key in _uiState.value.busyKeys) return false
        _uiState.update { it.copy(busyKeys = (it.busyKeys + key).toImmutableSet()) }
        return try {
            val declined = runSuspendCatching { requests.decline(request.id) }.onFailure {
                Logger.error("Failed to decline a payment request", it, context = TAG)
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.common__error),
                    description = it.toastDescription(context)?.takeIf { text -> text.isNotBlank() }
                        ?: context.getString(R.string.common__error_body),
                )
            }
            load()
            declined.isSuccess
        } finally {
            _uiState.update { it.copy(busyKeys = (it.busyKeys - key).toImmutableSet()) }
        }
    }
}

@Stable
data class PaymentRequestsUiState(
    val incoming: ImmutableList<PaykitIncomingRequest> = persistentListOf(),
    val sent: ImmutableList<PaykitSentRequest> = persistentListOf(),
    val hasLoaded: Boolean = false,
    /** Incoming requests with a decline in flight, by key. */
    val busyKeys: ImmutableSet<String> = persistentSetOf(),
    /** Incoming requests whose payment may already have been paid and needs checking, by request hash hex. */
    val checkedHashes: ImmutableSet<String> = persistentSetOf(),
    /** A profile linked from Pubky Ring, which can't approve payments or requests yet. */
    val isUnavailable: Boolean = false,
    /** Whether [isUnavailable] is known; until then no pay or request action shows. */
    val isIdentityChecked: Boolean = false,
    /** When the requests were read, which says the ones expired by then and on which day each was sent. */
    val loadedAtMs: Long = 0,
) {
    /** Whether the list shows only its loading state. */
    val isLoadingScreen: Boolean get() = !isIdentityChecked || !hasLoaded && items.isEmpty()

    val items: ImmutableList<PaymentRequestItem>
        get() = (
            incoming.map {
                PaymentRequestItem.from(
                    request = it,
                    needsCheck = it.id.requestHash.toHex() in checkedHashes,
                    isUnavailable = isUnavailable || !isIdentityChecked,
                    isBusy = it.key in busyKeys,
                )
            } + sent.map { PaymentRequestItem.from(it, loadedAtMs) }
            ).toImmutableList()
}
