package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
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
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentCheck
import to.bitkit.services.paykit.PaykitPaymentChecks
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendPaused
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

    // Whether the wallet that is open now gave its lists. Until then they are loading, whatever it answers.
    private var hasLists = false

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
    }

    private suspend fun load() = loadMutex.withLock {
        val hasLoaded = runSuspendCatching {
            // Each period of a subscription is paid as a request of its own; Subscriptions shows the subscriptions.
            val periods = requests.recurringRequests().flatMap { it.duePayments() + it.paidPayments() }
            val incoming = requests.incomingRequests() + periods
            val sent = requests.sentRequests().filter { it.frequency == null }
            val legacyPayments = pubkyRepo.legacyPayments().toImmutableMap()
            val openChecks = withContext(bgDispatcher) { checks.all() }
            _uiState.update {
                it.copy(
                    incoming = incoming.withPaying(requests.paying.value).toImmutableList(),
                    sent = sent.toImmutableList(),
                    legacyPayments = legacyPayments,
                    checks = openChecks.toImmutableList(),
                    loadedAtMs = clock.nowMs(),
                )
            }
            hasLists = true
            true
        }.getOrElse { error ->
            // The wallet opens after the node, and has its lists once it read its feed; the next change notification
            // loads them. A closed wallet, as after a sign-out or an identity switch, shows none of those it had.
            if (error !is PaykitWalletClosedError) {
                Logger.warn("Failed to load payment requests", error, context = TAG)
                return@getOrElse hasLists
            }
            hasLists = false
            val isExpected = requests.isWalletExpected()
            _uiState.update {
                it.copy(
                    incoming = persistentListOf(),
                    sent = persistentListOf(),
                    legacyPayments = persistentMapOf(),
                    checks = persistentListOf(),
                    hasLoaded = !isExpected,
                )
            }
            !isExpected
        }
        _uiState.update { it.copy(hasLoaded = hasLoaded) }
    }

    // Paid from the tap on: neither paid again nor dismissed.
    private fun List<PaykitIncomingRequest>.withPaying(paying: Set<String>) = map {
        if (it.isOpen && it.key in paying) {
            it.copy(
                status = PaykitIncomingRequest.Status.BEING_PAID,
                awaitsAutomaticPayment = requests.isPayingAutomatically(it.key),
            )
        } else {
            it
        }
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
            val declined = runSuspendCatching { requests.dismiss(request) }.onFailure {
                Logger.error("Failed to decline a payment request", it, context = TAG)
                if (ToastEventBus.sendPaused(it, context)) return@onFailure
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
    /** The payments of Bitkit 3.2, by their IDs. */
    val legacyPayments: ImmutableMap<String, LegacyPaykitPayment> = persistentMapOf(),
    val hasLoaded: Boolean = false,
    /** Incoming requests with a decline in flight, by key. */
    val busyKeys: ImmutableSet<String> = persistentSetOf(),
    /** The payments that may already have been made and need checking. */
    val checks: ImmutableList<PaykitPaymentCheck> = persistentListOf(),
    /** When the requests were read, which says the ones expired by then and on which day each was sent. */
    val loadedAtMs: Long = 0,
) {
    /** Whether the list shows only its loading state. */
    val isLoadingScreen: Boolean get() = !hasLoaded && items.isEmpty()

    val items: ImmutableList<PaymentRequestItem>
        get() = (
            incoming.map { request ->
                PaymentRequestItem.from(
                    request = request,
                    needsCheck = checks.any { it.isFor(request) },
                    isBusy = request.key in busyKeys,
                )
            } + sent.map { PaymentRequestItem.from(it, loadedAtMs) } +
                legacyPayments.map { (id, payment) -> PaymentRequestItem.from(id, payment) }
            ).toImmutableList()

    /** The [items] the list shows. */
    val listed: ImmutableList<PaymentRequestItem> get() = items.filterNot { it.isUnlisted }.toImmutableList()

    /** The requests that wait for the user, also one Paykit can't open right now. */
    val waiting: ImmutableList<PaymentRequestItem>
        get() = items.filter { it.isIncoming && it.isActive }.toImmutableList()
}
