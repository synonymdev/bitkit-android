package to.bitkit.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.PaymentType
import dagger.hilt.android.lifecycle.HiltViewModel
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
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.data.SettingsStore
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.isFromHardwareWallet
import to.bitkit.ext.isReplacedSentTransaction
import to.bitkit.ext.isTransfer
import to.bitkit.ext.rawId
import to.bitkit.ext.scopedId
import to.bitkit.ext.timestamp
import to.bitkit.ext.txType
import to.bitkit.ext.walletId
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.PubkyProfile
import to.bitkit.models.WalletScope
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitPaymentCheck
import to.bitkit.services.paykit.PaykitPaymentChecks
import to.bitkit.services.paykit.PaykitReceiptStatus
import to.bitkit.services.paykit.PaykitReceipts
import to.bitkit.services.paykit.PaykitUsdtContacts
import to.bitkit.ui.screens.wallets.activity.components.ActivityTab
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class ActivityListViewModel @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val activityRepo: ActivityRepo,
    private val hwWalletRepo: HwWalletRepo,
    pubkyRepo: PubkyRepo,
    settingsStore: SettingsStore,
    paykitPaymentChecks: PaykitPaymentChecks,
    paykitUsdtContacts: PaykitUsdtContacts,
    paykitReceipts: PaykitReceipts,
) : ViewModel() {
    private val _filteredActivities = MutableStateFlow<ImmutableList<Activity>?>(null)
    val filteredActivities = _filteredActivities.asStateFlow()

    private val _lightningActivities = MutableStateFlow<ImmutableList<Activity>?>(null)
    val lightningActivities = _lightningActivities.asStateFlow()

    private val _onchainActivities = MutableStateFlow<ImmutableList<Activity>?>(null)
    val onchainActivities = _onchainActivities.asStateFlow()

    private val _latestActivities = MutableStateFlow<ImmutableList<Activity>?>(null)
    private val _persistedActivityIds = MutableStateFlow<Set<String>>(emptySet())
    private val _persistedHardwareIds = MutableStateFlow<Set<String>>(emptySet())

    // Merge the device's watch-only hardware-wallet activity into the home list,
    // newest first, capped at the same limit as the on-chain/lightning list.
    val latestActivities: StateFlow<ImmutableList<Activity>?> = combine(
        _latestActivities,
        hwWalletRepo.activities,
        _persistedActivityIds,
    ) { localActivities, hardwareActivities, persistedActivityIds ->
        val visibleHardwareActivities = hardwareActivities.excludingPersisted(persistedActivityIds)
        if (localActivities == null && visibleHardwareActivities.isEmpty()) {
            null
        } else {
            (localActivities.orEmpty() + visibleHardwareActivities)
                .sortedByDescending { it.timestamp() }
                .take(SIZE_LATEST)
                .toImmutableList()
        }
    }.stateInScope(null)

    // Collected always, as [usdtContacts] is, so no screen starts with the names of the identity signed in before.
    val contacts: StateFlow<ImmutableList<PubkyProfile>> =
        combine(
            pubkyRepo.contacts,
            settingsStore.isPaykitEnabled.map {
                PaykitFeatureFlags.isUiEnabled(it) && PaykitFeatureFlags.arePaymentsAvailable
            },
        ) { contacts, isPaykitEnabled ->
            if (isPaykitEnabled) contacts.toImmutableList() else persistentListOf<PubkyProfile>()
        }.stateInScope(persistentListOf(), SharingStarted.Eagerly)

    private val arePaykitPaymentsOn = settingsStore.isPaykitEnabled.map {
        PaykitFeatureFlags.isUiEnabled(it) && PaykitFeatureFlags.arePaymentsAvailable
    }

    /** The payments Paykit keeps as possibly paid, which their activity shows while Paykit payments are on. */
    val paykitPaymentChecks: StateFlow<ImmutableList<PaykitPaymentCheck>> =
        combine(paykitPaymentChecks.checks, arePaykitPaymentsOn) { checks, isOn ->
            if (isOn) checks.toImmutableList() else persistentListOf()
        }.flowOn(bgDispatcher).stateInScope(persistentListOf())

    // The saved key counts too while its session can't be restored.
    private val identity = combine(pubkyRepo.publicKey, pubkyRepo.readOnlyProfile) { publicKey, readOnlyProfile ->
        publicKey ?: readOnlyProfile?.publicKey
    }

    /**
     * The contact each USDT transfer this identity paid through Paykit went to, by transfer ID, while Paykit payments
     * are on.
     */
    val usdtContacts: StateFlow<ImmutableMap<String, String>> =
        combine(paykitUsdtContacts.contacts(identity), arePaykitPaymentsOn) { contacts, isOn ->
            if (isOn) contacts.toImmutableMap() else persistentMapOf()
        }.flowOn(bgDispatcher).stateInScope(persistentMapOf(), SharingStarted.Eagerly)

    /**
     * How far the receipt of each payment received through Paykit got, by payment hash, on-chain address or USDT
     * transfer ID, lowercase, while Paykit payments are on.
     */
    val receiptStatuses: StateFlow<ImmutableMap<String, PaykitReceiptStatus>> =
        combine(paykitReceipts.statuses, arePaykitPaymentsOn) { statuses, isOn ->
            if (isOn) statuses.toImmutableMap() else persistentMapOf()
        }.flowOn(bgDispatcher).stateInScope(persistentMapOf())

    val availableTags: StateFlow<ImmutableList<String>> =
        activityRepo.state.map { it.tags }.stateInScope(persistentListOf())

    val hardwareIds: StateFlow<ImmutableSet<String>> = combine(
        hwWalletRepo.activities,
        _persistedHardwareIds,
    ) { activities, persistedHardwareIds ->
        (activities.map { it.scopedId() } + persistedHardwareIds)
            .toImmutableSet()
    }
        .stateInScope(persistentSetOf())

    private val _filters = MutableStateFlow(ActivityFilters())

    // individual filters for UI
    val searchText: StateFlow<String> = _filters.map { it.searchText }.stateInScope("")
    val startDate: StateFlow<Long?> = _filters.map { it.startDate }.stateInScope(null)
    val endDate: StateFlow<Long?> = _filters.map { it.endDate }.stateInScope(null)
    val selectedTags: StateFlow<ImmutableSet<String>> = _filters.map { it.tags.toImmutableSet() }.stateInScope(
        persistentSetOf()
    )
    val selectedTab: StateFlow<ActivityTab> = _filters.map { it.tab }.stateInScope(ActivityTab.ALL)

    fun setSearchText(text: String) = _filters.update { it.copy(searchText = text) }

    fun setTab(tab: ActivityTab) = _filters.update { it.copy(tab = tab) }

    fun toggleTag(tag: String) = _filters.update {
        val newTags = if (tag in it.tags) it.tags - tag else it.tags + tag
        it.copy(tags = newTags)
    }

    init {
        observeActivities()
        observeFilters()
        resync()
    }

    fun resolvePublishedRbfActivity(activity: Activity): Activity = activityRepo.resolvePublishedRbfActivity(activity)

    fun resync() = viewModelScope.launch {
        activityRepo.syncActivities()
    }

    private fun observeActivities() = viewModelScope.launch {
        activityRepo.activitiesChanged.collect {
            refreshActivityState()
        }
    }

    private fun observeFilters() = viewModelScope.launch {
        @OptIn(FlowPreview::class)
        combine(
            _filters.map { it.searchText }.debounce(300),
            _filters.map { it.copy(searchText = "") },
            activityRepo.activitiesChanged,
            hwWalletRepo.activities,
            _persistedActivityIds,
        ) { debouncedSearch, filtersWithoutSearch, _, hardwareActivities, persistedActivityIds ->
            val filters = filtersWithoutSearch.copy(searchText = debouncedSearch)
            fetchFilteredActivities(filters)?.let { activities ->
                (activities + hardwareActivities.excludingPersisted(persistedActivityIds).filteredWith(filters))
                    .sortedByDescending { it.timestamp() }
            }
        }.collect { activities ->
            _filteredActivities.update { activities?.toImmutableList() }
        }
    }

    private fun List<Activity>.filteredWith(filters: ActivityFilters): List<Activity> {
        if (filters.tags.isNotEmpty() || filters.tab == ActivityTab.OTHER) return emptyList()

        val minTimestamp = filters.startDate?.let { (it / 1000).toULong() }
        val maxTimestamp = filters.endDate?.let { (it / 1000).toULong() }

        return filter { activity ->
            val matchesTab = when (filters.tab) {
                ActivityTab.SENT -> activity.txType() == PaymentType.SENT
                ActivityTab.RECEIVED -> activity.txType() == PaymentType.RECEIVED
                else -> true
            }
            val matchesSearch = filters.searchText.isEmpty() ||
                activity.rawId().contains(filters.searchText, ignoreCase = true)
            val timestamp = activity.timestamp()
            val matchesDate = (minTimestamp == null || timestamp >= minTimestamp) &&
                (maxTimestamp == null || timestamp <= maxTimestamp)
            matchesTab && matchesSearch && matchesDate
        }
    }

    private fun List<Activity>.excludingPersisted(persistedActivityIds: Set<String>) = filterNot {
        it.scopedId() in persistedActivityIds
    }

    private suspend fun refreshActivityState() {
        val all = activityRepo.getActivities(walletId = null, filter = ActivityFilter.ALL).getOrNull() ?: emptyList()
        val filtered = filterOutReplacedSentTransactions(all)
        _persistedActivityIds.update { filtered.map { it.scopedId() }.toSet() }
        _persistedHardwareIds.update {
            filtered.filter { it.isFromHardwareWallet() }.map { it.scopedId() }.toSet()
        }
        _latestActivities.update { filtered.take(SIZE_LATEST).toImmutableList() }
        _lightningActivities.update {
            filtered.filterIsInstance<Activity.Lightning>()
                .filter { it.v1.walletId == WalletScope.default }
                .toImmutableList()
        }
        _onchainActivities.update {
            filtered.filterIsInstance<Activity.Onchain>()
                .filter { it.v1.walletId == WalletScope.default }
                .toImmutableList()
        }
    }

    private suspend fun fetchFilteredActivities(filters: ActivityFilters): List<Activity>? {
        val txType = when (filters.tab) {
            ActivityTab.SENT -> PaymentType.SENT
            ActivityTab.RECEIVED -> PaymentType.RECEIVED
            else -> null
        }

        val activities = activityRepo.getActivities(
            walletId = null,
            filter = ActivityFilter.ALL,
            txType = txType,
            tags = filters.tags.takeIf { it.isNotEmpty() }?.toList(),
            search = filters.searchText.takeIf { it.isNotEmpty() },
            minDate = filters.startDate?.let { it / 1000 }?.toULong(),
            maxDate = filters.endDate?.let { it / 1000 }?.toULong(),
        ).getOrElse {
            Logger.error("Failed to filter activities", it, context = TAG)
            return null
        }

        val filteredByTab = when (filters.tab) {
            ActivityTab.OTHER -> activities.filter { it.isTransfer() }
            ActivityTab.SENT, ActivityTab.RECEIVED -> activities.filterNot { it.isTransfer() }
            else -> activities
        }

        return filterOutReplacedSentTransactions(filteredByTab)
    }

    private suspend fun filterOutReplacedSentTransactions(activities: List<Activity>): List<Activity> {
        val boostTxIdsByWallet = activities.map { it.walletId() }.distinct().associateWith {
            activityRepo.getTxIdsInBoostTxIds(it)
        }
        return activities.filterNot {
            it.isReplacedSentTransaction(boostTxIdsByWallet[it.walletId()].orEmpty())
        }
    }

    fun updateAvailableTags() {
        viewModelScope.launch {
            activityRepo.getAllAvailableTags()
        }
    }

    fun setDateRange(startDate: Long?, endDate: Long?) = _filters.update {
        it.copy(startDate = startDate, endDate = endDate)
    }

    fun clearDateRange() = _filters.update {
        it.copy(startDate = null, endDate = null)
    }

    fun clearFilters() = _filters.update { ActivityFilters() }

    fun generateRandomTestData(count: Int) = viewModelScope.launch(bgDispatcher) {
        activityRepo.generateTestData(count)
    }

    fun removeAllActivities() = viewModelScope.launch(bgDispatcher) {
        activityRepo.removeAllActivities()
    }

    /** What the receipt of the payment a received sheet shows is kept by, null for a payment sent. */
    fun receiptPayment(details: NewTransactionSheetDetails): String? {
        if (details.direction != NewTransactionSheetDirection.RECEIVED) return null
        return (details.usdtTransferId ?: details.paymentHashOrTxId)?.lowercase()
    }

    suspend fun isCpfpChildTransaction(txId: String, walletId: String): Boolean {
        return activityRepo.isCpfpChildTransaction(txId, walletId)
    }

    private fun <T> Flow<T>.stateInScope(
        initialValue: T,
        started: SharingStarted = SharingStarted.WhileSubscribed(MS_TIMEOUT_SUB),
    ): StateFlow<T> = stateIn(viewModelScope, started, initialValue)

    companion object {
        private const val TAG = "ActivityListViewModel"
        private const val SIZE_LATEST = 4
        private const val MS_TIMEOUT_SUB = 5000L
    }
}

data class ActivityFilters(
    val tab: ActivityTab = ActivityTab.ALL,
    val tags: Set<String> = emptySet(),
    val searchText: String = "",
    val startDate: Long? = null,
    val endDate: Long? = null,
)
