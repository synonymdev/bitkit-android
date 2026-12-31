package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.lightningdevkit.ldknode.ChannelDetails
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.di.BgDispatcher
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.HealthState
import to.bitkit.services.paykit.PaykitStoreBackups
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
@Singleton
class HealthRepo @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val connectivityRepo: ConnectivityRepo,
    private val lightningRepo: LightningRepo,
    private val sparkRepo: SparkRepo,
    private val sparkExitRepo: SparkExitRepo,
    private val cacheStore: CacheStore,
    private val paykitStoreBackups: PaykitStoreBackups,
    private val clock: Clock,
) {
    companion object {
        private const val TAG = "HealthRepo"
    }

    private val repoScope = appScope(bgDispatcher, TAG)

    private val _healthState = MutableStateFlow(AppHealthState())
    val healthState: StateFlow<AppHealthState> = _healthState.asStateFlow()

    init {
        collectState()
        observeBackupStatus()
    }

    private fun collectState() {
        val internetHealthState = connectivityRepo.isOnline.map { it.asHealth() }

        repoScope.launch {
            combine(
                internetHealthState,
                lightningRepo.lightningState,
                sparkRepo.state,
                sparkExitRepo.state.map { it.record?.isActive == true },
            ) { internetHealth, lightningState, sparkState, isSparkExiting ->
                computeHealthState(internetHealth, lightningState, sparkState).copy(isSparkExiting = isSparkExiting)
            }.collect { newHealthState ->
                updateState {
                    it.copy(
                        internet = newHealthState.internet,
                        electrum = newHealthState.electrum,
                        node = newHealthState.node,
                        channels = newHealthState.channels,
                        isLightningViaSpark = newHealthState.isLightningViaSpark,
                        spark = newHealthState.spark,
                        isSparkExiting = newHealthState.isSparkExiting,
                    )
                }
            }
        }
    }

    private fun computeHealthState(
        internetHealth: HealthState,
        lightningState: LightningState,
        sparkState: SparkState,
    ): AppHealthState {
        val isOnline = internetHealth == HealthState.READY
        val nodeLifecycleState = lightningState.nodeLifecycleState
        val isSyncing = lightningState.isSyncingWallet
        val hasSyncError = lightningState.lastSyncError != null

        val nodeHealth = when {
            !isOnline -> HealthState.ERROR
            isSyncing -> HealthState.PENDING
            hasSyncError && nodeLifecycleState.isRunning() -> HealthState.ERROR
            else -> nodeLifecycleState.asHealth()
        }

        val electrumHealth = when {
            !isOnline -> HealthState.ERROR
            isSyncing -> HealthState.PENDING
            hasSyncError && nodeLifecycleState.isRunning() -> HealthState.ERROR
            nodeLifecycleState.isRunning() -> HealthState.READY
            lightningState.isConnectingChainSource -> HealthState.PENDING
            // A node being built has not contacted Electrum yet, so its last start speaks for it.
            nodeLifecycleState.canRun() && lightningState.hasChainSourceConnected -> HealthState.READY
            nodeLifecycleState.canRun() -> HealthState.PENDING
            else -> HealthState.ERROR
        }

        val hasUsableChannels = lightningState.channels.any { it.isUsable }
        val isLightningViaSpark = isOnline && !hasUsableChannels && sparkState.isUsable

        val channelsHealth = when {
            !isOnline -> HealthState.ERROR
            isLightningViaSpark -> HealthState.READY
            else -> computeChannelsHealth(lightningState.channels)
        }

        val sparkHealth = when {
            !sparkState.isSupported -> null
            !isOnline -> HealthState.ERROR
            sparkState.isReady -> HealthState.READY
            sparkState.hasStartFailed -> HealthState.ERROR
            else -> HealthState.PENDING
        }

        return AppHealthState(
            internet = internetHealth,
            electrum = electrumHealth,
            node = nodeHealth,
            channels = channelsHealth,
            isLightningViaSpark = isLightningViaSpark,
            spark = sparkHealth,
        )
    }

    private fun computeChannelsHealth(channels: List<ChannelDetails>): HealthState {
        val hasOpenChannels = channels.any { it.isChannelReady }
        val hasPendingChannels = channels.any { !it.isChannelReady }
        return when {
            hasOpenChannels -> HealthState.READY
            hasPendingChannels -> HealthState.PENDING
            else -> HealthState.ERROR
        }
    }

    private fun ConnectivityState.asHealth() = when (this) {
        ConnectivityState.CONNECTED -> HealthState.READY
        ConnectivityState.CONNECTING -> HealthState.PENDING
        ConnectivityState.DISCONNECTED -> HealthState.ERROR
    }

    private fun observeBackupStatus() {
        repoScope.launch {
            combine(
                cacheStore.backupStatuses,
                paykitStoreBackups.isReady,
                ::Pair,
            ).collect { (backupStatuses, isPaykitStoreReady) ->
                val now = clock.now().toEpochMilliseconds()

                fun isSyncOk(synced: Long, required: Long) =
                    synced >= required || (now - required) < 5.minutes.inWholeMilliseconds

                val isBackupSyncOk = BackupCategory.entries
                    .filter { it != BackupCategory.LIGHTNING_CONNECTIONS && it.isUploaded }
                    // It waits for the first read of its feed, which never comes without a Paykit app.
                    .filter { it != BackupCategory.PAYKIT_STORE || isPaykitStoreReady }
                    .all { category ->
                        val status: BackupItemStatus? = backupStatuses[category]
                        if (status != null) {
                            isSyncOk(status.synced, status.required)
                        } else {
                            true // no status means no backup required yet
                        }
                    }

                val backupStatus = if (isBackupSyncOk) HealthState.READY else HealthState.ERROR

                updateState { it.copy(backups = backupStatus) }
            }
        }
    }

    private fun updateState(update: (AppHealthState) -> AppHealthState) {
        _healthState.update { currentState ->
            val updatedState = update(currentState)

            updatedState.copy(app = updatedState.computeApp())
        }
    }
}

data class AppHealthState(
    val internet: HealthState = HealthState.READY,
    val electrum: HealthState = HealthState.READY,
    val node: HealthState = HealthState.READY,
    val channels: HealthState = HealthState.READY,
    /** No channel is usable, so Spark carries Lightning payments. */
    val isLightningViaSpark: Boolean = false,
    /** Null where Spark is unsupported. */
    val spark: HealthState? = null,
    val backups: HealthState = HealthState.READY,
    /** A force transfer to savings runs, which App Status shows on Spark's row. */
    val isSparkExiting: Boolean = false,
    val app: HealthState = HealthState.READY,
) {
    fun isOnline() = internet == HealthState.READY

    /** The menu's status: red when any part fails, else yellow while any is pending; Spark counts where supported. */
    internal fun computeApp(): HealthState {
        val sparkState = spark?.let { if (isSparkExiting) HealthState.PENDING else it }
        val states = listOfNotNull(internet, electrum, node, backups, sparkState)
        return when {
            HealthState.ERROR in states -> HealthState.ERROR
            HealthState.PENDING in states -> HealthState.PENDING
            else -> HealthState.READY
        }
    }
}
