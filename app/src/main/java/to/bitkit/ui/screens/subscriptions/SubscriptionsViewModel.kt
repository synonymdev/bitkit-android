package to.bitkit.ui.screens.subscriptions

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurrenceUnit
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyProfile
import to.bitkit.models.USat
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitCreditQuestion
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitPaymentChecks
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitV01SubscriptionsNotice
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.hasCheckFor
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/** The subscriptions this identity pays and proposed, and its Allowances, reloaded when they change. */
@HiltViewModel
class SubscriptionsViewModel @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val requests: PaykitWalletRequests,
    private val allowances: PaykitWalletAllowances,
    private val checks: PaykitPaymentChecks,
    private val v01Notice: PaykitV01SubscriptionsNotice,
    private val pubkyRepo: PubkyRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "SubscriptionsViewModel"
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.contacts

    /** A received payment Paykit credits only once the user accepts the risk of counting it twice. */
    val creditQuestion: StateFlow<PaykitCreditQuestion?> = requests.creditQuestion

    private val _uiState = MutableStateFlow(SubscriptionsUiState())
    val uiState: StateFlow<SubscriptionsUiState> = _uiState.asStateFlow()

    // Kept until read: the cancel sheet outlives a rotation, so a cancel ending while it is recreated still closes it.
    private val _cancelled = Channel<String>(Channel.BUFFERED)

    /** The key of each subscription cancelled here, so its cancel sheet closes. */
    val cancelled: Flow<String> = _cancelled.receiveAsFlow()

    /** Each load's number: a load that finishes after a later one began is dropped, so older lists never win. */
    private val generation = AtomicLong()

    init {
        viewModelScope.launch {
            val showsNotice = withContext(bgDispatcher) { v01Notice.shouldShow() }
            _uiState.update { it.copy(showsV01Notice = showsNotice) }
        }
        viewModelScope.launch {
            // Subscribed before the first load, so a change while it runs loads again.
            merge(flowOf(Unit), requests.changes, allowances.updates).collect { load() }
        }
        viewModelScope.launch {
            // A Ring identity has no Paykit wallet, so it can't propose a subscription or an Allowance; checked as the
            // payment requests check it, once the repository has initialized and again on each sign-in change.
            pubkyRepo.awaitInitialization()
            combine(
                pubkyRepo.signIn,
                pubkyRepo.backupStateVersion,
                pubkyRepo.identityRefreshVersion,
            ) { _, _, _ -> pubkyRepo.isRingAdoptedIdentity() }.collect { isRing ->
                _uiState.update { it.copy(isUnavailable = isRing, isIdentityChecked = true) }
            }
        }
    }

    private suspend fun load() {
        val current = generation.incrementAndGet()
        runSuspendCatching {
            val recurring = requests.recurringRequests()
            val sent = requests.sentRequests().filter { it.frequency != null }
            val list = allowances.allowances()
            val checked = withContext(bgDispatcher) { checks.all().mapNotNull { it.key } }
            if (current != generation.get()) return@runSuspendCatching
            _uiState.update {
                it.copy(
                    paying = recurring.toImmutableList(),
                    proposed = sent.toImmutableList(),
                    allowances = list.toImmutableList(),
                    checkedHashes = checked.toImmutableSet(),
                )
            }
        }.onFailure {
            // The wallet opens after the node; the next change notification loads it. A closed wallet, after a
            // sign-out too, shows nothing of the identity before.
            if (it is PaykitWalletClosedError && current == generation.get()) {
                _uiState.update {
                    it.copy(
                        paying = persistentListOf(),
                        proposed = persistentListOf(),
                        allowances = persistentListOf(),
                        checkedHashes = persistentSetOf(),
                    )
                }
            }
            if (it !is PaykitWalletClosedError) Logger.warn("Failed to load subscriptions", it, context = TAG)
        }
        if (current == generation.get()) _uiState.update { it.copy(hasLoaded = true) }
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

    fun dismissV01Notice() {
        _uiState.update { it.copy(showsV01Notice = false) }
        viewModelScope.launch(bgDispatcher) { v01Notice.dismiss() }
    }

    /** Ends a subscription the user pays, or declines one proposed to them: no later period is due. */
    fun cancel(request: PaykitIncomingRequest) = act(request.key) { requests.decline(request.id) }

    /** Withdraws a subscription this identity proposed. */
    fun cancel(request: PaykitSentRequest) = act(request.id) { requests.cancelSentRequest(request.id) }

    private fun act(key: String, action: suspend () -> Unit) {
        if (key in _uiState.value.busyKeys) return
        _uiState.update { it.copy(busyKeys = (it.busyKeys + key).toImmutableSet()) }
        viewModelScope.launch {
            runSuspendCatching { action() }
                .onSuccess { _cancelled.send(key) }
                .onFailure { e ->
                    Logger.error("Failed to cancel subscription '$key'", e, context = TAG)
                    ToastEventBus.send(e)
                    _uiState.update { it.copy(failures = it.failures + 1) }
                }
            load()
            _uiState.update { it.copy(busyKeys = (it.busyKeys - key).toImmutableSet()) }
        }
    }
}

