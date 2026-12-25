package to.bitkit.ui.screens.subscriptions

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitSubscriptionAcceptance
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.isRecordsNotListed
import to.bitkit.services.paykit.toSubscription
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendDescribed
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/** The subscriptions this identity pays and created, reloaded when they change. */
@HiltViewModel
class SubscriptionsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val requests: PaykitWalletRequests,
    pubkyRepo: PubkyRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "SubscriptionsViewModel"
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.namedContacts

    private val _uiState = MutableStateFlow(SubscriptionsUiState())
    val uiState: StateFlow<SubscriptionsUiState> = _uiState.asStateFlow()

    /** Each load's number: a load that finishes after a later one began is dropped, so older lists never win. */
    private val generation = AtomicLong()

    // The received requests behind the subscriptions of [uiState], by ID.
    @Volatile
    private var received = emptyMap<String, PaykitIncomingRequest>()

    /** The store that gave the list, or failed to. Until the one that is open now did it is loading. */
    @Volatile
    private var listedStore: Long? = null

    init {
        viewModelScope.launch {
            // What was read from a store that is replaced goes at once.
            requests.storeVersion.drop(1).collect { clear(hasLoaded = false) }
        }
        viewModelScope.launch {
            // Subscribed before the first load, so a change while it runs loads again.
            merge(flowOf(Unit), requests.changes).collect { load() }
        }
    }

    private suspend fun load() {
        val current = generation.incrementAndGet()
        val store = requests.storeVersion.value
        fun isCurrent() = current == generation.get() && store == requests.storeVersion.value
        runSuspendCatching {
            val recurring = requests.recurringRequests()
            val sent = requests.sentRequests()
            val subscriptions = recurring.mapNotNull { it.toSubscription() } + sent.mapNotNull { it.toSubscription() }
            if (!isCurrent()) return@runSuspendCatching
            received = recurring.associateBy { it.key }
            listedStore = store
            _uiState.update { it.copy(subscriptions = subscriptions.toImmutableList(), hasLoaded = true) }
        }.onFailure {
            // The wallet opens after the node, and has its list once it read its feed; the next change notification
            // loads it. Until then what it gave last stays, unless none opens any more, as after a sign-out.
            val isExpected = it !is PaykitWalletClosedError || requests.isWalletExpected()
            if (it !is PaykitWalletClosedError) Logger.warn("Failed to load subscriptions", it, context = TAG)
            if (!isCurrent()) return@onFailure
            if (!isExpected) return@onFailure clear(hasLoaded = true)
            // Any other failure ends the loading.
            if (it !is PaykitWalletClosedError && !it.isRecordsNotListed()) listedStore = store
            _uiState.update { state -> state.copy(hasLoaded = listedStore == store) }
        }
    }

    private fun clear(hasLoaded: Boolean) {
        received = emptyMap()
        listedStore = null
        _uiState.update { it.copy(subscriptions = persistentListOf(), hasLoaded = hasLoaded) }
    }

    /** Subscribes to [subscription], proposed by a contact. */
    suspend fun subscribe(subscription: PaykitSubscription): Result<PaykitSubscriptionAcceptance> =
        finish("subscribe to", subscription) { requests.subscribe(received(subscription)) }

    /** Ends a subscription the user pays, or withdraws one they created: no later period is due. */
    suspend fun cancel(subscription: PaykitSubscription): Result<Unit> = finish("cancel", subscription) {
        if (subscription.isPayer) {
            requests.endSubscription(received(subscription).id)
        } else {
            requests.cancelSubscription(subscription.id)
        }
    }

    private fun received(subscription: PaykitSubscription) =
        received[subscription.id] ?: throw PaykitRequestsError.UnknownRequest()

    /** What the user swiped for is finished also once its sheet, and this ViewModel with it, is gone. */
    private suspend fun <T> finish(name: String, subscription: PaykitSubscription, action: suspend () -> T): Result<T> =
        viewModelScope.async {
            withContext(NonCancellable) {
                runSuspendCatching { action() }
                    .onFailure {
                        Logger.error("Failed to $name subscription '${subscription.id}'", it, context = TAG)
                        ToastEventBus.sendDescribed(it, context)
                    }
                    // What Paykit kept changes no list yet, which a wallet waiting for its server can be long to give.
                    .also { if (it.getOrNull() != PaykitSubscriptionAcceptance.Kept) load() }
            }
        }.await()
}

@Immutable
data class SubscriptionsUiState(
    /** The subscriptions contacts proposed, those the user pays or paid, and those the user created. */
    val subscriptions: ImmutableList<PaykitSubscription> = persistentListOf(),
    val hasLoaded: Boolean = false,
)
