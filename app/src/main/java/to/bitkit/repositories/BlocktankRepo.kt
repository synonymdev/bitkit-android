package to.bitkit.repositories

import androidx.compose.runtime.Stable
import com.synonym.bitkitcore.IBtInfo
import com.synonym.bitkitcore.IBtOrder
import com.synonym.bitkitcore.IcJitEntry
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.async.appScope
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.BlocktankBackupV1
import to.bitkit.services.CoreService
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Blocktank's info, which still carries the on-chain fee rates, and the orders and CJIT entries saved before
 * Blocktank stopped selling channels. Orders and CJIT entries are only read from the local store.
 */
@Singleton
class BlocktankRepo @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val coreService: CoreService,
) {
    companion object {
        private const val TAG = "BlocktankRepo"
    }

    private val repoScope = appScope(bgDispatcher, TAG)

    private val _blocktankState = MutableStateFlow(BlocktankState())
    val blocktankState: StateFlow<BlocktankState> = _blocktankState.asStateFlow()

    private val ordersMutex = Mutex()

    /** Orders the info refresh and a restore's info fallback, so neither overwrites the other's result. */
    private val infoMutex = Mutex()

    /** Loads the saved orders once at start; a later restore or reset cancels it so it can't overwrite them. */
    private val startupLoad: Job = repoScope.launch { loadSavedOrders() }

    init {
        repoScope.launch { refreshInfo() }
    }

    suspend fun refreshInfo() = withContext(bgDispatcher) {
        runSuspendCatching {
            infoMutex.withLock {
                // Load from cache first
                val cachedInfo = coreService.blocktank.info(refresh = false)
                cachedInfo?.let { info -> _blocktankState.update { it.copy(info = info) } }

                // Then refresh from server
                val info = coreService.blocktank.info(refresh = true)
                info?.let { fresh -> _blocktankState.update { it.copy(info = fresh) } }
            }

            Logger.debug("Blocktank info refreshed", context = TAG)
        }.onFailure {
            Logger.error("Failed to refresh blocktank info", it, context = TAG)
        }
    }

    private suspend fun loadSavedOrders() {
        runSuspendCatching {
            ordersMutex.withLock {
                val orders = coreService.blocktank.orders()
                val cjitEntries = coreService.blocktank.cjitEntries()
                currentCoroutineContext().ensureActive()
                _blocktankState.update { state ->
                    state.copy(
                        orders = orders.toImmutableList(),
                        cjitEntries = cjitEntries.toImmutableList(),
                    )
                }
                Logger.debug("Loaded '${orders.size}' saved orders, '${cjitEntries.size}' CJIT entries", context = TAG)
            }
        }.onFailure {
            Logger.warn("Failed to load saved orders", it, context = TAG)
        }
    }

    suspend fun getOrder(orderId: String): Result<IBtOrder?> = withContext(bgDispatcher) {
        runSuspendCatching {
            _blocktankState.value.orders.find { it.id == orderId }
                ?: coreService.blocktank.orders(orderIds = listOf(orderId)).firstOrNull()
        }.onFailure {
            Logger.error("Failed to get order: $orderId", it, context = TAG)
        }
    }

    suspend fun resetState() = withContext(bgDispatcher) {
        startupLoad.cancel()
        ordersMutex.withLock { _blocktankState.update { BlocktankState(info = it.info) } }
        Logger.debug("Blocktank state reset", context = TAG)
    }

    suspend fun restoreFromBackup(payload: BlocktankBackupV1): Result<Unit> = withContext(bgDispatcher) {
        startupLoad.cancel()
        ordersMutex.withLock {
            runSuspendCatching {
                coreService.blocktank.upsertOrderList(payload.orders)
                coreService.blocktank.upsertCjitList(payload.cjitEntries)
                _blocktankState.update {
                    it.copy(
                        orders = payload.orders.toImmutableList(),
                        cjitEntries = payload.cjitEntries.toImmutableList(),
                    )
                }
                restoreInfo(payload.info)
            }.onSuccess {
                Logger.debug("Restored ${payload.orders.size} orders, ${payload.cjitEntries.size} CJITs", TAG)
            }
        }
    }

    private suspend fun restoreInfo(backupInfo: IBtInfo?) {
        infoMutex.withLock {
            runSuspendCatching {
                // The backup's info is frozen at its last upload: it only fills an empty cache, so a failed
                // first fetch still leaves fee rates, and never replaces info already fetched.
                val storedInfo = coreService.blocktank.info(refresh = false)
                val info = _blocktankState.value.info ?: storedInfo ?: backupInfo
                if (info != null && storedInfo == null) coreService.blocktank.setInfo(info)
                _blocktankState.update { it.copy(info = info) }
            }.onFailure {
                Logger.warn("Failed to restore Blocktank info", it, context = TAG)
            }
        }
    }
}

@Stable
data class BlocktankState(
    val orders: ImmutableList<IBtOrder> = persistentListOf(),
    val cjitEntries: ImmutableList<IcJitEntry> = persistentListOf(),
    val info: IBtInfo? = null,
)