@Stable
data class SubscriptionsUiState(
    /** Recurring requests contacts sent this identity: proposals and the subscriptions it pays. */
    val paying: ImmutableList<PaykitIncomingRequest> = persistentListOf(),
    /** Subscriptions this identity proposed. */
    val proposed: ImmutableList<PaykitSentRequest> = persistentListOf(),
    val allowances: ImmutableList<PaykitAllowance> = persistentListOf(),
    val hasLoaded: Boolean = false,
    val showsV01Notice: Boolean = false,
    /** A Pubky Ring identity, which can't create subscriptions or Allowances. */
    val isUnavailable: Boolean = false,
    /** Whether [isUnavailable] is known; until then no create action shows. */
    val isIdentityChecked: Boolean = false,
    /** Subscriptions with a cancel in flight, by request key or sent ID. */
    val busyKeys: ImmutableSet<String> = persistentSetOf(),
    /** Failed cancels so far: the cancel swipe starts over on each, however fast it failed. */
    val failures: Int = 0,
    /** Requests whose payment may already have gone out and needs checking, by [PaykitPaymentCheck.key]. */
    val checkedHashes: ImmutableSet<String> = persistentSetOf(),
) {
    val active: List<PaykitIncomingRequest> get() = paying.filter { it.isRunning }

    /** Proposals still open to an answer. */
    val proposals: List<PaykitIncomingRequest> get() = paying.filter { it.isOpenProposal }

    val ended: List<PaykitIncomingRequest> get() = paying.filter { it !in active && it !in proposals }

    /** What the running subscriptions cost a month, in sats; null when one of them can't be priced so. */
    val monthlyCostSats: ULong?
        get() = active.fold(0uL as ULong?) { total, request ->
            val sats = request.sats ?: return@fold null
            val perMonth = request.recurrence?.let { monthlyCost(sats, it) } ?: return@fold null
            total?.let { USat(it) + USat(perMonth) }
        }

    fun needsCheck(request: PaykitIncomingRequest): Boolean = checkedHashes.hasCheckFor(request)

    /** A period can be paid now, and no earlier attempt may already have paid it. */
    fun canPay(request: PaykitIncomingRequest): Boolean =
        request.period != null && request.canAct && !needsCheck(request)
}

/** A proposal the user hasn't answered yet, held or blocked ones too: it can still be declined. */
internal val PaykitIncomingRequest.isOpenProposal: Boolean
    get() = !isSubscribed && status in OPEN_PROPOSAL

private val OPEN_PROPOSAL = setOf(
    PaykitIncomingRequest.Status.PAYABLE,
    PaykitIncomingRequest.Status.HELD,
    PaykitIncomingRequest.Status.BLOCKED,
)

/** A subscription this identity proposed runs until the payer declines or either side cancels. */
internal val PaykitSentRequest.isRunning: Boolean
    get() = status !in setOf(
        PaykitSentRequest.Status.DECLINED,
        PaykitSentRequest.Status.CANCELLED,
        PaykitSentRequest.Status.FAILED,
    )

private const val DAYS_PER_MONTH = 30uL
private const val WEEKS_PER_YEAR = 52uL
private const val MONTHS_PER_YEAR = 12uL

/** A period's amount as a month's cost: 30 days, 52 weeks a year, 12 months a year; null for other units. */
internal fun monthlyCost(sats: ULong, recurrence: Recurrence): ULong? {
    val every = recurrence.every.takeIf { it > 0uL } ?: return null
    return when (recurrence.unit) {
        RecurrenceUnit.DAY -> USat(sats) * USat(DAYS_PER_MONTH) / every
        RecurrenceUnit.WEEK -> USat(sats) * USat(WEEKS_PER_YEAR) / MONTHS_PER_YEAR / every
        RecurrenceUnit.MONTH -> sats / every
        RecurrenceUnit.YEAR -> sats / MONTHS_PER_YEAR / every
        RecurrenceUnit.MINUTE, RecurrenceUnit.HOUR -> null
    }
}
