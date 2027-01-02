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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import to.bitkit.R
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentCheck
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.isListIncomplete
import to.bitkit.services.paykit.logListRead
import to.bitkit.services.paykit.readingForList
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendPaused
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Clock

/** The requests this identity received and sent, reloaded when they change. */
@Suppress("LongParameterList")
@HiltViewModel
class PaymentRequestsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val requests: PaykitWalletRequests,
    private val allowances: PaykitWalletAllowances,
    private val walletService: PaykitWalletService,
    private val pubkyRepo: PubkyRepo,
    private val clock: Clock,
) : ViewModel() {
    companion object {
        private const val TAG = "PaymentRequestsViewModel"
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.namedContacts

    /** Whether there is nobody to ask yet; contacts still loading count as some, also those of a sign-in to come. */
    val hasNoContacts: StateFlow<Boolean> = combine(
        pubkyRepo.publicKey,
        pubkyRepo.awaitsSession,
        pubkyRepo.contactsLoadVersion,
        pubkyRepo.contacts,
    ) { publicKey, awaitsSession, loadVersion, contacts ->
        publicKey == null && !awaitsSession || loadVersion > 0 && contacts.isEmpty()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _uiState = MutableStateFlow(PaymentRequestsUiState())
    val uiState: StateFlow<PaymentRequestsUiState> = _uiState.asStateFlow()

    // The parts of the list, each read for itself, so that a request paid meanwhile offers no payment while another
    // part is still read. Above init, whose collectors can load before the constructor ends on an immediate dispatcher.
    private val receivedPart = ListPart(
        read = { isSoFar ->
            (if (isSoFar) requests.receivedSoFar() else requests.incomingRequests()) to openChecks()
        },
        change = { (received, checks), dismissed ->
            val listed = received.withDismissed(dismissed)
            copy(incoming = incoming(listed, incoming.filter { it.period != null }), checks = checks)
        },
        behind = { copy(incoming = incoming.map { if (it.period == null) it.behind() else it }.toImmutableList()) },
    )
    private val parts = listOf(
        receivedPart,
        ListPart(
            // Each period of a subscription is paid as a request of its own; Subscriptions shows the subscriptions.
            // They are read first: what was sent is kept in a file, and is shown only while a wallet is open or opens.
            read = { isSoFar ->
                val recurring = if (isSoFar) requests.recurringSoFar().requests else requests.recurringRequests()
                val periods = recurring.flatMap { it.duePayments() + it.paidPayments() }
                val read = requests.sentForLists()
                val sent = read.requests.filter { it.frequency == null }
                val isHistoryLoading = !isSoFar && sent.isEmpty() && requests.isHistoryLoading()
                OtherLists(periods, sent, read.atMs, isHistoryLoading) to openChecks()
            },
            change = { (lists, checks), dismissed ->
                val periods = lists.periods.withDismissed(dismissed)
                copy(
                    incoming = incoming(incoming.filter { it.period == null }, periods),
                    sent = lists.sent.toImmutableList(),
                    sentLoadedAtMs = lists.sentAtMs,
                    isHistoryLoading = lists.isHistoryLoading,
                    checks = checks,
                )
            },
            behind = {
                copy(
                    // A record still to come may say that a period was paid, so none is offered until then.
                    incoming = incoming.map { if (it.period != null) it.behind().copy(isUnread = true) else it }
                        .toImmutableList(),
                    sent = sent.map { it.behind(sentLoadedAtMs) }.toImmutableList(),
                )
            },
        ),
        ListPart(
            // What keeps the requests from being read says nothing about the payments of 3.2. Those too are shown only
            // while a wallet is open or opens, which the checks tell.
            isLegacy = true,
            read = { pubkyRepo.legacyPayments().also { openChecks() } },
            change = { payments, _ ->
                copy(legacyPayments = payments.orEmpty().toImmutableMap(), awaitsLegacyPayments = payments == null)
            },
            behind = { this },
        ),
    )

    init {
        viewModelScope.launch {
            // Before the loads: what was read from a store that is replaced goes at once, whatever they wait for.
            requests.storeVersion.drop(1).collect { _uiState.update { it.cleared(hasLoaded = false) } }
        }
        for (part in parts) {
            viewModelScope.launch {
                // Subscribed before the first load, so a change during it, as the wallet opening, still reloads;
                // changes during a load fold into one more. Not `merge`: its channel drops no change, conflated or not.
                requests.changes.onStart { emit(Unit) }.conflate().collect { part.load() }
            }
        }
        viewModelScope.launch {
            // At once, as a read of the whole list can take seconds, and wherever it was dismissed: each screen has a
            // list of its own.
            var seen = requests.dismissed.value.size
            requests.dismissed.collect { dismissed ->
                val added = dismissed.drop(seen)
                seen = dismissed.size
                _uiState.update { it.copy(incoming = it.incoming.withDismissed(added).toImmutableList()) }
            }
        }
        viewModelScope.launch {
            // The Allowances decide which of the received requests are paid without asking the user.
            allowances.changes.conflate().collect { receivedPart.load() }
        }
        viewModelScope.launch {
            // A load started now would wait for the payment to end, so its request changes here. So does one that just
            // expired, as the load can wait for what a payment left under way.
            merge(requests.paying, requests.changes).collect {
                _uiState.update { it.copy(incoming = it.incoming.asOfNow().toImmutableList()) }
            }
        }
    }

    private class OtherLists(
        val periods: List<PaykitIncomingRequest>,
        val sent: List<PaykitSentRequest>,
        val sentAtMs: Long,
        val isHistoryLoading: Boolean,
    )

    private suspend fun load() = coroutineScope { parts.forEach { launch { it.load() } } }

    private inner class ListPart<T>(
        /** Whether the part is the payments of 3.2, which an empty list waits for until they were read once. */
        private val isLegacy: Boolean = false,
        /** Reads the part, or while its list isn't complete what that has so far. */
        private val read: suspend (isSoFar: Boolean) -> T,
        /** Takes what was read, which can still list as open what the user dismissed meanwhile, given by its keys. */
        private val change: PaymentRequestsUiState.(T, List<String>) -> PaymentRequestsUiState,
        /** Keeps what the part gave whole, with nothing in it expiring from now on: a record to come may say more. */
        private val behind: PaymentRequestsUiState.() -> PaymentRequestsUiState,
    ) {
        // One load at a time, so one that read earlier never shows over one that read later.
        private val mutex = Mutex()

        /** The store that gave this part. Until the one that is open now did it is loading. */
        private var store: Long? = null

        /** The store that gave this part whole, which stays while a later list of it isn't complete. */
        private var wholeStore: Long? = null

        fun isFrom(store: Long) = this.store == store

        suspend fun load() = mutex.withLock {
            val current = requests.storeVersion.value
            val dismissedBefore = requests.dismissed.value.size
            runSuspendCatching {
                val list = readingForList { read(false) }
                store = current
                wholeStore = current
                showRead(list, current, dismissedBefore)
            }.onFailure { error ->
                // The wallet opens after the node, and has its lists once it read its feed; the next change
                // notification loads them. Until then what it gave last stays, unless none opens any more, as after a
                // sign-out.
                val isLasting = PaykitWalletService.isLasting(error)
                if (error !is PaykitWalletClosedError) {
                    error.logListRead(TAG) { Logger.warn("Failed to load payment requests", error, context = TAG) }
                    // A failed read says nothing of what there is, unless none works later either. The payments of 3.2
                    // keep an empty list loading by themselves.
                    if (isLegacy || isLasting) store = current
                    // The reads of the requests see to that themselves, and so do those of the next store.
                    if (isLegacy && !isLasting && requests.storeVersion.value == current) requests.reloadLater()
                } else if (!requests.isWalletExpected()) {
                    store = null
                    wholeStore = null
                    return@onFailure show(current) { it.cleared(hasLoaded = true) }
                }
                // The payments of 3.2 come only with a sign-in, also when its end closed the wallet. Without one that
                // wallet stays closed, so nothing waits for its lists or older payments either.
                val lacksSignIn = pubkyRepo.lacksSignIn
                val staysClosed = lacksSignIn && error is PaykitWalletClosedError
                val isLegacyUnread = isLegacy && wholeStore != current
                // Nothing waits either for payments of 3.2 that no read brings any more.
                val endsLegacy = lacksSignIn || isLegacy && isLasting
                show(current) {
                    it.copy(
                        hasLoaded = hasLists(current) || staysClosed,
                        awaitsLegacyPayments = (it.awaitsLegacyPayments || isLegacyUnread) && !endsLegacy,
                        isHistoryLoading = it.isHistoryLoading && !staysClosed,
                    )
                }
                if (!error.isListIncomplete()) return@onFailure
                if (wholeStore == current) show(current) { it.behind() } else showSoFar(current)
            }
        }

        private suspend fun showSoFar(store: Long) = runSuspendCatching {
            val dismissedBefore = requests.dismissed.value.size
            showRead(readingForList { read(true) }, store, dismissedBefore)
        }.onFailure { Logger.warn("Failed to load the payment requests there are so far", it, context = TAG) }

        private fun showRead(list: T, store: Long, dismissedBefore: Int) {
            val readAtMs = clock.nowMs()
            val dismissed = requests.dismissed.value.drop(dismissedBefore)
            show(store) { it.change(list, dismissed).copy(hasLoaded = hasLists(store), loadedAtMs = readAtMs) }
        }
    }

    // The warnings that hold a request back, so they come with the requests. Null while one can be missing. A wallet
    // that closed meanwhile ends the load as it does for the requests.
    private suspend fun openChecks() = runSuspendCatching { walletService.warnedPayments().toImmutableList() }
        .onFailure {
            if (it is PaykitWalletClosedError) throw it
            Logger.warn("Failed to read which payments may have gone out", it, context = TAG)
        }
        .getOrNull()

    private fun hasLists(store: Long) = parts.all { it.isFrom(store) }

    // What was read from a store that is replaced by now counts no more.
    private fun show(store: Long, change: (PaymentRequestsUiState) -> PaymentRequestsUiState) =
        _uiState.update { if (requests.storeVersion.value == store) change(it) else it }

    private fun PaymentRequestsUiState.cleared(hasLoaded: Boolean) = copy(
        incoming = persistentListOf(),
        sent = persistentListOf(),
        legacyPayments = persistentMapOf(),
        awaitsLegacyPayments = false,
        checks = persistentListOf(),
        isHistoryLoading = false,
        hasLoaded = hasLoaded,
    )

    // As the next read lists them: a request declined, and no longer the due period of a subscription. First as they
    // are now: one read while its payment was under way, which was never made, would be open again after this. So would
    // one whose payment is still under way, once that turns out never made.
    private fun List<PaykitIncomingRequest>.withDismissed(keys: List<String>) = asOfNow().mapNotNull {
        when {
            it.key !in keys -> it
            !it.isOpen -> it.declined()
            it.isDuePeriod -> null
            else -> it.copy(status = PaykitIncomingRequest.Status.DECLINED, awaitsAutomaticPayment = false)
        }
    }

    private fun PaykitIncomingRequest.behind() = copy(mayBeBehind = true)

    private fun PaykitSentRequest.behind(shownAtMs: Long) =
        if (PaymentRequestDisplay.isActive(this, shownAtMs)) copy(isRecordUnloaded = true) else this

    private fun incoming(received: List<PaykitIncomingRequest>, periods: List<PaykitIncomingRequest>) =
        (received + periods).asOfNow().toImmutableList()

    // Paid from the tap on: neither paid again nor dismissed, unless Paykit was never told to pay it. Nor is one that
    // expired. One dismissed meanwhile is then as [withDismissed] leaves it.
    private fun List<PaykitIncomingRequest>.asOfNow(): List<PaykitIncomingRequest> {
        val paying = requests.paying.value
        val nowMs = clock.nowMs()
        return mapNotNull {
            val before = it.statusBeforePayment
            val isDismissed = before == PaykitIncomingRequest.Status.DECLINED
            when {
                it.isOpen && it.key in paying -> it.copy(
                    status = PaykitIncomingRequest.Status.BEING_PAID,
                    awaitsAutomaticPayment = requests.isPayingAutomatically(it.key),
                    statusBeforePayment = it.status,
                )

                before != null && it.key !in paying && requests.wasNeverMade(it.key) -> it.copy(
                    status = before,
                    awaitsAutomaticPayment = it.awaitsAutomaticPayment && !isDismissed,
                    statusBeforePayment = null,
                ).takeUnless { period -> isDismissed && period.isDuePeriod }?.shown(nowMs, isBeingPaid = false)

                else -> it.shown(nowMs, isBeingPaid = false)
            }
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
            if (declined.isSuccess) {
                viewModelScope.launch { load() }
            } else {
                load()
            }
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
    /** Whether there are some that can't be shown yet. */
    val awaitsLegacyPayments: Boolean = false,
    val hasLoaded: Boolean = false,
    /** Whether older payments are still to load, so that a list without any may only be unfinished. */
    val isHistoryLoading: Boolean = false,
    /** Incoming requests with a decline in flight, by key. */
    val busyKeys: ImmutableSet<String> = persistentSetOf(),
    /** The payments that may already have been made and need checking, null while they can't all be read. */
    val checks: ImmutableList<PaykitPaymentCheck>? = persistentListOf(),
    /** When a part of the list was last read, which says under which heading each payment belongs. */
    val loadedAtMs: Long = 0,
    /** When the sent requests were last read, which says the ones expired by then. */
    val sentLoadedAtMs: Long = 0,
) {
    /** Whether the list shows only its loading state. */
    val isLoadingScreen: Boolean
        get() = (!hasLoaded || awaitsLegacyPayments || isHistoryLoading) && listed.isEmpty()

    val items: ImmutableList<PaymentRequestItem>
        get() = (
            incoming.map { request ->
                PaymentRequestItem.from(
                    request = request,
                    // One that can't be ruled out holds each request back that could be paid.
                    needsCheck = checks?.any { it.isFor(request) } ?: request.isOpen,
                    isBusy = request.key in busyKeys,
                )
            } + sent.map { PaymentRequestItem.from(it, sentLoadedAtMs) } +
                legacyPayments.map { (id, payment) -> PaymentRequestItem.from(id, payment) }
            ).toImmutableList()

    /** The [items] the list shows. */
    val listed: ImmutableList<PaymentRequestItem> get() = items.filterNot { it.isUnlisted }.toImmutableList()

    /** The requests that wait for the user, also one Paykit can't open right now. */
    val waiting: ImmutableList<PaymentRequestItem>
        get() = items.filter { it.isIncoming && it.isActive }.toImmutableList()
}
