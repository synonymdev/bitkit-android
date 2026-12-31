package to.bitkit.repositories

import app.cash.turbine.test
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.ChannelDetails
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.CacheStore
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.HealthState
import to.bitkit.models.NodeLifecycleState
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.readyOnchainReadiness
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class)
class HealthRepoTest : BaseUnitTest() {
    private val onchainReadiness = readyOnchainReadiness()
    private val connectivityRepo = mock<ConnectivityRepo>()
    private val lightningRepo = mock<LightningRepo>()
    private val sparkRepo = mock<SparkRepo>()
    private val sparkExitRepo = mock<SparkExitRepo>()
    private val cacheStore = mock<CacheStore>()
    private val clock: Clock = mock()

    private lateinit var sut: HealthRepo

    private val fixedTime = Instant.fromEpochMilliseconds(1000000000L)

    @Before
    fun setUp() {
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.CONNECTED))
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState()))
        whenever(sparkExitRepo.state).thenReturn(MutableStateFlow(SparkExitState()))
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(emptyMap()))
        whenever(clock.now()).thenReturn(fixedTime)
    }

    private fun createSut(): HealthRepo {
        return HealthRepo(
            bgDispatcher = testDispatcher,
            connectivityRepo = connectivityRepo,
            lightningRepo = lightningRepo,
            sparkRepo = sparkRepo,
            sparkExitRepo = sparkExitRepo,
            cacheStore = cacheStore,
            clock = clock,
            onchainReadiness = onchainReadiness,
        )
    }

    @Test
    fun `backup status is ready when all backups are synced`() = test {
        val now = fixedTime.toEpochMilliseconds()
        val backupStatuses = mapOf(
            BackupCategory.WALLET to BackupItemStatus(synced = now, required = now - 1000),
            BackupCategory.SETTINGS to BackupItemStatus(synced = now, required = now - 1000),
        )
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(backupStatuses))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.backups)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `backup status is ready when within grace period`() = test {
        val now = fixedTime.toEpochMilliseconds()
        val backupStatuses = mapOf(
            BackupCategory.WALLET to BackupItemStatus(
                synced = now - 2.minutes.inWholeMilliseconds,
                required = now - 1.minutes.inWholeMilliseconds,
            )
        )
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(backupStatuses))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.backups)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `backup status is error when backup required beyond grace period`() = test {
        val now = fixedTime.toEpochMilliseconds()
        val backupStatuses = mapOf(
            BackupCategory.WALLET to BackupItemStatus(
                synced = now - 10.minutes.inWholeMilliseconds,
                required = now - 6.minutes.inWholeMilliseconds,
            )
        )
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(backupStatuses))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.ERROR, state.backups)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `backup status excludes LIGHTNING_CONNECTIONS category`() = test {
        val now = fixedTime.toEpochMilliseconds()
        val backupStatuses = mapOf(
            BackupCategory.WALLET to BackupItemStatus(synced = now, required = now - 1000),
            BackupCategory.LIGHTNING_CONNECTIONS to BackupItemStatus(
                synced = now - 10.minutes.inWholeMilliseconds,
                required = now - 6.minutes.inWholeMilliseconds,
            )
        )
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(backupStatuses))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.backups)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `backup status excludes BLOCKTANK category`() = test {
        val now = fixedTime.toEpochMilliseconds()
        val backupStatuses = mapOf(
            BackupCategory.WALLET to BackupItemStatus(synced = now, required = now - 1000),
            BackupCategory.BLOCKTANK to BackupItemStatus(
                synced = now - 10.minutes.inWholeMilliseconds,
                required = now - 6.minutes.inWholeMilliseconds,
            )
        )
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(backupStatuses))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.backups)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `backup status handles missing backup status as ready`() = test {
        val backupStatuses = emptyMap<BackupCategory, BackupItemStatus>()
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(backupStatuses))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.backups)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `channels status is ready when open channels exist`() = test {
        val mockChannel = mock<ChannelDetails> {
            on { isChannelReady } doReturn true
        }
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Running,
            channels = listOf(mockChannel).toImmutableList(),
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.channels)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `channels status is pending when only pending channels exist`() = test {
        val mockChannel = mock<ChannelDetails> {
            on { isChannelReady } doReturn false
        }
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Running,
            channels = listOf(mockChannel).toImmutableList(),
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.PENDING, state.channels)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `channels status is error when no channels exist`() = test {
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Running,
            channels = persistentListOf(),
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.ERROR, state.channels)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `spark is null when spark is unsupported`() = test {
        sut = createSut()

        sut.healthState.test {
            assertEquals(null, awaitItem().spark)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `spark maps to ready, pending and error`() = test {
        val sparkState = MutableStateFlow(SparkState(isSupported = true))
        val isOnline = MutableStateFlow(ConnectivityState.CONNECTED)
        whenever(sparkRepo.state).thenReturn(sparkState)
        whenever(connectivityRepo.isOnline).thenReturn(isOnline)

        sut = createSut()

        sut.healthState.test {
            assertEquals(HealthState.PENDING, awaitItem().spark)
            sparkState.value = SparkState(isSupported = true, isReady = true)
            assertEquals(HealthState.READY, awaitItem().spark)
            isOnline.value = ConnectivityState.DISCONNECTED
            val offline = awaitItem()
            assertEquals(HealthState.ERROR, offline.spark)
            assertEquals(HealthState.ERROR, offline.channels)
            assertEquals(false, offline.isLightningViaSpark)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `app status counts spark`() = test {
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        val sparkState = MutableStateFlow(SparkState(isSupported = true, isReady = true))
        whenever(sparkRepo.state).thenReturn(sparkState)

        sut = createSut()

        sut.healthState.test {
            assertEquals(HealthState.READY, awaitItem().app)
            sparkState.value = SparkState(isSupported = true)
            assertEquals(HealthState.PENDING, awaitItem().app)
            sparkState.value = SparkState(isSupported = true, hasStartFailed = true)
            assertEquals(HealthState.ERROR, awaitItem().app)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `app status is pending while a force transfer to savings runs`() = test {
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = true, hasStartFailed = true)))
        val exitState = MutableStateFlow(SparkExitState(record = SparkExitFixtures.record()))
        whenever(sparkExitRepo.state).thenReturn(exitState)

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(true, state.isSparkExiting)
            assertEquals(HealthState.ERROR, state.spark)
            assertEquals(HealthState.PENDING, state.app)
            exitState.value = SparkExitState(record = SparkExitFixtures.record(SparkExitRecord.Phase.Done))
            val ended = awaitItem()
            assertEquals(false, ended.isSparkExiting)
            assertEquals(HealthState.ERROR, ended.app)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `app status ignores spark where it is unsupported`() {
        val state = AppHealthState(spark = null)

        assertEquals(HealthState.READY, state.computeApp())
        assertEquals(HealthState.READY, state.copy(isSparkExiting = true).computeApp())
    }

    @Test
    fun `app status is pending while ready spark runs a force transfer`() {
        val state = AppHealthState(spark = HealthState.READY, isSparkExiting = true)

        assertEquals(HealthState.PENDING, state.computeApp())
    }

    @Test
    fun `spark is error when its start failed`() = test {
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = true, hasStartFailed = true)))

        sut = createSut()

        sut.healthState.test {
            assertEquals(HealthState.ERROR, awaitItem().spark)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `channels status is ready through spark when no channel is usable`() = test {
        val pendingChannel = mock<ChannelDetails> {
            on { isChannelReady } doReturn false
            on { isUsable } doReturn false
        }
        val lightningState = LightningState(channels = listOf(pendingChannel).toImmutableList())
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = true, isReady = true)))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.channels)
            assertEquals(true, state.isLightningViaSpark)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `channels status is ready through spark when the ready channel's peer is disconnected`() = test {
        val disconnectedChannel = mock<ChannelDetails> {
            on { isChannelReady } doReturn true
            on { isUsable } doReturn false
        }
        val lightningState = LightningState(channels = listOf(disconnectedChannel).toImmutableList())
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = true, isReady = true)))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.channels)
            assertEquals(true, state.isLightningViaSpark)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `channels status is open when a channel is usable beside spark`() = test {
        val openChannel = mock<ChannelDetails> {
            on { isChannelReady } doReturn true
            on { isUsable } doReturn true
        }
        val lightningState = LightningState(channels = listOf(openChannel).toImmutableList())
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = true, isReady = true)))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.channels)
            assertEquals(false, state.isLightningViaSpark)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `channels status is not through spark while an emergency exit runs`() = test {
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(SparkState(isSupported = true, isReady = true, isExiting = true))
        )

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.ERROR, state.channels)
            assertEquals(false, state.isLightningViaSpark)
            assertEquals(HealthState.READY, state.spark)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `channels status is error when neither a channel nor spark can pay`() = test {
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState(isSupported = true)))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.ERROR, state.channels)
            assertEquals(false, state.isLightningViaSpark)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `electrum is ready while the node runs and has synced`() = test {
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Running,
            lastSuccessfulSyncAt = System.currentTimeMillis(),
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.electrum)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `all statuses except backup go to error when internet connectivity is off`() = test {
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.DISCONNECTED))

        // Set up conditions that would normally be READY/PENDING if online
        val mockChannel = mock<ChannelDetails> {
            on { isChannelReady } doReturn true
        }
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Running,
            channels = listOf(mockChannel).toImmutableList(),
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))

        val now = fixedTime.toEpochMilliseconds()
        val backupStatuses = mapOf(
            BackupCategory.WALLET to BackupItemStatus(synced = now, required = now - 1000),
        )
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(backupStatuses))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.ERROR, state.internet)
            assertEquals(HealthState.ERROR, state.electrum)
            assertEquals(HealthState.ERROR, state.channels)
            // backups should still be READY as they don't depend on internet
            assertEquals(HealthState.READY, state.backups)
            // app should be ERROR due to other components being ERROR
            assertEquals(HealthState.ERROR, state.app)
            assertEquals(false, state.isOnline())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `electrum immediately updates when connectivity changes`() = test {
        val connectivityFlow = MutableStateFlow(ConnectivityState.CONNECTED)
        whenever(connectivityRepo.isOnline).thenReturn(connectivityFlow)

        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Running,
            lastSuccessfulSyncAt = System.currentTimeMillis(),
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))
        whenever(cacheStore.backupStatuses).thenReturn(flowOf(emptyMap()))

        sut = createSut()

        sut.healthState.test {
            // Initial state - all should be READY when connected
            val initialState = awaitItem()
            assertEquals(HealthState.READY, initialState.internet)
            assertEquals(HealthState.READY, initialState.electrum)

            // Disconnect internet
            connectivityFlow.value = ConnectivityState.DISCONNECTED

            // All should immediately become ERROR
            val disconnectedState = awaitItem()
            assertEquals(HealthState.ERROR, disconnectedState.internet)
            assertEquals(HealthState.ERROR, disconnectedState.electrum)
            assertEquals(HealthState.ERROR, disconnectedState.channels)

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `internet status maps to error when disconnected`() = test {
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.DISCONNECTED))

        sut = createSut()

        sut.healthState.test {
            val disconnectedState = awaitItem()
            assertEquals(HealthState.ERROR, disconnectedState.internet)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `electrum is error when sync fails`() = test {
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Running,
            lastSyncError = RuntimeException("Sync failed"),
            lastSuccessfulSyncAt = null,
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.ERROR, state.electrum)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `electrum is pending when syncing`() = test {
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Running,
            isSyncingWallet = true,
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.PENDING, state.electrum)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `electrum stays ready while a node whose last start reached it is built again`() = test {
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Starting,
            hasChainSourceConnected = true,
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.READY, state.electrum)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `electrum is pending while a node is built before any start reached it`() = test {
        for (lifecycle in listOf(NodeLifecycleState.Initializing, NodeLifecycleState.Starting)) {
            whenever(lightningRepo.lightningState)
                .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = lifecycle)))

            sut = createSut()

            sut.healthState.test {
                assertEquals(HealthState.PENDING, awaitItem().electrum)
                cancelAndIgnoreRemainingEvents()
            }
        }
    }

    @Test
    fun `electrum is pending while the built node connects to it`() = test {
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Starting,
            isConnectingChainSource = true,
            hasChainSourceConnected = true,
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.PENDING, state.electrum)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `electrum is error when the node failed to start`() = test {
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.ErrorStarting(RuntimeException("Connection failed")),
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(HealthState.ERROR, state.electrum)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `electrum follows the savings while the node is stopped`() = test {
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        sut = createSut()

        sut.healthState.test {
            assertEquals(HealthState.ERROR, awaitItem().electrum)
            onchainReadiness.update { it.copy(lastSyncAt = fixedTime) }
            assertEquals(HealthState.READY, awaitItem().electrum)
            onchainReadiness.update { it.copy(isLastSyncFailed = true) }
            assertEquals(HealthState.ERROR, awaitItem().electrum)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `electrum is error when savings cannot sync beside a node that can`() = test {
        val lightningState = LightningState(
            nodeLifecycleState = NodeLifecycleState.Running,
            lastSuccessfulSyncAt = System.currentTimeMillis(),
        )
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(lightningState))
        onchainReadiness.update { it.copy(isLastSyncFailed = true) }
        sut = createSut()

        sut.healthState.test {
            assertEquals(HealthState.ERROR, awaitItem().electrum)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `isOnline returns true when internet is ready`() = test {
        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(true, state.isOnline())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `isOnline returns false when internet is not ready`() = test {
        whenever(connectivityRepo.isOnline).thenReturn(MutableStateFlow(ConnectivityState.DISCONNECTED))

        sut = createSut()

        sut.healthState.test {
            val state = awaitItem()
            assertEquals(false, state.isOnline())
            cancelAndIgnoreRemainingEvents()
        }
    }
}
