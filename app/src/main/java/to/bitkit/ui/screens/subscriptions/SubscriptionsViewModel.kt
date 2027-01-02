package to.bitkit.ui.screens.subscriptions

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitActionsUnderWay
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Done
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitRecurringRead
import to.bitkit.services.paykit.PaykitRequestSender.Companion.ANSWER_WAIT
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSentRead
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitSubscriptionAcceptance
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.isListIncomplete
import to.bitkit.services.paykit.logListRead
import to.bitkit.services.paykit.readingForList
import to.bitkit.services.paykit.toSubscription
import to.bitkit.services.paykit.withoutPaidWith
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendDescribed
import to.bitkit.ui.utils.sendUnconfirmed
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** The subscriptions this identity pays and created, reloaded when they change. */
@HiltViewModel
class SubscriptionsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val requests: PaykitWalletRequests,
    private val actions: PaykitActionsUnderWay,
    private val pubkyRepo: PubkyRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "SubscriptionsViewModel"
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.namedContacts

    private val _uiState = MutableStateFlow(SubscriptionsUiState())
    val uiState: StateFlow<SubscriptionsUiState> = _uiState.asStateFlow()

    /** What is under way now, also what a sheet closed since began. */
    val underWay: StateFlow<ImmutableMap<Subject, Action>> = actions.actions

    /** Where the first payment of the subscription accepted in this sheet is. */
    enum class FirstPayment {
        /** The sheet for it takes this one's place as soon as it can. */
        OPENING,

        /** This sheet gave up on it, so it stays in the list and is paid with a swipe of its own. */
        LEFT,
    }

    private val _firstPayment = MutableStateFlow<FirstPayment?>(null)

    /** Kept here, as this sheet can be drawn anew before the payment's sheet is there: see [onSheetGone]. */
    val firstPayment: StateFlow<FirstPayment?> = _firstPayment.asStateFlow()

    /** When [FirstPayment.OPENING] began, by [SystemClock.elapsedRealtime]. */
    private var openingAtMs: Long? = null

    /** The sign-in of the last swipe, see [PaykitActionsUnderWay.signIn]. */
    private var swipedIn = 0

    /** Tells of an action that went through. */
    val wentThrough: SharedFlow<Done> = actions.wentThrough

    /** Each load's number: a load that finishes after a later one began is dropped, so older lists never win. */
    private val generation = AtomicLong()

    // The received requests behind the subscriptions of [uiState], by ID.
    @Volatile
    private var received = emptyMap<String, PaykitIncomingRequest>()

    /** The store that gave the list. Until the one that is open now did it is loading. */
    @Volatile
    private var listedStore: Long? = null

    init {
        viewModelScope.launch {
            // What was read from a store that is replaced goes at once.
            requests.storeVersion.drop(1).collect { clear(hasLoaded = false) }
        }
        viewModelScope.launch {
            showLast()
            // Subscribed before the first load, so a change while it runs loads again.
            merge(flowOf(Unit), requests.changes).collect { load() }
        }
    }

    // Until the wallet gives its lists, which can take as long as its server lets another call wait.
    private suspend fun showLast() {
        val store = requests.storeVersion.value
        // One that can't be read now is read again by the load.
        val (recurring, sent) = runSuspendCatching { requests.lastSubscriptions() }.getOrNull() ?: return
        if (store != requests.storeVersion.value) return
        show(recurring.requests, subscriptionsOf(recurring, sent), hasLoaded = false)
    }

    private fun subscriptionsOf(recurring: PaykitRecurringRead, sent: PaykitSentRead) =
        recurring.requests.mapNotNull { it.toSubscription()?.asReadAt(recurring.atMs) } +
            sent.requests.mapNotNull { it.toSubscription()?.asReadAt(sent.atMs) }

    private fun show(
        recurring: List<PaykitIncomingRequest>,
        subscriptions: List<PaykitSubscription>,
        hasLoaded: Boolean,
    ) {
        received = recurring.associateBy { it.key }
        _uiState.update { it.copy(subscriptions = subscriptions.toImmutableList(), hasLoaded = hasLoaded) }
    }

    /**
     * Reads the subscriptions, which show unless a newer read began. Null when they couldn't be read. [decides] when
     * more than what shows goes by them: then it waits for no payment, see [readingForList].
     */
    private suspend fun load(decides: Boolean = false): List<PaykitSubscription>? {
        val current = generation.incrementAndGet()
        val store = requests.storeVersion.value
        fun isCurrent() = current == generation.get() && store == requests.storeVersion.value
        return runSuspendCatching {
            val (recurring, sent) = reading(decides) { requests.recurringForLists() to requests.sentForLists() }
            val subscriptions = subscriptionsOf(recurring, sent)
            if (isCurrent()) {
                listedStore = store
                show(recurring.requests, subscriptions, hasLoaded = true)
            }
            subscriptions
        }.onFailure {
            // The wallet opens after the node, and has its list once it read its feed; the next change notification
            // loads it. Until then what it gave last stays, unless none opens any more, as after a sign-out.
            val isExpected = it !is PaykitWalletClosedError || requests.isWalletExpected()
            if (it !is PaykitWalletClosedError) {
                it.logListRead(TAG) { Logger.warn("Failed to load subscriptions", it, context = TAG) }
            }
            if (!isCurrent()) return@onFailure
            if (!isExpected) return@onFailure clear(hasLoaded = true)
            // A failed read says nothing of what there is, unless none works later either.
            if (PaykitWalletService.isLasting(it)) listedStore = store
            _uiState.update { state -> state.copy(hasLoaded = listedStore == store) }
            if (it.isListIncomplete()) showSoFar(store, decides, ::isCurrent)
        }.getOrNull()
    }

    // What the wallet has while it hasn't read all its records.
    private suspend fun showSoFar(store: Long, decides: Boolean, isCurrent: () -> Boolean) = runSuspendCatching {
        val (recurring, sent) = reading(decides) { requests.recurringSoFar() to requests.sentForLists() }
        val subscriptions = subscriptionsOf(recurring, sent)
        if (isCurrent()) show(recurring.requests, subscriptions, hasLoaded = listedStore == store)
    }.onFailure { Logger.warn("Failed to load the subscriptions there are so far", it, context = TAG) }

    // What only decides shows no payment that wasn't listed before, so it asks for no payments.
    private suspend fun <T> reading(decides: Boolean, read: suspend () -> T): T =
        if (decides) withoutPaidWith(read) else readingForList(read)

    private fun clear(hasLoaded: Boolean) {
        received = emptyMap()
        listedStore = null
        _uiState.update { it.copy(subscriptions = persistentListOf(), hasLoaded = hasLoaded) }
    }

    /**
     * Subscribes to [subscription], proposed by a contact. Null while another action on it is under way. The user is
     * told that Paykit kept it for later only while its sheet [isShown]. It fails while the profile or that contact is
     * being deleted, and until the contact's removal arrived. What a sign-in accepted that ended meanwhile is no longer
     * available.
     */
    suspend fun subscribe(
        subscription: PaykitSubscription,
        isShown: () -> Boolean = { true },
    ): Result<PaykitSubscriptionAcceptance>? {
        swipedIn = actions.signIn
        val result = finish(Action.ACCEPT, subscription) {
            // Under way already, so a deletion that begins now sees it: see [PaykitWalletRequests.runningSubscriptions]
            // and [PaykitWalletRequests.activeSubscriptions].
            val isDeleting = pubkyRepo.isDeletingProfile() || pubkyRepo.isDeletingContact(subscription.counterparty)
            if (isDeleting) throw PaykitWalletClosedError()
            requests.subscribe(received(subscription)).also {
                if (it == PaykitSubscriptionAcceptance.Kept) tellUnconfirmed(subscription, isShown)
            }
        }
        return if (isSignedInAsSwiped()) result else Result.failure(PaykitRequestsError.Unavailable())
    }

    /**
     * How much of [ANSWER_WAIT] is left for the acceptance of [subject], or for its first payment to open. Each step
     * begins it anew. It passes also while the app is in the background, where this sheet's own wait can stand still.
     */
    fun timeLeft(subject: Subject): Duration = timeLeftSince(openingAtMs ?: actions.steppedAtMs(subject))

    private fun timeLeftSince(sinceMs: Long?): Duration {
        if (sinceMs == null) return Duration.ZERO
        return ANSWER_WAIT - (SystemClock.elapsedRealtime() - sinceMs).milliseconds
    }

    /** The first payment of [subject] is to open its sheet. False once this sheet gave up on it, or should have. */
    fun openFirstPayment(subject: Subject): Boolean {
        if (!timeLeft(subject).isPositive() || !_firstPayment.compareAndSet(null, FirstPayment.OPENING)) return false
        openingAtMs = SystemClock.elapsedRealtime()
        return true
    }

    /** Whether the first payment's sheet may still take this one's place: asked right before it does. */
    fun isFirstPaymentWanted(): Boolean = isFirstPaymentOpening() && timeLeftSince(openingAtMs).isPositive()

    private fun isFirstPaymentOpening() = _firstPayment.value == FirstPayment.OPENING && isSignedInAsSwiped()

    /** Whether nobody signed out since the last swipe. */
    fun isSignedInAsSwiped(): Boolean = swipedIn == actions.signIn

    /** Gives up on the first payment, as its sheet couldn't open or takes too long. */
    fun leaveFirstPayment() = _firstPayment.update { FirstPayment.LEFT }

    /** The first payment opens only in place of the sheet that was swiped, not of one drawn anew. */
    fun onSheetGone() {
        _firstPayment.compareAndSet(FirstPayment.OPENING, FirstPayment.LEFT)
    }

    /**
     * Ends a subscription the user pays, or withdraws one they created: no later period is due. Null while another
     * action on it is under way. The user is told as by [subscribe].
     */
    suspend fun cancel(
        subscription: PaykitSubscription,
        isShown: () -> Boolean = { true },
    ): Result<Unit>? = finish(Action.END, subscription) {
        val isKept = if (subscription.isPayer) {
            requests.endSubscription(received(subscription).id)
        } else {
            requests.cancelSubscription(subscription.id)
        }
        if (isKept) tellUnconfirmed(subscription, isShown)
    }

    private suspend fun tellUnconfirmed(subscription: PaykitSubscription, isShown: () -> Boolean) =
        tellUnconfirmed(Subject.Subscription(subscription.id), isShown)

    /** Tells the user once, while its sheet [isShown], that Paykit hasn't confirmed what is under way on [subject]. */
    suspend fun tellUnconfirmed(subject: Subject, isShown: () -> Boolean = { true }) {
        if (isShown() && actions.tellsUnconfirmed(subject)) ToastEventBus.sendUnconfirmed(context)
    }

    /** Whether Paykit accepted [subject], see [PaykitActionsUnderWay.isAccepted], also once its lists were read. */
    fun isAccepted(subject: Subject): Boolean = isFirstPaymentOpening() || actions.isAccepted(subject)

    private fun received(subscription: PaykitSubscription) =
        received[subscription.id] ?: throw PaykitRequestsError.UnknownRequest()

    /** What the user swiped for is finished also once its sheet, and this ViewModel with it, is gone. */
    private suspend fun <T> finish(
        action: Action,
        subscription: PaykitSubscription,
        call: suspend () -> T,
    ): Result<T>? = viewModelScope.async {
        actions.run(
            action = action,
            on = Subject.Subscription(subscription.id),
            // What Paykit kept changes no list yet, which a wallet waiting for its server can be long to give.
            isListed = { it != PaykitSubscriptionAcceptance.Kept && isChanged(subscription) },
            onFailed = { ToastEventBus.sendDescribed(it, context) },
        ) {
            runSuspendCatching { call() }.onFailure {
                val name = action.name.lowercase()
                Logger.error("Failed to $name subscription '${subscription.id}'", it, context = TAG)
            }.getOrThrow()
        }?.onFailure { viewModelScope.launch { load() } }
    }.await()

    private suspend fun isChanged(before: PaykitSubscription): Boolean {
        val subscriptions = load(decides = true) ?: return false
        return subscriptions.firstOrNull { it.id == before.id }?.state != before.state
    }
}

@Immutable
data class SubscriptionsUiState(
    /** The subscriptions contacts proposed, those the user pays or paid, and those the user created. */
    val subscriptions: ImmutableList<PaykitSubscription> = persistentListOf(),
    /** Whether the wallet gave them to this screen. Before that they are as last read, if they were. */
    val hasLoaded: Boolean = false,
)
