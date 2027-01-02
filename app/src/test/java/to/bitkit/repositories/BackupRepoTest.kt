package to.bitkit.repositories

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityTags
import com.synonym.bitkitcore.LegacyPaykitBackup
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.paykit.NativeWallet
import com.synonym.vssclient.KeyVersion
import com.synonym.vssclient.VssException
import com.synonym.vssclient.VssItem
import com.synonym.vssclient.VssMergeException
import com.synonym.vssclient.VssMergeHandlerException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.PendingSweepBalance
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.AppCacheData
import to.bitkit.data.AppDb
import to.bitkit.data.CacheStore
import to.bitkit.data.CachedUsdtBalance
import to.bitkit.data.ContactPhotos
import to.bitkit.data.HwWalletData
import to.bitkit.data.HwWalletRename
import to.bitkit.data.HwWalletStore
import to.bitkit.data.PaykitGivenAddress
import to.bitkit.data.PaykitSwapHold
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.RingContact
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.SparkSendAttempt
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WatchOnlyAccountAllocationState
import to.bitkit.data.WatchOnlyAccountBackupSnapshot
import to.bitkit.data.WatchOnlyAccountData
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.WidgetsData
import to.bitkit.data.WidgetsStore
import to.bitkit.data.backup.MergedCopy
import to.bitkit.data.backup.PaykitLegacyBackupStore
import to.bitkit.data.backup.PaykitStoreBackupStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.backup.UsdtRecoveryBackupStore
import to.bitkit.data.backup.UsdtRecoveryBackupV1
import to.bitkit.data.backup.VssBackupClient
import to.bitkit.data.backup.VssBackupClientLdk
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.backup.VssMergeConflict
import to.bitkit.data.dao.TransferDao
import to.bitkit.data.entities.TransferEntity
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.serializers.AppCacheSerializer
import to.bitkit.data.withPublicSharingDisabledForRestore
import to.bitkit.di.json
import to.bitkit.env.Env
import to.bitkit.ext.create
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.ActiveOnchainAttemptBackup
import to.bitkit.models.ActivityBackupV1
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.FxRate
import to.bitkit.models.KnownDevice
import to.bitkit.models.MetadataBackupV1
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PaykitLegacyBackup
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyContactEdit
import to.bitkit.models.PubkyContactEdits
import to.bitkit.models.PubkyProfileData
import to.bitkit.models.PubkySessionBackupKind
import to.bitkit.models.PubkySessionBackupV1
import to.bitkit.models.SettingsBackupV1
import to.bitkit.models.SparkExitBackupV1
import to.bitkit.models.SparkExitEarlierAddressBackupV1
import to.bitkit.models.TransferType
import to.bitkit.models.TransportType
import to.bitkit.models.WalletBackupV1
import to.bitkit.models.WalletScope
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.WidgetsBackupV1
import to.bitkit.models.contactRowIds
import to.bitkit.models.tagRowIds
import to.bitkit.services.ActivityBackupSnapshot
import to.bitkit.services.ActivityService
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.LightningService
import to.bitkit.services.PreActivityMetadataMerge
import to.bitkit.services.SparkError
import to.bitkit.services.UsdtService
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.LegacyPaykitReader
import to.bitkit.services.paykit.PaykitBackedUpRecords
import to.bitkit.services.paykit.PaykitPeers
import to.bitkit.services.paykit.PaykitStoreBackupDeferred
import to.bitkit.services.paykit.PaykitStoreBackups
import to.bitkit.services.paykit.PaykitStoreNotBackedUp
import to.bitkit.services.paykit.PaykitUsdtContacts
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.legacyAttempt
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.memoryKeychain
import to.bitkit.usecases.WipeStep
import to.bitkit.usecases.WipeStepFailed
import to.bitkit.usecases.WipeWalletUseCase
import to.bitkit.utils.AppError
import to.bitkit.utils.jsonLogOf
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Provider
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class BackupRepoTest : BaseUnitTest() {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context = mock<Context>()
    private val cacheStore = mock<CacheStore>()
    private val vssBackupClient = mock<VssBackupClient>()
    private val vssClients = VssClientCoordinator()
    private val vssBackupClientLdk = mock<VssBackupClientLdk>()
    private val settingsStore = mock<SettingsStore>()
    private val widgetsStore = mock<WidgetsStore>()
    private val watchOnlyAccountStore = mock<WatchOnlyAccountStore>()
    private val watchOnlyAccountRepo = mock<WatchOnlyAccountRepo>()
    private val hwWalletStore = mock<HwWalletStore>()
    private val blocktankRepo = mock<BlocktankRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val coreService = mock<to.bitkit.services.CoreService>()
    private val lightningRepo = mock<LightningRepo>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val usdtRepo = mock<UsdtRepo>()
    private val walletRepo = mock<WalletRepo>()
    private val keychain = mock<Keychain>()
    private val onchainSendAttemptStore = mock<OnchainSendAttemptStore>()
    private val privatePaykitAddressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private val paykitLegacyBackupStore = mock<PaykitLegacyBackupStore>()
    private val paykitWalletBackupStore = PaykitWalletBackupStore(memoryKeychain(), json)
    private val paykitUsdtContacts = mock<PaykitUsdtContacts>()
    private val paykitStoreChanges = MutableStateFlow(0L)
    private val paykitStoreBackups = mock<PaykitStoreBackups> {
        on { changes } doReturn paykitStoreChanges
        on { isReady } doReturn MutableStateFlow(false)
    }
    private val storedCopies = mock<PaykitStoreBackupStore> { on { save(any(), any()) } doReturn true }
    private val paykitWalletService = mock<PaykitWalletService>()
    private val sparkRepo = mock<SparkRepo>()
    private val exitStateGeneration = MutableStateFlow(0L)
    private val vssStoreIdProvider = mock<to.bitkit.data.backup.VssStoreIdProvider>()
    private val preActivityMetadataRepo = mock<PreActivityMetadataRepo>()
    private val lightningService = mock<LightningService>()
    private val clock = mock<Clock>()
    private val db = mock<AppDb>()
    private val transferDao = mock<TransferDao>()

    // Metadata writes compare against a known set of held tag rows, so only the tests about it back up activities.
    private val cacheData = MutableStateFlow(
        AppCacheData(backupStatuses = mapOf(BackupCategory.METADATA to BackupItemStatus(heldRowIds = emptySet())))
    )
    private val settingsData = MutableStateFlow(SettingsData())
    private val widgetsData = MutableStateFlow(WidgetsData())
    private val hwWalletData = MutableStateFlow(HwWalletData())

    private val contactPhotos = mock<ContactPhotos>()

    private lateinit var sut: BackupRepo

    @Before
    fun setUp() = test {
        whenever(coreService.validateBitcoinAddress(any())).thenAnswer {
            com.synonym.bitkitcore.ValidationResult(
                address = it.getArgument(0),
                network = com.synonym.bitkitcore.NetworkType.REGTEST,
                addressType = com.synonym.bitkitcore.AddressType.P2WPKH,
            )
        }
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(1_000))
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.filesDir).thenReturn(tempFolder.root)
        whenever(db.transferDao()).thenReturn(transferDao)
        whenever(db.configDao()).thenReturn(mock())
        whenever(db.configDao().getAll()).thenReturn(MutableStateFlow(listOf(to.bitkit.data.entities.ConfigEntity())))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow(null))
        whenever(onchainSendAttemptStore.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(1).invoke()
            onchainSendAttemptStore.backupSnapshot(0)
        }
        whenever { transferDao.upsert(any<List<TransferEntity>>()) }.thenReturn(Unit)
        whenever { cacheStore.updateBackupStatus(any(), any()) }.thenReturn(Unit)
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            cacheData.update(transform)
        }
        whenever(cacheStore.data).thenReturn(cacheData)
        whenever(cacheStore.backupStatuses).thenReturn(cacheData.map { it.backupStatuses })
        whenever(settingsStore.data).thenReturn(settingsData)
        whenever { settingsStore.update(any()) }.thenReturn(Unit)
        whenever(widgetsStore.data).thenReturn(widgetsData)
        whenever(watchOnlyAccountStore.data).thenReturn(MutableStateFlow(WatchOnlyAccountData()))
        whenever { watchOnlyAccountStore.load() }.thenReturn(emptyList())
        whenever { watchOnlyAccountStore.backupSnapshot() }.thenReturn(
            WatchOnlyAccountBackupSnapshot(emptyList(), WatchOnlyAccountAllocationState())
        )
        whenever(hwWalletStore.data).thenReturn(hwWalletData)
        whenever { hwWalletStore.backupSnapshot() }.thenReturn(emptyMap())
        whenever { hwWalletStore.loadBackedUpDroppedJadeWalletIds() }.thenReturn(emptySet())
        whenever { hwWalletStore.restoreNames(any()) }.thenReturn(Unit)
        whenever { hwWalletStore.backupRenames() }.thenReturn(emptyMap())
        whenever { hwWalletStore.applyRenames(any()) }.thenReturn(Unit)
        whenever { pubkyRepo.addDeletedContacts(anyOrNull()) }.thenReturn(Result.success(Unit))
        whenever { pubkyRepo.mergeStoredContacts(any()) }.thenReturn(Result.success(Unit))
        whenever { pubkyRepo.snapshotContactEdits() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.contactProfileOverrides(anyOrNull()) }.thenReturn(null)
        whenever { activityRepo.getHardwareContacts() }.thenReturn(Result.success(emptyMap()))
        whenever { activityRepo.keepHardwareContacts(any(), any()) }.thenReturn(Result.success(Unit))
        whenever { vssBackupClient.getObject(any()) }.thenReturn(Result.success(null))
        whenever { vssBackupClient.putObject(any(), any()) }
            .thenReturn(Result.success(VssItem(key = BackupCategory.SETTINGS.name, value = byteArrayOf(), version = 1)))
        // Uploads that merge another device's copy end in putObject here, so tests check every upload in one place.
        whenever { vssBackupClient.putMerged(any(), any(), any(), any()) }.doSuspendableAnswer {
            val build = it.getArgument<suspend () -> ByteArray>(3)
            val value = build()
            vssBackupClient.putObject(it.getArgument(0), value).map { item -> MergedCopy.of(value, item.version) }
        }
        // The startup merge reads through getObject here, so tests stub a stored copy in one place.
        whenever { vssBackupClient.mergeStored(any(), any(), any()) }.doSuspendableAnswer {
            runSuspendCatching {
                val stored = vssBackupClient.getObject(it.getArgument(0)).getOrThrow()
                val seen = it.getArgument<MergedCopy>(1)
                if (stored == null || stored.version == seen.version) return@runSuspendCatching null
                it.getArgument<suspend (ByteArray) -> Unit>(2)(stored.value)
                MergedCopy.of(stored.value, stored.version)
            }
        }
        // The field rules run in the native client, so a merge here keeps this device's copy unless a test stubs it.
        whenever(vssBackupClient.mergeJson(any(), any(), any())).thenAnswer { it.getArgument<ByteArray>(1) }
        whenever { vssBackupClient.setupWithRetry(any(), any(), any()) }.thenReturn(Result.success(Unit))
        whenever { vssBackupClient.setup(any()) }.thenReturn(Result.success(Unit))
        whenever { vssBackupClientLdk.setup() }.thenReturn(Result.success(Unit))
        whenever { contactPhotos.missingInBackup() }.thenReturn(emptySet())
        whenever { transferDao.getAll() }.thenReturn(emptyList())
        whenever(usdtRepo.state).thenReturn(MutableStateFlow(UsdtWalletState()))
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        whenever { lightningRepo.watchMonitoredTypes() }.thenReturn(Result.success(Unit))

        whenever(privatePaykitAddressReservationRepo.preparePublicAddressRestore()).thenReturn(false)
        whenever { privatePaykitAddressReservationRepo.restoreBackup(anyOrNull(), any(), any()) }
            .thenReturn(Result.success(Unit))
        whenever { privatePaykitAddressReservationRepo.quarantinedPublicAddressesSnapshot() }.thenReturn(emptySet())
        whenever { privatePaykitAddressReservationRepo.restoredCeilings() }.thenReturn(emptyMap())
        whenever { privatePaykitAddressReservationRepo.backupSnapshot() }.thenReturn(Result.success(null))
        whenever(privatePaykitAddressReservationRepo.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitLegacyBackupStore.load()).thenReturn(PaykitLegacyBackup())
        whenever { paykitLegacyBackupStore.exclusively<Any?>(any()) }
            .doSuspendableAnswer { it.getArgument<suspend () -> Any?>(0)() }

        whenever { vssBackupClient.listKeys() }.thenReturn(Result.success(emptyList()))
        whenever { sparkRepo.exitBackup() }.thenReturn(Result.success(null))
        whenever { sparkRepo.restoreExitBackup(any(), any()) }.thenReturn(Result.success(Unit))
        whenever { sparkRepo.mergeRemoteExitBackup(anyOrNull()) }.thenReturn(Result.success(Unit))
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(true)
        whenever { sparkRepo.importStagedExitState() }.thenReturn(StagedExitImport.NothingStaged)
        whenever(sparkRepo.exitStateGeneration).thenReturn(exitStateGeneration)
        whenever(sparkRepo.state).thenReturn(MutableStateFlow(SparkState()))

        sut = createSut()
    }

    @Test
    fun `explicit first wallet backup does not wait for node observers`() = test {
        val statuses = MutableStateFlow(mapOf(BackupCategory.WALLET to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        sut.scheduleFullBackup()
        advanceTimeBy(5_000)
        runCurrent()
        verify(vssBackupClient).setup()
        verify(vssBackupClient, times(1)).putObject(eq(BackupCategory.WALLET.name), any())
        verify(vssBackupClient, never()).setupWithRetry(any(), any(), any())
    }

    @Test
    fun `observer bootstrap requeues a required backup after a failed identity transition`() = test {
        val statuses = MutableStateFlow(mapOf(BackupCategory.SETTINGS to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        try {
            sut.startObservingBackups()
            runCurrent()
            verify(vssBackupClient, times(1)).setupWithRetry(any(), any(), any())
            assertTrue(statuses.value.getValue(BackupCategory.SETTINGS).running)
            val recovery = connectionRecoveryFixture(settingsStore, keychain, vssClients)
            assertFailsWith<BackupRepoTestError> {
                recovery.withIdentityChange {
                    assertFalse(statuses.value.getValue(BackupCategory.SETTINGS).running)
                    throw BackupRepoTestError("credentials unchanged")
                }
            }
            runCurrent()
            verify(vssBackupClient, times(2)).setupWithRetry(any(), any(), any())
            verify(vssBackupClientLdk, times(2)).setup()
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient, times(1)).putObject(eq(BackupCategory.SETTINGS.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `isolated cache failure preserves other listeners and owner rearm`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000, synced = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        var failNext = true
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            if (failNext) {
                failNext = false
                throw java.io.IOException("isolated cache read failure")
            }
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            statuses.update { current -> transform(AppCacheData(backupStatuses = current)).backupStatuses }
        }
        try {
            sut.startObservingBackups()
            runCurrent()
            settingsData.update { it.copy(selectedCurrency = "EUR") }
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient, times(1)).putObject(eq(category.name), any())
            connectionRecoveryFixture(settingsStore, keychain, vssClients).withIdentityChange { }
            runCurrent()
            verify(vssBackupClient, times(2)).setupWithRetry(any(), any(), any())
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `failed required mark retries without another change and keeps observing`() = test {
        assertFailedRequiredMarkRecovers(restart = false)
    }

    @Test
    fun `failed required mark survives observation restart without another change`() = test {
        assertFailedRequiredMarkRecovers(restart = true)
    }

    private suspend fun TestScope.assertFailedRequiredMarkRecovers(restart: Boolean) {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000, synced = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        sut.startObservingBackups()
        runCurrent()
        var failedWrites = 0
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            val current = AppCacheData(backupStatuses = statuses.value)
            val updated = transform(current)
            if (failedWrites == 0 && updated.backupStatuses.getValue(category).required >
                current.backupStatuses.getValue(category).required
            ) {
                failedWrites++
                throw IOException("required mark could not be stored")
            }
            statuses.update { updated.backupStatuses }
        }
        try {
            settingsData.update { it.copy(selectedCurrency = "EUR") }
            runCurrent()
            assertEquals(1, failedWrites)
            assertFalse(statuses.value.getValue(category).isRequired)
            if (restart) {
                sut.stopObservingBackups()
                runCurrent()
                sut.startObservingBackups()
            }
            advanceTimeBy(65_000)
            runCurrent()
            val payload = argumentCaptor<ByteArray>()
            verify(vssBackupClient, times(1)).putObject(eq(category.name), payload.capture())
            assertTrue(payload.lastValue.decodeToString().contains("EUR"))
            assertFalse(statuses.value.getValue(category).isRequired)

            settingsData.update { it.copy(selectedCurrency = "GBP") }
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient, times(2)).putObject(eq(category.name), payload.capture())
            assertTrue(payload.lastValue.decodeToString().contains("GBP"))
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `aborted wipe retains the failed mark for the running wallet`() = test {
        assertFailedMarkSurvivesWipe(nodeRunning = true)
    }

    @Test
    fun `stopped wallet retries a failed mark before another wipe`() = test {
        assertFailedMarkSurvivesWipe(nodeRunning = false)
    }

    private suspend fun TestScope.assertFailedMarkSurvivesWipe(nodeRunning: Boolean) {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000, synced = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        sut.startObservingBackups()
        runCurrent()
        val original = vssClients.owners.value
        var failRequiredWrite = true
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            val current = AppCacheData(backupStatuses = statuses.value)
            val updated = transform(current)
            if (failRequiredWrite && updated.backupStatuses.getValue(category).required >
                current.backupStatuses.getValue(category).required
            ) {
                throw IOException("required mark could not be stored")
            }
            statuses.update { updated.backupStatuses }
        }
        val stopRefused = BackupRepoTestError("stop refused before local deletion")
        whenever { lightningRepo.stop() }.thenReturn(Result.failure(stopRefused))
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(
                    nodeLifecycleState = if (nodeRunning) NodeLifecycleState.Running else NodeLifecycleState.Stopped,
                ),
            ),
        )
        val wipe = createWipeUseCase()
        try {
            settingsData.update { it.copy(selectedCurrency = "EUR") }
            runCurrent()
            if (!nodeRunning) {
                sut.stopObservingBackups()
                runCurrent()
            }
            val result = wipe(resetWalletState = { error("must retain wallet") }, onSuccess = {})
            assertIs<BackupStatusWritePending>(result.exceptionOrNull())
            verify(lightningRepo, never()).stop()
            verify(keychain, never()).wipe(any())
            verify(settingsStore, never()).reset()
            runCurrent()
            failRequiredWrite = false
            if (nodeRunning) {
                advanceTimeBy(65_000)
                runCurrent()
                val payload = argumentCaptor<ByteArray>()
                verify(vssBackupClient, times(1)).putObject(eq(category.name), payload.capture())
                assertTrue(payload.lastValue.decodeToString().contains("EUR"))
                assertFalse(statuses.value.getValue(category).isRequired)
                assertSame(original, vssClients.owners.value)
            } else {
                val retried = wipe(resetWalletState = { error("must retain wallet") }, onSuccess = {})
                val failure = assertIs<WipeStepFailed>(retried.exceptionOrNull())
                assertEquals(WipeStep.STOP_NODE, failure.step)
                assertSame(stopRefused, failure.cause)
                assertTrue(statuses.value.getValue(category).isRequired)
                verify(lightningRepo).stop()
                verify(vssBackupClient, never()).putObject(eq(category.name), any())
            }
            verify(keychain, never()).wipe(any())
            verify(settingsStore, never()).reset()
        } finally {
            failRequiredWrite = false
            sut.stopObservingBackups()
        }
    }

    private suspend fun createWipeUseCase(): WipeWalletUseCase {
        val paykitWalletService = mock<PaykitWalletService>()
        whenever { paykitWalletService.tearingDown<Any?>(any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Any?>(0).invoke()
        }
        whenever { pubkyRepo.withWalletWipeAdmission<Unit>(any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(0).invoke()
        }
        return createWipeUseCase(paykitWalletService)
    }

    private fun createWipeUseCase(paykitWalletService: PaykitWalletService) = WipeWalletUseCase(
        context = context,
        bgDispatcher = testDispatcher,
        backupRepo = sut,
        keychain = keychain,
        coreService = coreService,
        db = db,
        settingsStore = settingsStore,
        cacheStore = cacheStore,
        watchOnlyAccountRepo = watchOnlyAccountRepo,
        widgetsStore = widgetsStore,
        blocktankRepo = mock(),
        activityRepo = activityRepo,
        hwWalletRepo = mock(),
        lightningRepo = lightningRepo,
        pubkyRepo = pubkyRepo,
        pubkyStore = mock(),
        contactPhotos = contactPhotos,
        pubkySwapsRouteRepo = mock(),
        privatePaykitAddressReservationRepo = privatePaykitAddressReservationRepo,
        paykitWalletService = paykitWalletService,
        firebaseMessaging = mock(),
        firebaseInstallations = mock(),
        migrationService = mock(),
        usdtRepo = usdtRepo,
        profileRemovalStore = ProfileRemovalStore.inMemoryForTesting(),
        connectionRecovery = connectionRecoveryFixture(settingsStore, keychain, vssClients),
        wakeRepo = mock(),
        watchLinkRepo = Provider { mock() },
        paymentRequestPresenter = Provider { mock() },
        paykitRequestCheck = Provider { mock() },
        paykitLegacyImport = Provider { mock() },
        quickPayRepo = mock(),
    )

    @Test
    fun `cancelled wipe drain resumes automatic backups for the retained wallet`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000, synced = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)),
        )
        sut.startObservingBackups()
        runCurrent()
        val original = vssClients.owners.value
        val committed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            val current = AppCacheData(backupStatuses = statuses.value)
            val updated = transform(current)
            statuses.update { updated.backupStatuses }
            if (!committed.isCompleted && updated.backupStatuses.getValue(category).required >
                current.backupStatuses.getValue(category).required
            ) {
                committed.complete(Unit)
                release.await()
            }
        }
        settingsData.update { it.copy(selectedCurrency = "EUR") }
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(committed.isCompleted)
        assertFalse(statuses.value.getValue(category).isRequired)
        val payload = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(category.name), payload.capture())
        assertTrue(payload.lastValue.decodeToString().contains("EUR"))
        val wipe = async { createWipeUseCase()(resetWalletState = { error("must retain wallet") }, onSuccess = {}) }
        try {
            runCurrent()
            wipe.cancel()
            runCurrent()
            assertFalse(wipe.isCompleted)
            release.complete(Unit)
            wipe.join()
            assertTrue(wipe.isCancelled)
            runCurrent()
            assertSame(original, vssClients.owners.value)
            verify(lightningRepo, never()).stop()
            verify(keychain, never()).wipe(any())
            verify(settingsStore, never()).reset()
            assertFalse(sut.isWiping.value)
            settingsData.update { it.copy(selectedCurrency = "GBP") }
            advanceTimeBy(65_000)
            runCurrent()
            verify(vssBackupClient, times(2)).putObject(eq(category.name), payload.capture())
            assertTrue(payload.lastValue.decodeToString().contains("GBP"))
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            release.complete(Unit)
            wipe.cancelAndJoin()
            sut.reset()
        }
    }

    @Test
    fun `older required mark completion retains a newer failed write`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000, synced = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        sut.startObservingBackups()
        runCurrent()
        val oldWriteCommitted = CompletableDeferred<Unit>()
        val releaseOldWrite = CompletableDeferred<Unit>()
        var requiredWrites = 0
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            val current = AppCacheData(backupStatuses = statuses.value)
            val updated = transform(current)
            val isRequiredWrite = updated.backupStatuses.getValue(category).required >
                current.backupStatuses.getValue(category).required
            if (isRequiredWrite) requiredWrites++
            if (isRequiredWrite && requiredWrites == 2) {
                throw IOException("newer required mark could not be stored")
            }
            statuses.update { updated.backupStatuses }
            if (isRequiredWrite && requiredWrites == 1) {
                oldWriteCommitted.complete(Unit)
                releaseOldWrite.await()
            }
        }
        try {
            settingsData.update { it.copy(selectedCurrency = "EUR") }
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue(oldWriteCommitted.isCompleted)
            val payload = argumentCaptor<ByteArray>()
            verify(vssBackupClient).putObject(eq(category.name), payload.capture())
            assertFalse(statuses.value.getValue(category).isRequired)

            sut.stopObservingBackups()
            sut.startObservingBackups()
            runCurrent()
            settingsData.update { it.copy(selectedCurrency = "GBP") }
            runCurrent()
            assertEquals(2, requiredWrites)
            assertFalse(statuses.value.getValue(category).isRequired)
            releaseOldWrite.complete(Unit)
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient, times(2)).putObject(eq(category.name), payload.capture())
            assertTrue(payload.lastValue.decodeToString().contains("GBP"))
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            releaseOldWrite.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `explicit coalesced request survives observer cancellation before dispatch`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        var beforeDispatch: (() -> Unit)? = null
        var intercepted = false
        val delegate = StandardTestDispatcher(testScheduler)

        @OptIn(InternalCoroutinesApi::class)
        val dispatcher = object : CoroutineDispatcher(), Delay by (delegate as Delay) {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                val hook = beforeDispatch
                beforeDispatch = null
                hook?.invoke()
                delegate.dispatch(context, block)
            }
        }
        sut = createSut(dispatcher = dispatcher)
        whenever(cacheStore.backupStatuses).thenReturn(
            flow {
                if (!intercepted) {
                    beforeDispatch = {
                        intercepted = true
                        sut.scheduleFullBackup()
                        sut.stopObservingBackups()
                    }
                }
                emit(statuses.value)
                beforeDispatch = null
                awaitCancellation()
            }
        )
        try {
            sut.startObservingBackups()
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue(intercepted)
            verify(vssBackupClient, times(1)).putObject(eq(category.name), any())
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            beforeDispatch = null
            sut.reset()
        }
    }

    @Test
    fun `retired replacement reservation cannot leave a cancelled backup running`() = test {
        for (retireBeforeCleanup in listOf(true, false)) {
            val category = BackupCategory.SETTINGS
            val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
            stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
            stubBackupObservers()
            val finishCleanup = CompletableDeferred<Unit>()
            var holdCleanup = false
            var cleanupEntered = false
            var holdDispatch = false
            val queued = mutableListOf<Pair<CoroutineContext, Runnable>>()
            val delegate = StandardTestDispatcher(testScheduler)

            @OptIn(InternalCoroutinesApi::class)
            val dispatcher = object : CoroutineDispatcher(), Delay by (delegate as Delay) {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    if (holdDispatch) queued += context to block else delegate.dispatch(context, block)
                }
            }
            sut = createSut(dispatcher = dispatcher)
            whenever(cacheStore.update(any())).doSuspendableAnswer {
                val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
                if (holdCleanup && !cleanupEntered) {
                    cleanupEntered = true
                    finishCleanup.await()
                }
                statuses.update { transform(AppCacheData(backupStatuses = it)).backupStatuses }
            }
            try {
                sut.startObservingBackups()
                runCurrent()
                assertTrue(statuses.value.getValue(category).running)
                holdCleanup = true
                sut.stopObservingBackups()
                runCurrent()
                assertTrue(cleanupEntered)

                holdDispatch = true
                sut.scheduleFullBackup()
                holdDispatch = false
                assertTrue(queued.isNotEmpty())
                if (retireBeforeCleanup) {
                    val retiring = launch(start = CoroutineStart.UNDISPATCHED) {
                        vssClients.withSuspendedClients(shutdown = {}) {
                            assertFalse(statuses.value.getValue(category).running)
                        }
                    }
                    assertNull(vssClients.owners.value)
                    finishCleanup.complete(Unit)
                    runCurrent()
                    retiring.join()
                } else {
                    finishCleanup.complete(Unit)
                    runCurrent()
                    vssClients.withSuspendedClients(shutdown = {}) {
                        assertFalse(statuses.value.getValue(category).running)
                    }
                }
                queued.forEach { (context, block) -> delegate.dispatch(context, block) }
                queued.clear()
                runCurrent()

                assertFalse(statuses.value.getValue(category).running)
                assertTrue(statuses.value.getValue(category).isRequired)
                verify(vssBackupClient, never()).putObject(eq(category.name), any())
            } finally {
                holdDispatch = false
                finishCleanup.complete(Unit)
                queued.forEach { (context, block) -> delegate.dispatch(context, block) }
                sut.reset()
            }
        }
    }

    @Test
    fun `retired queued full request cannot hide a new owner request`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        sut.scheduleFullBackup()
        connectionRecoveryFixture(settingsStore, keychain, vssClients).withIdentityChange { }
        sut.scheduleFullBackup()
        advanceTimeBy(5_000)
        runCurrent()
        verify(vssBackupClient, times(1)).putObject(eq(category.name), any())
        assertFalse(statuses.value.getValue(category).isRequired)
        sut.reset()
    }

    @Test
    fun `retired detached retry cannot upload for a replacement wallet`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever { vssBackupClient.putObject(eq(category.name), any()) }.thenReturn(
            Result.failure(java.io.IOException("temporary transport failure")),
        )
        assertTrue(sut.triggerBackup(category).isFailure)
        connectionRecoveryFixture(settingsStore, keychain, vssClients).withIdentityChange { }
        whenever { vssBackupClient.putObject(eq(category.name), any()) }.thenReturn(
            Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1)),
        )
        advanceTimeBy(120_000)
        runCurrent()
        verify(vssBackupClient, times(1)).putObject(eq(category.name), any())
        assertTrue(statuses.value.getValue(category).isRequired)
        sut.triggerBackup(category).getOrThrow()
        verify(vssBackupClient, times(2)).putObject(eq(category.name), any())
        assertFalse(statuses.value.getValue(category).isRequired)
        sut.reset()
    }

    @Test
    fun `replacement waits for consumed settings write before restarting observation`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000, synced = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        sut.startObservingBackups()
        runCurrent()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var replaced = false
        var crossed = false
        var holdNext = true
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            if (holdNext) {
                holdNext = false
                entered.complete(Unit)
                release.await()
                crossed = replaced
            }
            statuses.update { current -> transform(AppCacheData(backupStatuses = current)).backupStatuses }
        }
        settingsData.update { it.copy(selectedCurrency = "EUR") }
        entered.await()
        val transition = async {
            connectionRecoveryFixture(settingsStore, keychain, vssClients).withIdentityChange { replaced = true }
        }
        try {
            runCurrent()
            assertFalse(transition.isCompleted)
            assertFalse(replaced)
            release.complete(Unit)
            transition.await()
            runCurrent()
            assertFalse(crossed)
            assertTrue(statuses.value.getValue(category).isRequired)
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient, times(1)).putObject(eq(category.name), any())
            verify(vssBackupClient, times(2)).setupWithRetry(any(), any(), any())
        } finally {
            release.complete(Unit)
            transition.join()
            sut.reset()
        }
    }

    @Test
    fun `retiring explicit payload drains before credential change without upload`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var replaced = false
        whenever { activityRepo.getBackupSnapshot() }.doSuspendableAnswer {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            Result.success(activitySnapshot())
        }
        val manual = async { sut.triggerBackup(BackupCategory.ACTIVITY) }
        entered.await()
        val transition = async {
            connectionRecoveryFixture(settingsStore, keychain, vssClients).withIdentityChange { replaced = true }
        }
        try {
            runCurrent()
            assertFalse(transition.isCompleted)
            assertFalse(replaced)
            release.complete(Unit)
            transition.await()
            assertTrue(manual.await().isFailure)
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())
        } finally {
            release.complete(Unit)
            transition.join()
            sut.reset()
        }
    }

    @Test
    fun `cold explicit settings backup initializes its client without observation`() = test {
        val ready = CompletableDeferred<Unit>()
        whenever { vssBackupClient.setup(any()) }.doSuspendableAnswer {
            ready.complete(Unit)
            Result.success(Unit)
        }
        whenever { vssBackupClient.putObject(eq(BackupCategory.SETTINGS.name), any()) }.doSuspendableAnswer {
            ready.await()
            Result.success(VssItem(BackupCategory.SETTINGS.name, byteArrayOf(), 1))
        }
        val backup = async { sut.triggerBackup(BackupCategory.SETTINGS) }
        try {
            runCurrent()
            assertTrue(backup.isCompleted)
            backup.await().getOrThrow()
            verify(vssBackupClient, never()).setupWithRetry(any(), any(), any())
            verify(vssBackupClientLdk, never()).setup()
        } finally {
            backup.cancelAndJoin()
            sut.reset()
        }
    }

    @Test
    fun `cold explicit settings setup failure keeps its retry without observation`() = test {
        val error = VssException.ConnectionException("unavailable")
        val statuses = MutableStateFlow(mapOf(BackupCategory.SETTINGS to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever { vssBackupClient.setup(any()) }
            .thenReturn(Result.failure(error))
            .thenReturn(Result.success(Unit))
        try {
            assertEquals(error, sut.triggerBackup(BackupCategory.SETTINGS).exceptionOrNull())
            verify(vssBackupClient, never()).putObject(any(), any())
            assertTrue(statuses.value.getValue(BackupCategory.SETTINGS).isRequired)
            advanceTimeBy(15_000)
            runCurrent()
            verify(vssBackupClient, times(2)).setup(any())
            verify(vssBackupClient).putObject(eq(BackupCategory.SETTINGS.name), any())
            assertFalse(statuses.value.getValue(BackupCategory.SETTINGS).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `wallet upload retries after a client setup timeout`() = test {
        assertSetupTimeoutRetries(BackupCategory.WALLET) { sut.triggerBackup(BackupCategory.WALLET) }
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `USDT recovery upload retries the pending snapshot after a client setup timeout`() = test {
        whenever { usdtRepo.backupSnapshot() }.thenReturn("pending-snapshot")
        assertSetupTimeoutRetries(BackupCategory.USDT_RECOVERY) { sut.persistUsdtRecoveryBackup("pending-snapshot") }
        val payload = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, payload.capture())
        val backup = json.decodeFromString<UsdtRecoveryBackupV1>(payload.firstValue.decodeToString())
        assertEquals("pending-snapshot", backup.usdtWallet)
    }

    @Test
    fun `cold explicit setup timeout keeps its retry without observation`() = test {
        assertSetupTimeoutRetries(BackupCategory.SETTINGS) { sut.triggerBackup(BackupCategory.SETTINGS) }
        verify(vssBackupClient).putObject(eq(BackupCategory.SETTINGS.name), any())
    }

    private suspend fun TestScope.assertSetupTimeoutRetries(
        category: BackupCategory,
        upload: suspend () -> Result<Unit>,
    ) {
        sut = createSut(dispatcher = StandardTestDispatcher(testScheduler))
        var setupAttempts = 0
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever { vssBackupClient.setup(any()) }.doSuspendableAnswer {
            setupAttempts += 1
            if (setupAttempts == 1) runCatching { withTimeout(1) { awaitCancellation() } } else Result.success(Unit)
        }
        try {
            val result = upload()
            assertTrue(result.exceptionOrNull()?.isTemporaryBackupFailure() == true, result.toString())
            verify(vssBackupClient, never()).putObject(any(), any())
            assertTrue(statuses.value.getValue(category).isRequired)
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            verify(vssBackupClient, never()).putObject(any(), any())
            verify(vssBackupClient, times(1)).setup(any())
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient, times(2)).setup(any())
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `reset drains cold explicit setup before resetting clients`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { vssBackupClient.setup(any()) }.doSuspendableAnswer {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            Result.success(Unit)
        }
        val backup = async { sut.triggerBackup(BackupCategory.SETTINGS) }
        try {
            runCurrent()
            assertTrue(entered.isCompleted)
            val reset = async { sut.reset() }
            runCurrent()
            assertFalse(reset.isCompleted)
            release.complete(Unit)
            reset.await()
            assertTrue(backup.await().isFailure)
            verify(vssBackupClient, never()).putObject(any(), any())
        } finally {
            release.complete(Unit)
            backup.cancelAndJoin()
            sut.reset()
        }
    }

    @Test
    fun `caller cancellation drains cold explicit setup without upload`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { vssBackupClient.setup(any()) }.doSuspendableAnswer {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            Result.success(Unit)
        }
        val backup = async { sut.triggerBackup(BackupCategory.SETTINGS) }
        try {
            runCurrent()
            assertTrue(entered.isCompleted)
            backup.cancel()
            runCurrent()
            assertFalse(backup.isCompleted)
            release.complete(Unit)
            backup.join()
            assertTrue(backup.isCancelled)
            verify(vssBackupClient, never()).putObject(any(), any())
        } finally {
            release.complete(Unit)
            backup.cancelAndJoin()
            sut.reset()
        }
    }

    @Test
    fun `cold metadata backup refuses unreadable tags before setup`() = test {
        val error = AppError("Core is unavailable")
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }.thenReturn(Result.failure(error))

        assertEquals(error, sut.triggerBackup(BackupCategory.METADATA).exceptionOrNull())
        verify(vssBackupClient, never()).setup(any())
        verify(vssBackupClient, never()).putMerged(any(), any(), any(), any())
    }

    @Test
    fun `cold activity backup refuses an unavailable snapshot before setup`() = test {
        val error = AppError("Core is unavailable")
        whenever { activityRepo.getBackupSnapshot() }.thenReturn(Result.failure(error))

        assertEquals(error, sut.triggerBackup(BackupCategory.ACTIVITY).exceptionOrNull())
        verify(vssBackupClient, never()).setup(any())
        verify(vssBackupClient, never()).putObject(any(), any())
    }

    @Test
    fun `metadata backup preserves complete data when identity records cannot be read`() = test {
        stubMetadataBackupReads()
        val error = AppError("keychain unavailable")
        whenever(pubkyRepo.snapshotSessionBackupState()).thenReturn(Result.failure(error))
        val failure = assertIs<BackupIdentityUnavailable>(sut.triggerBackup(BackupCategory.METADATA).exceptionOrNull())
        assertEquals(error.message, failure.cause?.message)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())

        stubMetadataBackupReads()
        sut.triggerBackup(BackupCategory.METADATA).getOrThrow()
        verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
    }

    @Test
    fun `metadata backup preserves complete data when contact edits cannot be read`() = test {
        stubMetadataBackupReads()
        val error = AppError("store unavailable")
        whenever(pubkyRepo.snapshotContactEdits()).thenReturn(Result.failure(error))
        val failure = assertIs<BackupIdentityUnavailable>(sut.triggerBackup(BackupCategory.METADATA).exceptionOrNull())
        assertEquals(error.message, failure.cause?.message)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())

        stubMetadataBackupReads()
        sut.triggerBackup(BackupCategory.METADATA).getOrThrow()
        verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
    }

    @Test
    fun `the latest backup time skips the spark exit data`() {
        assertFalse(BackupCategory.SPARK_EXIT in BackupRepo.LATEST_BACKUP_TIME_CATEGORIES)
        // Its entry has a key and a form of its own.
        assertFalse(BackupCategory.PAYKIT_STORE in BackupRepo.LATEST_BACKUP_TIME_CATEGORIES)
        assertTrue(BackupCategory.WALLET in BackupRepo.LATEST_BACKUP_TIME_CATEGORIES)
    }

    @Test
    fun `the latest backup time still reads the old blocktank orders`() {
        assertFalse(BackupCategory.BLOCKTANK.isUploaded)
        assertTrue(BackupCategory.BLOCKTANK in BackupRepo.LATEST_BACKUP_TIME_CATEGORIES)
    }

    @Test
    fun `blocktank orders are never uploaded`() = test {
        assertTrue(sut.triggerBackup(BackupCategory.BLOCKTANK).isFailure)

        verify(vssBackupClient, never()).putObject(eq(BackupCategory.BLOCKTANK.name), any())
        verify(cacheStore, never()).updateBackupStatus(eq(BackupCategory.BLOCKTANK), any())
    }

    @Test
    fun `a full backup skips the blocktank orders`() = test {
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}

        sut.scheduleFullBackup()
        runCurrent()
        advanceTimeBy(61_000)
        runCurrent()

        assertFalse(BackupCategory.BLOCKTANK in statuses.value)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.BLOCKTANK.name), any())
    }

    @Test
    fun `a stale blocktank backup status neither uploads nor warns`() = test {
        val startedAt = currentTime
        whenever(clock.now()).thenAnswer { Instant.fromEpochMilliseconds(3_000 + currentTime - startedAt) }
        whenever(context.getString(R.string.settings__backup__failed_title)).thenReturn("Backup failed")
        whenever(context.getString(R.string.settings__backup__failed_message)).thenReturn("Retrying")
        val statuses = MutableStateFlow(
            mapOf(BackupCategory.BLOCKTANK to BackupItemStatus(synced = 1_000, required = 2_000))
        )
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()

        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(31.minutes.inWholeMilliseconds)
            runCurrent()

            verify(vssBackupClient, never()).putObject(eq(BackupCategory.BLOCKTANK.name), any())
            verify(context, never()).getString(R.string.settings__backup__failed_title)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `restore marker storage reads leave Main responsive`() = test {
        val entered = CompletableDeferred<Thread>()
        val release = CountDownLatch(1)
        val mainThread = Thread.currentThread()
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenAnswer {
            entered.complete(Thread.currentThread())
            check(release.await(5, TimeUnit.SECONDS)) { "Marker read was not released" }
            false
        }
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { ioDispatcher ->
            sut = createSut(dispatcher = ioDispatcher)
            try {
                val read = async(Dispatchers.Main) { sut.hasPendingWalletRestore() }
                val storageThread = withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) { entered.await() }
                }
                assertNotEquals(mainThread, storageThread)
                assertTrue(async(Dispatchers.Main) { true }.await())
                assertFalse(read.isCompleted)

                release.countDown()

                assertFalse(read.await())
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `spark exit backup uploads the exported state and restores it before the wallet`() = test {
        val backup = SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "{\"pedigrees\":[]}")
        whenever(sparkRepo.exitBackup()).thenReturn(Result.success(backup))

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), data.capture())
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name)).thenReturn(
            Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = data.firstValue, version = 1))
        )

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        inOrder(sparkRepo, vssBackupClient) {
            verify(sparkRepo).restoreExitBackup(backup, 0)
            verify(vssBackupClient).getObject(BackupCategory.WALLET.name)
        }
    }

    @Test
    fun `spark exit backup uploads when Spark was ready before observing started`() = test {
        val statuses = MutableStateFlow(mapOf(BackupCategory.SPARK_EXIT to BackupItemStatus(synced = 1, required = 1)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(SparkState(isSupported = true, isReady = true, hasSynced = true))
        )
        val backup = SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "state")
        whenever(sparkRepo.exitBackup()).thenReturn(Result.success(backup))
        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()

            verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    private fun stubPaykitStoreObserving(
        status: BackupItemStatus = BackupItemStatus(synced = 1, required = 1),
    ): MutableStateFlow<Map<BackupCategory, BackupItemStatus>> {
        val statuses = MutableStateFlow(mapOf(BackupCategory.PAYKIT_STORE to status))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        return statuses
    }

    @Test
    fun `a change of the paykit store is uploaded once after the wait, and leaves the other backups alone`() = test {
        val statuses = stubPaykitStoreObserving()
        try {
            sut.startObservingBackups()
            runCurrent()
            paykitStoreChanges.value = 1L
            runCurrent()
            paykitStoreChanges.value = 2L
            advanceTimeBy(4_999)
            runCurrent()
            verifyBlocking(paykitStoreBackups, never()) { upload() }

            advanceTimeBy(61_000)
            runCurrent()

            verifyBlocking(paykitStoreBackups, times(1)) { upload() }
            assertFalse(statuses.value.getValue(BackupCategory.PAYKIT_STORE).isRequired)
            verify(vssBackupClient, never()).putObject(any(), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a change of the paykit store while nothing observed is uploaded once observing starts, and only once`() =
        test {
            stubPaykitStoreObserving()
            paykitStoreChanges.value = 1L
            try {
                repeat(2) {
                    sut.startObservingBackups()
                    runCurrent()
                    advanceTimeBy(61_000)
                    runCurrent()
                    sut.stopObservingBackups()
                    runCurrent()
                }

                verifyBlocking(paykitStoreBackups, times(1)) { upload() }
            } finally {
                sut.stopObservingBackups()
            }
        }

    @Test
    fun `a change of paykit's records is uploaded once observing starts, also after a new start of the app`() = test {
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        // Paykit reads its feed without the node, which the observers wait for.
        sut.markPaykitRecordsChanged()
        assertTrue(checkNotNull(statuses.value[BackupCategory.WALLET]).isRequired)
        val restarted = createSut()
        try {
            repeat(2) {
                restarted.startObservingBackups()
                runCurrent()
                advanceTimeBy(61_000)
                runCurrent()
                restarted.stopObservingBackups()
                runCurrent()
            }

            verify(vssBackupClient, times(1)).putObject(any(), any())
            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
        } finally {
            restarted.stopObservingBackups()
        }
    }

    @Test
    fun `a mark for paykit's records that couldn't be saved is made up for once observing starts`() = test {
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        var failsToSave = true
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            if (failsToSave) throw IOException("mark could not be stored")
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            statuses.update { saved -> transform(AppCacheData(backupStatuses = saved)).backupStatuses }
        }
        sut.markPaykitRecordsChanged()
        assertTrue(statuses.value.isEmpty())
        failsToSave = false
        try {
            sut.startObservingBackups()
            advanceTimeBy(61_000)
            runCurrent()

            verify(vssBackupClient, times(1)).putObject(any(), any())
            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a change of paykit's records is marked once a restore has ended, and not during a wipe`() = test {
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        sut.setRestorePending(true)
        val marking = backgroundScope.launch { sut.markPaykitRecordsChanged() }
        runCurrent()
        assertTrue(statuses.value.isEmpty())

        sut.setRestorePending(false)
        runCurrent()
        assertTrue(marking.isCompleted)
        assertTrue(checkNotNull(statuses.value[BackupCategory.WALLET]).isRequired)

        val marked = statuses.value
        sut.setWiping(true)
        sut.markPaykitRecordsChanged()
        assertEquals(marked, statuses.value)
    }

    @Test
    fun `an upload of the paykit store that failed stays due and is made again`() =
        testUploadIsMadeAgain(VssMergeException.Unavailable("offline"))

    @Test
    fun `an upload of the paykit store that paykit can't make now stays due and is made again`() =
        testUploadIsMadeAgain(PaykitStoreNotBackedUp())

    private fun testUploadIsMadeAgain(failure: Exception) = test {
        val statuses = stubPaykitStoreObserving()
        var error: Exception? = failure
        whenever { paykitStoreBackups.upload() }.thenAnswer { error?.let { throw it } }
        try {
            sut.startObservingBackups()
            runCurrent()
            paykitStoreChanges.value = 1L
            advanceTimeBy(5_001)
            runCurrent()
            assertTrue(statuses.value.getValue(BackupCategory.PAYKIT_STORE).isRequired)
            assertFalse(statuses.value[BackupCategory.WALLET]?.isRequired == true)

            error = null
            advanceTimeBy(61_000)
            runCurrent()

            verifyBlocking(paykitStoreBackups, times(2)) { upload() }
            assertFalse(statuses.value.getValue(BackupCategory.PAYKIT_STORE).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    private fun unreadStoreBackups() = PaykitStoreBackups(
        remote = storedCopies,
        sent = PaykitStoreBackups.sentFile(File(tempFolder.root, "backed-up.json")),
        keychain = memoryKeychain(),
        ioDispatcher = testDispatcher,
    )

    private suspend fun readToEnd(backups: PaykitStoreBackups) {
        val wallet = mock<NativeWallet>()
        whenever(wallet.appId()).thenReturn(byteArrayOf(1))
        whenever(wallet.identity()).thenReturn(byteArrayOf(2))
        whenever(wallet.backup()).thenReturn(byteArrayOf(3))
        backups.onRead(wallet, mock { on { events } doReturn emptyList() })
    }

    @Test
    fun `a change of the paykit store waits for the first read, also after a new start, and is uploaded then`() = test {
        val statuses = stubPaykitStoreObserving(BackupItemStatus(synced = 1, required = 2))
        try {
            sut = createSut(storeBackups = unreadStoreBackups())
            sut.startObservingBackups()
            advanceTimeBy(61_000)
            assertTrue(statuses.value.getValue(BackupCategory.PAYKIT_STORE).isRequired)
            sut.stopObservingBackups()
            runCurrent()

            val backups = unreadStoreBackups()
            sut = createSut(storeBackups = backups)
            sut.startObservingBackups()
            advanceTimeBy(61_000)
            assertTrue(statuses.value.getValue(BackupCategory.PAYKIT_STORE).isRequired)

            readToEnd(backups)
            advanceTimeBy(61_000)
            runCurrent()

            verifyBlocking(storedCopies, times(1)) { save(any(), any()) }
            assertFalse(statuses.value.getValue(BackupCategory.PAYKIT_STORE).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a paykit store that waits for its first read, or has no app, counts as no failed backup`() = test {
        val startedAt = currentTime
        whenever(clock.now()).thenAnswer { Instant.fromEpochMilliseconds(3_000 + currentTime - startedAt) }
        whenever(context.getString(R.string.settings__backup__failed_title)).thenReturn("Backup failed")
        whenever(context.getString(R.string.settings__backup__failed_message)).thenReturn("Retrying")
        stubPaykitStoreObserving(BackupItemStatus(synced = 1_000, required = 2_000))
        sut = createSut(storeBackups = unreadStoreBackups())
        try {
            sut.startObservingBackups()
            advanceTimeBy(65.minutes.inWholeMilliseconds)
            runCurrent()

            verify(context, never()).getString(R.string.settings__backup__failed_title)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `trying the backup of the paykit store again before its first read uploads nothing and says so`() = test {
        val statuses = stubPaykitStoreObserving(BackupItemStatus(synced = 1, required = 2))
        sut = createSut(storeBackups = unreadStoreBackups())

        assertIs<PaykitStoreBackupDeferred>(sut.triggerBackup(BackupCategory.PAYKIT_STORE).exceptionOrNull())

        val status = statuses.value.getValue(BackupCategory.PAYKIT_STORE)
        assertTrue(status.isRequired)
        assertFalse(status.running)
    }

    @Test
    fun `a last upload of the paykit store before its first read is told as not made`() = test {
        stubPaykitStoreObserving(BackupItemStatus(synced = 1, required = 2))
        sut = createSut(storeBackups = unreadStoreBackups())
        sut.setWiping(true)

        assertIs<PaykitStoreBackupDeferred>(sut.finishPaykitStoreBackup().exceptionOrNull())

        verifyBlocking(storedCopies, never()) { save(any(), any()) }
    }

    @Test
    fun `an upload of the paykit store follows the payment an allowance is about to make, but never the last one`() =
        test {
            stubPaykitStoreObserving()
            var payment = CompletableDeferred<Unit>()
            whenever(paykitWalletService.awaitAutomaticPayment()).doSuspendableAnswer { payment.await() }
            suspend fun change(number: Long) {
                paykitStoreChanges.value = number
                advanceTimeBy(20_000)
                runCurrent()
            }
            try {
                sut.startObservingBackups()
                runCurrent()
                change(1L)
                verifyBlocking(paykitStoreBackups, never()) { upload() }
                payment.complete(Unit)
                runCurrent()
                verifyBlocking(paykitStoreBackups, times(1)) { upload() }

                payment = CompletableDeferred()
                change(2L)
                verifyBlocking(paykitStoreBackups, times(1)) { upload() }
                val last = async { sut.finishPaykitStoreBackup() }
                runCurrent()
                assertTrue(last.isCompleted, "It waits for the payment")
                verifyBlocking(paykitStoreBackups, times(2)) { upload() }
            } finally {
                sut.stopObservingBackups()
            }
        }

    @Test
    fun `a change of the paykit store during a restore is uploaded after it`() = test {
        stubPaykitStoreObserving()
        sut.setRestorePending(true)
        try {
            sut.startObservingBackups()
            runCurrent()
            paykitStoreChanges.value = 1L
            advanceTimeBy(20_000)
            runCurrent()
            verifyBlocking(paykitStoreBackups, never()) { upload() }

            sut.setRestorePending(false)
            advanceTimeBy(20_000)
            runCurrent()
            verifyBlocking(paykitStoreBackups, times(1)) { upload() }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a last upload of the paykit store is made only for a change that still waits for one`() = test {
        val statuses = stubPaykitStoreObserving()
        sut.setWiping(true)
        assertTrue(sut.finishPaykitStoreBackup().isSuccess)
        verifyBlocking(paykitStoreBackups, never()) { upload() }

        statuses.value = mapOf(BackupCategory.PAYKIT_STORE to BackupItemStatus(synced = 1, required = 2))
        assertTrue(sut.finishPaykitStoreBackup().isSuccess)
        verifyBlocking(paykitStoreBackups, times(1)) { upload() }

        // A change nothing has seen yet.
        paykitStoreChanges.value = 1L
        assertTrue(sut.finishPaykitStoreBackup().isSuccess)
        verifyBlocking(paykitStoreBackups, times(2)) { upload() }
    }

    @Test
    fun `a change of the paykit store in the last upload before a reset asks for none in the next wallet`() = test {
        val statuses = stubPaykitStoreObserving()
        paykitStoreChanges.value = 1L
        sut.setWiping(true)
        assertTrue(sut.finishPaykitStoreBackup().isSuccess)
        statuses.value = emptyMap()
        sut.setWiping(false)
        try {
            sut.startObservingBackups()
            advanceTimeBy(61_000)
            runCurrent()

            verifyBlocking(paykitStoreBackups, times(1)) { upload() }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a last upload of the paykit store that outlasts the reset never reaches the next wallet`() = test {
        stubPaykitStoreObserving()
        paykitStoreChanges.value = 1L
        sut.setWiping(true)
        var context: CoroutineContext = EmptyCoroutineContext
        whenever { paykitStoreBackups.upload() }.doSuspendableAnswer {
            // As the upload goes on when its caller ends.
            context = currentCoroutineContext().minusKey(Job)
        }
        assertTrue(sut.finishPaykitStoreBackup().isSuccess)

        vssClients.withSuspendedClients(shutdown = {}) {}

        assertFailsWith<CancellationException> { withContext(context) { vssClients.withWallet {} } }
    }

    @Test
    fun `a last upload of the paykit store doesn't wait for a pay screen the reset closes`() = test {
        stubPaykitStoreObserving()
        paykitStoreChanges.value = 1L
        sut.setWiping(true)

        assertTrue(sut.finishPaykitStoreBackup().isSuccess)

        inOrder(paykitStoreBackups) {
            verify(paykitStoreBackups).setPayScreenOpen(false)
            verifyBlocking(paykitStoreBackups) { upload() }
        }
    }

    @Test
    fun `the paykit wallet that waited for a restore opens at its end, not after one that is incomplete`() = test {
        whenever(keychain.loadString(WalletConnectionRecovery.KEY, 0)).thenReturn("malformed")
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(paykitWalletService, never()).startIfInUse()

        whenever(keychain.loadString(WalletConnectionRecovery.KEY, 0)).thenReturn(null)
        assertTrue(sut.performFullRestoreFromLatestBackup().isSuccess)
        verify(paykitWalletService).startIfInUse()
    }

    @Test
    fun `spark exit backup does not upload again when observing restarts on foreground`() = test {
        val statuses = MutableStateFlow(mapOf(BackupCategory.SPARK_EXIT to BackupItemStatus(synced = 1, required = 1)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(SparkState(isSupported = true, isReady = true, hasSynced = true))
        )
        val backup = SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "state")
        whenever(sparkRepo.exitBackup()).thenReturn(Result.success(backup))
        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()
            sut.stopObservingBackups()

            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()

            verify(vssBackupClient, times(1)).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `spark exit data that changed while observing was stopped uploads when observing restarts`() = test {
        val statuses = MutableStateFlow(mapOf(BackupCategory.SPARK_EXIT to BackupItemStatus(synced = 1, required = 1)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(SparkState(isSupported = true, isReady = true, hasSynced = true))
        )
        val backup = SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "state")
        whenever(sparkRepo.exitBackup()).thenReturn(Result.success(backup))
        exitStateGeneration.value = 1L
        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()
            sut.stopObservingBackups()

            exitStateGeneration.value = 2L
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()

            verify(vssBackupClient, times(2)).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `spark connection backup survives a cancelled required-status write`() = test {
        assertSparkBackupSurvivesOwnerRetirement(initiallyReady = false)
    }

    @Test
    fun `spark exit backup resumes when the pending restore clears`() = test {
        assertSparkBackupResumesAfterRestore(expires = false)
    }

    @Test
    fun `spark exit backup resumes when the pending restore expires`() = test {
        assertSparkBackupResumesAfterRestore(expires = true)
    }

    @Test
    fun `spark exit backup resumes when another restore interrupts its debounce`() = test {
        assertSparkBackupResumesAfterRestore(expires = false, interruptDebounce = true)
    }

    private suspend fun TestScope.assertSparkBackupResumesAfterRestore(
        expires: Boolean,
        interruptDebounce: Boolean = false,
    ) {
        val category = BackupCategory.SPARK_EXIT
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(synced = 1, required = 1)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        val sparkState = MutableStateFlow(SparkState())
        whenever(sparkRepo.state).thenReturn(sparkState)
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "state"))
        )
        try {
            sut.setRestorePending(true)
            sut.startObservingBackups()
            runCurrent()
            sparkState.update { SparkState(isSupported = true, isReady = true, hasSynced = true) }
            exitStateGeneration.update { 1L }
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()
            assertFalse(statuses.value.getValue(category).isRequired)
            verify(vssBackupClient, never()).putObject(eq(category.name), any())

            if (expires) {
                whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(RESTORE_GATE_EXPIRED_AT))
                advanceTimeBy(RESTORE_GATE_EXPIRED_AT)
            } else {
                sut.setRestorePending(false)
            }
            runCurrent()
            if (interruptDebounce) {
                assertTrue(statuses.value.getValue(category).isRequired)
                sut.setRestorePending(true)
                runCurrent()
                advanceTimeBy(61_000)
                runCurrent()
                assertTrue(statuses.value.getValue(category).isRequired)
                assertFalse(statuses.value.getValue(category).running)
                verify(vssBackupClient, never()).putObject(eq(category.name), any())
                sut.setRestorePending(false)
                runCurrent()
            }
            advanceTimeBy(61_000)
            runCurrent()
            verify(vssBackupClient).putObject(eq(category.name), any())
            assertFalse(statuses.value.getValue(category).isRequired)

            sut.setRestorePending(true)
            runCurrent()
            sut.setRestorePending(false)
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()
            verify(vssBackupClient, times(1)).putObject(eq(category.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `spark exit generation survives a cancelled required-status write`() = test {
        assertSparkBackupSurvivesOwnerRetirement(initiallyReady = true)
    }

    @Test
    fun `spark exit observation continues after a required-status storage failure`() = test {
        val category = BackupCategory.SPARK_EXIT
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(synced = 1, required = 1)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(SparkState(isSupported = true, isReady = true, hasSynced = true))
        )
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "state"))
        )
        var failRequiredWrite = true
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            val prior = statuses.value[category] ?: BackupItemStatus()
            val updated = transform(AppCacheData(backupStatuses = statuses.value))
            val next = updated.backupStatuses[category] ?: BackupItemStatus()
            if (failRequiredWrite && next.required > prior.required) {
                failRequiredWrite = false
                throw IOException("status storage unavailable")
            }
            statuses.value = updated.backupStatuses
        }
        try {
            sut.startObservingBackups()
            runCurrent()
            assertFalse(failRequiredWrite)
            exitStateGeneration.value = 1L
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()
            verify(vssBackupClient).putObject(eq(category.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    private suspend fun TestScope.assertSparkBackupSurvivesOwnerRetirement(
        initiallyReady: Boolean,
    ) {
        val category = BackupCategory.SPARK_EXIT
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(synced = 1, required = 1)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        val sparkState = MutableStateFlow(
            SparkState(isSupported = true, isReady = initiallyReady, hasSynced = initiallyReady)
        )
        whenever(sparkRepo.state).thenReturn(sparkState)
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "state"))
        )
        val requiredWrite = CompletableDeferred<Unit>()
        var holdRequiredWrite = false
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            val prior = statuses.value[category] ?: BackupItemStatus()
            val updated = transform(AppCacheData(backupStatuses = statuses.value))
            val next = updated.backupStatuses[category] ?: BackupItemStatus()
            if (holdRequiredWrite && next.required > prior.required) {
                requiredWrite.complete(Unit)
                awaitCancellation()
            }
            statuses.value = updated.backupStatuses
        }
        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()
            holdRequiredWrite = true
            if (initiallyReady) {
                exitStateGeneration.value = 1L
            } else {
                sparkState.value = SparkState(isSupported = true, isReady = true, hasSynced = true)
            }
            runCurrent()
            assertTrue(requiredWrite.isCompleted)
            holdRequiredWrite = false
            val recovery = connectionRecoveryFixture(settingsStore, keychain, vssClients)
            assertFailsWith<BackupRepoTestError> {
                recovery.withIdentityChange { throw BackupRepoTestError("credentials unchanged") }
            }
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()
            val expectedUploads = if (initiallyReady) 2 else 1
            verify(vssBackupClient, times(expectedUploads)).putObject(eq(category.name), any())

            sut.stopObservingBackups()
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()
            verify(vssBackupClient, times(expectedUploads)).putObject(eq(category.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `spark exit backup defers, without uploading, until Spark has connected and synced`() = test {
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(false)

        assertIs<SparkExitBackupDeferred>(sut.triggerBackup(BackupCategory.SPARK_EXIT).exceptionOrNull())

        verify(vssBackupClient, never()).getObject(BackupCategory.SPARK_EXIT.name)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
    }

    @Test
    fun `first spark exit backup merges the stored one into Spark before replacing it`() = test {
        val stored = SparkExitBackupV1(createdAt = 500, network = "regtest", exitState = "stored")
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(false)
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name)).thenReturn(
            Result.success(
                VssItem(
                    key = BackupCategory.SPARK_EXIT.name,
                    value = json.encodeToString(stored).toByteArray(),
                    version = 1,
                )
            )
        )
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "merged"))
        )

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        inOrder(sparkRepo, vssBackupClient) {
            verify(sparkRepo).mergeRemoteExitBackup(stored)
            verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
        }
    }

    @Test
    fun `stored spark exit data spark can't import is kept apart and the upload goes through`() = test {
        val stored = json.encodeToString(SparkExitBackupV1(createdAt = 500, network = "regtest", exitState = "v9"))
            .toByteArray()
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(false)
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = stored, version = 1)))
        whenever(sparkRepo.mergeRemoteExitBackup(anyOrNull()))
            .thenReturn(Result.failure(SparkError.ExitStateUnimportable()))
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh"))
        )

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        inOrder(sparkRepo, vssBackupClient) {
            verify(vssBackupClient).putObject(BackupRepo.rejectedExitKey(stored), stored)
            verify(sparkRepo).skipUnimportableRemoteExitState("v9")
            verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
        }
    }

    @Test
    fun `stored spark exit data that doesn't parse is kept apart and the upload goes through`() = test {
        val stored = "not exit data".toByteArray()
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(false)
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = stored, version = 1)))
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh"))
        )

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        verify(vssBackupClient).putObject(BackupRepo.rejectedExitKey(stored), stored)
        verify(sparkRepo, never()).mergeRemoteExitBackup(anyOrNull())
        verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
    }

    @Test
    fun `a rejected spark exit copy already set aside is not uploaded again`() = test {
        val stored = "not exit data".toByteArray()
        stubUnreadableStoredExit(stored)
        val key = BackupRepo.rejectedExitKey(stored)
        whenever(
            vssBackupClient.getObject(key)
        ).thenReturn(Result.success(VssItem(key = key, value = stored, version = 1)))

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        verify(vssBackupClient, never()).putObject(argThat { startsWith(BackupRepo.SPARK_EXIT_REJECTED_KEY) }, any())
        verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
    }

    @Test
    fun `each rejected spark exit copy goes under its own digest key and never the plain key`() = test {
        val stored = "not exit data".toByteArray()
        stubUnreadableStoredExit(stored)

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        val digest = MessageDigest.getInstance("SHA-256").digest(stored).joinToString("") { "%02x".format(it) }
        verify(vssBackupClient).putObject("${BackupRepo.SPARK_EXIT_REJECTED_KEY}_${digest.take(16)}", stored)
        verify(vssBackupClient, never()).putObject(eq(BackupRepo.SPARK_EXIT_REJECTED_KEY), any())
    }

    private suspend fun stubUnreadableStoredExit(stored: ByteArray) {
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(false)
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = stored, version = 1)))
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh"))
        )
    }

    @Test
    fun `staged exit data spark rejects is set aside as the stored backup that holds it`() = test {
        val stored = json.encodeToString(SparkExitBackupV1(createdAt = 500, network = "regtest", exitState = "v9"))
            .toByteArray()
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = stored, version = 1)))
        whenever(sparkRepo.importStagedExitState()).thenReturn(StagedExitImport.Rejected("v9", "regtest"))
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh"))
        )

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        inOrder(sparkRepo, vssBackupClient) {
            verify(vssBackupClient).putObject(BackupRepo.rejectedExitKey(stored), stored)
            verify(sparkRepo).discardStagedExitState("v9")
            verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
        }
    }

    @Test
    fun `staged exit data spark rejects is set aside on its own once the stored backup moved on`() = test {
        val stored = json.encodeToString(SparkExitBackupV1(createdAt = 500, network = "regtest", exitState = "newer"))
            .toByteArray()
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = stored, version = 1)))
        whenever(sparkRepo.importStagedExitState()).thenReturn(StagedExitImport.Rejected("v9", "regtest"))
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh"))
        )

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        val kept = argumentCaptor<ByteArray>()
        verify(
            vssBackupClient
        ).putObject(argThat { startsWith("${BackupRepo.SPARK_EXIT_REJECTED_KEY}_") }, kept.capture())
        assertEquals(
            SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "v9"),
            json.decodeFromString<SparkExitBackupV1>(String(kept.firstValue)),
        )
        verify(sparkRepo).discardStagedExitState("v9")
        verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
    }

    @Test
    fun `staged exit data spark rejects merges the stored backup another device replaced before the upload`() = test {
        val newer = SparkExitBackupV1(createdAt = 500, network = "regtest", exitState = "newer")
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name)).thenReturn(
            Result.success(
                VssItem(
                    key = BackupCategory.SPARK_EXIT.name,
                    value = json.encodeToString(newer).toByteArray(),
                    version = 2
                )
            )
        )
        // A merge already ran in this session, before another device stored newer exit data.
        mergeFlagFollowsDiscard(hasMerged = true)
        whenever(sparkRepo.importStagedExitState()).thenReturn(StagedExitImport.Rejected("v9", "regtest"))
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh"))
        )

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        inOrder(sparkRepo, vssBackupClient) {
            verify(sparkRepo).mergeRemoteExitBackup(newer)
            verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
        }
    }

    @Test
    fun `a rejected staged copy dropped before a failed merge still merges on the next upload`() = test {
        val newer = SparkExitBackupV1(createdAt = 500, network = "regtest", exitState = "other device")
        val stored = VssItem(
            key = BackupCategory.SPARK_EXIT.name,
            value = json.encodeToString(newer).toByteArray(),
            version = 2
        )
        mergeFlagFollowsDiscard(hasMerged = true)
        whenever(sparkRepo.importStagedExitState())
            .thenReturn(StagedExitImport.Rejected("v9", "regtest"), StagedExitImport.NothingStaged)
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh"))
        )
        // The copy is set aside and dropped, then the read for the merge fails.
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name)).thenReturn(
            Result.success(stored),
            Result.failure(IllegalStateException("offline")),
            Result.success(stored),
        )
        assertTrue(sut.triggerBackup(BackupCategory.SPARK_EXIT).isFailure)

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        inOrder(sparkRepo, vssBackupClient) {
            verify(sparkRepo).mergeRemoteExitBackup(newer)
            verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
        }
    }

    @Test
    fun `stored exit data replaced while unreadable data was set aside is merged before the upload`() = test {
        val unreadable = "not exit data".toByteArray()
        val replaced = SparkExitBackupV1(createdAt = 600, network = "regtest", exitState = "other device")
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(false)
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name)).thenReturn(
            Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = unreadable, version = 1)),
            Result.success(
                VssItem(
                    key = BackupCategory.SPARK_EXIT.name,
                    value = json.encodeToString(replaced).toByteArray(),
                    version = 2
                )
            ),
        )
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh"))
        )

        sut.triggerBackup(BackupCategory.SPARK_EXIT).getOrThrow()

        inOrder(sparkRepo, vssBackupClient) {
            verify(vssBackupClient).putObject(BackupRepo.rejectedExitKey(unreadable), unreadable)
            verify(sparkRepo).mergeRemoteExitBackup(replaced)
            verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
        }
        verify(sparkRepo, never()).skipUnimportableRemoteExitState(anyOrNull())
    }

    @Test
    fun `a spark exit merge that fails for another reason still blocks the upload`() = test {
        val stored = json.encodeToString(SparkExitBackupV1(createdAt = 500, network = "regtest", exitState = "v1"))
            .toByteArray()
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(false)
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = stored, version = 1)))
        whenever(sparkRepo.mergeRemoteExitBackup(anyOrNull())).thenReturn(Result.failure(AppError("not connected")))
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh"))
        )

        assertTrue(sut.triggerBackup(BackupCategory.SPARK_EXIT).isFailure)

        verify(vssBackupClient, never()).putObject(argThat { startsWith(BackupRepo.SPARK_EXIT_REJECTED_KEY) }, any())
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
    }

    @Test
    fun `spark exit backup defers without uploading when merging stored exit data awaits reconciliation`() = test {
        val stored = json.encodeToString(SparkExitBackupV1(createdAt = 500, network = "regtest", exitState = "v1"))
            .toByteArray()
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(false)
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = stored, version = 1)))
        whenever(sparkRepo.mergeRemoteExitBackup(anyOrNull())).thenReturn(Result.failure(SparkExitBackupDeferred()))
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh")),
        )

        val result = sut.triggerBackup(BackupCategory.SPARK_EXIT)

        assertIs<SparkExitBackupDeferred>(result.exceptionOrNull())
        verify(vssBackupClient, never()).putObject(argThat { startsWith(BackupRepo.SPARK_EXIT_REJECTED_KEY) }, any())
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
    }

    @Test
    fun `spark exit backup defers immediately when staged exit import stays pending`() = test {
        whenever(sparkRepo.importStagedExitState()).thenReturn(StagedExitImport.Pending)

        val result = sut.triggerBackup(BackupCategory.SPARK_EXIT)

        assertIs<SparkExitBackupDeferred>(result.exceptionOrNull())
        verify(sparkRepo, never()).exitBackup()
        verify(vssBackupClient, never()).getObject(any())
        verify(vssBackupClient, never()).putObject(any(), any())
    }

    @Test
    fun `deferred spark exit backup uploads automatically once exitStateGeneration advances`() = test {
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever(sparkRepo.state).thenReturn(
            MutableStateFlow(SparkState(isSupported = true, isReady = true, hasSynced = true)),
        )
        val stored = json.encodeToString(SparkExitBackupV1(createdAt = 500, network = "regtest", exitState = "v1"))
            .toByteArray()
        var merged = false
        whenever(sparkRepo.hasMergedRemoteExitState).thenAnswer { merged }
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = stored, version = 1)))
        whenever { sparkRepo.mergeRemoteExitBackup(anyOrNull()) }.doSuspendableAnswer {
            merged = true
            Result.failure(SparkExitBackupDeferred())
        }
        var reconciled = false
        whenever { sparkRepo.exitBackup() }.doSuspendableAnswer {
            if (!merged || reconciled) {
                Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "clean"))
            } else {
                Result.success(null)
            }
        }
        try {
            sut.startObservingBackups()
            exitStateGeneration.value = 1L
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.SPARK_EXIT.name), any())

            reconciled = true
            exitStateGeneration.value = 2L
            runCurrent()
            advanceTimeBy(61_000)
            runCurrent()
            verify(vssBackupClient, times(1)).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a slow spark exit reconciliation does not block other backup categories`() = test {
        val stored = json.encodeToString(SparkExitBackupV1(createdAt = 500, network = "regtest", exitState = "v1"))
            .toByteArray()
        val mergeStarted = CompletableDeferred<Unit>()
        val releaseMerge = CompletableDeferred<Unit>()
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(false)
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = stored, version = 1)))
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "clean")),
        )
        whenever { sparkRepo.mergeRemoteExitBackup(anyOrNull()) }.doSuspendableAnswer {
            mergeStarted.complete(Unit)
            releaseMerge.await()
            Result.success(Unit)
        }

        val sparkBackup = async { sut.triggerBackup(BackupCategory.SPARK_EXIT) }
        runCurrent()
        assertTrue(mergeStarted.isCompleted)
        assertFalse(sparkBackup.isCompleted)

        sut.triggerBackup(BackupCategory.SETTINGS).getOrThrow()
        verify(vssBackupClient).putObject(eq(BackupCategory.SETTINGS.name), any())
        assertFalse(sparkBackup.isCompleted)

        releaseMerge.complete(Unit)
        sparkBackup.await().getOrThrow()
        verify(vssBackupClient).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
    }

    @Test
    fun `spark exit backup never replaces a stored one it could not read`() = test {
        whenever(sparkRepo.hasMergedRemoteExitState).thenReturn(false)
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.failure(AppError("unreachable")))
        whenever(sparkRepo.exitBackup()).thenReturn(
            Result.success(SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "fresh"))
        )

        assertTrue(sut.triggerBackup(BackupCategory.SPARK_EXIT).isFailure)

        verify(sparkRepo, never()).mergeRemoteExitBackup(anyOrNull())
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.SPARK_EXIT.name), any())
    }

    @Test
    fun `a restore sets aside spark exit data it can't read and reports it not restored`() = test {
        val stored = "not exit data".toByteArray()
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.success(VssItem(key = BackupCategory.SPARK_EXIT.name, value = stored, version = 1)))

        val failed = sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(BackupCategory.SPARK_EXIT in failed)
        verify(vssBackupClient).putObject(BackupRepo.rejectedExitKey(stored), stored)
        verify(sparkRepo, never()).restoreExitBackup(any(), any())
        verify(cacheStore, never()).updateBackupStatus(eq(BackupCategory.SPARK_EXIT), any())
    }

    private fun walletCopy(transfers: List<TransferEntity>, ceilings: Map<String, Int>? = null) = json.encodeToString(
        WalletBackupV1(
            createdAt = 1,
            transfers = transfers,
            privatePaykitHighestReservedReceiveIndexByAddressType = ceilings,
            paykitPaymentState = PaykitPaymentStateBackup(),
        )
    ).toByteArray()

    /** Stores [stored] as another device's WALLET copy, which uploads merge first, as the client's loop does. */
    private fun storeWalletCopy(stored: ByteArray) {
        whenever { vssBackupClient.putMerged(eq(BackupCategory.WALLET.name), any(), any(), any()) }
            .doSuspendableAnswer {
                // A copy the merge can't decode is written over.
                runSuspendCatching { it.getArgument<suspend (ByteArray) -> Unit>(2)(stored) }.onFailure { e ->
                    if (e !is IllegalArgumentException && e !is VssMergeHandlerException.Undecodable) {
                        return@doSuspendableAnswer Result.failure<MergedCopy>(e)
                    }
                }
                val value = it.getArgument<suspend () -> ByteArray>(3)()
                vssBackupClient.putObject(BackupCategory.WALLET.name, value)
                    .map { item -> MergedCopy.of(value, item.version) }
            }
    }

    @Test
    fun `a failed spark exit restore is reported as an incomplete restore`() = test {
        whenever(vssBackupClient.getObject(BackupCategory.SPARK_EXIT.name))
            .thenReturn(Result.failure(AppError("unreachable")))

        val failed = sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(BackupCategory.SPARK_EXIT in failed)
    }

    @Test
    fun `cancelled manual backup completes success and failure status writes`() = test {
        for (uploadSucceeds in listOf(true, false)) {
            val category = BackupCategory.SETTINGS
            val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
            val statusWriteStarted = CompletableDeferred<Unit>()
            val finishStatusWrite = CompletableDeferred<Unit>()
            whenever(cacheStore.backupStatuses).thenReturn(statuses)
            whenever(cacheStore.update(any())).doSuspendableAnswer {
                val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
                val updated = transform(AppCacheData(backupStatuses = statuses.value)).backupStatuses
                if (!updated.getValue(category).running) {
                    statusWriteStarted.complete(Unit)
                    finishStatusWrite.await()
                }
                statuses.value = updated
            }
            val uploadResult = if (uploadSucceeds) {
                Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1))
            } else {
                Result.failure(BackupRepoTestError("upload failed"))
            }
            whenever(vssBackupClient.putObject(eq(category.name), any())).thenReturn(uploadResult)

            val backup = launch { sut.triggerBackup(category) }
            runCurrent()
            assertTrue(statusWriteStarted.isCompleted)
            assertTrue(statuses.value.getValue(category).running)

            backup.cancel()
            runCurrent()
            assertFalse(backup.isCompleted)
            finishStatusWrite.complete(Unit)
            backup.join()

            val status = statuses.value.getValue(category)
            assertTrue(backup.isCancelled)
            assertFalse(status.running)
            assertEquals(if (uploadSucceeds) status.required else 0L, status.synced)
            assertEquals(!uploadSucceeds, status.isRequired)
        }
    }

    @Test
    fun `active guard uses captured backup namespace index instead of assuming index zero`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        val wire = requireNotNull(state.activeOnchainAttempt)
        whenever(db.configDao().getAll()).thenReturn(MutableStateFlow(listOf(to.bitkit.data.entities.ConfigEntity(2))))
        whenever(vssStoreIdProvider.getBackupWalletBinding(2)).thenReturn(wire.wallet.binding)
        stubWalletBackup(paykitPaymentState = state)
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        verify(
            onchainSendAttemptStore
        ).restoreActive(wire.restored("regtest", wire.wallet.binding, WalletScope.default, 2))
        verify(
            onchainSendAttemptStore,
            never()
        ).restoreActive(wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0))
    }

    @Test
    fun `payment backup waits for earlier uploads and propagates failure`() = test {
        val release = CompletableDeferred<Unit>()
        val uploads = mutableListOf<String?>()
        var fail = false
        whenever(usdtRepo.backupSnapshot()).thenReturn("older")
        whenever {
            vssBackupClient.putObject(
                argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) },
                any(),
            )
        }.doSuspendableAnswer {
            val payload = json.decodeFromString<UsdtRecoveryBackupV1>(it.getArgument<ByteArray>(1).decodeToString())
            if (payload.usdtWallet == "older") release.await()
            uploads += payload.usdtWallet
            if (fail) {
                Result.failure(BackupRepoTestError("offline"))
            } else {
                Result.success(VssItem(key = BackupCategory.WALLET.name, value = byteArrayOf(), version = 1))
            }
        }
        val background = async { sut.triggerBackup(BackupCategory.USDT_RECOVERY) }
        runCurrent()
        val payment = async { sut.persistUsdtRecoveryBackup("signed") }
        runCurrent()
        assertTrue(uploads.isEmpty())
        release.complete(Unit)
        background.await().getOrThrow()
        payment.await().getOrThrow()
        assertEquals(listOf<String?>("older", "signed"), uploads.toList())
        fail = true
        assertTrue(sut.persistUsdtRecoveryBackup("signed").isFailure)
    }

    @Test
    fun `payment backup retries setup before uploading`() = test {
        whenever { vssBackupClient.setup(any()) }
            .thenReturn(Result.failure(BackupRepoTestError("offline")))
            .thenReturn(Result.success(Unit))

        assertTrue(sut.persistUsdtRecoveryBackup("signed").isFailure)
        verify(vssBackupClient, never()).putObject(any(), any())

        sut.persistUsdtRecoveryBackup("signed").getOrThrow()
        verify(vssBackupClient, times(2)).setup(any())
        verify(vssBackupClient).putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any())
    }

    @Test
    fun `core restore failure retains wallet backup`() = test {
        stubWalletBackup(usdtWallet = "signed")
        whenever { usdtRepo.restoreBackup("signed") }.thenReturn(Result.failure(BackupRepoTestError("storage")))
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        val retained = argumentCaptor<String>()
        verify(keychain, times(2)).upsertString(eq(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name), retained.capture())
        assertEquals("signed", json.decodeFromString<WalletBackupV1>(retained.lastValue).usdtWallet)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `payment backup is refused while a wipe is pending from an earlier process`() = test {
        whenever(keychain.loadWipePending()).thenReturn("{}")

        assertTrue(sut.persistWalletBackup().isFailure)
        verify(vssBackupClient, never()).putObject(any(), any())
    }

    @Test
    fun `start observing is skipped while wiping`() = test {
        sut.setWiping(true)

        sut.startObservingBackups()
        runCurrent()

        verify(vssBackupClient, never()).setupWithRetry(any(), any(), any())
    }

    @Test
    fun `cancelled wallet restore clears transient state and retains its backup guard`() = test {
        val key = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name
        var retained: String? = null
        whenever(keychain.exists(key)).thenAnswer { retained != null }
        whenever(keychain.loadString(key)).thenAnswer { retained }
        whenever(keychain.upsertString(eq(key), any())).thenAnswer {
            retained = it.getArgument(1)
            Unit
        }
        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name))
            .thenReturn(Result.failure(CancellationException("cancelled")))

        assertFailsWith<CancellationException> {
            sut.performFullRestoreFromLatestBackup()
        }

        assertFalse(sut.isRestoring.value)
        assertEquals("", retained)
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
    }

    @Test
    fun `a restore gate that lapses by its timeout ends the restore in progress`() = test {
        val startedAt = currentTime
        whenever(clock.now()).thenAnswer { Instant.fromEpochMilliseconds(3_000 + currentTime - startedAt) }
        val states = mutableListOf<Boolean>()
        backgroundScope.launch { sut.restoreInProgress.collect { states += it } }
        runCurrent()

        sut.setRestorePending(true)
        runCurrent()
        advanceTimeBy(10.minutes + 1.seconds)
        runCurrent()

        assertEquals(listOf(false, true, false), states)
    }

    private suspend fun applyCacheUpdates() = doAnswer {
        val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
        cacheData.update(transform)
    }.whenever(cacheStore).update(any())

    @Test
    fun `a restore keeps the higher spark exit funding index of the device and the backup`() = test {
        applyCacheUpdates()
        cacheData.value = AppCacheData(sparkExitNextFundingIndexes = mapOf("regtest/wallet0" to 5))
        val backedUp = mapOf("regtest/wallet0" to 3, "regtest/wallet1" to 2)
        stubMetadataRestore(envelope = metadataEnvelope(cache = AppCacheData(sparkExitNextFundingIndexes = backedUp)))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(
            mapOf("regtest/wallet0" to 5, "regtest/wallet1" to 2),
            cacheData.value.sparkExitNextFundingIndexes,
            "an exit would fund from an address an earlier exit used",
        )
    }

    @Test
    fun `a restore brings back the backed-up spark exit funding index`() = test {
        applyCacheUpdates()
        val backedUp = mapOf("regtest/wallet0" to 3)
        stubMetadataRestore(envelope = metadataEnvelope(cache = AppCacheData(sparkExitNextFundingIndexes = backedUp)))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(backedUp, cacheData.value.sparkExitNextFundingIndexes)
    }

    @Test
    fun `a restore drops the device-only fields an older backup carried`() = test {
        applyCacheUpdates()
        val backedUp = AppCacheData(
            usdtDisplayBalance = CachedUsdtBalance(address = "0xaddress", network = "regtest", balance = 1u),
            deletedActivities = listOf("activity"),
        )
        stubMetadataRestore(envelope = metadataEnvelope(cache = backedUp))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertNull(cacheData.value.usdtDisplayBalance)
        assertEquals(listOf("activity"), cacheData.value.deletedActivities)
    }

    @Test
    fun `a restore marks each restored spark exit funding index for a look at its funding addresses`() = test {
        applyCacheUpdates()
        val backedUp = mapOf("regtest/wallet0" to 3)
        stubMetadataRestore(envelope = metadataEnvelope(cache = AppCacheData(sparkExitNextFundingIndexes = backedUp)))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(setOf("regtest/wallet0"), cacheData.value.sparkExitFundingRecoveryPending)
    }

    @Test
    fun `a metadata backup written before the spark exit funding index restores with none kept`() = test {
        applyCacheUpdates()
        val cache = json.parseToJsonElement(json.encodeToString(AppCacheData())).jsonObject -
            "sparkExitNextFundingIndexes"
        stubMetadataRestore(envelope = envelopeWithRawField(metadataEnvelope(), "cache", JsonObject(cache).toString()))

        val failed = sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertFalse(BackupCategory.METADATA in failed)
        assertTrue(cacheData.value.sparkExitNextFundingIndexes.isEmpty(), "an exit then scans for the index")
    }

    private fun earlierAddressStore(): SparkExitEarlierAddressStore {
        Env.initAppStoragePath(tempFolder.root.absolutePath)
        return SparkExitEarlierAddressStore(File(Env.sparkExitEarlierAddressesPath(0)))
    }

    private val sparkWalletKey get() = "${Env.network.name.lowercase()}/wallet0"

    @Test
    fun `a metadata backup carries the wallet's earlier spark exit addresses`() = test {
        val store = earlierAddressStore()
        val kept = SparkExitEarlierAddress.Kind.KEPT_CHANGE
        val cancelled = SparkExitEarlierAddress.Kind.CANCELLED_FUNDING
        store.add(SparkExitEarlierAddress("bcrt1qkept", "m/84'/1'/7797'/0/2", kept, sats = 600uL, atMillis = 1L))
        store.add(SparkExitEarlierAddress("bcrt1qcancelled", "m/84'/1'/7797'/0/0", cancelled, atMillis = 2L))
        stubMetadataBackupReads()
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture()) }
        val payload = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString())
        val expected = listOf(
            SparkExitEarlierAddressBackupV1("bcrt1qkept", "m/84'/1'/7797'/0/2", "keptChange", 1L),
            SparkExitEarlierAddressBackupV1("bcrt1qcancelled", "m/84'/1'/7797'/0/0", "cancelledFunding", 2L),
        )
        assertEquals(mapOf(sparkWalletKey to expected), payload.sparkExitEarlierAddresses)
    }

    @Test
    fun `a metadata backup has no trace of what is known of the node on this phone`() = test {
        stubMetadataBackupReads()
        cacheData.update { it.copy(knownChannelCount = 0, ldkSendHashesCompleteAt = 1L) }
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture()) }
        assertFalse("knownChannelCount" in dataCaptor.firstValue.decodeToString())
        assertFalse("ldkSendHashesCompleteAt" in dataCaptor.firstValue.decodeToString())
    }

    @Test
    fun `a metadata backup carries the jade wallets removed without their data, sorted`() = test {
        stubMetadataBackupReads()
        whenever { hwWalletStore.loadBackedUpDroppedJadeWalletIds() }.thenReturn(setOf("jade:b", "jade:a"))
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture()) }
        val payload = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString())
        assertEquals(listOf("jade:a", "jade:b"), payload.droppedJadeWalletIds)
    }

    @Test
    fun `a restore lists the backed-up earlier spark exit addresses and keeps the device's`() = test {
        val store = earlierAddressStore()
        val kept = SparkExitEarlierAddress.Kind.KEPT_CHANGE
        val onDevice = SparkExitEarlierAddress("bcrt1qdevice", "m/84'/1'/7797'/0/1", kept, sats = 600uL, atMillis = 5L)
        store.add(onDevice)
        val backedUp = listOf(
            SparkExitEarlierAddressBackupV1("bcrt1qdevice", "m/84'/1'/7797'/0/1", "cancelledFunding", 1L),
            SparkExitEarlierAddressBackupV1("bcrt1qrestored", "m/84'/1'/7797'/0/2", "keptChange", 2L),
            SparkExitEarlierAddressBackupV1("bcrt1qfuture", "m/84'/1'/7797'/0/3", "someLaterKind", 3L),
        )
        val envelope = json.encodeToString(
            MetadataBackupV1(
                createdAt = 123,
                tagMetadata = emptyList(),
                cache = AppCacheData(),
                sparkExitEarlierAddresses = mapOf(sparkWalletKey to backedUp),
            )
        )
        stubMetadataRestore(envelope = envelope)

        val failed = sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertFalse(BackupCategory.METADATA in failed, "a kind this app does not know fails the whole metadata")
        val restored = SparkExitEarlierAddress("bcrt1qrestored", "m/84'/1'/7797'/0/2", kept, atMillis = 2L)
        assertEquals(listOf(onDevice, restored), store.load())
    }

    @Test
    fun `a restore without a metadata backup still holds older invoices on both rails`() = test {
        whenever { cacheStore.update(any()) }.thenAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }

        cacheData.update { it.copy(knownChannelCount = 0, ldkSendHashesCompleteAt = 1L) }

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertNotNull(cacheData.value.sparkHistoryUnseededSince)
        assertNotNull(cacheData.value.ldkHistoryUnseededSince)
        assertNotNull(cacheData.value.sparkRestoredAt)
        assertNull(cacheData.value.knownChannelCount)
        assertNull(cacheData.value.ldkSendHashesCompleteAt)
    }

    @Test
    fun `metadata restore waits for admitted metadata capture and upload to drain`() = test {
        stubMetadataBackupReads()
        val captureStarted = CompletableDeferred<Unit>()
        val finishCapture = CompletableDeferred<Unit>()
        val uploadStarted = CompletableDeferred<Unit>()
        val finishUpload = CompletableDeferred<Unit>()
        val metadataRead = CompletableDeferred<Unit>()
        whenever(pubkyRepo.snapshotSessionBackupState()).doSuspendableAnswer {
            captureStarted.complete(Unit)
            finishCapture.await()
            Result.success(null)
        }
        whenever(vssBackupClient.putObject(eq(BackupCategory.METADATA.name), any())).doSuspendableAnswer {
            uploadStarted.complete(Unit)
            finishUpload.await()
            Result.success(VssItem(key = BackupCategory.METADATA.name, value = it.getArgument(1), version = 1))
        }
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).doSuspendableAnswer {
            metadataRead.complete(Unit)
            Result.success(null)
        }
        val backup = async { sut.triggerBackup(BackupCategory.METADATA) }
        captureStarted.await()
        val restore = async { sut.performFullRestoreFromLatestBackup() }
        try {
            runCurrent()
            assertFalse(metadataRead.isCompleted)
            assertFalse(restore.isCompleted)
            finishCapture.complete(Unit)
            runCurrent()
            assertTrue(uploadStarted.isCompleted)
            assertFalse(metadataRead.isCompleted)
            assertFalse(restore.isCompleted)

            finishUpload.complete(Unit)
            backup.await().getOrThrow()
            restore.await().getOrThrow()
            assertTrue(metadataRead.isCompleted)
        } finally {
            finishCapture.complete(Unit)
            finishUpload.complete(Unit)
            backup.cancelAndJoin()
            restore.cancelAndJoin()
        }
    }

    @Test
    fun `unavailable backup identity is temporary`() {
        assertTrue(BackupIdentityUnavailable().isTemporaryBackupFailure())
        assertTrue(BackupIdentityUnavailable(AppError("keychain unavailable")).isTemporaryBackupFailure())
    }

    @Test
    fun `released VSS auth transport failure is temporary without retrying authorization failures`() {
        for (prefix in listOf("", "error performing external request: ")) {
            for (url in listOf("http://127.0.0.1:1/lnurl_auth/auth", "https://auth.example.com/signed?k1=fixture")) {
                assertTrue(
                    VssException.AuthException(
                        "${prefix}error sending request for url ($url)"
                    ).isTemporaryBackupFailure()
                )
            }
            assertTrue(VssException.AuthException("${prefix}LNURL authentication timed out").isTemporaryBackupFailure())
            assertTrue(VssException.AuthException("${prefix}error sending request").isTemporaryBackupFailure())
        }
        listOf(
            "authorization was refused: LNURL Auth failed",
            "invalid data: invalid JWT",
            "HTTP status client error (401 Unauthorized)",
            "error performing external request: error decoding response body",
            "prefix error sending request for url (https://auth.example.com/auth)",
            "error performing external request: prefix error sending request for url (https://auth.example.com/auth)",
            "error sending request for url (file://auth.example.com/auth)",
            "error sending request for url (https:///auth)",
            "error sending request for url (not a URL)",
            "error sending request for url (https://auth.example.com/auth) suffix",
            "LNURL authentication timed out after retry",
            "error sending request body",
            "prefix error sending request",
        ).forEach { assertFalse(VssException.AuthException(it).isTemporaryBackupFailure(), it) }
        assertFalse(
            VssException.UnknownException(
                "error sending request for url (https://auth.example.com/auth)"
            ).isTemporaryBackupFailure()
        )
    }

    @Test
    fun `cold explicit auth transport failure retries without observation or another request`() = test {
        val category = BackupCategory.SETTINGS
        val error = VssException.AuthException(
            "error performing external request: error sending request for url (http://127.0.0.1:1/lnurl_auth/auth)",
        )
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever(vssBackupClient.putObject(eq(category.name), any()))
            .thenReturn(Result.failure(error))
            .thenReturn(Result.success(VssItem(category.name, byteArrayOf(), 1)))
        try {
            assertEquals(error, sut.triggerBackup(category).exceptionOrNull())
            assertTrue(statuses.value.getValue(category).isRequired)
            assertFalse(statuses.value.getValue(category).running)
            advanceTimeBy(10_000)
            runCurrent()
            verify(vssBackupClient, times(1)).putObject(eq(category.name), any())
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient, times(2)).setup(any())
            verify(vssBackupClient, times(2)).putObject(eq(category.name), any())
            assertFalse(statuses.value.getValue(category).isRequired)
            advanceTimeBy(600_000)
            runCurrent()
            verify(vssBackupClient, times(2)).putObject(eq(category.name), any())
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `cold explicit authorization denial stays pending without automatic retry`() = test {
        val category = BackupCategory.SETTINGS
        val error = VssException.AuthException("authorization was refused: LNURL Auth failed")
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever(vssBackupClient.putObject(eq(category.name), any())).thenReturn(Result.failure(error))
        try {
            assertEquals(error, sut.triggerBackup(category).exceptionOrNull())
            advanceTimeBy(600_000)
            runCurrent()
            verify(vssBackupClient, times(1)).putObject(eq(category.name), any())
            assertTrue(statuses.value.getValue(category).isRequired)
            assertFalse(statuses.value.getValue(category).running)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `merged read of an unsent auth request is temporary and other merged reads are not`() {
        for (prefix in listOf("", "error performing external request: ")) {
            assertTrue(
                VssMergeException.Read(
                    "Authentication error: ${prefix}error sending request for url (https://auth.example.com/auth)"
                ).isTemporaryBackupFailure()
            )
        }
        listOf(
            "Authentication error: authorization was refused: LNURL Auth failed",
            "Authentication error: HTTP status client error (401 Unauthorized)",
            "error sending request for url (https://auth.example.com/auth)",
            "Get error: error sending request for url (https://auth.example.com/auth)",
            "The stored copy cannot be decrypted or decoded",
        ).forEach { assertFalse(VssMergeException.Read(it).isTemporaryBackupFailure(), it) }
    }

    @Test
    fun `activity backup retries after a merged auth transport failure`() = test {
        val failure = mergedAuthFailure(sent = false)
        val statuses = MutableStateFlow(mapOf(BackupCategory.ACTIVITY to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubActivityBackupReads()
        failFirstActivityUpload(failure)
        try {
            assertEquals(failure, sut.triggerBackup(BackupCategory.ACTIVITY).exceptionOrNull())
            advanceTimeBy(15_000)
            runCurrent()
            verify(vssBackupClient, times(2)).putMerged(eq(BackupCategory.ACTIVITY.name), any(), any(), any())
            assertFalse(statuses.value.getValue(BackupCategory.ACTIVITY).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `metadata backup retries after its activity upload hits a merged auth transport failure`() = test {
        val failure = mergedAuthFailure(sent = false)
        // Held tag rows unknown, so the metadata write backs up activities first.
        cacheData.value = AppCacheData(
            backupStatuses = mapOf(BackupCategory.METADATA to BackupItemStatus(required = 1_000))
        )
        stubMetadataBackupReads()
        stubActivityBackupReads()
        failFirstActivityUpload(failure)
        try {
            assertEquals(failure, sut.triggerBackup(BackupCategory.METADATA).exceptionOrNull())
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
            advanceTimeBy(15_000)
            runCurrent()
            verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
            assertFalse(cacheData.value.backupStatuses.getValue(BackupCategory.METADATA).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `refused merged authorization leaves activity and metadata pending without retry`() = test {
        val failure = mergedAuthFailure(sent = true)
        cacheData.value = AppCacheData(
            backupStatuses = mapOf(
                BackupCategory.ACTIVITY to BackupItemStatus(required = 1_000),
                BackupCategory.METADATA to BackupItemStatus(required = 1_000),
            )
        )
        stubMetadataBackupReads()
        stubActivityBackupReads()
        whenever(vssBackupClient.putMerged(eq(BackupCategory.ACTIVITY.name), any(), any(), any()))
            .thenReturn(Result.failure(failure))
        try {
            assertEquals(failure, sut.triggerBackup(BackupCategory.ACTIVITY).exceptionOrNull())
            assertEquals(failure, sut.triggerBackup(BackupCategory.METADATA).exceptionOrNull())
            advanceTimeBy(600_000)
            runCurrent()
            verify(vssBackupClient, times(2)).putMerged(eq(BackupCategory.ACTIVITY.name), any(), any(), any())
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
            assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.ACTIVITY).isRequired)
            assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.METADATA).isRequired)
        } finally {
            sut.reset()
        }
    }

    /** The merge API's wrap of an auth error: [sent] is a refusal by the server, else a request that never left. */
    private fun mergedAuthFailure(sent: Boolean) = VssMergeException.Read(
        if (sent) {
            "Authentication error: authorization was refused: LNURL Auth failed"
        } else {
            "Authentication error: error performing external request: " +
                "error sending request for url (http://127.0.0.1:1/lnurl_auth/auth)"
        }
    )

    private suspend fun failFirstActivityUpload(failure: Throwable) {
        var calls = 0
        whenever(vssBackupClient.putMerged(eq(BackupCategory.ACTIVITY.name), any(), any(), any()))
            .doSuspendableAnswer {
                if (calls++ == 0) return@doSuspendableAnswer Result.failure(failure)
                val value = it.getArgument<suspend () -> ByteArray>(3)()
                vssBackupClient.putObject(it.getArgument(0), value).map { item -> MergedCopy.of(value, item.version) }
            }
    }

    @Test
    fun `released VSS connection failure is temporary without broad unknown retry`() {
        assertTrue(
            VssException.UnknownException("error sending request for url (http://127.0.0.1:1/putObjects)")
                .isTemporaryBackupFailure(),
        )
        listOf(
            "invalid ciphertext",
            "permission denied",
            "HTTP status client error (401 Unauthorized)",
            "error sending request for url (not a URL)",
            "prefix error sending request for url (https://example.com)",
            "error sending request for url (https://example.com/other)",
            "error sending request for url (file://example.com/putObjects)",
            "error sending request for url (https:///putObjects)",
            "error sending request for url (https://example.com/putObjects) suffix",
        ).forEach { assertFalse(VssException.UnknownException(it).isTemporaryBackupFailure()) }
    }

    @Test
    fun `settings backup retries the released VSS connection error and acknowledges recovery`() = test {
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(3_000))
        val category = BackupCategory.SETTINGS
        val backupStatuses = MutableStateFlow(mapOf(category to BackupItemStatus(synced = 1_000, required = 2_000)))
        stubBackupStatuses(backupStatuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        var attempts = 0
        whenever(vssBackupClient.putObject(eq(category.name), any())).doSuspendableAnswer {
            attempts += 1
            if (attempts == 1) {
                Result.failure(
                    VssException.UnknownException("error sending request for url (http://127.0.0.1:1/putObjects)")
                )
            } else {
                Result.success(VssItem(category.name, it.getArgument(1), 1))
            }
        }
        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(1, attempts)
            assertTrue(backupStatuses.value.getValue(category).isRequired)
            advanceTimeBy(20_000)
            runCurrent()
            assertEquals(2, attempts)
            assertFalse(backupStatuses.value.getValue(category).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `reset prevents an interrupted observer setup from initializing the old LDK client`() = test {
        val setupStarted = CompletableDeferred<Unit>()
        val allowSetup = CompletableDeferred<Unit>()
        val backupStatuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        val allowWalletClear = CompletableDeferred<Unit>().apply { complete(Unit) }
        stubBackupStatuses(backupStatuses, allowWalletClear) {}
        stubBackupObservers()
        whenever { vssBackupClient.setupWithRetry(any(), any(), any()) }.doSuspendableAnswer {
            setupStarted.complete(Unit)
            allowSetup.await()
            Result.success(Unit)
        }

        sut.startObservingBackups()
        setupStarted.await()
        sut.setWiping(true)
        val reset = async { sut.reset() }
        runCurrent()
        allowSetup.complete(Unit)
        reset.await()
        runCurrent()

        verify(vssBackupClientLdk, never()).setup()
    }

    @Test
    fun `consumed settings change survives observation stop`() = test {
        assertConsumedSettingsChangeSurvivesStop(reset = false)
    }

    @Test
    fun `consumed settings change survives reset when wipe does not clear data`() = test {
        assertConsumedSettingsChangeSurvivesStop(reset = true)
    }

    private suspend fun TestScope.assertConsumedSettingsChangeSurvivesStop(reset: Boolean) {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000, synced = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        sut.startObservingBackups()
        runCurrent()

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var holdNextWrite = true
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            if (holdNextWrite) {
                holdNextWrite = false
                entered.complete(Unit)
                release.await()
            }
            statuses.update { current -> transform(AppCacheData(backupStatuses = current)).backupStatuses }
        }
        settingsData.update { it.copy(selectedCurrency = "EUR") }
        entered.await()
        val resetJob = if (reset) async { sut.reset() } else null
        if (!reset) sut.stopObservingBackups()
        try {
            runCurrent()
            release.complete(Unit)
            resetJob?.await()
            runCurrent()
            assertTrue(statuses.value.getValue(category).isRequired)
            sut.startObservingBackups()
            advanceTimeBy(5_000)
            runCurrent()
            val payload = argumentCaptor<ByteArray>()
            verify(vssBackupClient).putObject(eq(category.name), payload.capture())
            assertTrue(payload.firstValue.decodeToString().contains("EUR"))
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            release.complete(Unit)
            resetJob?.join()
            sut.reset()
        }
    }

    @Test
    fun `reset drains cancelled setup even after stop and restart`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever { vssBackupClient.setupWithRetry(any(), any(), any()) }.doSuspendableAnswer {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            Result.success(Unit)
        }

        sut.startObservingBackups()
        entered.await()
        sut.stopObservingBackups()
        sut.startObservingBackups()
        sut.setWiping(true)
        val reset = async { sut.reset() }
        try {
            runCurrent()
            assertFalse(reset.isCompleted)
            verify(vssBackupClient, times(1)).setupWithRetry(any(), any(), any())
            reset.cancel()
            runCurrent()
            assertFalse(reset.isCompleted)
        } finally {
            release.complete(Unit)
            reset.join()
        }
        verify(vssBackupClientLdk, never()).setup()
    }

    @Test
    fun `restart waits for prior upload cleanup before scheduling replacement`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        var attempts = 0
        whenever { vssBackupClient.putObject(eq(category.name), any()) }.doSuspendableAnswer {
            attempts += 1
            if (attempts == 1) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
            Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1))
        }

        sut.startObservingBackups()
        advanceTimeBy(5_000)
        runCurrent()
        entered.await()
        sut.stopObservingBackups()
        sut.startObservingBackups()
        try {
            runCurrent()
            assertTrue(statuses.value.getValue(category).running)
            verify(vssBackupClient, times(1)).setupWithRetry(any(), any(), any())
            assertEquals(1, attempts)
            release.complete(Unit)
            runCurrent()
            verify(vssBackupClient, times(2)).setupWithRetry(any(), any(), any())
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(2, attempts)
            assertFalse(statuses.value.getValue(category).running)
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `settings changed during restart cleanup remain pending without another edit`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val statuses = MutableStateFlow(
            mapOf(
                BackupCategory.WIDGETS to BackupItemStatus(required = 1_000),
                BackupCategory.SETTINGS to BackupItemStatus(required = 1_000, synced = 1_000),
            )
        )
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        var widgetAttempts = 0
        whenever { vssBackupClient.putObject(eq(BackupCategory.WIDGETS.name), any()) }.doSuspendableAnswer {
            widgetAttempts += 1
            if (widgetAttempts == 1) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
            Result.success(VssItem(key = BackupCategory.WIDGETS.name, value = byteArrayOf(), version = 1))
        }
        sut.startObservingBackups()
        advanceTimeBy(5_000)
        runCurrent()
        entered.await()
        sut.stopObservingBackups()
        sut.startObservingBackups()
        try {
            runCurrent()
            settingsData.update { it.copy(selectedCurrency = "EUR") }
            runCurrent()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.SETTINGS.name), any())
            release.complete(Unit)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            val payload = argumentCaptor<ByteArray>()
            verify(vssBackupClient).putObject(eq(BackupCategory.SETTINGS.name), payload.capture())
            assertTrue(payload.firstValue.decodeToString().contains("EUR"))
            assertFalse(statuses.value.getValue(BackupCategory.SETTINGS).isRequired)
        } finally {
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `temporary retry waits for other category cleanup during restart`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val statuses = MutableStateFlow(
            mapOf(
                BackupCategory.WIDGETS to BackupItemStatus(required = 1_000),
                BackupCategory.WALLET to BackupItemStatus(required = 1_000),
            )
        )
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever { privatePaykitAddressReservationRepo.backupSnapshot() }
            .thenReturn(Result.failure(VssException.NetworkException("offline")))
            .thenReturn(Result.success(null))
        var widgetAttempts = 0
        whenever { vssBackupClient.putObject(eq(BackupCategory.WIDGETS.name), any()) }.doSuspendableAnswer {
            widgetAttempts += 1
            if (widgetAttempts == 1) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
            Result.success(VssItem(key = BackupCategory.WIDGETS.name, value = byteArrayOf(), version = 1))
        }
        sut.startObservingBackups()
        advanceTimeBy(5_000)
        runCurrent()
        entered.await()
        verify(privatePaykitAddressReservationRepo).backupSnapshot()
        sut.stopObservingBackups()
        sut.startObservingBackups()
        try {
            advanceTimeBy(20_000)
            runCurrent()
            verify(privatePaykitAddressReservationRepo, times(1)).backupSnapshot()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
            release.complete(Unit)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
            assertFalse(statuses.value.getValue(BackupCategory.WALLET).isRequired)
        } finally {
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `full backup requested during observer cleanup resumes without restart`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        var attempts = 0
        whenever { vssBackupClient.putObject(eq(category.name), any()) }.doSuspendableAnswer {
            attempts += 1
            if (attempts == 1) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
            Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1))
        }

        sut.startObservingBackups()
        advanceTimeBy(5_000)
        runCurrent()
        entered.await()
        sut.stopObservingBackups()
        sut.scheduleFullBackup()
        try {
            runCurrent()
            assertTrue(statuses.value.getValue(category).running)
            verify(vssBackupClient, times(1)).setupWithRetry(any(), any(), any())
            assertEquals(1, attempts)
            release.complete(Unit)
            runCurrent()
            verify(vssBackupClient, times(1)).setupWithRetry(any(), any(), any())
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(2, attempts)
            assertFalse(statuses.value.getValue(category).running)
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `manual finalization cannot recreate status entries after reset`() = test {
        val data = MutableStateFlow(AppCacheData())
        val store = mock<DataStore<AppCacheData>>()
        whenever(store.data).thenReturn(data)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var holdNextWrite = false
        whenever { store.updateData(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<suspend (AppCacheData) -> AppCacheData>(0)
            if (holdNextWrite) {
                holdNextWrite = false
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
            transform(data.value).also { value -> data.value = value }
        }
        whenever { vssBackupClient.putObject(eq(BackupCategory.SETTINGS.name), any()) }.doSuspendableAnswer {
            holdNextWrite = true
            Result.success(VssItem(key = BackupCategory.SETTINGS.name, value = byteArrayOf(), version = 1))
        }
        val repo = createSut(backupCache = CacheStore(store))
        val manual = async { repo.triggerBackup(BackupCategory.SETTINGS) }
        entered.await()
        val reset = async { repo.reset() }
        try {
            runCurrent()
            assertFalse(reset.isCompleted)
        } finally {
            release.complete(Unit)
            reset.await()
        }
        data.value = AppCacheData()
        assertTrue(manual.await().isFailure)
        assertTrue(data.value.backupStatuses.isEmpty())
    }

    @Test
    fun `reset drains manual upload so failed wipe can resume pending backups`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        var attempts = 0
        whenever { vssBackupClient.putObject(eq(category.name), any()) }.doSuspendableAnswer {
            attempts += 1
            if (attempts == 1) {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                return@doSuspendableAnswer Result.failure(AppError("upload interrupted"))
            }
            Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1))
        }
        val manual = async { sut.triggerBackup(category) }
        entered.await()
        val reset = async { sut.reset() }
        try {
            runCurrent()
            assertFalse(reset.isCompleted)
        } finally {
            release.complete(Unit)
            reset.await()
            manual.await()
        }
        try {
            sut.startObservingBackups()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(2, attempts)
            assertFalse(statuses.value.getValue(category).running)
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `failed explicit USDT callback retries backup after observation stops without acknowledging Core`() = test {
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        sut.startObservingBackups()
        sut.stopObservingBackups()
        runCurrent()
        val service = UsdtService(keychain, Provider { sut })
        whenever(usdtRepo.backupSnapshot()).thenReturn("same-signed-operation")
        whenever { vssBackupClient.putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any()) }
            .thenReturn(
                Result.failure(
                    VssException.UnknownException("error sending request for url (http://127.0.0.1:1/putObjects)")
                )
            )
            .thenReturn(Result.success(VssItem(key = "recovery", value = byteArrayOf(), version = 1)))
        try {
            assertTrue(runCatching { service.recoveryBackup.persist("same-signed-operation") }.isFailure)
            assertEquals(0L, service.recoveryGeneration)
            advanceTimeBy(15_001)
            runCurrent()
            assertFalse(statuses.value.getValue(BackupCategory.USDT_RECOVERY).isRequired)
            assertEquals(0L, service.recoveryGeneration)
            service.recoveryBackup.persist("same-signed-operation")
            assertEquals(1L, service.recoveryGeneration)
            val keys = argumentCaptor<String>()
            val payloads = argumentCaptor<ByteArray>()
            verify(vssBackupClient, times(3)).putObject(keys.capture(), payloads.capture())
            assertEquals(1, keys.allValues.distinct().size)
            assertTrue(payloads.allValues.all { it.contentEquals(payloads.firstValue) })
            verify(privatePaykitAddressReservationRepo, never()).backupSnapshot()
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `manual backup failure retries without observation`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever { vssBackupClient.putObject(eq(category.name), any()) }
            .thenReturn(Result.failure(VssException.NetworkException("offline")))
            .thenReturn(Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1)))
        try {
            assertTrue(sut.triggerBackup(category).isFailure)
            advanceTimeBy(15_001)
            runCurrent()
            verify(vssBackupClient, times(2)).putObject(eq(category.name), any())
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `reset and wipe revoke explicit retry admission before client replacement`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever { vssBackupClient.putObject(eq(category.name), any()) }
            .thenReturn(Result.failure(VssException.NetworkException("offline")))
            .thenReturn(Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1)))
        assertTrue(sut.triggerBackup(category).isFailure)
        sut.setWiping(true)
        sut.reset()
        advanceTimeBy(20_000)
        runCurrent()
        verify(vssBackupClient, times(1)).putObject(eq(category.name), any())
        assertTrue(sut.triggerBackup(category).isFailure)
        sut.setWiping(false)
        sut.triggerBackup(category).getOrThrow()
        advanceTimeBy(20_000)
        runCurrent()
        verify(vssBackupClient, times(2)).putObject(eq(category.name), any())
        assertFalse(statuses.value.getValue(category).isRequired)
        sut.reset()
    }

    @Test
    fun `explicit retry retains newer required data until the successor succeeds`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        var attempts = 0
        whenever { vssBackupClient.putObject(eq(category.name), any()) }.doSuspendableAnswer {
            attempts += 1
            if (attempts == 1) return@doSuspendableAnswer Result.failure(VssException.NetworkException("offline"))
            if (attempts == 2) {
                statuses.update { data ->
                    val current = data.getValue(category)
                    data + (category to current.copy(required = current.required + 1))
                }
            }
            Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1))
        }
        try {
            assertTrue(sut.triggerBackup(category).isFailure)
            advanceTimeBy(20_001)
            runCurrent()
            assertEquals(3, attempts)
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `full request survives coalescing with a cancelled observer upload`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        whenever { vssBackupClient.putObject(eq(category.name), any()) }.doSuspendableAnswer {
            attempts += 1
            if (attempts == 1) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
            Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1))
        }
        sut.startObservingBackups()
        advanceTimeBy(5_000)
        runCurrent()
        entered.await()
        sut.scheduleFullBackup()
        sut.stopObservingBackups()
        try {
            advanceTimeBy(20_000)
            runCurrent()
            assertEquals(1, attempts)
            release.complete(Unit)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(2, attempts)
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `permanent failure and caller cancellation do not admit explicit retry`() = test {
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        val entered = CompletableDeferred<Unit>()
        var attempts = 0
        whenever { vssBackupClient.putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any()) }
            .doSuspendableAnswer {
                attempts += 1
                if (attempts == 1) {
                    Result.failure(VssException.UnknownException("invalid credentials"))
                } else {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
        assertTrue(sut.persistUsdtRecoveryBackup("signed").isFailure)
        advanceTimeBy(600_000)
        runCurrent()
        assertEquals(1, attempts)
        val caller = launch { sut.persistUsdtRecoveryBackup("signed") }
        entered.await()
        caller.cancelAndJoin()
        advanceTimeBy(600_000)
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(statuses.value.getValue(BackupCategory.USDT_RECOVERY).isRequired)
        sut.reset()
    }

    @Test
    fun `manual success follows a consumed change after observers stop`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000, synced = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        sut.startObservingBackups()
        runCurrent()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        whenever { vssBackupClient.putObject(eq(category.name), any()) }.doSuspendableAnswer {
            attempts += 1
            if (attempts == 1) {
                entered.complete(Unit)
                release.await()
            }
            Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1))
        }
        val manual = async { sut.triggerBackup(category) }
        entered.await()
        settingsData.update { it.copy(selectedCurrency = "EUR") }
        runCurrent()
        sut.stopObservingBackups()
        try {
            release.complete(Unit)
            manual.await().getOrThrow()
            advanceTimeBy(5_001)
            runCurrent()
            assertEquals(2, attempts)
            assertFalse(statuses.value.getValue(category).isRequired)
            val payloads = argumentCaptor<ByteArray>()
            verify(vssBackupClient, times(2)).putObject(eq(category.name), payloads.capture())
            assertTrue(payloads.secondValue.decodeToString().contains("EUR"))
        } finally {
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `consumed change cannot orphan a retained explicit retry timer`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000, synced = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        sut.startObservingBackups()
        runCurrent()
        whenever { vssBackupClient.putObject(eq(category.name), any()) }
            .thenReturn(Result.failure(VssException.NetworkException("offline")))
            .thenReturn(Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1)))
        assertTrue(sut.triggerBackup(category).isFailure)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var holdNextWrite = true
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            if (holdNextWrite) {
                holdNextWrite = false
                entered.complete(Unit)
                release.await()
            }
            statuses.update { current -> transform(AppCacheData(backupStatuses = current)).backupStatuses }
        }
        settingsData.update { it.copy(selectedCurrency = "EUR") }
        entered.await()
        sut.stopObservingBackups()
        try {
            release.complete(Unit)
            runCurrent()
            advanceTimeBy(15_001)
            runCurrent()
            verify(vssBackupClient, times(2)).putObject(eq(category.name), any())
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `older retry timer cannot shorten a newer explicit failure backoff`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        var attempts = 0
        whenever { vssBackupClient.putObject(eq(category.name), any()) }.doSuspendableAnswer {
            attempts += 1
            if (attempts < 3) {
                Result.failure(VssException.NetworkException("offline"))
            } else {
                Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1))
            }
        }
        try {
            assertTrue(sut.triggerBackup(category).isFailure)
            advanceTimeBy(5_000)
            assertTrue(sut.triggerBackup(category).isFailure)
            advanceTimeBy(15_000)
            runCurrent()
            assertEquals(2, attempts)
            advanceTimeBy(10_001)
            runCurrent()
            assertEquals(3, attempts)
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `stale timer continuation respects a concurrent explicit failure backoff`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        var attempts = 0
        whenever { vssBackupClient.putObject(eq(category.name), any()) }.doSuspendableAnswer {
            attempts += 1
            if (attempts < 3) {
                Result.failure(VssException.NetworkException("offline"))
            } else {
                Result.success(VssItem(key = category.name, value = byteArrayOf(), version = 1))
            }
        }
        assertTrue(sut.triggerBackup(category).isFailure)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var holdNextReturn = true
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            statuses.update { current -> transform(AppCacheData(backupStatuses = current)).backupStatuses }
            if (holdNextReturn) {
                holdNextReturn = false
                entered.complete(Unit)
                release.await()
            }
        }
        advanceTimeBy(10_000)
        runCurrent()
        entered.await()
        try {
            assertTrue(sut.triggerBackup(category).isFailure)
            release.complete(Unit)
            runCurrent()
            advanceTimeBy(5_001)
            runCurrent()
            assertEquals(2, attempts)
            advanceTimeBy(20_000)
            runCurrent()
            assertEquals(3, attempts)
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `committed recovery revision survives cancellation after an older permanent failure`() = test {
        val category = BackupCategory.USDT_RECOVERY
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever(usdtRepo.backupSnapshot()).thenReturn("signed")
        var attempts = 0
        whenever { vssBackupClient.putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any()) }
            .doSuspendableAnswer {
                attempts++
                if (attempts == 1) {
                    Result.failure(VssException.UnknownException("invalid data"))
                } else {
                    Result.success(VssItem(key = "recovery", value = byteArrayOf(), version = 1))
                }
            }
        assertTrue(sut.persistUsdtRecoveryBackup("signed").isFailure)
        val failedRevision = statuses.value.getValue(category).required
        sut.startObservingBackups()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, attempts)
        val committed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            statuses.update { current -> transform(AppCacheData(backupStatuses = current)).backupStatuses }
            val status = statuses.value.getValue(category)
            if (!committed.isCompleted && status.required > failedRevision && !status.running) {
                committed.complete(Unit)
                release.await()
            }
        }
        val service = UsdtService(keychain, Provider { sut })
        val callback = launch { service.recoveryBackup.persist("signed") }
        try {
            committed.await()
            callback.cancel()
            runCurrent()
            release.complete(Unit)
            callback.join()
            assertEquals(0L, service.recoveryGeneration)
            assertTrue(statuses.value.getValue(category).required > failedRevision)
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(2, attempts)
            assertFalse(statuses.value.getValue(category).isRequired)
            assertEquals(0L, service.recoveryGeneration)
        } finally {
            release.complete(Unit)
            callback.cancelAndJoin()
            sut.reset()
        }
    }

    @Test
    fun `explicit recovery callback bypasses scheduled debounce and owns its acknowledgement`() = test {
        val category = BackupCategory.USDT_RECOVERY
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever(usdtRepo.backupSnapshot()).thenReturn("background")
        val uploads = mutableListOf<String?>()
        whenever { vssBackupClient.putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any()) }
            .doSuspendableAnswer {
                val payload = json.decodeFromString<UsdtRecoveryBackupV1>(it.getArgument<ByteArray>(1).decodeToString())
                uploads += payload.usdtWallet
                Result.success(VssItem(key = "recovery", value = byteArrayOf(), version = 1))
            }
        sut.startObservingBackups()
        runCurrent()
        advanceTimeBy(150)
        val service = UsdtService(keychain, Provider { sut })
        val callback = async { service.recoveryBackup.persist("signed") }
        try {
            runCurrent()
            assertTrue(callback.isCompleted, "Explicit recovery must not wait for scheduled debounce")
            callback.await()
            assertEquals(listOf<String?>("signed"), uploads)
            assertEquals(1L, service.recoveryGeneration)
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(listOf<String?>("signed"), uploads)
        } finally {
            callback.cancelAndJoin()
            sut.reset()
        }
    }

    @Test
    fun `cancelled queued USDT callback retains its required revision`() = test {
        val category = BackupCategory.USDT_RECOVERY
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        val release = CompletableDeferred<Unit>()
        val uploads = mutableListOf<String?>()
        val service = UsdtService(keychain, Provider { sut })
        whenever(usdtRepo.backupSnapshot()).thenReturn("older")
        whenever { vssBackupClient.putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any()) }
            .doSuspendableAnswer {
                val payload = json.decodeFromString<UsdtRecoveryBackupV1>(it.getArgument<ByteArray>(1).decodeToString())
                uploads += payload.usdtWallet
                release.await()
                Result.success(VssItem(key = "recovery", value = byteArrayOf(), version = 1))
            }
        val older = async { sut.triggerBackup(category) }
        runCurrent()
        val olderRequired = statuses.value.getValue(category).required
        val queued = launch { service.recoveryBackup.persist("newer") }
        try {
            runCurrent()
            queued.cancelAndJoin()
            release.complete(Unit)
            older.await().getOrThrow()
            runCurrent()
            val status = statuses.value.getValue(category)
            assertTrue(status.required > olderRequired)
            assertTrue(status.isRequired)
            assertEquals(0L, service.recoveryGeneration)
            assertEquals(listOf<String?>("older"), uploads)
        } finally {
            queued.cancelAndJoin()
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `queued USDT callback cannot satisfy a later cancelled revision`() = test {
        val category = BackupCategory.USDT_RECOVERY
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        val release = CompletableDeferred<Unit>()
        val uploads = mutableListOf<String?>()
        whenever(usdtRepo.backupSnapshot()).thenReturn("older")
        whenever { vssBackupClient.putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any()) }
            .doSuspendableAnswer {
                val payload = json.decodeFromString<UsdtRecoveryBackupV1>(it.getArgument<ByteArray>(1).decodeToString())
                uploads += payload.usdtWallet
                if (payload.usdtWallet == "older") release.await()
                Result.success(VssItem(key = "recovery", value = byteArrayOf(), version = 1))
            }
        val older = async { sut.triggerBackup(category) }
        runCurrent()
        val first = async { sut.persistUsdtRecoveryBackup("first") }
        runCurrent()
        val second = launch { sut.persistUsdtRecoveryBackup("second") }
        try {
            runCurrent()
            second.cancelAndJoin()
            release.complete(Unit)
            older.await().getOrThrow()
            first.await().getOrThrow()
            runCurrent()
            assertTrue(statuses.value.getValue(category).isRequired)
            assertEquals(listOf<String?>("older", "first"), uploads)
        } finally {
            second.cancelAndJoin()
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `older reserved callback preserves a newer failure backoff`() = test {
        val category = BackupCategory.USDT_RECOVERY
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever(usdtRepo.backupSnapshot()).thenReturn("newer")
        val uploads = mutableListOf<String?>()
        whenever { vssBackupClient.putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any()) }
            .doSuspendableAnswer {
                val payload = json.decodeFromString<UsdtRecoveryBackupV1>(it.getArgument<ByteArray>(1).decodeToString())
                uploads += payload.usdtWallet
                if (uploads.size == 1) {
                    Result.failure(VssException.NetworkException("offline"))
                } else {
                    Result.success(VssItem(key = "recovery", value = byteArrayOf(), version = 1))
                }
            }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var holdNextReturn = true
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            statuses.update { current -> transform(AppCacheData(backupStatuses = current)).backupStatuses }
            if (holdNextReturn) {
                holdNextReturn = false
                entered.complete(Unit)
                release.await()
            }
        }
        val older = async { sut.persistUsdtRecoveryBackup("older") }
        entered.await()
        try {
            assertTrue(sut.persistUsdtRecoveryBackup("newer").isFailure)
            advanceTimeBy(5_000)
            release.complete(Unit)
            older.await().getOrThrow()
            runCurrent()
            advanceTimeBy(5_001)
            runCurrent()
            assertEquals(listOf<String?>("newer", "older"), uploads)
            assertTrue(statuses.value.getValue(category).isRequired)
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(listOf<String?>("newer", "older", "newer"), uploads)
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            release.complete(Unit)
            sut.reset()
        }
    }

    @Test
    fun `USDT callback does not acknowledge reset cancellation and retries the same recovery record`() = test {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val service = UsdtService(keychain, Provider { sut })
        var attempts = 0
        whenever { vssBackupClient.putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any()) }
            .doSuspendableAnswer {
                attempts += 1
                if (attempts == 1) {
                    entered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                }
                Result.success(VssItem(key = "recovery", value = byteArrayOf(), version = 1))
            }
        val pending = async { runCatching { service.recoveryBackup.persist("same-signed-operation") } }
        entered.await()
        val reset = async { sut.reset() }
        try {
            runCurrent()
            assertFalse(reset.isCompleted)
        } finally {
            release.complete(Unit)
            reset.await()
        }
        assertTrue(pending.await().isFailure)
        assertEquals(0L, service.recoveryGeneration)
        service.recoveryBackup.persist("same-signed-operation")
        assertEquals(1L, service.recoveryGeneration)
        val keys = argumentCaptor<String>()
        val payloads = argumentCaptor<ByteArray>()
        verify(vssBackupClient, times(2)).putObject(keys.capture(), payloads.capture())
        assertEquals(keys.firstValue, keys.secondValue)
        assertTrue(payloads.firstValue.contentEquals(payloads.secondValue))
        sut.reset()
    }

    @Test
    fun `explicit backups are rejected throughout wallet wipe`() = test {
        sut.setWiping(true)
        sut.reset()
        assertTrue(sut.triggerBackup(BackupCategory.SETTINGS).isFailure)
        assertTrue(sut.persistWalletBackup().isFailure)
        assertTrue(sut.persistUsdtRecoveryBackup("signed").isFailure)
        sut.scheduleFullBackup()
        verify(vssBackupClient, never()).setup(any())
        verify(vssBackupClient, never()).putObject(any(), any())
        verify(cacheStore, never()).update(any())
        sut.setWiping(false)
        sut.triggerBackup(BackupCategory.SETTINGS).getOrThrow()
        verify(vssBackupClient).putObject(eq(BackupCategory.SETTINGS.name), any())
    }

    @Test
    fun `explicit USDT recovery backup works after observers stop`() = test {
        stubBackupObservers()
        stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred(Unit)) {}
        sut.startObservingBackups()
        sut.stopObservingBackups()
        whenever { privatePaykitAddressReservationRepo.backupSnapshot() }
            .thenReturn(Result.failure(VssException.NetworkException("offline")))
        sut.persistUsdtRecoveryBackup("same-signed-operation").getOrThrow()
        verify(vssBackupClient).putObject(argThat { startsWith(UsdtRecoveryBackupStore.PREFIX) }, any())
        verify(privatePaykitAddressReservationRepo, never()).backupSnapshot()
        sut.reset()
    }

    @Test
    fun `concurrent lifecycle and scheduling drains with a real cache store`() = test {
        stubBackupObservers()
        val directory = Files.createTempDirectory("backup-lifecycle-test").toFile()
        val dispatcher = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
        val dataJob = SupervisorJob()
        val store = DataStoreFactory.create(
            serializer = AppCacheSerializer,
            scope = CoroutineScope(dispatcher + dataJob),
            produceFile = { directory.resolve("cache.json") },
        )
        val repo = createSut(backupCache = CacheStore(store), dispatcher = dispatcher)
        val setupCalls = AtomicInteger()
        whenever { vssBackupClient.setupWithRetry(any(), any(), any()) }.doSuspendableAnswer {
            setupCalls.incrementAndGet()
            Result.success(Unit)
        }
        try {
            withContext(dispatcher) {
                withTimeout(10.seconds) {
                    val start = CompletableDeferred<Unit>()
                    val tasks = listOf(
                        async {
                            start.await()
                            repeat(25) {
                                repo.startObservingBackups()
                                repo.scheduleFullBackup()
                                yield()
                            }
                        },
                        async {
                            start.await()
                            repeat(25) {
                                repo.stopObservingBackups()
                                yield()
                            }
                        },
                    )
                    start.complete(Unit)
                    tasks.awaitAll()
                    repo.reset()
                    val beforeRestart = setupCalls.get()
                    val restarted = CompletableDeferred<Unit>()
                    whenever { vssBackupClient.setupWithRetry(any(), any(), any()) }.doSuspendableAnswer {
                        setupCalls.incrementAndGet()
                        restarted.complete(Unit)
                        Result.success(Unit)
                    }
                    repeat(25) { repo.startObservingBackups() }
                    restarted.await()
                    repo.reset()
                    assertEquals(beforeRestart + 1, setupCalls.get())
                }
            }
        } finally {
            repo.reset()
            dataJob.cancelAndJoin()
            dispatcher.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun `scheduled backup stays running until completion or observation stops`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        try {
            sut.startObservingBackups()
            runCurrent()
            assertTrue(statuses.value.getValue(category).running)
            advanceTimeBy(4_999)
            runCurrent()
            assertTrue(statuses.value.getValue(category).running)
            verify(vssBackupClient, never()).putObject(eq(category.name), any())

            sut.stopObservingBackups()
            runCurrent()
            assertFalse(statuses.value.getValue(category).running)
            assertTrue(statuses.value.getValue(category).isRequired)

            sut.startObservingBackups()
            runCurrent()
            assertTrue(statuses.value.getValue(category).running)
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient).putObject(eq(category.name), any())
            assertFalse(statuses.value.getValue(category).running)
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `delayed startup cleanup preserves a newly scheduled backup status`() = test {
        val category = BackupCategory.SETTINGS
        val statuses = MutableStateFlow(mapOf(category to BackupItemStatus(required = 1_000)))
        val finishSetup = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        var cleanupEntered = false
        var startupUpdates = 0
        whenever(vssBackupClient.setupWithRetry(any(), any(), any())).doSuspendableAnswer {
            finishSetup.await()
            Result.success(Unit)
        }
        whenever(cacheStore.backupStatuses).thenReturn(statuses)
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            // Hold this category's startup update before its persisted-state transform runs.
            if (++startupUpdates == BackupCategory.entries.indexOf(category) + 1) {
                cleanupEntered = true
                finishCleanup.await()
            }
            statuses.update { current -> transform(AppCacheData(backupStatuses = current)).backupStatuses }
        }
        stubBackupObservers()
        try {
            sut.startObservingBackups()
            runCurrent()
            assertTrue(cleanupEntered)
            assertTrue(statuses.value.getValue(category).running)

            finishCleanup.complete(Unit)
            runCurrent()
            assertTrue(statuses.value.getValue(category).running)
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient).putObject(eq(category.name), any())
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            finishCleanup.complete(Unit)
            finishSetup.complete(Unit)
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `start observing backs up stale required status after clearing running flag`() = test {
        val backupStatuses = MutableStateFlow(
            mapOf(
                BackupCategory.WALLET to BackupItemStatus(
                    running = true,
                    synced = 1_000,
                    required = 2_000,
                ),
            )
        )
        val allowWalletClear = CompletableDeferred<Unit>()
        var delayedWalletClear = false
        stubBackupStatuses(backupStatuses, allowWalletClear) {
            delayedWalletClear = true
        }
        stubBackupObservers()

        try {
            sut.startObservingBackups()
            runCurrent()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

            allowWalletClear.complete(Unit)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            assertTrue(delayedWalletClear)
            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `failed automatic backup waits for new required timestamp before retrying`() = test {
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(3_000))
        whenever { vssBackupClient.putObject(eq(BackupCategory.SETTINGS.name), any()) }
            .thenReturn(Result.failure(BackupRepoTestError("backup failed")))
        val backupStatuses = MutableStateFlow(
            mapOf(
                BackupCategory.SETTINGS to BackupItemStatus(
                    synced = 1_000,
                    required = 2_000,
                ),
            )
        )
        val allowWalletClear = CompletableDeferred<Unit>().apply { complete(Unit) }
        stubBackupStatuses(backupStatuses, allowWalletClear) {}
        stubBackupObservers()

        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            verify(vssBackupClient).putObject(eq(BackupCategory.SETTINGS.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `successful upload leaves a newer required snapshot queued`() = test {
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(3_000))
        val backupStatuses = MutableStateFlow(
            mapOf(
                BackupCategory.SETTINGS to BackupItemStatus(
                    synced = 1_000,
                    required = 2_000,
                ),
            )
        )
        var uploadAttempts = 0
        whenever { vssBackupClient.putObject(eq(BackupCategory.SETTINGS.name), any()) }
            .doSuspendableAnswer {
                uploadAttempts += 1
                if (uploadAttempts == 1) {
                    backupStatuses.update { statuses ->
                        val status = statuses.getValue(BackupCategory.SETTINGS)
                        statuses + (BackupCategory.SETTINGS to status.copy(required = 4_000))
                    }
                    whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(5_000))
                    Result.success(VssItem(key = BackupCategory.SETTINGS.name, value = byteArrayOf(), version = 1))
                } else {
                    Result.success(
                        VssItem(
                            key = BackupCategory.SETTINGS.name,
                            value = byteArrayOf(),
                            version = 1,
                        )
                    )
                }
            }
        val allowWalletClear = CompletableDeferred<Unit>().apply { complete(Unit) }
        stubBackupStatuses(backupStatuses, allowWalletClear) {}
        stubBackupObservers()

        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            verify(vssBackupClient, times(2)).putObject(eq(BackupCategory.SETTINGS.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `full backup follows newer required data after observers coalesce`() = test {
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(3_000))
        val backupStatuses = MutableStateFlow(
            mapOf(
                BackupCategory.SETTINGS to BackupItemStatus(
                    synced = 1_000,
                    required = 2_000,
                ),
            )
        )
        var uploadAttempts = 0
        whenever { vssBackupClient.putObject(eq(BackupCategory.SETTINGS.name), any()) }
            .doSuspendableAnswer {
                uploadAttempts += 1
                if (uploadAttempts == 1) {
                    backupStatuses.update { statuses ->
                        val status = statuses.getValue(BackupCategory.SETTINGS)
                        statuses + (BackupCategory.SETTINGS to status.copy(required = 4_000))
                    }
                    whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(5_000))
                    Result.success(VssItem(key = BackupCategory.SETTINGS.name, value = byteArrayOf(), version = 1))
                } else {
                    Result.success(
                        VssItem(
                            key = BackupCategory.SETTINGS.name,
                            value = byteArrayOf(),
                            version = 1,
                        )
                    )
                }
            }
        val allowWalletClear = CompletableDeferred<Unit>().apply { complete(Unit) }
        stubBackupStatuses(backupStatuses, allowWalletClear) {}
        stubBackupObservers()

        try {
            sut.scheduleFullBackup()
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            verify(vssBackupClient, times(2)).putObject(eq(BackupCategory.SETTINGS.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `failed automatic backup retries newer required timestamp`() = test {
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(3_000))
        val backupStatuses = MutableStateFlow(
            mapOf(
                BackupCategory.SETTINGS to BackupItemStatus(
                    synced = 1_000,
                    required = 2_000,
                ),
            )
        )
        var uploadAttempts = 0
        whenever { vssBackupClient.putObject(eq(BackupCategory.SETTINGS.name), any()) }
            .doSuspendableAnswer {
                uploadAttempts += 1
                if (uploadAttempts == 1) {
                    backupStatuses.update { statuses ->
                        val status = statuses.getValue(BackupCategory.SETTINGS)
                        statuses + (BackupCategory.SETTINGS to status.copy(required = 4_000))
                    }
                    whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(5_000))
                    Result.failure(BackupRepoTestError("backup failed"))
                } else {
                    Result.success(
                        VssItem(
                            key = BackupCategory.SETTINGS.name,
                            value = byteArrayOf(),
                            version = 1,
                        )
                    )
                }
            }
        val allowWalletClear = CompletableDeferred<Unit>().apply { complete(Unit) }
        stubBackupStatuses(backupStatuses, allowWalletClear) {}
        stubBackupObservers()

        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            verify(vssBackupClient, times(2)).putObject(eq(BackupCategory.SETTINGS.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `wallet backup includes watch-only accounts and allocator state`() = test {
        val account = watchOnlyAccount()
        val allocationState = WatchOnlyAccountAllocationState(
            highestAccountIndexByWallet = mapOf("0" to 7),
            pendingAccountIndexByRequest = mapOf("0:pending" to 7),
        )
        whenever { watchOnlyAccountStore.backupSnapshot() }.thenReturn(
            WatchOnlyAccountBackupSnapshot(listOf(account), allocationState)
        )
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.WALLET)

        verifyBlocking(vssBackupClient) {
            putObject(eq(BackupCategory.WALLET.name), dataCaptor.capture())
        }
        val payload = json.decodeFromString<WalletBackupV1>(dataCaptor.firstValue.decodeToString())
        assertEquals(listOf(account), payload.watchOnlyAccounts)
        assertEquals(allocationState, payload.watchOnlyAccountAllocationState)
    }

    @Test
    fun `wallet restore restores watch-only accounts and allocator before runtime reconciliation`() = test {
        val account = watchOnlyAccount()
        val allocationState = WatchOnlyAccountAllocationState(
            highestAccountIndexByWallet = mapOf("0" to 7),
            pendingAccountIndexByRequest = mapOf("0:pending" to 7),
        )
        stubWalletBackup(
            watchOnlyAccounts = listOf(account),
            watchOnlyAccountAllocationState = allocationState,
        )
        var accountsWereRestored = false
        whenever { watchOnlyAccountRepo.restore(listOf(account), allocationState) }.thenAnswer {
            accountsWereRestored = true
            Unit
        }
        whenever { lightningService.reconcileWatchOnlyAccounts() }.thenAnswer {
            assertTrue(accountsWereRestored)
            true
        }

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isSuccess)
        verifyBlocking(watchOnlyAccountRepo) { restore(listOf(account), allocationState) }
        verifyBlocking(lightningService) { reconcileWatchOnlyAccounts() }
    }

    @Test
    fun `legacy activity backup is migrated by core before decode`() = test {
        stubWalletBackup()
        stubActivityRestore()

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isSuccess)
        verifyBlocking(activityRepo) { migrateBackupActivitiesJson(LEGACY_ACTIVITIES_JSON) }
        verifyBlocking(activityRepo) { migrateBackupActivityTagsJson(LEGACY_TAGS_JSON) }

        val payloadCaptor = argumentCaptor<ActivityBackupV1>()
        verifyBlocking(activityRepo) { restoreFromBackup(payloadCaptor.capture()) }
        assertEquals(listOf(defaultTag()), payloadCaptor.firstValue.activityTags)
    }

    @Test
    fun `legacy metadata backup is migrated by core before decode`() = test {
        stubWalletBackup()
        stubMetadataRestore()

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isSuccess)
        verifyBlocking(preActivityMetadataRepo) { migrateBackupPreActivityMetadataJson(LEGACY_METADATA_JSON) }

        val metadataCaptor = argumentCaptor<List<PreActivityMetadata>>()
        verifyBlocking(preActivityMetadataRepo) { upsertPreActivityMetadata(metadataCaptor.capture()) }
        assertEquals(listOf(preActivityMetadata()), metadataCaptor.firstValue)
    }

    @Test
    fun `full restore drops blank tags from the stored tag rows`() = test {
        stubWalletBackup()
        val blank = preActivityMetadata().copy(tags = listOf("coffee", " ", ""))
        stubMetadataRestore(migratedMetadataJson = json.encodeToString(listOf(blank)))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        val metadataCaptor = argumentCaptor<List<PreActivityMetadata>>()
        verifyBlocking(preActivityMetadataRepo) { upsertPreActivityMetadata(metadataCaptor.capture()) }
        assertEquals(listOf(preActivityMetadata()), metadataCaptor.firstValue)
    }

    @Test
    fun `iOS metadata backup restores the Pubky profile session`() = test {
        stubWalletBackup()
        val envelope = iosFixture("metadata")
        stubMetadataRestore(
            envelope = envelope,
            migratedMetadataJson = json.parseToJsonElement(envelope).jsonObject["tagMetadata"].toString(),
        )

        val failed = sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(emptySet(), failed)
        verifyBlocking(pubkyRepo) { restoreSessionBackupState(PubkySessionBackupV1(PubkySessionBackupKind.LocalSeed)) }
        val metadataCaptor = argumentCaptor<List<PreActivityMetadata>>()
        verifyBlocking(preActivityMetadataRepo) { upsertPreActivityMetadata(metadataCaptor.capture()) }
        assertEquals(2, metadataCaptor.firstValue.size)
    }

    @Test
    fun `full restore reports the categories it could not restore`() = test {
        stubWalletBackup()
        stubMetadataRestore(envelope = iosFixture("metadata"))
        whenever { pubkyRepo.restoreSessionBackupState(anyOrNull()) }
            .thenReturn(Result.failure(BackupRepoTestError("pubky")))
        stubRestoreEnvelope(BackupCategory.BLOCKTANK, iosFixture("blocktank"))
        whenever { blocktankRepo.restoreFromBackup(any()) }.thenReturn(Result.failure(BackupRepoTestError("core")))
        val widgetsEnvelope = json.encodeToString(WidgetsBackupV1(createdAt = 1, widgets = WidgetsData()))
        stubRestoreEnvelope(BackupCategory.WIDGETS, widgetsEnvelope)
        whenever { widgetsStore.restoreFromBackup(any()) }.thenReturn(Result.failure(BackupRepoTestError("disk")))

        val failed = sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(setOf(BackupCategory.METADATA, BackupCategory.WIDGETS, BackupCategory.BLOCKTANK), failed)
    }

    @Test
    fun `migrated backups are rewritten to vss after restore`() = test {
        stubWalletBackup()
        stubActivityRestore()
        stubMetadataRestore()

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isSuccess)
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.ACTIVITY.name), any()) }
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), any()) }
    }

    @Test
    fun `current backups are not rewritten after restore`() = test {
        stubWalletBackup()
        // Envelopes already carry wallet ids, so Core hands the slices back untouched.
        stubActivityRestore(envelope = activityEnvelope(tags = listOf(defaultTag())))
        stubMetadataRestore(envelope = metadataEnvelope(metadata = listOf(preActivityMetadata())))

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isSuccess)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
    }

    @Test
    fun `metadata backup carries hardware tags as pre-activity metadata`() = test {
        val hardwareTagMetadata = preActivityMetadata().copy(
            walletId = HARDWARE_WALLET_ID,
            paymentId = "hw-txid",
            tags = listOf("hw"),
        )
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }
            .thenReturn(Result.success(listOf(preActivityMetadata())))
        whenever { activityRepo.getHardwareTagsAsPreActivityMetadata() }
            .thenReturn(Result.success(listOf(hardwareTagMetadata)))
        whenever { pubkyRepo.snapshotSessionBackupState() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotRingContacts() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotDeletedContacts() }.thenReturn(Result.success(null))
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) {
            putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture())
        }
        val payload = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString())
        assertEquals(listOf(preActivityMetadata(), hardwareTagMetadata), payload.tagMetadata)
    }

    @Test
    fun `metadata backup carries the ring identities' contacts`() = test {
        stubMetadataBackupReads()
        val ringContacts = mapOf(RING_IDENTITY to listOf(RingContact(RING_CONTACT, "Alice")))
        whenever(pubkyRepo.snapshotRingContacts()).thenReturn(Result.success(ringContacts))
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) {
            putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture())
        }
        val payload = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString())
        assertEquals(ringContacts, payload.pubkyRingContacts)
    }

    @Test
    fun `a restore hands the backed-up ring contacts to the repository`() = test {
        val ringContacts = mapOf(RING_IDENTITY to listOf(RingContact(RING_CONTACT, "Alice")))
        stubMetadataRestore(envelope = metadataEnvelope(pubkyRingContacts = ringContacts))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        verifyBlocking(pubkyRepo) { restoreRingContacts(ringContacts) }
    }

    @Test
    fun `a metadata write backs up activities first when a merged row goes before the snapshot`() = test {
        stubMetadataBackupReads()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        // The merge imports the stored row, and a payment sync stores its activity before the snapshot.
        whenever(preActivityMetadataRepo.getAllPreActivityMetadata()).thenReturn(Result.success(emptyList()))
        whenever(vssBackupClient.putMerged(eq(BackupCategory.METADATA.name), any(), any(), any()))
            .doSuspendableAnswer {
                val stored = metadataEnvelope(listOf(preActivityMetadata())).toByteArray()
                it.getArgument<suspend (ByteArray) -> Unit>(2)(stored)
                val build = it.getArgument<suspend () -> ByteArray>(3)
                val value = build()
                vssBackupClient.putObject(it.getArgument(0), value).map { item -> MergedCopy.of(value, item.version) }
            }

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        inOrder(vssBackupClient) {
            verify(vssBackupClient).putObject(eq(BackupCategory.ACTIVITY.name), any())
            verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
        }
        assertEquals(emptySet(), heldRows())
    }

    @Test
    fun `metadata backup carries the contacts the user deleted`() = test {
        stubMetadataBackupReads()
        val deleted = mapOf(RING_IDENTITY to setOf(RING_CONTACT))
        whenever(pubkyRepo.snapshotDeletedContacts()).thenReturn(Result.success(deleted))
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) {
            putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture())
        }
        val payload = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString())
        assertEquals(deleted, payload.pubkyDeletedContacts)
    }

    @Test
    fun `a contact deleted while a metadata backup reads is in it with no deletion yet`() = test {
        stubMetadataBackupReads()
        val contacts = mapOf(RING_IDENTITY to listOf(RingContact(RING_CONTACT, "Alice")))
        var isDeleted = false
        whenever { pubkyRepo.snapshotDeletedContacts() }.doSuspendableAnswer {
            Result.success(mapOf(RING_IDENTITY to setOf(RING_CONTACT)).takeIf { isDeleted })
        }
        whenever { pubkyRepo.snapshotRingContacts() }.doSuspendableAnswer {
            Result.success(contacts.takeUnless { isDeleted }).also { isDeleted = true }
        }
        val written = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA).getOrThrow()

        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), written.capture()) }
        val payload = json.decodeFromString<MetadataBackupV1>(written.firstValue.decodeToString())
        assertEquals(contacts, payload.pubkyRingContacts)
        assertNull(payload.pubkyDeletedContacts)
    }

    @Test
    fun `a restore and a merge of another device's copy hand on the contacts deleted there`() = test {
        val deleted = mapOf(RING_IDENTITY to setOf(RING_CONTACT))
        stubMetadataRestore(envelope = metadataEnvelope(pubkyDeletedContacts = deleted))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        verifyBlocking(pubkyRepo) { addDeletedContacts(deleted) }
        clearInvocations(pubkyRepo)
        stubStoredMetadataMerge()
        whenever(vssBackupClient.putMerged(eq(BackupCategory.METADATA.name), any(), any(), any()))
            .doSuspendableAnswer {
                val stored = metadataEnvelope(pubkyDeletedContacts = deleted).toByteArray()
                it.getArgument<suspend (ByteArray) -> Unit>(2)(stored)
                val build = it.getArgument<suspend () -> ByteArray>(3)
                vssBackupClient.putObject(it.getArgument(0), build()).map { item -> MergedCopy(item.version) }
            }

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        verifyBlocking(pubkyRepo) { mergeStoredContacts(argThat { pubkyDeletedContacts == deleted }) }
    }

    @Test
    fun `a metadata write takes over the contacts of another device's copy before it reads its own`() = test {
        stubMetadataBackupReads()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        val ringContacts = mapOf(RING_IDENTITY to listOf(RingContact(RING_CONTACT, "Alice")))
        val edits = mapOf(RING_IDENTITY to mapOf(RING_CONTACT to PubkyContactEdit(PubkyProfileData("Al", ""), 5)))
        val overrides = mapOf(RING_CONTACT to PubkyProfileData("Al", ""))
        whenever { pubkyRepo.contactProfileOverrides(edits) }.thenReturn(overrides)
        whenever(pubkyRepo.mergeStoredContacts(any())).thenAnswer {
            val stored = it.getArgument<MetadataBackupV1>(0)
            whenever { pubkyRepo.snapshotRingContacts() }.thenReturn(Result.success(stored.pubkyRingContacts))
            whenever { pubkyRepo.snapshotContactEdits() }.thenReturn(Result.success(stored.pubkyContactEdits))
            Result.success(Unit)
        }
        val envelope = metadataEnvelope(pubkyRingContacts = ringContacts, pubkyContactEdits = edits)
        whenever(vssBackupClient.putMerged(eq(BackupCategory.METADATA.name), any(), any(), any()))
            .doSuspendableAnswer {
                it.getArgument<suspend (ByteArray) -> Unit>(2)(envelope.toByteArray())
                val build = it.getArgument<suspend () -> ByteArray>(3)
                vssBackupClient.putObject(it.getArgument(0), build()).map { item -> MergedCopy(item.version) }
            }

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        val written = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), written.capture()) }
        val payload = json.decodeFromString<MetadataBackupV1>(written.lastValue.decodeToString())
        assertEquals(ringContacts, payload.pubkyRingContacts)
        assertEquals(edits, payload.pubkyContactEdits)
        assertEquals(overrides, payload.pubkyContactProfileOverrides)
        inOrder(contactPhotos) {
            verifyBlocking(contactPhotos) { checkAgain() }
            verifyBlocking(contactPhotos) { backUp() }
        }
    }

    @Test
    fun `a restore has the next backup look at the stored photos of contacts`() = test {
        stubMetadataRestore(envelope = metadataEnvelope())

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        verifyBlocking(contactPhotos) { checkAgain() }
    }

    @Test
    fun `a start looks for the contacts' photos once, though no backup is due`() = test {
        stubPhotoCheck()
        whenever { vssBackupClient.getObject(any()) }.thenReturn(Result.success(null))

        assertStartLooksForContactPhotos()
    }

    @Test
    fun `a start that merged another device's copy looks for the contacts' photos without a backup`() = test {
        stubPhotoCheck()
        val copy = VssItem(BackupCategory.METADATA.name, metadataEnvelope().toByteArray(), version = 2)
        whenever { vssBackupClient.getObject(BackupCategory.METADATA.name) }.thenReturn(Result.success(copy))

        assertStartLooksForContactPhotos()

        verifyBlocking(pubkyRepo, atLeastOnce()) { mergeStoredContacts(any()) }
    }

    @Test
    fun `a start without network holds no backup up and looks for the contacts' photos again later`() = test {
        stubPhotoCheck()
        stubMetadataBackupReads()
        var looks = 0
        var isOnline = false
        whenever { contactPhotos.missingInBackup() }.doSuspendableAnswer {
            looks += 1
            if (!isOnline) throw VssException.NetworkException("offline")
            emptySet()
        }

        try {
            sut.startObservingBackups()
            runCurrent()
            assertEquals(1, looks)

            isOnline = true
            assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)
            assertEquals(1, looks)

            advanceTimeBy(STARTUP_MERGE_RETRY)
            runCurrent()
            assertEquals(2, looks)
            advanceTimeBy(10.minutes)
            runCurrent()
            assertEquals(2, looks)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a slow look for the contacts' photos holds no backup up`() = test {
        stubPhotoCheck()
        stubMetadataBackupReads()
        val listed = CompletableDeferred<Set<String>>()
        whenever { contactPhotos.missingInBackup() }.doSuspendableAnswer { listed.await() }

        try {
            sut.startObservingBackups()
            runCurrent()
            verifyBlocking(contactPhotos) { missingInBackup() }

            val backup = withTimeoutOrNull(1.minutes) { sut.triggerBackup(BackupCategory.METADATA) }
            assertTrue(backup?.isSuccess == true, "The backup waits for the look")

            listed.complete(setOf(CONTACT_PHOTO))
            runCurrent()
            verifyBlocking(contactPhotos) { upload(CONTACT_PHOTO) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a start whose merge failed uploads the contacts' photos but deletes none`() = test {
        stubPhotoCheck()
        whenever { vssBackupClient.getObject(any()) }
            .thenReturn(Result.failure(VssException.NetworkException("offline")))
        whenever { contactPhotos.missingInBackup() }.thenReturn(setOf(CONTACT_PHOTO))

        try {
            sut.startObservingBackups()
            runCurrent()
            verifyBlocking(contactPhotos, never()) { missingInBackup() }
            // Past the retries of a merge.
            advanceTimeBy(2.minutes)
            runCurrent()

            verifyBlocking(contactPhotos) { upload(CONTACT_PHOTO) }
            // That also deletes the photos no edit here uses, which another phone's edit still can.
            verifyBlocking(contactPhotos, never()) { backUp() }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a wipe ends the look for the contacts' photos`() = test {
        stubPhotoCheck()
        var looks = 0
        var hasEnded = false
        whenever { contactPhotos.missingInBackup() }.doSuspendableAnswer {
            looks += 1
            try {
                awaitCancellation()
            } finally {
                hasEnded = true
            }
        }

        try {
            sut.startObservingBackups()
            runCurrent()
            assertEquals(1, looks)

            sut.setWiping(true)
            runCurrent()
            assertTrue(hasEnded)
            advanceTimeBy(10.minutes)
            runCurrent()
            assertEquals(1, looks)
        } finally {
            sut.stopObservingBackups()
            sut.setWiping(false)
        }
    }

    @Test
    fun `contacts' photos follow their edits, and one that fails is tried again without holding the edits up`() = test {
        stubMetadataBackupReads()
        stubHeldRows(emptySet())
        var attempts = 0
        whenever { contactPhotos.backUp() }.doSuspendableAnswer {
            attempts += 1
            if (attempts == 1) throw VssException.NetworkException("offline")
        }
        try {
            assertTrue(sut.triggerBackup(BackupCategory.METADATA).isFailure)

            inOrder(vssBackupClient, contactPhotos) {
                verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), any()) }
                verifyBlocking(contactPhotos) { backUp() }
            }
            assertTrue(checkNotNull(cacheData.value.backupStatuses[BackupCategory.METADATA]).isRequired)

            advanceTimeBy(15_001)
            runCurrent()

            assertEquals(2, attempts)
            assertFalse(checkNotNull(cacheData.value.backupStatuses[BackupCategory.METADATA]).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `a metadata write carries the contacts of hardware payments, another device's too`() = test {
        stubMetadataBackupReads()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        val contacts = mapOf("$HARDWARE_WALLET_ID:row" to RING_CONTACT)
        whenever(activityRepo.getHardwareContacts()).thenReturn(Result.success(contacts))
        val theirs = mapOf("$HARDWARE_WALLET_ID:other" to RING_IDENTITY)
        val removed = setOf("$HARDWARE_WALLET_ID:removed")
        whenever(vssBackupClient.putMerged(eq(BackupCategory.METADATA.name), any(), any(), any()))
            .doSuspendableAnswer {
                val cache = AppCacheData(hwActivityContacts = theirs, detachedActivityContacts = removed)
                val stored = metadataEnvelope(cache = cache).toByteArray()
                it.getArgument<suspend (ByteArray) -> Unit>(2)(stored)
                val build = it.getArgument<suspend () -> ByteArray>(3)
                vssBackupClient.putObject(it.getArgument(0), build()).map { item -> MergedCopy(item.version) }
            }

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        val written = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), written.capture()) }
        val payload = json.decodeFromString<MetadataBackupV1>(written.lastValue.decodeToString())
        assertEquals(contacts, payload.cache.hwActivityContacts)
        verifyBlocking(activityRepo) { keepHardwareContacts(theirs, removed) }
    }

    @Test
    fun `a metadata write uploads the tags a merge of another device's copy brought in`() = test {
        stubMetadataBackupReads()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        whenever(preActivityMetadataRepo.getAllPreActivityMetadata())
            .thenReturn(Result.success(emptyList()))
            .thenReturn(Result.success(listOf(preActivityMetadata())))
        whenever(vssBackupClient.putMerged(eq(BackupCategory.METADATA.name), any(), any(), any()))
            .doSuspendableAnswer {
                val stored = metadataEnvelope(listOf(preActivityMetadata())).toByteArray()
                it.getArgument<suspend (ByteArray) -> Unit>(2)(stored)
                val build = it.getArgument<suspend () -> ByteArray>(3)
                vssBackupClient.putObject(it.getArgument(0), build()).map { item -> MergedCopy(item.version) }
            }
        val dataCaptor = argumentCaptor<ByteArray>()

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture())
        val payload = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString())
        assertEquals(listOf(preActivityMetadata()), payload.tagMetadata)
    }

    @Test
    fun `a metadata write backs up activities first when a held row is gone`() = test {
        stubMetadataBackupReads()
        stubActivityBackupReads()
        stubHeldRows(listOf(preActivityMetadata()).tagRowIds())
        whenever(preActivityMetadataRepo.getAllPreActivityMetadata()).thenReturn(Result.success(emptyList()))

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        inOrder(vssBackupClient) {
            verify(vssBackupClient).putObject(eq(BackupCategory.ACTIVITY.name), any())
            verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
        }
        assertEquals(emptySet(), heldRows())
    }

    @Test
    fun `a metadata write that keeps every held row backs up no activities`() = test {
        stubMetadataBackupReads()
        val held = listOf(preActivityMetadata()).tagRowIds()
        stubHeldRows(held)

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())
        verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
        assertEquals(held, heldRows())
    }

    @Test
    fun `a metadata write backs up activities first when the held rows are unknown`() = test {
        stubMetadataBackupReads()
        stubActivityBackupReads()
        stubHeldRows(null)

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isSuccess)

        inOrder(vssBackupClient) {
            verify(vssBackupClient).putObject(eq(BackupCategory.ACTIVITY.name), any())
            verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
        }
        assertEquals(listOf(preActivityMetadata()).tagRowIds(), heldRows())
    }

    @Test
    fun `a metadata write keeps the stored rows when the activity backup fails`() = test {
        stubMetadataBackupReads()
        stubHeldRows(null)
        whenever(activityRepo.getBackupSnapshot()).thenReturn(Result.failure(BackupRepoTestError("activities")))

        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isFailure)

        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
        assertNull(heldRows())
    }

    @Test
    fun `a contact set without the node leaves the metadata backup only once the activities were backed up`() = test {
        stubMetadataBackupReads()
        val cache = cacheStoreHolding(listOf(preActivityMetadata()).tagRowIds())
        val paid = LightningActivity.create(
            id = "hash",
            txType = PaymentType.SENT,
            status = PaymentState.SUCCEEDED,
            value = 1_000uL,
            invoice = "invoice",
            timestamp = 1uL,
        )
        var row = paid
        val activities = mock<ActivityService>()
        whenever(coreService.activity).thenReturn(activities)
        whenever { activities.getActivity("hash", WalletScope.default) }.thenAnswer { Activity.Lightning(row) }
        whenever { activities.setStoredContactIfNone(any(), any(), any()) }.thenAnswer {
            row = paid.copy(contact = it.getArgument(2))
            true
        }
        fun startApp() = ActivityRepo(
            bgDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            coreService = coreService,
            lightningRepo = lightningRepo,
            blocktankRepo = blocktankRepo,
            cacheStore = cache,
            hwWalletStore = hwWalletStore,
            transferRepo = mock(),
            connectionRecovery = connectionRecoveryFixture(settingsStore, keychain, vssClients),
            clock = clock,
        )
        // Nothing is backed up while the node is off.
        startApp().setPaymentContact("contact", "hash").getOrThrow()
        assertEquals("contact", row.contact)
        assertEquals(setOf("hash"), cache.data.first().paykitPaymentContacts.keys)
        startApp().dropSettledPaymentContacts()
        assertEquals(emptySet(), cache.data.first().paykitPaymentContacts.keys)

        val repo = createSut(backupCache = cache)
        whenever(activityRepo.getBackupSnapshot()).thenReturn(Result.failure(BackupRepoTestError("activities")))
        repeat(2) { assertTrue(repo.triggerBackup(BackupCategory.METADATA).isFailure) }
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())

        whenever(activityRepo.getBackupSnapshot())
            .thenReturn(Result.success(activitySnapshot().copy(activities = listOf(Activity.Lightning(row)))))
        repeat(2) { assertTrue(repo.triggerBackup(BackupCategory.METADATA).isSuccess) }
        inOrder(vssBackupClient) {
            verify(vssBackupClient).putObject(eq(BackupCategory.ACTIVITY.name), any())
            verify(vssBackupClient, times(2)).putObject(eq(BackupCategory.METADATA.name), any())
        }
        val uploaded = argumentCaptor<ByteArray>()
        verify(vssBackupClient, times(1)).putObject(eq(BackupCategory.ACTIVITY.name), uploaded.capture())
        val payload = json.decodeFromString<ActivityBackupV1>(uploaded.firstValue.decodeToString())
        assertEquals(listOf<Activity>(Activity.Lightning(paid.copy(contact = "contact"))), payload.activities)
    }

    @Test
    fun `a contact dropped during the first metadata backup is in the next one`() = test {
        stubMetadataBackupReads()
        val cache = cacheStoreHolding(null)
        whenever(activityRepo.getBackupSnapshot()).doSuspendableAnswer {
            // Set and dropped after the first metadata backup read the kept contacts.
            cache.addPaykitPaymentContact("hash", "contact")
            cache.removePaykitPaymentContacts(setOf("hash"))
            Result.success(activitySnapshot())
        }
        val repo = createSut(backupCache = cache)

        repeat(2) { assertTrue(repo.triggerBackup(BackupCategory.METADATA).isSuccess) }

        val uploaded = argumentCaptor<ByteArray>()
        verify(vssBackupClient, times(2)).putObject(eq(BackupCategory.METADATA.name), uploaded.capture())
        val payload = json.decodeFromString<MetadataBackupV1>(uploaded.secondValue.decodeToString())
        assertEquals(mapOf("hash" to "contact"), payload.cache.paykitPaymentContacts)
    }

    @Test
    fun `a contact dropped during a metadata backup is held for the next one`() = test {
        stubMetadataBackupReads()
        val cache = cacheStoreHolding(setOf("${WalletScope.default}/gone"))
        cache.addPaykitPaymentContact("hash", "contact")
        whenever(activityRepo.getBackupSnapshot()).doSuspendableAnswer {
            cache.removePaykitPaymentContacts(setOf("hash"))
            Result.success(activitySnapshot())
        }

        assertTrue(createSut(backupCache = cache).triggerBackup(BackupCategory.METADATA).isSuccess)

        assertEquals(
            listOf(preActivityMetadata()).tagRowIds() + setOf("hash").contactRowIds(),
            cache.data.first().backupStatuses[BackupCategory.METADATA]?.heldRowIds,
        )
    }

    @Test
    fun `a contact dropped before anything observes the backups leaves the metadata backup, which is made once`() =
        test {
            stubBackupObservers()
            stubActivityBackupReads()
            stubMetadataBackupReads()
            val cache = cacheStoreHolding(
                listOf(preActivityMetadata()).tagRowIds() + setOf("hash").contactRowIds()
            )
            cache.addPaykitPaymentContact("hash", "contact")
            cache.removePaykitPaymentContacts(setOf("hash"))
            val repo = createSut(backupCache = cache)

            repeat(2) {
                try {
                    repo.startObservingBackups()
                    advanceTimeBy(10_000)
                    runCurrent()
                } finally {
                    repo.stopObservingBackups()
                }
            }

            val uploaded = argumentCaptor<ByteArray>()
            verify(vssBackupClient, times(1)).putObject(eq(BackupCategory.METADATA.name), uploaded.capture())
            val payload = json.decodeFromString<MetadataBackupV1>(uploaded.firstValue.decodeToString())
            assertEquals(emptyMap(), payload.cache.paykitPaymentContacts)
        }

    private fun cacheStoreHolding(held: Set<String>?): CacheStore {
        val status = BackupCategory.METADATA to BackupItemStatus(heldRowIds = held)
        return CacheStore(InMemoryDataStore(AppCacheData(backupStatuses = mapOf(status))))
    }

    @Test
    fun `the startup merge holds the stored tag rows and backs up no activities`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(
            Result.success(
                VssItem(
                    key = BackupCategory.METADATA.name,
                    value = metadataEnvelope(listOf(preActivityMetadata())).toByteArray(),
                    version = 2,
                )
            )
        )

        try {
            sut.startObservingBackups()
            runCurrent()

            verifyBlocking(preActivityMetadataRepo) { mergeStored(listOf(preActivityMetadata())) }
            assertEquals(listOf(preActivityMetadata()).tagRowIds(), heldRows())
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `the startup merge applies the cache fields and names the rules merge, and no send holds`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        cacheData.update {
            it.copy(
                deletedActivities = listOf("a"),
                addressSearchLastUsedReceiveIndexes = mapOf("w" to 3),
                sparkExitNextFundingIndexes = mapOf("k1" to 2),
            )
        }
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }
        whenever { hwWalletStore.backupSnapshot() }.thenReturn(mapOf("w1" to "Mine"))
        val stored = metadataEnvelope(
            cache = AppCacheData(deletedActivities = listOf("b"), sparkSendHashes = listOf("their-hold")),
            hwWalletNames = mapOf("w1" to "Theirs", "w2" to "Other"),
        )
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(
            Result.success(VssItem(key = BackupCategory.METADATA.name, value = stored.toByteArray(), version = 2))
        )
        // What the client's rules return: tombstones unioned, indexes raised, names this device lacks, and the stored
        // copy's other cache fields, which only the other device holds.
        val merged = """{"cache": {"deletedActivities": ["a", "b"], "addressSearchLastUsedReceiveIndexes": {"w": 7},
            "sparkExitNextFundingIndexes": {"k1": 5, "k2": 3, "k3": -1},
            "sparkSendHashes": ["their-hold"]}, "hwWalletNames": {"w1": "Mine", "w2": "Other"},
            "hwWalletRenames": {"w1": {"name": "Theirs", "updatedAt": 9}}}"""
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.METADATA.name), any(), any()))
            .thenReturn(merged.toByteArray())

        try {
            sut.startObservingBackups()
            runCurrent()

            assertEquals(listOf("a", "b"), cacheData.value.deletedActivities)
            assertEquals(mapOf("w" to 7), cacheData.value.addressSearchLastUsedReceiveIndexes)
            // Raised indexes look for the other device's exit funding once, as after a restore; negatives are ignored.
            assertEquals(mapOf("k1" to 5, "k2" to 3), cacheData.value.sparkExitNextFundingIndexes)
            assertEquals(setOf("k1", "k2"), cacheData.value.sparkExitFundingRecoveryPending)
            assertEquals(emptyList(), cacheData.value.sparkSendHashes)
            // A newer rename of a wallet this device holds is applied too, by its time, before the added names.
            inOrder(hwWalletStore) {
                verifyBlocking(hwWalletStore) { applyRenames(mapOf("w1" to HwWalletRename("Theirs", 9))) }
                verifyBlocking(hwWalletStore) { restoreNames(mapOf("w2" to "Other")) }
            }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `the startup merge applies the other device's wallet copy and leaves it for the next write to carry`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any(), any()) }
            .thenReturn(Result.success(true))
        whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
        val exit = TransferEntity(id = "exit", type = TransferType.SPARK_EXIT, amountSats = 2000, createdAt = 1)
        val stored = walletCopy(transfers = listOf(exit), ceilings = mapOf("nativeSegwit" to 9))
        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name)).thenReturn(
            Result.success(VssItem(key = BackupCategory.WALLET.name, value = stored, version = 3))
        )
        // What the client's rules return: raised ceilings, and the keys only the other device holds.
        val merged = """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 9},
            "usdtWallet": "their-usdt", "transfers": [${json.encodeToString(exit)}]}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)

        try {
            sut.startObservingBackups()
            runCurrent()

            // The address goes before the raised ceilings are saved, so a merge cut short never leaves it cached.
            inOrder(cacheStore, walletRepo, privatePaykitAddressReservationRepo) {
                verifyBlocking(cacheStore) { update(argThat { clearsReceiveAddress() }) }
                verify(walletRepo).clearReceiveAddress()
                verifyBlocking(privatePaykitAddressReservationRepo) {
                    mergeBackup(mapOf("nativeSegwit" to 9), emptySet(), emptyMap())
                }
            }
            verifyBlocking(vssBackupClient, never()) { mergeStored(eq(BackupCategory.WALLET.name), any(), any()) }
            assertNull(cacheData.value.backupStatuses[BackupCategory.WALLET]?.mergedDigest)
        } finally {
            sut.stopObservingBackups()
        }

        // Not counted as seen, so the next write merges that copy again and carries what only the other device holds.
        storeWalletCopy(stored)
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val seen = argumentCaptor<MergedCopy>()
        verifyBlocking(vssBackupClient) { putMerged(eq(BackupCategory.WALLET.name), seen.capture(), any(), any()) }
        assertNull(seen.firstValue.digest)
        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val upload = json.parseToJsonElement(String(data.firstValue)).jsonObject
        assertEquals("their-usdt", upload["usdtWallet"]?.jsonPrimitive?.content)
        assertEquals(json.encodeToJsonElement(listOf(exit)), upload["transfers"])
    }

    @Test
    fun `a new receive address waits for the startup read of the wallet copy and sees its ceilings`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        var raised = false
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any(), any()) }.thenAnswer {
            raised = true
            Result.success(true)
        }
        whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
        val read = CompletableDeferred<Unit>()
        val stored = walletCopy(transfers = emptyList(), ceilings = mapOf("nativeSegwit" to 9))
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.doSuspendableAnswer {
            read.await()
            Result.success(VssItem(key = BackupCategory.WALLET.name, value = stored, version = 3))
        }
        val merged = """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 9}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)

        try {
            sut.startObservingBackups()
            runCurrent()
            var raisedFirst: Boolean? = null
            val waiting = async {
                sut.awaitReservationImport()
                raisedFirst = raised
            }
            runCurrent()
            assertFalse(waiting.isCompleted)

            read.complete(Unit)
            runCurrent()

            assertTrue(waiting.isCompleted)
            assertEquals(true, raisedFirst)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a wipe during the startup read leaves no receive address waiting`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.doSuspendableAnswer { awaitCancellation() }

        try {
            sut.startObservingBackups()
            runCurrent()
            sut.setWiping(true)
            val waiting = async { sut.awaitReservationImport() }
            runCurrent()

            assertTrue(waiting.isCompleted)
        } finally {
            sut.setWiping(false)
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `an owner retired while vss setup retries leaves no receive address waiting`() = test {
        stubBackupObservers()
        whenever { vssBackupClient.setupWithRetry(any(), any(), any()) }.doSuspendableAnswer { awaitCancellation() }
        val hold = CompletableDeferred<Unit>()

        try {
            sut.startObservingBackups()
            runCurrent()
            val retiring = launch { vssClients.withSuspendedClients(shutdown = {}) { hold.await() } }
            runCurrent()
            assertNull(vssClients.owners.value)

            val waiting = async { sut.awaitReservationImport() }
            runCurrent()

            assertTrue(waiting.isCompleted, "Receive waits for the import of an owner that is gone")
            hold.complete(Unit)
            retiring.join()
        } finally {
            hold.complete(Unit)
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a new receive address stops waiting for a wallet copy read that never ends`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.doSuspendableAnswer { awaitCancellation() }

        try {
            sut.startObservingBackups()
            runCurrent()
            val waiting = async { sut.awaitReservationImport() }
            advanceTimeBy(4.seconds)
            assertFalse(waiting.isCompleted)

            advanceTimeBy(2.seconds)

            assertTrue(waiting.isCompleted)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `receive addresses taken one after another wait for a wallet copy read that never ends only once`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.doSuspendableAnswer { awaitCancellation() }

        try {
            sut.startObservingBackups()
            runCurrent()
            val waiting = async { repeat(3) { sut.awaitReservationImport() } }
            advanceTimeBy(4.seconds)
            assertFalse(waiting.isCompleted)

            advanceTimeBy(2.seconds)

            assertTrue(waiting.isCompleted)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `the startup merge applies the wallet copy before receive goes on when activities fail`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        var raised = false
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any(), any()) }.thenAnswer {
            raised = true
            Result.success(true)
        }
        whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
        whenever { vssBackupClient.mergeStored(eq(BackupCategory.ACTIVITY.name), any(), any()) }
            .thenReturn(Result.failure(AppError("read failed")))
        val read = CompletableDeferred<Unit>()
        val stored = walletCopy(transfers = emptyList(), ceilings = mapOf("nativeSegwit" to 9))
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.doSuspendableAnswer {
            read.await()
            Result.success(VssItem(key = BackupCategory.WALLET.name, value = stored, version = 3))
        }
        val merged = """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 9}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)

        try {
            sut.startObservingBackups()
            runCurrent()
            var raisedFirst: Boolean? = null
            val waiting = async {
                sut.awaitReservationImport()
                raisedFirst = raised
            }
            runCurrent()
            assertFalse(waiting.isCompleted)

            read.complete(Unit)
            runCurrent()

            assertTrue(waiting.isCompleted)
            assertEquals(true, raisedFirst)
            verifyBlocking(vssBackupClient) { getObject(BackupCategory.WALLET.name) }
            verifyBlocking(vssBackupClient) { mergeStored(eq(BackupCategory.ACTIVITY.name), any(), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a slow wallet copy read holds up no activity merge`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        whenever { vssBackupClient.mergeStored(any(), any(), any()) }.thenReturn(Result.success(null))
        val read = CompletableDeferred<Unit>()
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.doSuspendableAnswer {
            read.await()
            Result.success(null)
        }

        try {
            sut.startObservingBackups()
            runCurrent()

            verifyBlocking(vssBackupClient) { mergeStored(eq(BackupCategory.ACTIVITY.name), any(), any()) }
            // Metadata shares the wallet lock, so it waits for the wallet copy.
            verifyBlocking(vssBackupClient, never()) { mergeStored(eq(BackupCategory.METADATA.name), any(), any()) }
            read.complete(Unit)
            runCurrent()
            verifyBlocking(vssBackupClient) { mergeStored(eq(BackupCategory.METADATA.name), any(), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `the startup merge goes past a stored metadata copy the merge rules can't decode`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(
            Result.success(
                VssItem(key = BackupCategory.METADATA.name, value = metadataEnvelope().toByteArray(), version = 2)
            )
        )
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.METADATA.name), any(), any()))
            .thenAnswer { throw VssMergeHandlerException.Undecodable("The backup is not a JSON object") }

        try {
            sut.startObservingBackups()
            runCurrent()

            verifyBlocking(vssBackupClient, times(2)) { mergeStored(eq(BackupCategory.ACTIVITY.name), any(), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `the startup merge holds the stored copy's rows while the held rows are unknown`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(null)
        stubStoredMetadataMerge()
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(
            Result.success(
                VssItem(
                    key = BackupCategory.METADATA.name,
                    value = metadataEnvelope(listOf(preActivityMetadata())).toByteArray(),
                    version = 2,
                )
            )
        )

        try {
            sut.startObservingBackups()
            runCurrent()

            assertEquals(listOf(preActivityMetadata()).tagRowIds(), heldRows())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `hardware wallet tag rows are never held`() {
        val hardware = preActivityMetadata().copy(walletId = "trezor:wallet")

        assertEquals(setOf("${WalletScope.default}/p1"), listOf(preActivityMetadata(), hardware).tagRowIds())
    }

    @Test
    fun `a startup merge that fails to apply the stored tag rows holds none of them`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        whenever { preActivityMetadataRepo.mergeStored(any()) }.thenReturn(Result.failure(AppError("merge failed")))
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(
            Result.success(
                VssItem(
                    key = BackupCategory.METADATA.name,
                    value = metadataEnvelope(listOf(preActivityMetadata())).toByteArray(),
                    version = 2,
                )
            )
        )

        try {
            sut.startObservingBackups()
            runCurrent()

            verifyBlocking(preActivityMetadataRepo) { mergeStored(listOf(preActivityMetadata())) }
            assertEquals(emptySet(), heldRows())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `the startup merge reads activities again after metadata`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        whenever(activityRepo.migrateBackupActivitiesJson(any())).thenAnswer {
            it.getArgument<String>(0)
        }
        whenever(activityRepo.migrateBackupActivityTagsJson(any())).thenAnswer {
            it.getArgument<String>(0)
        }
        whenever(activityRepo.mergeStoredBackup(any())).thenReturn(Result.success(true))
        // Another device stores its activities, then its metadata, after this device first read the activities.
        whenever(vssBackupClient.getObject(BackupCategory.ACTIVITY.name)).thenReturn(
            Result.success(VssItem(BackupCategory.ACTIVITY.name, activityEnvelope().toByteArray(), version = 2)),
            Result.success(
                VssItem(BackupCategory.ACTIVITY.name, activityEnvelope(listOf(defaultTag())).toByteArray(), version = 3)
            ),
        )
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(
            Result.success(VssItem(BackupCategory.METADATA.name, metadataEnvelope().toByteArray(), version = 2)),
        )

        try {
            sut.startObservingBackups()
            runCurrent()

            val merged = argumentCaptor<ActivityBackupV1>()
            verifyBlocking(activityRepo, times(2)) { mergeStoredBackup(merged.capture()) }
            assertEquals(listOf(defaultTag()), merged.lastValue.activityTags)
            assertEquals(3L, cacheData.value.backupStatuses[BackupCategory.ACTIVITY]?.mergedVersion)
            assertEquals(
                MergedCopy.of(activityEnvelope(listOf(defaultTag())).toByteArray(), 3).digest,
                cacheData.value.backupStatuses[BackupCategory.ACTIVITY]?.mergedDigest,
            )
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `the startup merge merges metadata past a stored activity copy it cannot read`() = test {
        assertStartupMergeGoesPastActivities(Result.failure(VssMergeException.Read("unreadable")))
    }

    @Test
    fun `the startup merge merges metadata past a stored activity copy it cannot decode`() = test {
        assertStartupMergeGoesPastActivities(
            Result.success(
                VssItem(
                    key = BackupCategory.ACTIVITY.name,
                    value = "not a backup".toByteArray(),
                    version = 1,
                )
            )
        )
    }

    @Test
    fun `a stored tag row folded into a local row is held as the local row`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        val own = preActivityMetadata().copy(paymentId = "mine")
        val folded = listOf(preActivityMetadata()).tagRowIds().single()
        whenever { preActivityMetadataRepo.mergeStored(any()) }.thenReturn(
            Result.success(
                PreActivityMetadataMerge(
                    rowsChanged = true,
                    tagsApplied = false,
                    folded = mapOf(folded to listOf(own).tagRowIds().single()),
                )
            )
        )
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(
            Result.success(
                VssItem(
                    key = BackupCategory.METADATA.name,
                    value = metadataEnvelope(listOf(preActivityMetadata())).toByteArray(),
                    version = 2,
                )
            )
        )

        try {
            sut.startObservingBackups()
            runCurrent()

            assertEquals(listOf(own).tagRowIds(), heldRows())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `the startup merge leaves metadata for later when the stored activities fail to merge`() = test {
        stubBackupObservers()
        stubActivityBackupReads()
        stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred<Unit>().apply { complete(Unit) }) {}
        whenever { vssBackupClient.getObject(BackupCategory.ACTIVITY.name) }
            .thenReturn(Result.failure(BackupRepoTestError("activity read")))
        whenever { vssBackupClient.getObject(BackupCategory.METADATA.name) }.thenReturn(
            Result.success(
                VssItem(
                    key = BackupCategory.METADATA.name,
                    value = metadataEnvelope().toByteArray(),
                    version = 2,
                )
            )
        )

        try {
            sut.startObservingBackups()
            runCurrent()

            verifyBlocking(preActivityMetadataRepo, never()) { mergeStored(any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `log copies of the cache leave out the held tag rows`() {
        val cache = AppCacheData(
            backupStatuses = mapOf(BackupCategory.METADATA to BackupItemStatus(heldRowIds = setOf("bitkit/p1"))),
        )

        assertNull(cache.withoutPaymentDetails().backupStatuses[BackupCategory.METADATA]?.heldRowIds)
    }

    @Test
    fun `metadata backup carries the hardware wallet names`() = test {
        stubMetadataBackupReads()
        whenever { hwWalletStore.backupSnapshot() }.thenReturn(mapOf(HARDWARE_WALLET_ID to "Cold Storage"))
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) {
            putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture())
        }
        val payload = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString())
        assertEquals(mapOf(HARDWARE_WALLET_ID to "Cold Storage"), payload.hwWalletNames)
    }

    @Test
    fun `metadata backup leaves out the fields that only mean something on this device`() = test {
        stubMetadataBackupReads()
        cacheData.value = cacheData.value.copy(
            onchainAddress = "bcrt1qaddress",
            bolt11 = "lnbcrt1invoice",
            bip21 = "bitcoin:bcrt1qaddress",
            sparkRestoredAt = 1L,
            deletedActivities = listOf("activity"),
            pendingSparkWithdrawal = PendingSparkWithdrawal(address = "bcrt1qcontact", amountSats = 1u, contact = null),
            sparkSentDeposits = mapOf("txid" to SparkSentDeposit(amountSats = 1u, sentAt = 1L)),
        )
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) {
            putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture())
        }
        val cache = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString()).cache
        assertEquals("bcrt1qaddress", cache.onchainAddress)
        assertEquals(listOf("activity"), cache.deletedActivities)
        assertEquals("", cache.bolt11)
        assertEquals("", cache.bip21)
        assertNull(cache.sparkRestoredAt)
        assertEquals("bcrt1qcontact", cache.pendingSparkWithdrawal?.address)
        assertTrue(cache.sparkSentDeposits.isEmpty())
    }

    @Test
    fun `metadata backup omits the hardware wallet names when none are set`() = test {
        stubMetadataBackupReads()
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) {
            putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture())
        }
        val payload = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString())
        assertNull(payload.hwWalletNames)
    }

    @Test
    fun `metadata backup fails when the hardware wallet names cannot be read`() = test {
        stubMetadataBackupReads()
        whenever { hwWalletStore.backupSnapshot() }
            .doSuspendableAnswer { throw BackupRepoTestError("store unavailable") }

        val result = sut.triggerBackup(BackupCategory.METADATA)

        assertTrue(result.isFailure)
        // This envelope is the only copy of the names, so uploading without them would drop them.
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
    }

    @Test
    fun `metadata restore applies the backed up hardware wallet names`() = test {
        val names = mapOf(HARDWARE_WALLET_ID to "Cold Storage")
        stubMetadataRestore(
            envelope = metadataEnvelope(metadata = listOf(preActivityMetadata()), hwWalletNames = names),
        )

        sut.performFullRestoreFromLatestBackup()

        verifyBlocking(hwWalletStore) { restoreNames(names) }
    }

    @Test
    fun `metadata restore applies the backed up dated renames`() = test {
        val renames = mapOf(HARDWARE_WALLET_ID to HwWalletRename("Cold Storage", 7))
        stubMetadataRestore(
            envelope = metadataEnvelope(metadata = listOf(preActivityMetadata()), hwWalletRenames = renames),
        )

        sut.performFullRestoreFromLatestBackup()

        inOrder(hwWalletStore) {
            verifyBlocking(hwWalletStore) { applyRenames(renames) }
            verifyBlocking(hwWalletStore) { restoreNames(any()) }
        }
    }

    @Test
    fun `metadata backup carries the dated renames`() = test {
        stubMetadataBackupReads()
        val renames = mapOf(HARDWARE_WALLET_ID to HwWalletRename("Cold Storage", 7))
        whenever { hwWalletStore.backupRenames() }.thenReturn(renames)
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.METADATA)

        verifyBlocking(vssBackupClient) {
            putObject(eq(BackupCategory.METADATA.name), dataCaptor.capture())
        }
        val payload = json.decodeFromString<MetadataBackupV1>(dataCaptor.firstValue.decodeToString())
        assertEquals(renames, payload.hwWalletRenames)
    }

    @Test
    fun `metadata restore keeps the stored names when the envelope carries none`() = test {
        stubMetadataRestore(envelope = metadataEnvelope(metadata = listOf(preActivityMetadata())))

        sut.performFullRestoreFromLatestBackup()

        // An envelope written before this field must not clear what this wallet already holds.
        verifyBlocking(hwWalletStore) { restoreNames(emptyMap()) }
    }

    @Test
    fun `metadata restore carries the jade wallets removed without their data`() = test {
        stubMetadataRestore(
            envelope = metadataEnvelope(
                metadata = listOf(preActivityMetadata()),
                droppedJadeWalletIds = listOf("jade:ns"),
            ),
        )

        sut.performFullRestoreFromLatestBackup()

        // A restore on a fresh install must still drop what an older version kept for that Jade.
        verifyBlocking(hwWalletStore) { restoreDroppedJadeWalletIds(listOf("jade:ns")) }
    }

    @Test
    fun `metadata restore stays due when the dropped jade wallets cannot be stored`() = test {
        stubWalletBackup()
        stubMetadataRestore(
            envelope = metadataEnvelope(
                metadata = listOf(preActivityMetadata()),
                droppedJadeWalletIds = listOf("jade:ns"),
            ),
        )
        whenever { hwWalletStore.restoreDroppedJadeWalletIds(any()) }
            .doSuspendableAnswer { throw BackupRepoTestError("store unavailable") }

        sut.performFullRestoreFromLatestBackup()

        // A lost mark lets a wired pairing bring back dropped data: the copy stays unread for a later merge.
        verify(vssBackupClient, never()).markSeen(eq(BackupCategory.METADATA.name), any())
    }

    @Test
    fun `metadata restore records the category when the hardware wallet names cannot be stored`() = test {
        stubWalletBackup()
        stubMetadataRestore(
            envelope = metadataEnvelope(
                metadata = listOf(preActivityMetadata()),
                hwWalletNames = mapOf(HARDWARE_WALLET_ID to "Cold Storage"),
            ),
        )
        whenever { hwWalletStore.restoreNames(any()) }
            .doSuspendableAnswer { throw BackupRepoTestError("store unavailable") }

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isSuccess)
        // The names are the last and the least of this envelope: the caches and tags above them were
        // already applied, so losing the whole category's synced marker over a name would be wrong.
        verifyBlocking(cacheStore) { updateBackupStatus(eq(BackupCategory.METADATA), any()) }
    }

    @Test
    fun `renaming a hardware wallet triggers a metadata backup`() = test {
        stubMetadataBackupReads()
        stubBackupObservers()
        stubBackupStatuses(
            MutableStateFlow(emptyMap()),
            CompletableDeferred<Unit>().apply { complete(Unit) },
        ) {}

        try {
            sut.startObservingBackups()
            runCurrent()

            // Reconnecting rewrites the entry without touching its name.
            hwWalletData.update { HwWalletData(knownDevices = listOf(knownDevice())) }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())

            hwWalletData.update { HwWalletData(knownDevices = listOf(knownDevice(customLabel = "Cold Storage"))) }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a metadata backup waits for the wallet backup that carries the public address exclusions`() = test {
        stubMetadataBackupReads()
        stubBackupObservers()
        whenever { privatePaykitAddressReservationRepo.quarantinedPublicAddressesSnapshot() }
            .thenReturn(setOf("bcrt1qpublic"))
        val pending = BackupItemStatus(synced = 1_000, required = 2_000, heldRowIds = emptySet())
        val statuses = MutableStateFlow(mapOf(BackupCategory.WALLET to pending, BackupCategory.METADATA to pending))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        whenever(cacheStore.data).thenReturn(statuses.map { AppCacheData(backupStatuses = it) })

        assertIs<MetadataBackupDeferred>(sut.triggerBackup(BackupCategory.METADATA).exceptionOrNull())
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())

        try {
            sut.startObservingBackups()
            repeat(2) {
                runCurrent()
                advanceTimeBy(5_000)
            }
            runCurrent()

            inOrder(vssBackupClient) {
                verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
                verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
            }
            assertFalse(statuses.value.getValue(BackupCategory.METADATA).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `activity traffic alone does not trigger a metadata backup`() = test {
        val activitiesChanged = MutableStateFlow(0L)
        val activityTagsChanged = MutableStateFlow(0L)
        stubMetadataBackupReads()
        stubBackupObservers()
        whenever(activityRepo.activitiesChanged).thenReturn(activitiesChanged)
        whenever(activityRepo.activityTagsChanged).thenReturn(activityTagsChanged)
        stubBackupStatuses(
            MutableStateFlow(emptyMap()),
            CompletableDeferred<Unit>().apply { complete(Unit) },
        ) {}

        try {
            sut.startObservingBackups()
            runCurrent()

            // A payment or sync bumps activities without touching tags.
            activitiesChanged.update { 1L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())

            // Tagging does bump the tag signal, which the metadata backup must follow.
            activityTagsChanged.update { 2L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `device-only cache changes alone do not trigger a metadata backup`() = test {
        stubMetadataBackupReads()
        stubBackupObservers()
        stubBackupStatuses(
            MutableStateFlow(emptyMap()),
            CompletableDeferred<Unit>().apply { complete(Unit) },
        ) {}

        try {
            sut.startObservingBackups()
            runCurrent()

            cacheData.update { it.copy(bip21 = "bitcoin:bcrt1qaddress", sparkRestoredAt = 1L) }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())

            cacheData.update { it.copy(deletedActivities = listOf("activity")) }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.METADATA.name), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `ordinary activity upload is skipped while a restore is pending`() = test {
        val activitiesChanged = MutableStateFlow(0L)
        stubBackupObservers()
        stubActivityBackupReads()
        whenever(activityRepo.activitiesChanged).thenReturn(activitiesChanged)
        stubBackupStatuses(
            MutableStateFlow(emptyMap()),
            CompletableDeferred<Unit>().apply { complete(Unit) },
        ) {}

        try {
            // The restore flow announces itself long before it reads the backup.
            sut.setRestorePending(true)
            sut.startObservingBackups()
            runCurrent()

            // Meanwhile the node started and synced the fresh wallet's activities.
            activitiesChanged.update { 1L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            // Uploading here replaces the stored envelope with the fresh wallet's state before the
            // restore reads it, which loses the tags and the closed channels it still holds.
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `ordinary activity upload resumes once the restore is no longer pending`() = test {
        val activitiesChanged = MutableStateFlow(0L)
        stubBackupObservers()
        stubActivityBackupReads()
        whenever(activityRepo.activitiesChanged).thenReturn(activitiesChanged)
        stubBackupStatuses(
            MutableStateFlow(emptyMap()),
            CompletableDeferred<Unit>().apply { complete(Unit) },
        ) {}

        try {
            sut.setRestorePending(true)
            sut.startObservingBackups()
            runCurrent()

            activitiesChanged.update { 1L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())

            sut.setRestorePending(false)
            whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(2_000))

            activitiesChanged.update { 2L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.ACTIVITY.name), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `scheduled activity backup skips an unchanged payload`() = test {
        val activitiesChanged = MutableStateFlow(0L)
        val backupStatuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupObservers()
        stubActivityBackupReads()
        whenever(activityRepo.activitiesChanged).thenReturn(activitiesChanged)
        stubBackupStatuses(backupStatuses, CompletableDeferred<Unit>().apply { complete(Unit) }) {}

        try {
            sut.startObservingBackups()
            runCurrent()

            activitiesChanged.update { 1L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            verify(vssBackupClient, times(1)).putObject(eq(BackupCategory.ACTIVITY.name), any())

            // Every wallet sync announces a change, even when no activity was added or updated.
            whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(2_000))
            activitiesChanged.update { 2L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, times(1)).putObject(eq(BackupCategory.ACTIVITY.name), any())
            val status = backupStatuses.value.getValue(BackupCategory.ACTIVITY)
            assertFalse(status.isRequired)
            assertFalse(status.running)

            whenever(activityRepo.getBackupSnapshot())
                .thenReturn(Result.success(activitySnapshot(listOf(defaultTag()))))
            activitiesChanged.update { 3L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, times(2)).putObject(eq(BackupCategory.ACTIVITY.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a full backup upgrades a pending activity upload for the same wallet`() = test {
        val category = BackupCategory.ACTIVITY
        val changes = MutableStateFlow(0L)
        val statuses = MutableStateFlow<Map<BackupCategory, BackupItemStatus>>(emptyMap())
        stubBackupObservers()
        stubActivityBackupReads()
        whenever(activityRepo.activitiesChanged).thenReturn(changes)
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}

        try {
            sut.startObservingBackups()
            runCurrent()
            sut.triggerBackup(category).getOrThrow()
            changes.update { it + 1 }
            runCurrent()
            assertTrue(statuses.value.getValue(category).running)
            sut.scheduleFullBackup()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, times(2)).putObject(eq(category.name), any())
            assertFalse(statuses.value.getValue(category).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a full backup requested during unchanged activity capture still uploads`() = test {
        val category = BackupCategory.ACTIVITY
        val changes = MutableStateFlow(0L)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        stubBackupObservers()
        stubActivityBackupReads()
        whenever(activityRepo.activitiesChanged).thenReturn(changes)
        stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred(Unit)) {}

        try {
            sut.startObservingBackups()
            runCurrent()
            sut.triggerBackup(category).getOrThrow()
            whenever(activityRepo.getBackupSnapshot()).doSuspendableAnswer {
                entered.complete(Unit)
                resume.await()
                Result.success(activitySnapshot())
            }
            changes.update { it + 1 }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            assertTrue(entered.isCompleted)

            sut.scheduleFullBackup()
            advanceTimeBy(10_000)
            runCurrent()
            resume.complete(Unit)
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, times(2)).putObject(eq(category.name), any())
        } finally {
            resume.complete(Unit)
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `full activity backup survives observer stop while an unchanged result is being recorded`() = test {
        assertFullActivityBackupDuringStatusWrite(afterTransform = false)
    }

    @Test
    fun `full activity backup survives observer stop before a clean status is published`() = test {
        assertFullActivityBackupDuringStatusWrite(afterTransform = true)
    }

    private suspend fun TestScope.assertFullActivityBackupDuringStatusWrite(afterTransform: Boolean) {
        val category = BackupCategory.ACTIVITY
        val changes = MutableStateFlow(0L)
        val recording = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val storeLock = Mutex()
        val statusesBeforePut = mutableListOf<BackupItemStatus>()
        var fullRequested = false
        var uploaded = false
        var captured = false
        stubBackupObservers()
        stubActivityBackupReads()
        whenever(activityRepo.activitiesChanged).thenReturn(changes)

        try {
            sut.startObservingBackups()
            runCurrent()
            sut.triggerBackup(category).getOrThrow()
            whenever(vssBackupClient.putObject(eq(category.name), any())).doSuspendableAnswer {
                uploaded = true
                Result.success(VssItem(key = category.name, value = it.getArgument(1), version = 2))
            }
            whenever(activityRepo.getBackupSnapshot()).doSuspendableAnswer {
                captured = true
                Result.success(activitySnapshot())
            }
            whenever(cacheStore.update(any())).doSuspendableAnswer {
                val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
                storeLock.withLock {
                    if (captured && !recording.isCompleted) {
                        val updated = if (afterTransform) transform(cacheData.value) else null
                        recording.complete(Unit)
                        resume.await()
                        cacheData.value = updated ?: transform(cacheData.value)
                    } else {
                        cacheData.update(transform)
                    }
                    if (fullRequested && !uploaded) {
                        statusesBeforePut += cacheData.value.backupStatuses.getValue(category)
                    }
                }
            }
            changes.update { it + 1 }
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue(recording.isCompleted)
            verify(vssBackupClient).putObject(eq(category.name), any())

            fullRequested = true
            sut.scheduleFullBackup()
            sut.stopObservingBackups()
            resume.complete(Unit)
            advanceTimeBy(5_000)
            runCurrent()

            verify(vssBackupClient, times(2)).putObject(eq(category.name), any())
            assertFalse(cacheData.value.backupStatuses.getValue(category).isRequired)
            if (!afterTransform) {
                assertTrue(statusesBeforePut.isNotEmpty())
                assertTrue(statusesBeforePut.all { it.isRequired }, "Full request lost: $statusesBeforePut")
            }
        } finally {
            resume.complete(Unit)
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a new wallet owner uploads activity even if its payload matches the previous owner`() = test {
        val category = BackupCategory.ACTIVITY
        val changes = MutableStateFlow(0L)
        stubBackupObservers()
        stubActivityBackupReads()
        whenever(activityRepo.activitiesChanged).thenReturn(changes)
        stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred(Unit)) {}

        sut.triggerBackup(category).getOrThrow()
        vssClients.withSuspendedClients(shutdown = {}) {}
        try {
            sut.startObservingBackups()
            runCurrent()
            changes.update { it + 1 }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, times(2)).putObject(eq(category.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `scheduled activity backup uploads a reverted payload after a failed upload`() = test {
        val activitiesChanged = MutableStateFlow(0L)
        stubBackupObservers()
        stubActivityBackupReads()
        whenever(activityRepo.activitiesChanged).thenReturn(activitiesChanged)
        stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred<Unit>().apply { complete(Unit) }) {}

        try {
            sut.startObservingBackups()
            runCurrent()
            sut.triggerBackup(BackupCategory.ACTIVITY).getOrThrow()

            // The server can commit a write whose response never reaches the client.
            whenever(activityRepo.getBackupSnapshot())
                .thenReturn(Result.success(activitySnapshot(listOf(defaultTag()))))
            whenever(vssBackupClient.putObject(any(), any())).thenReturn(Result.failure(BackupRepoTestError("io")))
            assertTrue(sut.triggerBackup(BackupCategory.ACTIVITY).isFailure)

            val uploaded = VssItem(key = BackupCategory.ACTIVITY.name, value = byteArrayOf(), version = 2)
            whenever(vssBackupClient.putObject(any(), any())).thenReturn(Result.success(uploaded))
            whenever(activityRepo.getBackupSnapshot()).thenReturn(Result.success(activitySnapshot()))
            activitiesChanged.update { 1L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, times(3)).putObject(eq(BackupCategory.ACTIVITY.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `scheduled activity backup uploads an unchanged payload after reset`() = test {
        val activitiesChanged = MutableStateFlow(0L)
        stubBackupObservers()
        stubActivityBackupReads()
        whenever(activityRepo.activitiesChanged).thenReturn(activitiesChanged)
        stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred<Unit>().apply { complete(Unit) }) {}
        sut.triggerBackup(BackupCategory.ACTIVITY).getOrThrow()

        sut.reset()
        try {
            sut.startObservingBackups()
            runCurrent()
            activitiesChanged.update { 1L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verify(vssBackupClient, times(2)).putObject(eq(BackupCategory.ACTIVITY.name), any())
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a VSS transport error is a temporary backup failure and an unreadable copy is not`() {
        listOf("getObject", "listKeyVersions", "deleteObject").forEach {
            assertTrue(
                VssException.UnknownException("error sending request for url (http://127.0.0.1:1/$it)")
                    .isTemporaryBackupFailure()
            )
        }
        assertFalse(VssException.GetException("undecryptable").isTemporaryBackupFailure())
        assertTrue(VssMergeException.Unavailable("timeout").isTemporaryBackupFailure())
        assertFalse(VssMergeException.Read("unauthorized").isTemporaryBackupFailure())
        assertTrue(VssMergeException.OutcomeUnknown().isTemporaryBackupFailure())
        assertTrue(VssMergeException.ClientNotInitialized().isTemporaryBackupFailure())
        assertTrue(VssMergeConflict("ACTIVITY").isTemporaryBackupFailure())
    }

    @Test
    fun `activity backup fails without uploading when a closed channel read fails`() = test {
        whenever(activityRepo.getBackupSnapshot()).thenReturn(Result.failure(BackupRepoTestError("db")))

        assertTrue(sut.triggerBackup(BackupCategory.ACTIVITY).isFailure)

        verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())
        verify(vssBackupClient, never()).putMerged(eq(BackupCategory.ACTIVITY.name), any(), any(), any())
    }

    @Test
    fun `explicit activity backup uploads an unchanged payload`() = test {
        stubActivityBackupReads()

        sut.triggerBackup(BackupCategory.ACTIVITY).getOrThrow()
        sut.triggerBackup(BackupCategory.ACTIVITY).getOrThrow()

        verify(vssBackupClient, times(2)).putObject(eq(BackupCategory.ACTIVITY.name), any())
    }

    @Test
    fun `a merged write passes back the copy it last wrote`() = test {
        // Each write backs up other bytes, so only the first write's digest matches what the second one is given.
        // A write reads the snapshot twice: once to skip an unchanged upload, once to build it.
        val coffee = Result.success(activitySnapshot(listOf(defaultTag())))
        val rent = Result.success(activitySnapshot(listOf(defaultTag().copy(tags = listOf("rent")))))
        whenever { activityRepo.getBackupSnapshot() }.thenReturn(coffee, coffee, rent, rent)
        // Saves statuses into the cache, so the second write reads what the first one saved.
        stubHeldRows(emptySet())

        sut.triggerBackup(BackupCategory.ACTIVITY).getOrThrow()
        sut.triggerBackup(BackupCategory.ACTIVITY).getOrThrow()

        val seen = argumentCaptor<MergedCopy>()
        verifyBlocking(vssBackupClient, times(2)) {
            putMerged(eq(BackupCategory.ACTIVITY.name), seen.capture(), any(), any())
        }
        val written = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient, times(2)) { putObject(eq(BackupCategory.ACTIVITY.name), written.capture()) }
        assertFalse(written.firstValue.contentEquals(written.secondValue))
        assertEquals(MergedCopy(0), seen.firstValue)
        assertEquals(MergedCopy.of(written.firstValue, 1), seen.secondValue)
    }

    @Test
    fun `pending restore stops gating uploads once it expires`() = test {
        val activitiesChanged = MutableStateFlow(0L)
        stubBackupObservers()
        stubActivityBackupReads()
        whenever(activityRepo.activitiesChanged).thenReturn(activitiesChanged)
        stubBackupStatuses(
            MutableStateFlow(emptyMap()),
            CompletableDeferred<Unit>().apply { complete(Unit) },
        ) {}

        try {
            sut.setRestorePending(true)
            sut.startObservingBackups()
            runCurrent()

            // The restore never returns, so nothing ever clears the gate.
            whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(RESTORE_GATE_EXPIRED_AT))

            activitiesChanged.update { 1L }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.ACTIVITY.name), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `migration rewrite still uploads while a restore is pending`() = test {
        stubWalletBackup()
        stubActivityRestore()
        sut.setRestorePending(true)

        val result = sut.performFullRestoreFromLatestBackup()

        // The rewrite is the restore's own upload, so the gate must never hold it.
        assertTrue(result.isSuccess)
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.ACTIVITY.name), any()) }
    }

    @Test
    fun `metadata backup fails when pre-activity metadata cannot be read`() = test {
        stubMetadataBackupReads()
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }
            .thenReturn(Result.failure(BackupRepoTestError("core unavailable")))

        val result = sut.triggerBackup(BackupCategory.METADATA)

        assertTrue(result.isFailure)
        // Uploading here would replace the stored tags with an empty set.
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
    }

    @Test
    fun `metadata backup fails when hardware tags cannot be read`() = test {
        stubMetadataBackupReads()
        whenever { activityRepo.getHardwareTagsAsPreActivityMetadata() }
            .thenReturn(Result.failure(BackupRepoTestError("core unavailable")))

        val result = sut.triggerBackup(BackupCategory.METADATA)

        assertTrue(result.isFailure)
        // This envelope is the only copy of hardware tags, so a partial upload would lose them.
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
    }

    @Test
    fun `activity backup excludes hardware tags`() = test {
        // ActivityRepo already scopes this to the default wallet, so a hardware tag can never appear here.
        whenever { activityRepo.getBackupSnapshot() }.thenReturn(Result.success(activitySnapshot(listOf(defaultTag()))))
        val dataCaptor = argumentCaptor<ByteArray>()

        sut.triggerBackup(BackupCategory.ACTIVITY)

        verifyBlocking(vssBackupClient) {
            putObject(eq(BackupCategory.ACTIVITY.name), dataCaptor.capture())
        }
        val payload = json.decodeFromString<ActivityBackupV1>(dataCaptor.firstValue.decodeToString())
        assertTrue(payload.activityTags.none { it.walletId == HARDWARE_WALLET_ID })
    }

    @Test
    fun `activity backup is not rewritten when core restore fails`() = test {
        stubWalletBackup()
        stubActivityRestore()
        whenever { activityRepo.restoreFromBackup(any()) }
            .thenReturn(Result.failure(BackupRepoTestError("upsert failed")))

        val result = sut.performFullRestoreFromLatestBackup()

        assertEquals(setOf(BackupCategory.ACTIVITY), result.getOrThrow())
        // Rewriting here would replace the legacy backup with whatever Core happens to hold.
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())
    }

    @Test
    fun `failed core migration skips the category without failing the restore`() = test {
        stubWalletBackup()
        stubActivityRestore()
        whenever { activityRepo.migrateBackupActivityTagsJson(any()) }
            .thenReturn(Result.failure(BackupRepoTestError("core migration failed")))

        val result = sut.performFullRestoreFromLatestBackup()

        // Only WALLET is fatal, so the restore still succeeds and reports the category.
        assertEquals(setOf(BackupCategory.ACTIVITY), result.getOrThrow())
        // The legacy slice stays unmigrated and no longer decodes, so nothing of this category is applied.
        verifyBlocking(activityRepo, never()) { restoreFromBackup(any()) }
        // Nothing was restored, so the stored backup must not be replaced.
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.ACTIVITY.name), any())
    }

    private fun stubActivityBackupReads() {
        whenever { activityRepo.getBackupSnapshot() }.thenReturn(Result.success(activitySnapshot()))
    }

    private fun stubMetadataBackupReads() {
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }
            .thenReturn(Result.success(listOf(preActivityMetadata())))
        whenever { activityRepo.getHardwareTagsAsPreActivityMetadata() }.thenReturn(Result.success(emptyList()))
        whenever { pubkyRepo.snapshotSessionBackupState() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotContactEdits() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotRingContacts() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotDeletedContacts() }.thenReturn(Result.success(null))
    }

    private fun stubActivityRestore(
        envelope: String = legacyActivityEnvelope(),
        migratedTagsJson: String = json.encodeToString(listOf(defaultTag())),
        backedUpTags: List<ActivityTags> = listOf(defaultTag()),
    ) {
        stubRestoreEnvelope(BackupCategory.ACTIVITY, envelope)
        whenever { activityRepo.migrateBackupActivitiesJson(any()) }.thenReturn(Result.success("[]"))
        whenever { activityRepo.migrateBackupActivityTagsJson(any()) }.thenReturn(Result.success(migratedTagsJson))
        whenever { activityRepo.restoreFromBackup(any()) }.thenReturn(Result.success(Unit))
        // Read back by the rewrite through getBackupDataBytes(ACTIVITY).
        whenever { activityRepo.getBackupSnapshot() }.thenReturn(Result.success(activitySnapshot(backedUpTags)))
    }

    private fun stubMetadataRestore(
        envelope: String = legacyMetadataEnvelope(),
        migratedMetadataJson: String = json.encodeToString(listOf(preActivityMetadata())),
        restorableMetadata: List<PreActivityMetadata> = listOf(preActivityMetadata()),
    ) {
        stubRestoreEnvelope(BackupCategory.METADATA, envelope)
        whenever { preActivityMetadataRepo.migrateBackupPreActivityMetadataJson(any()) }
            .thenReturn(Result.success(migratedMetadataJson))
        whenever { preActivityMetadataRepo.upsertPreActivityMetadata(any()) }.thenReturn(Result.success(Unit))
        whenever { pubkyRepo.restoreSessionBackupState(anyOrNull()) }.thenReturn(Result.success(Unit))
        whenever { pubkyRepo.restoreContactEdits(any()) }.thenReturn(Result.success(Unit))
        whenever { pubkyRepo.restoreRingContacts(anyOrNull()) }.thenReturn(Result.success(Unit))
        // Read back by the rewrite through getMetadataBackupPayload().
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }
            .thenReturn(Result.success(restorableMetadata))
        whenever { activityRepo.getHardwareTagsAsPreActivityMetadata() }.thenReturn(Result.success(emptyList()))
        whenever { pubkyRepo.snapshotSessionBackupState() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotRingContacts() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.snapshotDeletedContacts() }.thenReturn(Result.success(null))
    }

    private fun iosFixture(name: String) =
        requireNotNull(javaClass.getResourceAsStream("/ios-backup/$name.json")).bufferedReader().readText()

    private fun stubRestoreEnvelope(category: BackupCategory, envelope: String) {
        whenever { vssBackupClient.getObject(category.name) }.thenReturn(
            Result.success(
                VssItem(key = category.name, value = envelope.toByteArray(), version = 1)
            )
        )
    }

    /** An `ActivityBackupV1` whose Core-owned tag records predate `walletId`. */
    private fun legacyActivityEnvelope(): String = envelopeWithRawField(
        base = activityEnvelope(),
        field = "activityTags",
        rawJson = LEGACY_TAGS_JSON,
    )

    /** A `MetadataBackupV1` whose Core-owned metadata records predate `walletId`. */
    private fun legacyMetadataEnvelope(): String = envelopeWithRawField(
        base = metadataEnvelope(),
        field = "tagMetadata",
        rawJson = LEGACY_METADATA_JSON,
    )

    private fun activityEnvelope(tags: List<ActivityTags> = emptyList()) = json.encodeToString(
        ActivityBackupV1(
            createdAt = 123,
            activities = emptyList(),
            activityTags = tags,
            closedChannels = emptyList(),
        )
    )

    private fun metadataEnvelope(
        metadata: List<PreActivityMetadata> = emptyList(),
        cache: AppCacheData = AppCacheData(),
        hwWalletNames: Map<String, String>? = null,
        pubkyRingContacts: Map<String, List<RingContact>>? = null,
        pubkyDeletedContacts: Map<String, Set<String>>? = null,
        pubkyContactEdits: PubkyContactEdits? = null,
        droppedJadeWalletIds: List<String>? = null,
        hwWalletRenames: Map<String, HwWalletRename>? = null,
    ) = json.encodeToString(
        MetadataBackupV1(
            createdAt = 123,
            tagMetadata = metadata,
            cache = cache,
            pubkyRingContacts = pubkyRingContacts,
            pubkyDeletedContacts = pubkyDeletedContacts,
            pubkyContactEdits = pubkyContactEdits,
            hwWalletNames = hwWalletNames,
            hwWalletRenames = hwWalletRenames,
            droppedJadeWalletIds = droppedJadeWalletIds,
        )
    )

    private fun envelopeWithRawField(base: String, field: String, rawJson: String): String {
        val patched = json.parseToJsonElement(base).jsonObject.toMutableMap()
        patched[field] = json.parseToJsonElement(rawJson)
        return JsonObject(patched).toString()
    }

    private fun stubHeldRows(held: Set<String>?) {
        cacheData.update {
            it.copy(backupStatuses = mapOf(BackupCategory.METADATA to BackupItemStatus(heldRowIds = held)))
        }
        whenever(cacheStore.backupStatuses).thenReturn(cacheData.map { it.backupStatuses })
        whenever { cacheStore.updateBackupStatus(any(), any()) }.doSuspendableAnswer {
            val category = it.getArgument<BackupCategory>(0)
            val transform = it.getArgument<(BackupItemStatus) -> BackupItemStatus>(1)
            cacheData.update { data ->
                val status = transform(data.backupStatuses[category] ?: BackupItemStatus())
                data.copy(backupStatuses = data.backupStatuses + (category to status))
            }
        }
    }

    private fun heldRows() = cacheData.value.backupStatuses[BackupCategory.METADATA]?.heldRowIds

    /** Metadata merges past the stored activity copy [activityRead] gives, and the merge runs again later. */
    private suspend fun TestScope.assertStartupMergeGoesPastActivities(activityRead: Result<VssItem?>) {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
        whenever(vssBackupClient.getObject(BackupCategory.ACTIVITY.name)).thenReturn(activityRead)
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(
            Result.success(
                VssItem(
                    key = BackupCategory.METADATA.name,
                    value = metadataEnvelope(listOf(preActivityMetadata())).toByteArray(),
                    version = 2,
                )
            )
        )

        try {
            sut.startObservingBackups()
            runCurrent()

            verifyBlocking(preActivityMetadataRepo) { mergeStored(listOf(preActivityMetadata())) }
            verifyBlocking(vssBackupClient) { mergeStored(eq(BackupCategory.METADATA.name), any(), any()) }
            advanceTimeBy(STARTUP_MERGE_RETRY)
            runCurrent()
            verifyBlocking(vssBackupClient, times(2)) { mergeStored(eq(BackupCategory.METADATA.name), any(), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    private fun stubPhotoCheck() {
        stubBackupObservers()
        stubActivityBackupReads()
        stubHeldRows(emptySet())
        stubStoredMetadataMerge()
    }

    private suspend fun TestScope.assertStartLooksForContactPhotos() {
        whenever { contactPhotos.missingInBackup() }.thenReturn(setOf(CONTACT_PHOTO))
        try {
            sut.startObservingBackups()
            runCurrent()
            // Past the retries of a merge.
            advanceTimeBy(2.minutes)
            runCurrent()
            verifyBlocking(contactPhotos) { upload(CONTACT_PHOTO) }

            sut.stopObservingBackups()
            runCurrent()
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(2.minutes)
            runCurrent()
            verifyBlocking(contactPhotos) { missingInBackup() }
            verifyBlocking(vssBackupClient, never()) { putObject(eq(BackupCategory.METADATA.name), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    private fun stubStoredMetadataMerge() {
        whenever { preActivityMetadataRepo.migrateBackupPreActivityMetadataJson(any()) }.thenAnswer {
            it.getArgument<String>(0)
        }
        whenever { preActivityMetadataRepo.mergeStored(any()) }.thenReturn(
            Result.success(PreActivityMetadataMerge(rowsChanged = true, tagsApplied = false))
        )
    }

    private fun activitySnapshot(tags: List<ActivityTags> = emptyList()) = ActivityBackupSnapshot(
        activities = emptyList(),
        activityTags = tags,
        closedChannels = emptyList(),
    )

    private fun defaultTag() = ActivityTags(
        walletId = WalletScope.default,
        activityId = "a1",
        tags = listOf("coffee"),
    )

    private fun knownDevice(customLabel: String? = null) = KnownDevice(
        id = "dev1",
        name = "Trezor",
        path = "usb-1",
        transportType = TransportType.USB,
        label = null,
        model = "Safe 3",
        lastConnectedAt = 1,
        xpubs = mapOf("nativeSegwit" to "zpubNS"),
        customLabel = customLabel,
        walletId = HARDWARE_WALLET_ID,
    )

    private fun preActivityMetadata() = PreActivityMetadata(
        walletId = WalletScope.default,
        paymentId = "p1",
        tags = listOf("coffee"),
        paymentHash = null,
        txId = null,
        address = null,
        isReceive = true,
        feeRate = 1uL,
        isTransfer = false,
        channelId = null,
        createdAt = 1uL,
    )

    private fun stubWalletBackup(
        watchOnlyAccounts: List<WatchOnlyAccountRecord>? = null,
        watchOnlyAccountAllocationState: WatchOnlyAccountAllocationState? = null,
        paykitPaymentState: PaykitPaymentStateBackup? = null,
        usdtWallet: String? = null,
        paykitWallet: PaykitWalletBackup? = null,
    ) {
        val walletBackup = WalletBackupV1(
            createdAt = 123,
            transfers = emptyList(),
            watchOnlyAccounts = watchOnlyAccounts,
            watchOnlyAccountAllocationState = watchOnlyAccountAllocationState,
            paykitPaymentState = paykitPaymentState,
            usdtWallet = usdtWallet,
            paykitWallet = paykitWallet,
        )
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }
            .thenReturn(
                Result.success(
                    VssItem(
                        key = BackupCategory.WALLET.name,
                        value = json.encodeToString(walletBackup).toByteArray(),
                        version = 1,
                    )
                )
            )
    }

    private fun stubBackupStatuses(
        backupStatuses: MutableStateFlow<Map<BackupCategory, BackupItemStatus>>,
        allowWalletClear: CompletableDeferred<Unit>,
        onWalletClearDelayed: () -> Unit,
    ) {
        whenever(cacheStore.backupStatuses).thenReturn(backupStatuses)
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            if (!allowWalletClear.isCompleted) {
                val current = AppCacheData(backupStatuses = backupStatuses.value)
                if (transform(current).backupStatuses[BackupCategory.WALLET] !=
                    current.backupStatuses[BackupCategory.WALLET]
                ) {
                    onWalletClearDelayed()
                    allowWalletClear.await()
                }
            }
            backupStatuses.update { statuses -> transform(AppCacheData(backupStatuses = statuses)).backupStatuses }
        }
    }

    private fun stubBackupObservers() {
        whenever { transferDao.observeAll() }.thenReturn(MutableStateFlow(emptyList()))
        whenever(blocktankRepo.blocktankState).thenReturn(MutableStateFlow(BlocktankState()))
        whenever(activityRepo.activitiesChanged).thenReturn(MutableStateFlow(0L))
        whenever(activityRepo.activityTagsChanged).thenReturn(MutableStateFlow(0L))
        whenever(pubkyRepo.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(preActivityMetadataRepo.preActivityMetadataChanged).thenReturn(MutableStateFlow(0L))
        whenever(lightningService.syncStatusChanged).thenReturn(MutableSharedFlow())
    }

    @Test
    fun `native restore gate survives malformed connection correction`() = test {
        whenever(keychain.loadString(WalletConnectionRecovery.KEY, 0)).thenReturn("malformed")
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        verify(keychain).upsertString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, "")
        verify(vssBackupClient, never()).getObject(any())
    }

    @Test
    fun `legacy USDT restore gate precedes malformed connection correction`() = test {
        whenever(keychain.loadString(WalletConnectionRecovery.KEY, 0)).thenReturn("malformed")
        assertTrue(sut.restoreUsdtRecoveryAfterLegacyMigration().isFailure)
        verify(keychain).upsertString(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name, "")
        verify(vssBackupClient, never()).getObject(any())
    }

    private fun ((AppCacheData) -> AppCacheData).clearsReceiveAddress(): Boolean {
        val cleared = this(AppCacheData(onchainAddress = "bc1q", bip21 = "bitcoin:bc1q"))
        return cleared.onchainAddress.isEmpty() && cleared.bip21.isEmpty()
    }

    private fun createSut(
        backupCache: CacheStore = cacheStore,
        dispatcher: CoroutineDispatcher = testDispatcher,
        reservationRepo: PrivatePaykitAddressReservationRepo = privatePaykitAddressReservationRepo,
        legacyBackupStore: PaykitLegacyBackupStore = paykitLegacyBackupStore,
        walletBackupStore: PaykitWalletBackupStore = paykitWalletBackupStore,
        phoneKeychain: Keychain = keychain,
        storeBackups: PaykitStoreBackups = paykitStoreBackups,
    ) = BackupRepo(
        context = context,
        ioDispatcher = dispatcher,
        cacheStore = backupCache,
        vssBackupClient = vssBackupClient,
        vssBackupClientLdk = vssBackupClientLdk,
        settingsStore = settingsStore,
        widgetsStore = widgetsStore,
        watchOnlyAccountStore = watchOnlyAccountStore,
        watchOnlyAccountRepo = watchOnlyAccountRepo,
        hwWalletStore = hwWalletStore,
        blocktankRepo = blocktankRepo,
        activityRepo = activityRepo,
        coreService = coreService,
        pubkyRepo = pubkyRepo,
        usdtRepo = Provider { usdtRepo },
        keychain = phoneKeychain,
        onchainSendAttemptStore = onchainSendAttemptStore,
        privatePaykitAddressReservationRepo = Provider { reservationRepo },
        paykitLegacyBackupStore = legacyBackupStore,
        paykitWalletBackupStore = walletBackupStore,
        paykitBackedUpRecords = PaykitBackedUpRecords(
            saved = walletBackupStore,
            usdtContacts = { paykitUsdtContacts },
            receipts = { mock() },
            requests = { mock() },
            keychain = memoryKeychain(),
            json = json,
        ),
        paykitStoreBackups = storeBackups,
        paykitWalletService = Provider { paykitWalletService },
        lightningRepo = Provider { lightningRepo },
        sparkRepo = sparkRepo,
        vssStoreIdProvider = vssStoreIdProvider,
        preActivityMetadataRepo = preActivityMetadataRepo,
        lightningService = lightningService,
        clock = clock,
        db = db,
        contactPhotos = contactPhotos,
        connectionRecovery = connectionRecoveryFixture(settingsStore, phoneKeychain, vssClients),
        vssClients = vssClients,
        walletRepo = Provider { walletRepo },
    )

    @Test
    fun `the restore log leaves out every payment detail`() {
        val id = "PAYMENT_DETAIL"
        val cache = AppCacheData(
            onchainAddress = id,
            bolt11 = id,
            bolt11PaymentHash = id,
            bip21 = id,
            usdtDisplayBalance = CachedUsdtBalance(address = id, network = "regtest", balance = 1u),
            deletedActivities = listOf(id),
            detachedActivityContacts = setOf(id),
            hwActivityContacts = mapOf(id to id),
            pendingLightningMessages = mapOf(id to id),
            paykitSwapHolds = mapOf(id to PaykitSwapHold(deliveredSats = 1uL, note = id)),
            paykitRequestNotes = mapOf(id to id),
            paykitPaymentContacts = mapOf(id to id),
            unfinishedPubkySwaps = listOf(id),
            pubkySwapHoldHashes = mapOf(id to id),
            sparkSendHashes = listOf(id),
            sparkSendExpiries = mapOf(id to 1),
            sparkUncertainSends = mapOf(id to 1),
            sparkSendAttemptIds = mapOf(id to id),
            sparkSendAttempts = mapOf(id to SparkSendAttempt(0, 1)),
            sparkUnsavedOwnFailures = setOf(id),
            ldkSendHashes = listOf(id),
            ldkSendExpiries = mapOf(id to 1),
            ldkUncertainSends = setOf(id),
            ldkFailedSends = setOf(id),
            sparkSentDeposits = mapOf(id to SparkSentDeposit(amountSats = 1uL, sentAt = 1)),
            heldUsdtSends = mapOf(id to id),
        )

        assertFalse(id in jsonLogOf(cache.withoutPaymentDetails()))
    }

    private class BackupRepoTestError(message: String) : AppError(message)

    private companion object {
        const val HARDWARE_WALLET_ID = "trezor:abc123"
        const val RING_IDENTITY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        const val RING_CONTACT = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"

        /** Past the 10 minute restore gate, counted from the 1 000 ms the clock starts at. */
        const val RESTORE_GATE_EXPIRED_AT = 700_000L

        /** Core-owned slices as written before `walletId` existed. */
        const val LEGACY_ACTIVITIES_JSON = "[]"
        const val LEGACY_TAGS_JSON = """[{"activityId":"a1","tags":["coffee"]}]"""

        /** The startup merge's first retry delay. */
        val STARTUP_MERGE_RETRY = 10.seconds
        const val CONTACT_PHOTO = "contact-photo:alice"

        const val LEGACY_METADATA_JSON =
            """[{"paymentId":"p1","tags":["coffee"],"isReceive":true,"feeRate":1,""" +
                """"isTransfer":false,"createdAt":1}]"""
    }

    private fun watchOnlyAccount() = WatchOnlyAccountRecord(
        id = "account-7",
        walletIndex = 0,
        accountIndex = 7,
        addressType = "nativeSegwit",
        xpub = "xpub-7",
        requestFingerprint = "pending",
        createdAt = 1,
        name = "Server account",
        isTrackingEnabled = true,
        setupState = WatchOnlyAccountSetupState.Authorizing,
    )

    private fun mergeFlagFollowsDiscard(hasMerged: Boolean) {
        var merged = hasMerged
        whenever(sparkRepo.hasMergedRemoteExitState).thenAnswer { merged }
        whenever { sparkRepo.discardStagedExitState(any()) }.doSuspendableAnswer { merged = false }
        whenever { sparkRepo.mergeRemoteExitBackup(anyOrNull()) }.thenAnswer {
            merged = true
            Result.success(Unit)
        }
    }

    @Test
    fun `wallet backup captures transfer completed before locked attempt snapshot`() = test {
        val transfer = TransferEntity(
            id = "original-transfer",
            type = TransferType.TO_SPENDING,
            amountSats = 1000,
            fundingTxId = "ab".repeat(32),
            createdAt = 1,
        )
        var savedTransfers = emptyList<TransferEntity>()
        whenever(transferDao.getAll()).thenAnswer { savedTransfers }
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            // Accepted follow-up commits its transfer and completes the guard before this lock is acquired.
            savedTransfers = listOf(transfer)
            val capture = it.getArgument<suspend () -> Unit>(1)
            capture()
            null
        }
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val payload = json.decodeFromString<WalletBackupV1>(data.firstValue.decodeToString())
        assertEquals(listOf(transfer), payload.transfers)
    }

    @Test
    fun `wallet backup keeps both devices' transfers`() = test {
        val mine = TransferEntity(
            id = "mine",
            type = TransferType.TO_SPENDING,
            amountSats = 1000,
            createdAt = 1,
        )
        val theirs = mine.copy(id = "theirs")
        whenever(transferDao.getAll()).thenReturn(listOf(mine))
        // What the client's rules return: transfers by id from both devices.
        val merged = walletCopy(transfers = listOf(mine, theirs))
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(walletCopy(transfers = listOf(theirs)))

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verifyBlocking(transferDao) { upsert(listOf(theirs)) }
        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        assertEquals(json.parseToJsonElement(String(merged)), json.parseToJsonElement(String(data.firstValue)))
    }

    @Test
    fun `wallet merge settles a transfer this device holds as pending and keeps one it settled`() = test {
        val pending = TransferEntity(
            id = "t1",
            type = TransferType.TO_SPENDING,
            amountSats = 1000,
            channelId = "mine",
            createdAt = 1,
        )
        val settledHere = pending.copy(id = "t2", isSettled = true)
        val exit = pending.copy(id = "exit", type = TransferType.SPARK_EXIT)
        whenever(transferDao.getAll()).thenReturn(listOf(pending, settledHere, exit))
        // This node's balances are known and hold no balance for the channel.
        whenever(lightningService.balances).thenReturn(balances())
        // What the client's rules return: the settled copy of each transfer wins over a pending one.
        val theirs = pending.copy(channelId = null, isSettled = true, settledAt = 9)
        val merged = walletCopy(transfers = listOf(theirs, settledHere, exit.copy(isSettled = true)))
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        val stored = listOf(pending.copy(isSettled = true), settledHere.copy(isSettled = false))
        storeWalletCopy(walletCopy(transfers = stored))

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        // Only the settled fields change, in place: this device's details stay, and its running exit settles by its
        // own record.
        verifyBlocking(transferDao) { markSettled("t1", 9) }
        verifyBlocking(transferDao, never()) { markSettled(eq("exit"), any()) }
        verifyBlocking(transferDao, never()) { upsert(any<List<TransferEntity>>()) }
    }

    @Test
    fun `wallet merge keeps a to-savings transfer pending while this node still holds its sweep`() = test {
        val mine = TransferEntity(
            id = "fc",
            type = TransferType.FORCE_CLOSE,
            amountSats = 75_000,
            channelId = "chan-x",
            createdAt = 1,
        )
        whenever(transferDao.getAll()).thenReturn(listOf(mine))
        // This node still claims the channel's output: the sweep has not confirmed.
        whenever(lightningService.balances).thenReturn(
            balances(PendingSweepBalance.PendingBroadcast(channelId = "chan-x", amountSatoshis = 75_000u))
        )
        // The other phone's node has no balance for chan-x, so its sync settled the imported row.
        val theirs = mine.copy(isSettled = true, settledAt = 9)
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any()))
            .thenReturn(walletCopy(transfers = listOf(theirs)))
        storeWalletCopy(walletCopy(transfers = listOf(theirs)))

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verifyBlocking(transferDao, never()) { markSettled(eq("fc"), any()) }
    }

    @Test
    fun `wallet merge keeps a channel transfer pending while this node's balances are unknown`() = test {
        val mine = TransferEntity(
            id = "cc",
            type = TransferType.COOP_CLOSE,
            amountSats = 50_000,
            channelId = "chan-y",
            createdAt = 1,
        )
        whenever(transferDao.getAll()).thenReturn(listOf(mine))
        whenever(lightningService.balances).thenReturn(null)
        val theirs = mine.copy(isSettled = true, settledAt = 9)
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any()))
            .thenReturn(walletCopy(transfers = listOf(theirs)))
        storeWalletCopy(walletCopy(transfers = listOf(theirs)))

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verifyBlocking(transferDao, never()) { markSettled(eq("cc"), any()) }
    }

    private fun balances(vararg sweeps: PendingSweepBalance) = BalanceDetails(
        totalOnchainBalanceSats = 0u,
        spendableOnchainBalanceSats = 0u,
        totalAnchorChannelsReserveSats = 0u,
        totalLightningBalanceSats = 0u,
        lightningBalances = emptyList(),
        pendingBalancesFromChannelClosures = sweeps.toList(),
    )

    @Test
    fun `wallet merge never applies the other device's USDT export or payment guards`() = test {
        // A key only the stored copy has is taken by the rules, so the merged copy carries the other device's state.
        val merged = json.encodeToString(
            WalletBackupV1(
                createdAt = 1,
                transfers = emptyList(),
                usdtWallet = "their-usdt-export",
                paykitPaymentState = goldenPaymentState(),
            )
        ).toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verifyBlocking(usdtRepo, never()) { restoreBackup(any()) }
        verifyBlocking(paykitLegacyBackupStore, never()) { save(any()) }
        verifyBlocking(onchainSendAttemptStore, never()) { restoreActive(any()) }
        verifyBlocking(watchOnlyAccountRepo, never()) { restore(anyOrNull(), anyOrNull()) }
        verifyBlocking(transferDao, never()) { upsert(any<List<TransferEntity>>()) }
    }

    @Test
    fun `wallet backup writes over a stored copy the merge rules can't decode`() = test {
        val mine = TransferEntity(
            id = "mine",
            type = TransferType.TO_SPENDING,
            amountSats = 1000,
            createdAt = 1,
        )
        whenever(transferDao.getAll()).thenReturn(listOf(mine))
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any()))
            .thenAnswer { throw VssMergeHandlerException.Undecodable("The backup is not a JSON object") }
        storeWalletCopy("[1]".toByteArray())

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        assertEquals(listOf(mine), json.decodeFromString<WalletBackupV1>(data.firstValue.decodeToString()).transfers)
        verifyBlocking(transferDao, never()) { upsert(any<List<TransferEntity>>()) }
    }

    @Test
    fun `wallet merge raises reservations and account indexes, and replaces the receive address`() =
        test {
            whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any(), any()) }
                .thenReturn(Result.success(true))
            whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
            val merged = """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 9},
                "publicPaykitLegacyAddresses": ["old"],
                "watchOnlyAccountAllocationState": {"highestAccountIndexByWallet": {"0": 4}}}""".toByteArray()
            whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
            storeWalletCopy(merged)

            sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
            runCurrent()

            verifyBlocking(privatePaykitAddressReservationRepo) {
                mergeBackup(mapOf("nativeSegwit" to 9), setOf("old"), emptyMap())
            }
            verifyBlocking(privatePaykitAddressReservationRepo) { reconcileReservedIndexesWithLdk() }
            // Backup status writes go through the cache too; exactly one write clears the receive address.
            verifyBlocking(cacheStore) { update(argThat { clearsReceiveAddress() }) }
            verifyBlocking(walletRepo) { replaceReusableReceiveAddress() }
            verifyBlocking(watchOnlyAccountStore) { raiseHighestAccountIndexes(mapOf("0" to 4)) }
        }

    @Test
    fun `wallet upload keeps this device's own on-chain send and proofs over the stored copy's`() = test {
        // The other device's copy still carries this device's ended send and its proof.
        val ended = """{"requestId": "r1", "payerIdentity": "me"}"""
        val stored = """{"createdAt": 1, "transfers": [],
            "paykitPaymentState": {"subscriptions": {}, "activeOnchainAttempt": $ended,
                "pendingProofs": [{"requestId": "r1", "identity": "me"}]}}""".toByteArray()
        // What the client's rules return: a key this device has as null or none is taken from the stored copy.
        val merged = """{"createdAt": 2, "transfers": [], "usdtWallet": "their-usdt",
            "paykitPaymentState": {"subscriptions": {}, "activeOnchainAttempt": $ended,
                "pendingProofs": [{"requestId": "r1", "identity": "me"}]}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), eq(stored))).thenReturn(merged)
        storeWalletCopy(stored)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val upload = json.parseToJsonElement(String(data.firstValue)).jsonObject
        val payments = upload.getValue("paykitPaymentState").jsonObject
        assertEquals(JsonNull, payments["activeOnchainAttempt"])
        assertEquals(JsonArray(emptyList()), payments["pendingProofs"])
        assertEquals("their-usdt", upload["usdtWallet"]?.jsonPrimitive?.content)
    }

    @Test
    fun `wallet merge adds another device's Paykit parts and keeps this device's own`() = test {
        paykitWalletBackupStore.update { paykitWallet("mine" to "01") }
        val stored = """{"createdAt": 1, "transfers": [],
            "paykitWallet": {"signerIds": {"mine": "02", "theirs": "03"}, "laterPart": 1}}""".toByteArray()
        // The client's rules don't know the parts, so whatever they return for them is not used.
        val merged = """{"createdAt": 1, "transfers": [], "paykitWallet": {"signerIds": {"mine": "02"}}}"""
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any()))
            .thenReturn(merged.toByteArray())
        storeWalletCopy(stored)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val expected = json.parseToJsonElement("""{"signerIds": {"mine": "01", "theirs": "03"}, "laterPart": 1}""")
        assertEquals(expected, json.parseToJsonElement(String(data.firstValue)).jsonObject["paykitWallet"])
        assertEquals(expected, json.encodeToJsonElement(paykitWalletBackupStore.load()))
    }

    @Test
    fun `the other phone's signer comes with its stored wallet copy, which isn't replaced`() = test {
        paykitWalletBackupStore.update { paykitWallet("me" to "01") }
        val stored = """{"createdAt": 1, "transfers": [],
            "paykitWallet": {"signerIds": {"me": {"id": "02", "at": 9}}}}""".toByteArray()
        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name)).thenReturn(
            Result.success(VssItem(key = BackupCategory.WALLET.name, value = stored, version = 3)),
            Result.failure(AppError("offline")),
        )
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any()))
            .thenReturn("""{"createdAt": 1, "transfers": []}""".toByteArray())

        assertTrue(sut.mergeOtherPhonesWallet().isSuccess)

        val expected = json.parseToJsonElement("""{"signerIds": {"me": {"id": "02", "at": 9}}}""")
        assertEquals(expected, json.encodeToJsonElement(paykitWalletBackupStore.load()))
        assertTrue(sut.mergeOtherPhonesWallet().isFailure)
        verifyBlocking(vssBackupClient, never()) { putMerged(any(), any(), any(), any()) }
    }

    @Test
    fun `wallet merge keeps this phone's own Paykit records and adds the other phone's one by one`() = test {
        whenever(paykitUsdtContacts.backup()).thenReturn(mapOf("me" to mapOf("shared" to "mine", "here" to "mine")))
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any()))
            .thenReturn("""{"createdAt": 1, "transfers": []}""".toByteArray())
        val stored = """{"usdtContacts": {"me": {"shared": "theirs", "there": "theirs"}, "other": {"a": "b"}}, """ +
            """"receipts": ["theirs"]}"""
        storeWalletCopy("""{"createdAt": 1, "transfers": [], "paykitWallet": $stored}""".toByteArray())

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val expected = """{"usdtContacts": {"me": {"shared": "mine", "here": "mine", "there": "theirs"}, """ +
            """"other": {"a": "b"}}, "receipts": ["theirs"]}"""
        val upload = json.parseToJsonElement(String(data.firstValue)).jsonObject
        assertEquals(json.parseToJsonElement(expected), upload["paykitWallet"])
    }

    @Test
    fun `a wallet backup fails while the Paykit records can't be read`() = test {
        whenever(paykitUsdtContacts.backup()).thenThrow(IllegalStateException("unreadable"))

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)

        verifyBlocking(vssBackupClient, never()) { putObject(eq(BackupCategory.WALLET.name), any()) }
    }

    // Two phones, one wallet: the new one took signing over, then the old one writes the shared backup again.
    @Test
    fun `an old phone's wallet backup keeps the signer id of the phone that signs now`() = test {
        val old = """{"signerIds": {"mine": {"id": "01", "at": 1}}}"""
        val new = """{"signerIds": {"mine": {"id": "02", "at": 2}}}"""
        paykitWalletBackupStore.update { json.decodeFromString(old) }
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any()))
            .thenReturn("""{"createdAt": 1, "transfers": [], "paykitWallet": $old}""".toByteArray())
        storeWalletCopy("""{"createdAt": 1, "transfers": [], "paykitWallet": $new}""".toByteArray())

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val upload = json.parseToJsonElement(String(data.firstValue)).jsonObject
        assertEquals(json.parseToJsonElement(new), upload["paykitWallet"])
    }

    @Test
    fun `a restored Paykit wallet goes into the next wallet backup`() = test {
        val stored = json.decodeFromString<PaykitWalletBackup>("""{"signerIds": {"a": "01"}, "laterPart": 1}""")
        stubWalletBackup(paykitWallet = stored)

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(stored, paykitWalletBackupStore.load())
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        assertEquals(stored, json.decodeFromString<WalletBackupV1>(String(data.firstValue)).paykitWallet)
    }

    /** A phone's own records and its import from 3.2, as a start of the app has them. */
    private inner class Phone(reader: LegacyPaykitReader, wallet: PaykitWalletService) {
        private val keychain = memoryKeychain()
        private val walletBackup = PaykitWalletBackupStore(keychain, json)
        val backups = createSut(
            legacyBackupStore = PaykitLegacyBackupStore(keychain, json),
            walletBackupStore = walletBackup,
            phoneKeychain = keychain,
        )
        val legacyImport = PaykitLegacyImport(
            reader = reader,
            wallet = wallet,
            walletBackup = walletBackup,
            usdtContacts = paykitUsdtContacts,
            sentReceipts = mock(),
            activityRepo = { activityRepo },
            requests = { mock() },
            backupRepo = { backups },
            connectivityRepo = mock { on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED) },
            keychain = keychain,
            json = json,
            clock = mock { on { now() } doReturn Instant.parse("2026-07-20T12:00:00Z") },
        )
    }

    @Test
    fun `what a wallet updated from 3_2 backs up shows its history once on an empty phone and starts nothing`() = test {
        // The server: the wallet backup as 3.2 left it, and what 3.2 kept with Paykit.
        val server = mutableMapOf<String, ByteArray>()
        whenever { vssBackupClient.getObject(any()) }.doSuspendableAnswer {
            val key = it.getArgument<String>(0)
            Result.success(server[key]?.let { value -> VssItem(key = key, value = value, version = 1) })
        }
        whenever { vssBackupClient.putObject(any(), any()) }.doSuspendableAnswer {
            val item = VssItem(key = it.getArgument(0), value = it.getArgument(1), version = 1)
            server[item.key] = item.value
            Result.success(item)
        }
        val ids = """["ended","active"]"""
        val allowances = """{"$RING_IDENTITY":{"endedAllowanceIds":["$RING_CONTACT/ended"],"automaticSpends":[],""" +
            """"groups":[{"id":"g","counterparty":"$RING_CONTACT","allowanceIds":$ids}]}}"""
        server[BackupCategory.WALLET.name] = json.encodeToString(
            WalletBackupV1(
                createdAt = 123,
                transfers = emptyList(),
                paykitSdkBackupState = """{"sdkState":"00ff","consumedPrivatePaymentListVersions":{}}""",
                paykitPaymentState = PaykitPaymentStateBackup(allowances = json.parseToJsonElement(allowances)),
            )
        ).toByteArray()
        val may = "2026-05-22T12:00:00Z" to "2026-06-22T12:00:00Z"
        val june = "2026-06-22T12:00:00Z" to "2026-07-22T12:00:00Z"
        val attempts = listOf(
            legacyAttempt("a1", RING_CONTACT, "plan", may, at = "2026-05-22T13:00:00Z", note = "Coffee plan"),
            legacyAttempt("a2", RING_CONTACT, "beans", at = "2026-06-01T13:00:00Z", note = "Coffee beans"),
            legacyAttempt("a3", RING_CONTACT, "plan", june, at = "2026-06-22T13:00:00Z", note = "Coffee plan"),
        )
        var reads = 0
        val reader = object : LegacyPaykitReader {
            override suspend fun fetchLegacyPaykitState(
                expectedPublicKey: String,
                secretKeyHex: String,
                minimumGeneration: ULong,
            ) = LegacyPaykitBackup(emptyList(), emptyList(), attempts, emptyList()).also { reads++ }

            override fun readLegacyPaykitBackup(sdkStateHex: String, expectedPublicKey: String) =
                error("The homeserver answered")
        }

        // The activity of the phone in use: each payment, one with a note of its own.
        val paid = attempts.map {
            Activity.Lightning(
                LightningActivity.create(
                    id = "payment-${it.attemptId}",
                    txType = PaymentType.SENT,
                    status = PaymentState.SUCCEEDED,
                    value = 1_700uL,
                    invoice = "",
                    timestamp = 1uL,
                )
            )
        }
        val tags = listOf(ActivityTags(WalletScope.default, "payment-a2", listOf("before-the-restore")))
        val activity = MutableStateFlow(ActivityBackupSnapshot(paid, tags, emptyList()))
        whenever { activityRepo.getBackupSnapshot() }.doSuspendableAnswer { Result.success(activity.value) }
        whenever { activityRepo.migrateBackupActivitiesJson(any()) }
            .doSuspendableAnswer { Result.success(it.getArgument<String>(0)) }
        whenever { activityRepo.migrateBackupActivityTagsJson(any()) }
            .doSuspendableAnswer { Result.success(it.getArgument<String>(0)) }
        whenever { activityRepo.restoreFromBackup(any()) }.doSuspendableAnswer {
            val stored = it.getArgument<ActivityBackupV1>(0)
            activity.value = ActivityBackupSnapshot(stored.activities, stored.activityTags, stored.closedChannels)
            Result.success(Unit)
        }

        val openToken = MutableStateFlow(1L)
        val wallet = mock<PaykitWalletService> { on { this.openToken } doReturn openToken }
        whenever { wallet.peers() }.thenReturn(PaykitPeers(emptySet(), emptySet()))
        whenever { wallet.blockedPeers() }.thenReturn(emptySet())
        val contacts = mock<PaykitLegacyImport.ContactList> { on { publicKey } doReturn RING_IDENTITY }
        whenever { contacts.secretKey() }.thenReturn("secret")

        val updated = Phone(reader, wallet)
        assertTrue(updated.legacyImport.run(contacts))
        updated.legacyImport.tellEndedPlans(assertNotNull(updated.legacyImport.endedPlans.value)) {}
        val before = assertNotNull(updated.legacyImport.payments(RING_IDENTITY))
        updated.backups.triggerBackup(BackupCategory.WALLET).getOrThrow()
        updated.backups.triggerBackup(BackupCategory.ACTIVITY).getOrThrow()

        activity.value = ActivityBackupSnapshot(emptyList(), emptyList(), emptyList())
        val restored = Phone(reader, wallet)
        assertEquals(emptySet(), restored.backups.performFullRestoreFromLatestBackup().getOrThrow())
        repeat(2) {
            openToken.value++
            assertTrue(restored.legacyImport.run(contacts))

            val history = assertNotNull(restored.legacyImport.payments(RING_IDENTITY))
            assertEquals(before, history)
            assertEquals(listOf("a1", "a2", "a3"), history.keys.toList())
            assertEquals(listOf("Coffee plan", "Coffee beans", "Coffee plan"), history.values.map { row -> row.note })
            assertTrue(history.values.all { row -> row.kind == LegacyPaykitPayment.Kind.PAID })
            assertEquals(ActivityBackupSnapshot(paid, tags, emptyList()), activity.value)
            assertNull(restored.legacyImport.endedPlans.value, "The user was told on the phone before")
        }
        assertEquals(1, reads, "What 3.2 left is not read again")
        // No subscription or Allowance came back: the wallet was only asked whom it knows.
        val calls = mockingDetails(wallet).invocations.map { it.method.name }.toSet()
        assertEquals(setOf("getOpenToken", "peers", "blockedPeers"), calls)
    }

    @Test
    fun `a changed Paykit wallet asks for a wallet backup`() = test {
        stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred(Unit)) {}
        stubBackupObservers()
        // As PaykitWalletStarter does while the app runs.
        backgroundScope.launch {
            paykitWalletBackupStore.backupStateVersion.filter { it > 0 }.collect { sut.markPaykitRecordsChanged() }
        }
        try {
            sut.startObservingBackups()
            runCurrent()
            clearInvocations(vssBackupClient)

            paykitWalletBackupStore.update { paykitWallet("mine" to "01") }
            advanceTimeBy(61_000)
            runCurrent()

            verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), any()) }

            paykitWalletBackupStore.update { paykitWallet("mine" to "01") }
            advanceTimeBy(61_000)
            runCurrent()

            verifyBlocking(vssBackupClient, times(1)) { putObject(eq(BackupCategory.WALLET.name), any()) }
        } finally {
            sut.stopObservingBackups()
        }
    }

    private fun paykitWallet(vararg signerIds: Pair<String, String>) = json.decodeFromJsonElement<PaykitWalletBackup>(
        buildJsonObject { putJsonObject("signerIds") { signerIds.forEach { (identity, id) -> put(identity, id) } } }
    )

    @Test
    fun `wallet merge replaces the cleared receive address when nothing was raised here`() = test {
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any(), any()) }
            .thenReturn(Result.success(false))
        whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
        val merged = """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 9}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()

        verify(walletRepo).clearReceiveAddress()
        verifyBlocking(walletRepo) { replaceReusableReceiveAddress() }
        verifyBlocking(privatePaykitAddressReservationRepo, never()) { reconcileReservedIndexesWithLdk() }
    }

    /** The real record of given addresses, whose next two new addresses have the indexes 12 and 13. */
    private suspend fun reservationRepo(
        data: MutableStateFlow<PrivatePaykitReservationData> = MutableStateFlow(PrivatePaykitReservationData()),
    ): PrivatePaykitAddressReservationRepo {
        val store = mock<PrivatePaykitReservationStore>()
        whenever(store.data).thenReturn(data)
        whenever { store.update(any()) }.thenAnswer {
            data.update(it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0))
        }
        whenever { lightningRepo.revealReceiveAddresses(any(), any()) }.thenReturn(Result.success(Unit))
        whenever { lightningRepo.newAddressInfoForType(any()) }.thenReturn(
            Result.success(AddressDerivationInfo("address12", 12)),
            Result.success(AddressDerivationInfo("address13", 13)),
        )
        whenever { walletRepo.replaceReusableReceiveAddress() }.thenReturn(Result.success(Unit))
        whenever { coreService.isAddressUsed(any()) }.thenReturn(false)
        whenever { lightningRepo.getAddressBalance(any()) }.thenReturn(Result.success(0u))
        return PrivatePaykitAddressReservationRepo(
            testDispatcher,
            store,
            settingsStore,
            coreService,
            lightningRepo,
            cacheStore,
            keychain,
            backupRepo = { sut },
        )
    }

    @Test
    fun `wallet merge joins the addresses both devices gave their contacts`() = test {
        val (alice, bob) = "pubky" + "y".repeat(52) to "pubky" + "z".repeat(52)
        val reservationData = MutableStateFlow(PrivatePaykitReservationData())
        val reservations = reservationRepo(reservationData)
        reservations.newContactAddress(alice).getOrThrow()
        val theirs = PaykitGivenAddress("nativeSegwit", 30, "address30")
        val request = PaykitGivenAddress("nativeSegwit", 31, "address31")
        val stored = """{"createdAt": 1, "transfers": [], "paykitGivenAddresses": {
            "$alice": [${json.encodeToString(theirs)}, {"laterEntry": 1}],
            "$bob": [${json.encodeToString(request)}]}}""".toByteArray()
        // The client's rules don't know the field, so whatever they return for it is not used.
        val merged = """{"createdAt": 1, "transfers": [], "paykitGivenAddresses": {"$bob": []}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(stored)

        createSut(reservationRepo = reservations).triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()

        val own = PaykitGivenAddress("nativeSegwit", 12, "address12")
        val joined = mapOf(alice to listOf(own, theirs), bob to listOf(request))
        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        assertEquals(joined, json.decodeFromString<WalletBackupV1>(String(data.firstValue)).paykitGivenAddresses)
        assertEquals(joined, reservationData.value.contactAssignmentHistory)
        // Nothing here had reserved up to the other device's addresses yet, so Receive takes a new one past them.
        assertEquals(
            mapOf("nativeSegwit" to 31),
            reservationData.value.restoredReservedReceiveIndexCeilingsByAddressType,
        )
        verifyBlocking(walletRepo) { replaceReusableReceiveAddress() }
    }

    @Test
    fun `wallet merge watches a type the other device gave an address of before the ceilings are saved`() = test {
        val alice = "pubky" + "y".repeat(52)
        val known = mapOf("nativeSegwit" to 9, "legacy" to 4)
        val reservationData = MutableStateFlow(
            PrivatePaykitReservationData(restoredReservedReceiveIndexCeilingsByAddressType = known)
        )
        settingsData.value = SettingsData(addressTypesToMonitor = listOf("nativeSegwit"))
        whenever { settingsStore.update(any()) }.thenAnswer {
            assertEquals(known, reservationData.value.restoredReservedReceiveIndexCeilingsByAddressType)
            settingsData.update(it.getArgument<(SettingsData) -> SettingsData>(0))
        }
        val given = PaykitGivenAddress("taproot", 3, "address3")
        val stored = """{"createdAt": 1, "transfers": [],
            "privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 9, "legacy": 4},
            "paykitGivenAddresses": {"$alice": [${json.encodeToString(given)}]}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(stored)
        storeWalletCopy(stored)

        createSut(reservationRepo = reservationRepo(reservationData))
            .triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()

        // One this device doesn't watch by choice stays off, as nothing new was given there.
        assertEquals(listOf("nativeSegwit", "taproot"), settingsData.value.addressTypesToMonitor)
        assertEquals(
            known + ("taproot" to 3),
            reservationData.value.restoredReservedReceiveIndexCeilingsByAddressType,
        )
        verifyBlocking(lightningRepo) { watchMonitoredTypes() }
    }

    @Test
    fun `wallet merge gives up an address whose list never went out before the upload is made`() = test {
        val (alice, bob) = "pubky" + "y".repeat(52) to "pubky" + "z".repeat(52)
        val reservations = reservationRepo()
        assertEquals("address12", reservations.newContactAddress(bob, isForList = true).getOrThrow())
        assertEquals("address13", reservations.newContactAddress(bob, isForList = true).getOrThrow())
        reservations.confirmUnpaid(listOf("address12", "address13"))
        val theirs = PaykitGivenAddress("nativeSegwit", 12, "address12")
        val stored = """{"createdAt": 1, "transfers": [],
            "paykitGivenAddresses": {"$alice": [${json.encodeToString(theirs)}]}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(stored)
        storeWalletCopy(stored)

        createSut(reservationRepo = reservations).triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        assertEquals(
            mapOf(alice to listOf(theirs), bob to listOf(PaykitGivenAddress("nativeSegwit", 13, "address13"))),
            json.decodeFromString<WalletBackupV1>(String(data.firstValue)).paykitGivenAddresses,
        )
    }

    @Test
    fun `wallet merge doesn't take this device's own reservations for the other device's`() = test {
        val alice = "pubky" + "y".repeat(52)
        val reservationData = MutableStateFlow(
            PrivatePaykitReservationData(reservedReceiveIndexesByAddressType = mapOf("legacy" to setOf(4)))
        )
        val reservations = reservationRepo(reservationData)
        settingsData.value = SettingsData(addressTypesToMonitor = listOf("nativeSegwit"))
        whenever { settingsStore.update(any()) }.thenAnswer {
            settingsData.update(it.getArgument<(SettingsData) -> SettingsData>(0))
        }
        val address = reservations.newContactAddress(alice).getOrThrow()
        // The rules keep the higher index of the two devices for each type.
        val field = "privatePaykitHighestReservedReceiveIndexByAddressType"
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any()))
            .thenReturn("""{"$field": {"nativeSegwit": 12, "legacy": 4}}""".toByteArray())
        storeWalletCopy("""{"$field": {"nativeSegwit": 9}}""".toByteArray())

        createSut(reservationRepo = reservations).triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()

        assertEquals(mapOf("nativeSegwit" to 9), reservations.restoredCeilings())
        assertTrue(reservations.startSending(alice, address, isBackedUp = false))
        assertEquals(listOf("nativeSegwit"), settingsData.value.addressTypesToMonitor)
    }

    @Test
    fun `wallet merge adds given addresses below the known ceiling and leaves Receive alone`() = test {
        val alice = "pubky" + "y".repeat(52)
        val reservationData = MutableStateFlow(
            PrivatePaykitReservationData(
                restoredReservedReceiveIndexCeilingsByAddressType = mapOf("nativeSegwit" to 30),
            )
        )
        val given = PaykitGivenAddress("nativeSegwit", 30, "address30")
        val stored = """{"createdAt": 1, "transfers": [],
            "paykitGivenAddresses": {"$alice": [${json.encodeToString(given)}]}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(stored)
        storeWalletCopy(stored)

        createSut(reservationRepo = reservationRepo(reservationData))
            .triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()

        assertEquals(mapOf(alice to listOf(given)), reservationData.value.contactAssignmentHistory)
        verify(walletRepo, never()).clearReceiveAddress()
        verifyBlocking(walletRepo, never()) { replaceReusableReceiveAddress() }
    }

    @Test
    fun `wallet merge retires the shown receive address the other device reserved below this device's own`() = test {
        val reservations = reservationRepo()
        // Receive shows index 12 here, then a contact takes index 13.
        assertEquals("address12", reservations.nextReusableReceiveAddress().getOrThrow())
        val contact = "pubky" + "z".repeat(52)
        assertEquals("address13", reservations.newContactAddress(contact).getOrThrow())
        assertFalse(reservations.isUnavailableForReusableReceive("address12"))
        // The other device gave index 12 to a contact of its own; the rules keep the higher ceiling of the two.
        val merged = """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 13}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(
            """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 12}}""".toByteArray()
        )

        createSut(reservationRepo = reservations).triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()

        assertTrue(
            reservations.isUnavailableForReusableReceive("address12"),
            "Receive still offers index 12, which the other device reserved for a contact",
        )
        verify(walletRepo).clearReceiveAddress()
        verifyBlocking(walletRepo) { replaceReusableReceiveAddress() }
    }

    @Test
    fun `a wallet merge that fails to save the ceilings takes no new receive address`() = test {
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any(), any()) }
            .thenReturn(Result.failure(IllegalStateException("store unavailable")))
        val merged = """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 9}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        runCurrent()

        verify(walletRepo).clearReceiveAddress()
        verifyBlocking(walletRepo, never()) { replaceReusableReceiveAddress() }
    }

    @Test
    fun `a wipe cancels the receive address replacement a wallet merge started`() = test {
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any(), any()) }
            .thenReturn(Result.success(true))
        var cancelled = false
        whenever(walletRepo.replaceReusableReceiveAddress()).doSuspendableAnswer {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        val merged = """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 9}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()
        verifyBlocking(walletRepo) { replaceReusableReceiveAddress() }
        sut.setWiping(true)
        runCurrent()

        assertTrue(cancelled)
        // The shown address went with the cached one, so a refresh after the cancel takes a new address.
        verify(walletRepo).clearReceiveAddress()
    }

    @Test
    fun `a wallet merge that a restore or a wipe overtakes changes neither Receive nor the watched types`() = test {
        stubWalletBackup()
        val overtakes = listOf<suspend TestScope.() -> Unit>(
            { launch { sut.performFullRestoreFromLatestBackup() } },
            { sut.setWiping(true) },
            { sut.setRestorePending(true) },
        )
        for (overtake in overtakes) {
            val merging = stubWalletMerge()
            val backup = async { sut.triggerBackup(BackupCategory.WALLET) }
            runCurrent()
            assertFalse(backup.isCompleted)

            overtake()
            runCurrent()
            merging.complete(Unit)
            backup.await()
            runCurrent()

            verifyBlocking(walletRepo, never()) { replaceReusableReceiveAddress() }
            verifyBlocking(lightningRepo, never()) { watchMonitoredTypes() }
            sut.setWiping(false)
            sut.setRestorePending(false)
        }
    }

    @Test
    fun `a restore announced while Receive gets its new address leaves the watched types to it`() = test {
        stubWalletMerge().complete(Unit)
        whenever(walletRepo.replaceReusableReceiveAddress()).doSuspendableAnswer {
            sut.setRestorePending(true)
            Result.success(Unit)
        }

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()

        verifyBlocking(walletRepo) { replaceReusableReceiveAddress() }
        verifyBlocking(lightningRepo, never()) { watchMonitoredTypes() }
    }

    @Test
    fun `a reset and a restore wait for the end of the change of watched types a wallet merge started`() = test {
        stubWalletBackup()
        val ends = listOf<suspend () -> Unit>(
            { sut.reset() },
            { sut.performFullRestoreFromLatestBackup() },
        )
        for (end in ends) {
            stubWalletMerge().complete(Unit)
            whenever(walletRepo.replaceReusableReceiveAddress()).thenReturn(Result.success(Unit))
            val changed = CompletableDeferred<Unit>()
            // The node's own part of the change can't be cancelled.
            var changes = 0
            whenever(lightningRepo.watchMonitoredTypes()).doSuspendableAnswer {
                if (changes++ == 0) withContext(NonCancellable) { changed.await() }
                Result.success(Unit)
            }
            // The second merge cancels what the first one started.
            repeat(2) {
                sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
                runCurrent()
            }

            val ending = async { end() }
            runCurrent()
            assertFalse(ending.isCompleted)
            verifyBlocking(privatePaykitAddressReservationRepo, never()) { preparePublicAddressRestore() }

            changed.complete(Unit)
            ending.await()
        }
        verifyBlocking(privatePaykitAddressReservationRepo) { preparePublicAddressRestore() }
    }

    @Test
    fun `a merged type the running node didn't take before the app's screen closed is watched when it opens`() = test {
        stubWalletMerge().complete(Unit)
        whenever(walletRepo.replaceReusableReceiveAddress()).thenReturn(Result.success(Unit))
        whenever(lightningRepo.watchMonitoredTypes()).doSuspendableAnswer { awaitCancellation() }
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()
        sut.stopObservingBackups()
        runCurrent()
        // Nothing is left to raise when the stored copy is read again.
        storeWalletCopy("{}".toByteArray())
        clearInvocations(lightningRepo)

        try {
            sut.startObservingBackups()
            runCurrent()

            verifyBlocking(lightningRepo) { watchMonitoredTypes() }
        } finally {
            sut.stopObservingBackups()
        }
    }

    /** Another device's copy raises a ceiling here, saved once the returned deferred completes. */
    private fun stubWalletMerge(): CompletableDeferred<Unit> {
        val merging = CompletableDeferred<Unit>()
        whenever { privatePaykitAddressReservationRepo.mergeBackup(any(), any(), any()) }.doSuspendableAnswer {
            merging.await()
            Result.success(true)
        }
        val merged = """{"privatePaykitHighestReservedReceiveIndexByAddressType": {"nativeSegwit": 9}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)
        return merging
    }

    @Test
    fun `wallet merge leaves out the other device's running spark exit and adds its other transfers`() = test {
        val transfer = TransferEntity(id = "theirs", type = TransferType.TO_SPENDING, amountSats = 1000, createdAt = 1)
        val running = TransferEntity(id = "exit", type = TransferType.SPARK_EXIT, amountSats = 2000, createdAt = 1)
        val ended = running.copy(id = "ended-exit", isSettled = true, settledAt = 2)
        val merged = walletCopy(transfers = listOf(transfer, running, ended))
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verifyBlocking(transferDao) { upsert(listOf(transfer, ended)) }
    }

    @Test
    fun `wallet merge skips the stored entries this build can't read and merges the rest`() = test {
        val identity = "pubky" + "z".repeat(52)
        val theirs = TransferEntity(
            id = "theirs",
            type = TransferType.TO_SPENDING,
            amountSats = 1000,
            createdAt = 1,
        )
        // A newer build's transfer layout sits next to an entry this build reads.
        val merged = """{"transfers": [{"id": "newer", "type": "SOMETHING_NEW"}, ${json.encodeToString(theirs)}],
            "paykitPaymentState": {"allowances": {"$identity": {"ledgerRevisionFloor": 3}}}}""".toByteArray()
        whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenReturn(merged)
        storeWalletCopy(merged)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        verifyBlocking(transferDao) { upsert(listOf(theirs)) }
        // The upload keeps what it can't read too.
        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val expected = json.parseToJsonElement(String(merged)).jsonObject
        val upload = json.parseToJsonElement(String(data.firstValue)).jsonObject
        assertEquals(expected["transfers"], upload["transfers"])
        assertEquals(
            expected.getValue("paykitPaymentState").jsonObject["allowances"],
            upload.getValue("paykitPaymentState").jsonObject["allowances"],
        )
    }

    @Test
    fun `wallet backup fails without writing when this device's side of a merge can't be read`() = test {
        whenever { watchOnlyAccountStore.backupSnapshot() }.thenThrow(SerializationException("unreadable state"))
        storeWalletCopy(walletCopy(transfers = emptyList()))

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)

        verifyBlocking(vssBackupClient, never()) { putObject(eq(BackupCategory.WALLET.name), any()) }
        verify(vssBackupClient, never()).mergeJson(any(), any(), any())
    }

    @Test
    fun `wallet backup neither merges nor writes while a wallet restore is incomplete`() = test {
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        storeWalletCopy(walletCopy(transfers = emptyList()))

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)

        verifyBlocking(vssBackupClient, never()) { putObject(eq(BackupCategory.WALLET.name), any()) }
        verify(vssBackupClient, never()).mergeJson(any(), any(), any())
        verifyBlocking(transferDao, never()) { upsert(any<List<TransferEntity>>()) }
    }

    @Test
    fun `a restore through the retained wallet copy holds it as seen`() = test {
        stubWalletBackup()
        val stored = requireNotNull(vssBackupClient.getObject(BackupCategory.WALLET.name).getOrThrow()).value
        val keychainValues = mutableMapOf<String, String>()
        whenever(keychain.exists(any())).thenAnswer { it.getArgument<String>(0) in keychainValues }
        whenever(keychain.loadString(any())).thenAnswer { keychainValues[it.getArgument<String>(0)] }
        whenever { keychain.upsertString(any(), any()) }.thenAnswer {
            keychainValues[it.getArgument(0)] = it.getArgument(1)
            Unit
        }
        whenever { keychain.delete(any()) }.thenAnswer {
            keychainValues.remove(it.getArgument<String>(0))
            Unit
        }
        whenever { cacheStore.updateBackupStatus(any(), any()) }.doSuspendableAnswer {
            val category = it.getArgument<BackupCategory>(0)
            val transform = it.getArgument<(BackupItemStatus) -> BackupItemStatus>(1)
            cacheData.update { data ->
                val status = transform(data.backupStatuses[category] ?: BackupItemStatus())
                data.copy(backupStatuses = data.backupStatuses + (category to status))
            }
        }

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        verify(vssBackupClient).markSeen(eq(BackupCategory.WALLET.name), argThat { contentEquals(stored) })
        assertEquals(
            MergedCopy.of(stored, 0).digest,
            cacheData.value.backupStatuses[BackupCategory.WALLET]?.mergedDigest,
        )
    }

    @Test
    fun `wallet backup captures again when a reservation changes during the snapshot`() = test {
        val version = MutableStateFlow(0L)
        whenever(privatePaykitAddressReservationRepo.backupStateVersion).thenReturn(version)
        var captures = 0
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            captures++
            if (captures == 1) version.update { current -> current + 1 }
            it.getArgument<suspend () -> Unit>(1)()
            null
        }

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        assertEquals(2, captures)
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), any()) }
    }

    @Test
    fun `the wallet backup holds which contact got which address and a restore hands them back`() = test {
        val given = mapOf("contact" to listOf(PaykitGivenAddress("nativeSegwit", 41, "bcrt1q41")))
        whenever(privatePaykitAddressReservationRepo.givenAddressesSnapshot()).thenReturn(given)

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val backup = json.decodeFromString<WalletBackupV1>(data.firstValue.decodeToString())
        assertEquals(given, backup.paykitGivenAddresses)

        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name))
            .thenReturn(Result.success(VssItem(BackupCategory.WALLET.name, data.firstValue, 1)))
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        verifyBlocking(privatePaykitAddressReservationRepo) { restoreBackup(null, emptySet(), given) }
    }

    @Test
    fun `an address is backed up before it goes out`() = test {
        stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred(Unit)) {}

        assertTrue(sut.backUpWalletBeforeSending())

        assertEquals(0, currentTime)
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), any()) }
    }

    @Test
    fun `an address goes out without the backup server and its backup stays due`() = test {
        val uploads: List<suspend () -> Result<VssItem>> = listOf(
            { Result.failure(VssException.NetworkException("offline")) },
            { awaitCancellation() },
        )
        for (upload in uploads) {
            val statuses = MutableStateFlow(emptyMap<BackupCategory, BackupItemStatus>())
            stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
            whenever(vssBackupClient.putObject(eq(BackupCategory.WALLET.name), any())).doSuspendableAnswer { upload() }
            val repo = createSut()
            val started = currentTime

            assertFalse(repo.backUpWalletBeforeSending())

            assertTrue(currentTime - started <= 3_000)
            assertTrue(statuses.value.getValue(BackupCategory.WALLET).isRequired)
            repo.reset()
        }
    }

    @Test
    fun `an address whose backup was started before waits only for that one`() = test {
        stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred(Unit)) {}
        val stored = Result.success(VssItem(BackupCategory.WALLET.name, byteArrayOf(), 1))
        var attempts = 0
        whenever(vssBackupClient.putObject(eq(BackupCategory.WALLET.name), any())).doSuspendableAnswer {
            attempts++
            delay(2.seconds)
            stored
        }
        val started = sut.startWalletBackup()
        advanceTimeBy(500)

        // Still running: the rest of it is waited for.
        assertTrue(sut.backUpWalletBeforeSending(started))
        assertEquals(2_000, currentTime)
        // Done: nothing is.
        assertTrue(sut.backUpWalletBeforeSending(started))
        assertEquals(2_000, currentTime)
        assertEquals(1, attempts)
    }

    @Test
    fun `an address whose backup failed before is backed up again as it goes out, for no longer than a new one`() =
        test {
            stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred(Unit)) {}
            val stored = Result.success(VssItem(BackupCategory.WALLET.name, byteArrayOf(), 1))
            val offline = Result.failure<VssItem>(VssException.NetworkException("offline"))
            whenever(vssBackupClient.putObject(eq(BackupCategory.WALLET.name), any()))
                .thenReturn(offline, stored)
            assertTrue(sut.backUpWalletBeforeSending(sut.startWalletBackup()))
            verifyBlocking(vssBackupClient, times(2)) { putObject(eq(BackupCategory.WALLET.name), any()) }

            whenever(vssBackupClient.putObject(eq(BackupCategory.WALLET.name), any())).doSuspendableAnswer {
                delay(2.seconds)
                offline
            }
            val sent = currentTime
            assertFalse(sut.backUpWalletBeforeSending(sut.startWalletBackup()))
            assertEquals(3_000, currentTime - sent)
            sut.reset()
        }

    @Test
    fun `wallet backup waits while a request payment's guard has no matching Paykit v0 1 proof`() = test {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/active-onchain-attempt-golden.json")).readBytes()
        val state = requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
        // The fixture's later candidate needs its fee rate to install; the proof check does not read it.
        val wire = requireNotNull(state.activeOnchainAttempt).let { attempt ->
            attempt.copy(candidateFeeRates = attempt.candidateTxids.drop(1).associateWith { "3" })
        }
        val attempt = wire.restored(wire.wallet.network, wire.wallet.binding, WalletScope.default, 0)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(1)()
            attempt
        }
        whenever(paykitLegacyBackupStore.load()).thenReturn(
            PaykitLegacyBackup(paymentState = state.copy(activeOnchainAttempt = null, pendingProofs = emptyList())),
        )

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        verifyBlocking(vssBackupClient, never()) { putObject(eq(BackupCategory.WALLET.name), any()) }

        whenever(paykitLegacyBackupStore.load()).thenReturn(
            PaykitLegacyBackup(paymentState = state.copy(activeOnchainAttempt = null)),
        )

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), any()) }
    }

    @Test
    fun `restored accepted Blocktank funding finishes through the ordinary follow-up`() = test {
        val state = goldenPaymentState()
        val originalWire = requireNotNull(state.activeOnchainAttempt)
        val original = originalWire.restored("regtest", originalWire.wallet.binding, WalletScope.default, 0)
        val funding = original.copy(
            requestId = null,
            payerIdentity = null,
            orderId = "original-order",
            amountSats = 1_000uL,
            isTransfer = true,
            evidence = OnchainSendEvidence.Accepted,
            candidateFeeRates = mapOf(requireNotNull(original.txid) to 4uL),
            transferContext = OnchainTransferContext(2_000uL, 3_000uL, 900uL, 1_000uL),
            backupFollowup = requireNotNull(original.backupFollowup).copy(contact = null),
        )
        val wire = ActiveOnchainAttemptBackup.from(funding, "regtest", originalWire.wallet.binding)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(originalWire.wallet.binding)
        whenever(onchainSendAttemptStore.current()).thenReturn(funding)
        stubWalletBackup(paykitPaymentState = state.copy(pendingProofs = emptyList(), activeOnchainAttempt = wire))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        val ordered = inOrder(
            onchainSendAttemptStore,
            transferDao,
            privatePaykitAddressReservationRepo,
            lightningRepo,
        )
        ordered.verify(onchainSendAttemptStore).restoreActive(
            wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        )
        ordered.verify(transferDao).upsert(any<List<TransferEntity>>())
        ordered.verify(privatePaykitAddressReservationRepo).restoreBackup(anyOrNull(), any(), any())
        ordered.verify(lightningRepo).completeAcceptedOrdinaryFollowup(requireNotNull(funding.txid))

        whenever(onchainSendAttemptStore.current()).thenReturn(funding.copy(evidence = OnchainSendEvidence.Unknown))
        stubWalletBackup(
            paykitPaymentState = state.copy(
                pendingProofs = emptyList(),
                activeOnchainAttempt = wire.copy(status = "unknown"),
            )
        )
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        verify(lightningRepo, times(1)).completeAcceptedOrdinaryFollowup(any())
    }

    @Test
    fun `restored accepted ordinary payment resumes after original context without another node event`() = test {
        val state = goldenPaymentState()
        val originalWire = requireNotNull(state.activeOnchainAttempt)
        val original = originalWire.restored("regtest", originalWire.wallet.binding, WalletScope.default, 0)
        val ordinary = original.copy(
            requestId = null,
            payerIdentity = null,
            orderId = null,
            isTransfer = false,
            evidence = OnchainSendEvidence.Accepted,
            candidateFeeRates = mapOf(requireNotNull(original.txid) to 4uL),
        )
        val wire = ActiveOnchainAttemptBackup.from(ordinary, "regtest", originalWire.wallet.binding)
        whenever(onchainSendAttemptStore.current()).thenReturn(ordinary)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(originalWire.wallet.binding)
        stubWalletBackup(paykitPaymentState = state.copy(pendingProofs = emptyList(), activeOnchainAttempt = wire))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        val ordered = inOrder(onchainSendAttemptStore, privatePaykitAddressReservationRepo, lightningRepo)
        ordered.verify(onchainSendAttemptStore)
            .restoreActive(wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0))
        ordered.verify(privatePaykitAddressReservationRepo).restoreBackup(anyOrNull(), any(), any())
        ordered.verify(lightningRepo).completeAcceptedOrdinaryFollowup(requireNotNull(ordinary.txid))

        whenever(onchainSendAttemptStore.current()).thenReturn(ordinary.copy(evidence = OnchainSendEvidence.Unknown))
        stubWalletBackup(
            paykitPaymentState = state.copy(
                pendingProofs = emptyList(),
                activeOnchainAttempt = wire.copy(status = "unknown"),
            )
        )
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        verify(lightningRepo, times(1)).completeAcceptedOrdinaryFollowup(any())
    }

    @Test
    fun `older unresolved backup resumes accepted merged ordinary guard`() = test {
        val state = goldenPaymentState()
        val originalWire = requireNotNull(state.activeOnchainAttempt)
        val wire = originalWire.copy(requestId = null, payerIdentity = null)
        val downloaded = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        val merged = downloaded.copy(
            evidence = OnchainSendEvidence.Accepted,
            candidateFeeRates = mapOf(requireNotNull(downloaded.txid) to 4uL),
        )
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(onchainSendAttemptStore.current()).thenReturn(merged)
        stubWalletBackup(paykitPaymentState = state.copy(pendingProofs = emptyList(), activeOnchainAttempt = wire))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        val ordered = inOrder(onchainSendAttemptStore, privatePaykitAddressReservationRepo, lightningRepo)
        ordered.verify(onchainSendAttemptStore).restoreActive(downloaded)
        ordered.verify(privatePaykitAddressReservationRepo).restoreBackup(anyOrNull(), any(), any())
        ordered.verify(lightningRepo).completeAcceptedOrdinaryFollowup(requireNotNull(merged.txid))
    }

    @Test
    fun `wallet backup exports and restores the shared active guard`() = test {
        val state = goldenPaymentState()
        val wire = requireNotNull(state.activeOnchainAttempt)
        val attempt = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        whenever(onchainSendAttemptStore.backupSnapshot(0)).thenReturn(attempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(paykitLegacyBackupStore.load())
            .thenReturn(PaykitLegacyBackup(paymentState = state.copy(activeOnchainAttempt = null)))
        val data = argumentCaptor<ByteArray>()

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isSuccess)

        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val exported = json.decodeFromString<WalletBackupV1>(data.firstValue.decodeToString())
        assertEquals(wire, exported.paykitPaymentState?.activeOnchainAttempt)
        stubWalletBackup(paykitPaymentState = state)
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        val ordered = inOrder(onchainSendAttemptStore, paykitLegacyBackupStore)
        ordered.verify(onchainSendAttemptStore).restoreActive(attempt)
        ordered.verify(paykitLegacyBackupStore)
            .save(PaykitLegacyBackup(paymentState = state.copy(activeOnchainAttempt = null)))
    }

    @Test
    fun `a started on-chain proof goes up only with its send`() = test {
        val state = goldenPaymentState()
        val wire = requireNotNull(state.activeOnchainAttempt)
        val started = state.pendingProofs.single().jsonObject
        fun proof(id: String, vararg fields: Pair<String, JsonElement>): JsonObject {
            val request = started.getValue("requestId").jsonObject + ("paymentRequestId" to JsonPrimitive(id))
            return JsonObject(started + fields + ("requestId" to JsonObject(request)))
        }
        val others = listOf(
            proof("lightning", "kind" to JsonPrimitive("bitcoin-bolt11-preimage")),
            proof("accepted", "onchainAcceptanceVerified" to JsonPrimitive(true)),
            proof("hardware", "onchainWalletId" to JsonPrimitive("trezor")),
            // 3.2 settles it from Spark's own payments.
            proof("spark", "sparkWithdrawal" to JsonPrimitive(true)),
            proof("unstarted", "paymentStarted" to JsonPrimitive(false)),
        )
        whenever(paykitLegacyBackupStore.load()).thenReturn(
            PaykitLegacyBackup(
                paymentState = state.copy(activeOnchainAttempt = null, pendingProofs = others + started),
            ),
        )
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        val send = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        val uploads = listOf(
            send to others + started,
            // The send was released, or another one took its place.
            null to others,
            send.copy(requestId = null, payerIdentity = null) to others,
        )

        for ((active, _) in uploads) {
            whenever(onchainSendAttemptStore.backupSnapshot(0)).thenReturn(active)
            sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        }

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient, times(3)) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val proofs = data.allValues.map {
            json.decodeFromString<WalletBackupV1>(it.decodeToString()).paykitPaymentState?.pendingProofs
        }
        assertEquals(uploads.map { it.second }, proofs)
        // The phone's own store keeps the proof.
        verifyBlocking(paykitLegacyBackupStore, never()) { save(any()) }
    }

    @Test
    fun `a proof settled during the first wallet backup stays settled`() = test {
        val state = goldenPaymentState()
        val wire = requireNotNull(state.activeOnchainAttempt).copy(status = "accepted")
        val accepted = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        val proofsKey = Keychain.Key.PAYKIT_PENDING_PAYMENT_PROOFS.name
        val local = JsonObject(state.pendingProofs.single().jsonObject + ("kind" to JsonPrimitive("Onchain")))
        val saved = mutableMapOf(proofsKey to JsonObject(mapOf("proofs" to JsonArray(listOf(local)))).toString())
        val legacyStore = PaykitLegacyBackupStore(keychain, json)
        var isSettling = false
        whenever(keychain.loadString(any())).thenAnswer { call ->
            val read = saved[call.getArgument(0)]
            // The send finishes right after the upload has read the proof as started.
            if (call.getArgument<String>(0) == proofsKey && !isSettling) {
                isSettling = true
                launch(start = CoroutineStart.UNDISPATCHED) { legacyStore.settleProof(accepted) }
            }
            read
        }
        whenever { keychain.upsertString(any(), any()) }.doSuspendableAnswer {
            saved[it.getArgument(0)] = it.getArgument(1)
        }
        stubWalletBackup(paykitPaymentState = state)

        createSut(legacyBackupStore = legacyStore).triggerBackup(BackupCategory.WALLET).getOrThrow()
        runCurrent()

        assertTrue(isSettling)
        val kept = legacyStore.load()?.paymentState?.pendingProofs?.single()?.jsonObject
        assertEquals(JsonPrimitive(true), kept?.get("onchainAcceptanceVerified"))
        assertEquals(JsonPrimitive(accepted.txid), kept?.get("proofData"))
    }

    @Test
    fun `a send that finishes while the wallet is backed up goes up as paid`() = test {
        val (own, paid) = proofsOfOneRequest()
        var kept = own
        whenever(paykitLegacyBackupStore.load()).thenAnswer { kept }
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            // The upload has begun when the send finishes, and only then reads the send.
            kept = own.copy(paymentState = PaykitPaymentStateBackup(pendingProofs = listOf(paid)))
            it.getArgument<suspend () -> Unit>(1)()
            null
        }

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        assertEquals(listOf<JsonElement>(paid), uploadedWallet().paykitPaymentState?.pendingProofs)
    }

    @Test
    fun `a request send that finishes during a restore stays paid`() = test {
        val state = goldenPaymentState()
        val wire = requireNotNull(state.activeOnchainAttempt).copy(status = "accepted")
        val accepted = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        stubWalletBackup(paykitPaymentState = state.copy(activeOnchainAttempt = wire))
        // A running node can finish the send before the restore has kept its proof, or before the restore runs again.
        for (isSecondRun in listOf(false, true)) {
            val sendKeychain = keychainWith(mutableMapOf())
            val legacyStore = PaykitLegacyBackupStore(sendKeychain, json)
            val store = OnchainSendAttemptStore(testDispatcher, sendKeychain, mock(), clock, legacyStore)
            whenever { onchainSendAttemptStore.restoreActive(any()) }.doSuspendableAnswer {
                store.restoreActive(it.getArgument(0))
                if (!isSecondRun) store.markLocalFollowupComplete(accepted.attemptId, 0)
            }
            whenever { onchainSendAttemptStore.current() }.doSuspendableAnswer { store.current() }
            val restoring = createSut(legacyBackupStore = legacyStore)
            if (isSecondRun) {
                var isNodeReady = false
                whenever { privatePaykitAddressReservationRepo.reconcileReservedIndexesWithLdk() }
                    .doSuspendableAnswer {
                        if (!isNodeReady) throw BackupRepoTestError("The node isn't ready").also { isNodeReady = true }
                    }
                assertTrue(restoring.performFullRestoreFromLatestBackup().isFailure)
                store.markLocalFollowupComplete(accepted.attemptId, 0)
            }

            restoring.performFullRestoreFromLatestBackup().getOrThrow()

            assertNull(store.backupSnapshot(0))
            val kept = legacyStore.load()?.paymentState?.pendingProofs?.single()?.jsonObject
            assertEquals(JsonPrimitive(true), kept?.get("onchainAcceptanceVerified"), "second run: $isSecondRun")
            assertEquals(JsonPrimitive(accepted.txid), kept?.get("proofData"))
        }
    }

    private fun keychainWith(saved: MutableMap<String, String>): Keychain {
        val stored = mock<Keychain>()
        whenever(stored.loadString(any())).thenAnswer { saved[it.getArgument(0)] }
        whenever(stored.loadString(any(), any())).thenAnswer { saved[it.getArgument(0)] }
        whenever { stored.upsertString(any(), any()) }.doSuspendableAnswer {
            saved[it.getArgument(0)] = it.getArgument(1)
        }
        whenever { stored.upsertString(any(), any(), any()) }.doSuspendableAnswer {
            saved[it.getArgument(0)] = it.getArgument(1)
        }
        return stored
    }

    @Test
    fun `wallet backup defers the entire never prepared request payment snapshot`() = test {
        val state = goldenPaymentState()
        val wire = requireNotNull(state.activeOnchainAttempt)
        val attempt = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0).asUnsigned()
        whenever(onchainSendAttemptStore.backupSnapshot(0)).thenReturn(attempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(paykitLegacyBackupStore.load()).thenReturn(unsignedLegacyBackup(state))

        val result = sut.triggerBackup(BackupCategory.WALLET)

        assertEquals("Waiting for signed receipt before wallet backup", result.exceptionOrNull()?.message)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `wallet backup defers unsigned ordinary and transfer snapshots`() = test {
        val state = goldenPaymentState()
        val wire = requireNotNull(state.activeOnchainAttempt)
        val unsigned = wire.restored("regtest", wire.wallet.binding, WalletScope.default, 0).asUnsigned()
            .copy(requestId = null, preparationPending = false)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(paykitLegacyBackupStore.load()).thenReturn(unsignedLegacyBackup(state))

        for (transfer in listOf(false, true)) {
            whenever(onchainSendAttemptStore.backupSnapshot(0)).thenReturn(unsigned.copy(isTransfer = transfer))
            val result = sut.triggerBackup(BackupCategory.WALLET)
            assertEquals("Waiting for signed receipt before wallet backup", result.exceptionOrNull()?.message)
        }
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `invalid restored recipient cannot install a blocking wallet guard`() = test {
        val state = goldenPaymentState()
        val wire = requireNotNull(state.activeOnchainAttempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(coreService.validateBitcoinAddress(wire.address))
            .thenThrow(IllegalArgumentException("invalid address"))
        stubWalletBackup(paykitPaymentState = state)

        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)

        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitLegacyBackupStore, never()).save(any())
    }

    @Test
    fun `wrong network restored recipient cannot install a blocking wallet guard`() = test {
        val state = goldenPaymentState()
        val wire = requireNotNull(state.activeOnchainAttempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        whenever(coreService.validateBitcoinAddress(wire.address)).thenReturn(
            com.synonym.bitkitcore.ValidationResult(
                wire.address,
                com.synonym.bitkitcore.NetworkType.BITCOIN,
                com.synonym.bitkitcore.AddressType.P2WPKH,
            )
        )
        stubWalletBackup(paykitPaymentState = state)

        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)

        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(paykitLegacyBackupStore, never()).save(any())
    }

    @Test
    fun `full restore should fail when private Paykit reservations fail to restore`() = test {
        stubWalletBackup()
        whenever { privatePaykitAddressReservationRepo.restoreBackup(anyOrNull(), any(), any()) }
            .thenReturn(Result.failure(BackupRepoTestError("restore failed")))

        val result = sut.performFullRestoreFromLatestBackup()

        assertTrue(result.isFailure)
        verify(paykitLegacyBackupStore, never()).save(any())
        verify(settingsStore, never()).update(any())
    }

    @Test
    fun `restart after legacy migration restores only pending USDT state`() = test {
        whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(false)

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        verify(keychain).delete(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)
        verify(paykitLegacyBackupStore, never()).save(any())
        verify(privatePaykitAddressReservationRepo, never()).restoreBackup(anyOrNull(), any(), any())
        verify(vssBackupClient, never()).getObject(BackupCategory.METADATA.name)
        verify(vssBackupClient, never()).getObject(BackupCategory.SETTINGS.name)
        verify(keychain, never()).upsertString(eq(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name), any())
    }

    @Test
    fun `failed journal import retains legacy recovery and blocks replacement across restart`() = test {
        val key = Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name
        var retained: String? = null
        whenever(keychain.exists(key)).thenAnswer { retained != null }
        whenever(keychain.loadString(key)).thenAnswer { retained }
        whenever(keychain.upsertString(eq(key), any())).thenAnswer {
            retained = it.getArgument(1)
            Unit
        }
        whenever(keychain.delete(key)).thenAnswer {
            retained = null
            Unit
        }
        stubWalletBackup(usdtWallet = "legacy-signed-operation")
        whenever(vssBackupClient.listKeys()).thenReturn(Result.failure(BackupRepoTestError("offline")))

        assertTrue(sut.restoreUsdtRecoveryAfterLegacyMigration().isFailure)
        assertEquals(
            "legacy-signed-operation",
            json.decodeFromString<WalletBackupV1>(requireNotNull(retained)).usdtWallet,
        )
        assertTrue(sut.persistWalletBackup().isFailure)
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
        verify(usdtRepo, never()).restoreBackup(any())

        sut = createSut()
        assertTrue(sut.hasPendingWalletRestore())
        assertTrue(sut.persistWalletBackup().isFailure)
        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name))
            .thenReturn(Result.failure(BackupRepoTestError("remote wallet changed")))
        whenever(vssBackupClient.listKeys()).thenReturn(Result.success(emptyList()))
        whenever(usdtRepo.restoreBackup("legacy-signed-operation")).thenReturn(Result.success(Unit))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertNull(retained)
        verify(usdtRepo).restoreBackup("legacy-signed-operation")
        verify(vssBackupClient, times(1)).getObject(BackupCategory.WALLET.name)
        verify(paykitLegacyBackupStore, never()).save(any())
        verify(onchainSendAttemptStore, never()).restoreActive(any())
        verify(vssBackupClient, never()).getObject(BackupCategory.METADATA.name)
        verify(keychain, never()).upsertString(eq(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name), any())
    }

    @Test
    fun `wallet backup rejects reservations that change on every capture`() = test {
        val version = MutableStateFlow(0L)
        whenever(privatePaykitAddressReservationRepo.backupStateVersion).thenReturn(version)
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            version.update { current -> current + 1 }
            it.getArgument<suspend () -> Unit>(1)()
            null
        }

        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)

        verify(privatePaykitAddressReservationRepo, times(3)).backupSnapshot()
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `wallet backup checks reservation changes through the last capture`() = test {
        val version = MutableStateFlow(0L)
        whenever(privatePaykitAddressReservationRepo.backupStateVersion).thenReturn(version)
        whenever(usdtRepo.backupSnapshot()).thenAnswer {
            version.update { current -> current + 1 }
            null
        }

        val result = sut.triggerBackup(BackupCategory.WALLET)

        assertIs<WalletBackupSnapshotChanged>(result.exceptionOrNull())
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
    }

    @Test
    fun `automatic backup retries exhausted contention after state becomes quiet`() = test {
        val statuses = MutableStateFlow(mapOf(BackupCategory.WALLET to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        val version = MutableStateFlow(0L)
        whenever(privatePaykitAddressReservationRepo.backupStateVersion).thenReturn(version)
        var collisions = 3
        whenever(onchainSendAttemptStore.backupSnapshot(eq(0), any())).doSuspendableAnswer {
            if (collisions-- > 0) version.update { current -> current + 1 }
            it.getArgument<suspend () -> Unit>(1)()
            null
        }
        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())
            assertTrue(statuses.value.getValue(BackupCategory.WALLET).isRequired)

            advanceTimeBy(5_000)
            runCurrent()

            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
            assertFalse(statuses.value.getValue(BackupCategory.WALLET).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `automatic backup reschedules snapshot contention without a new required revision`() = test {
        val statuses = MutableStateFlow(mapOf(BackupCategory.WALLET to BackupItemStatus(required = 1_000)))
        stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()
        whenever { privatePaykitAddressReservationRepo.backupSnapshot() }
            .thenReturn(Result.failure(WalletBackupSnapshotChanged()))
            .thenReturn(Result.failure(WalletBackupSnapshotChanged()))
            .thenReturn(Result.failure(WalletBackupSnapshotChanged()))
            .thenReturn(Result.success(null))
        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            verify(privatePaykitAddressReservationRepo, times(3)).backupSnapshot()
            assertEquals(1_000, statuses.value.getValue(BackupCategory.WALLET).required)
            verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

            advanceTimeBy(5_000)
            runCurrent()

            verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), any())
            assertFalse(statuses.value.getValue(BackupCategory.WALLET).isRequired)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `failing wallet backup still warns once it stays pending past the failure window`() = test {
        val startedAt = currentTime
        whenever(clock.now()).thenAnswer { Instant.fromEpochMilliseconds(3_000 + currentTime - startedAt) }
        whenever { vssBackupClient.putObject(eq(BackupCategory.WALLET.name), any()) }
            .thenReturn(Result.failure(VssException.NetworkException("offline")))
        whenever(context.getString(R.string.settings__backup__failed_title)).thenReturn("Backup failed")
        whenever(context.getString(R.string.settings__backup__failed_message)).thenReturn("Retrying")
        val backupStatuses = MutableStateFlow(
            mapOf(BackupCategory.WALLET to BackupItemStatus(synced = 1_000, required = 2_000))
        )
        stubBackupStatuses(backupStatuses, CompletableDeferred(Unit)) {}
        stubBackupObservers()

        try {
            sut.startObservingBackups()
            runCurrent()
            advanceTimeBy(31.minutes.inWholeMilliseconds)
            runCurrent()

            verify(context, atLeastOnce()).getString(R.string.settings__backup__failed_title)
        } finally {
            sut.stopObservingBackups()
        }
    }

    @Test
    fun `a spark exit backup held back by an exit warns of nothing, and one that fails later counts from its end`() =
        test {
            val startedAt = currentTime
            whenever(clock.now()).thenAnswer { Instant.fromEpochMilliseconds(3_000 + currentTime - startedAt) }
            whenever(context.getString(R.string.settings__backup__failed_title)).thenReturn("Backup failed")
            whenever(context.getString(R.string.settings__backup__failed_message)).thenReturn("Retrying")
            val spark = MutableStateFlow(SparkState(isSupported = true, isReady = true, hasSynced = true))
            whenever(sparkRepo.state).thenReturn(spark)
            whenever { sparkRepo.exitBackup() }.doSuspendableAnswer {
                val backup = SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "state")
                Result.success(backup.takeUnless { spark.value.isExiting })
            }
            var uploads = 0
            whenever { vssBackupClient.putObject(eq(BackupCategory.SPARK_EXIT.name), any()) }.doSuspendableAnswer {
                uploads++
                Result.failure(VssException.NetworkException("offline"))
            }
            stubBackupStatuses(MutableStateFlow(emptyMap()), CompletableDeferred(Unit)) {}
            stubBackupObservers()

            try {
                sut.startObservingBackups()
                advanceTimeBy(5.minutes.inWholeMilliseconds)
                assertTrue(uploads > 0, "No backup failed before the exit")

                spark.update { it.copy(isExiting = true) }
                advanceTimeBy(65.minutes.inWholeMilliseconds)
                verify(context, never()).getString(R.string.settings__backup__failed_title)

                uploads = 0
                spark.update { it.copy(isExiting = false) }
                advanceTimeBy(25.minutes.inWholeMilliseconds)
                assertTrue(uploads > 0, "The end of the exit asked for no backup")
                verify(context, never()).getString(R.string.settings__backup__failed_title)

                advanceTimeBy(10.minutes.inWholeMilliseconds)
                verify(context, atLeastOnce()).getString(R.string.settings__backup__failed_title)
            } finally {
                sut.stopObservingBackups()
            }
        }

    @Test
    fun `a spark exit backup that fails after an exit counts from its end, also with another overdue during it`() =
        test {
            val startedAt = currentTime
            whenever(clock.now()).thenAnswer { Instant.fromEpochMilliseconds(3_600_000 + currentTime - startedAt) }
            whenever(context.getString(R.string.settings__backup__failed_title)).thenReturn("Backup failed")
            whenever(context.getString(R.string.settings__backup__failed_message)).thenReturn("Retrying")
            val spark = MutableStateFlow(SparkState(isSupported = true, isReady = true, hasSynced = true))
            whenever(sparkRepo.state).thenReturn(spark)
            whenever { sparkRepo.exitBackup() }.doSuspendableAnswer {
                val backup = SparkExitBackupV1(createdAt = 1_000, network = "regtest", exitState = "state")
                Result.success(backup.takeUnless { spark.value.isExiting })
            }
            var uploads = 0
            whenever { vssBackupClient.putObject(eq(BackupCategory.SPARK_EXIT.name), any()) }.doSuspendableAnswer {
                uploads++
                Result.failure(VssException.NetworkException("offline"))
            }
            whenever { vssBackupClient.putObject(eq(BackupCategory.SETTINGS.name), any()) }
                .thenReturn(Result.failure(VssException.NetworkException("offline")))
            // Overdue from the start.
            val overdue = BackupItemStatus(synced = 1_000, required = 2_000)
            val statuses = MutableStateFlow(mapOf(BackupCategory.SETTINGS to overdue))
            stubBackupStatuses(statuses, CompletableDeferred(Unit)) {}
            stubBackupObservers()

            try {
                sut.startObservingBackups()
                advanceTimeBy(5.minutes.inWholeMilliseconds)
                assertTrue(uploads > 0, "No backup failed before the exit")

                spark.update { it.copy(isExiting = true) }
                advanceTimeBy(65.minutes.inWholeMilliseconds)
                verify(context, atLeastOnce()).getString(R.string.settings__backup__failed_title)

                clearInvocations(context)
                uploads = 0
                statuses.update { it + (BackupCategory.SETTINGS to BackupItemStatus(synced = 3_600_000)) }
                spark.update { it.copy(isExiting = false) }
                advanceTimeBy(30.minutes.inWholeMilliseconds)
                assertTrue(uploads > 0, "The end of the exit asked for no backup")
                verify(context, never()).getString(R.string.settings__backup__failed_title)

                advanceTimeBy(5.minutes.inWholeMilliseconds)
                verify(context, atLeastOnce()).getString(R.string.settings__backup__failed_title)
            } finally {
                sut.stopObservingBackups()
            }
        }

    @Test
    fun `metadata cache failure remains optional after public address quarantine succeeds`() = test {
        val publicAddress = "bcrt1qpublic"
        val reservationStore = stubPublicAddressRestore(publicAddress)
        var failCacheWrite = true
        doAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            val updated = transform(cacheData.value)
            // The metadata cache write is the one that holds the restored tag rows.
            val held = { cache: AppCacheData -> cache.backupStatuses[BackupCategory.METADATA]?.heldRowIds }
            if (failCacheWrite && held(updated) != held(cacheData.value)) {
                failCacheWrite = false
                throw BackupRepoTestError("cache store unavailable")
            }
            cacheData.update { updated }
        }.whenever(cacheStore).update(any())

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(settingsData.value.backupVerified)
        assertFalse(sut.hasPendingWalletRestore())
        assertFalse(settingsData.value.legacyPublicAddressQuarantinePending)
        assertEquals(setOf(publicAddress), reservationStore.data.first().quarantinedPublicAddresses)
        verify(paykitLegacyBackupStore).save(PaykitLegacyBackup())
        assertTrue(createReservationRepo(reservationStore).isUnavailableForReusableReceive(publicAddress))
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
        assertFalse(failCacheWrite, "the metadata cache write never failed")
    }

    @Test
    fun `wallet backup round trips public address exclusions alongside reservation floors`() = test {
        val legacy = setOf("bcrt1qpublic")
        val floors = mapOf("nativeSegwit" to 8)
        whenever { privatePaykitAddressReservationRepo.quarantinedPublicAddressesSnapshot() }.thenReturn(legacy)
        whenever { privatePaykitAddressReservationRepo.backupSnapshot() }.thenReturn(Result.success(floors))

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val bytes = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), bytes.capture())
        val payload = json.decodeFromString<WalletBackupV1>(bytes.firstValue.decodeToString())
        assertEquals(legacy.toList(), payload.publicPaykitLegacyAddresses)
        assertEquals(floors, payload.privatePaykitHighestReservedReceiveIndexByAddressType)
        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name)).thenReturn(
            Result.success(VssItem(BackupCategory.WALLET.name, bytes.firstValue, 1)),
        )
        sut.performFullRestoreFromLatestBackup().getOrThrow()
        verify(privatePaykitAddressReservationRepo).restoreBackup(floors, legacy)
    }

    private fun goldenPaymentState(): PaykitPaymentStateBackup {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/candidate-fee-rates-golden.json")).readBytes()
        return requireNotNull(json.decodeFromString<WalletBackupV1>(bytes.decodeToString()).paykitPaymentState)
    }

    /** An attempt that was admitted and never signed. */
    private fun OnchainSendAttempt.asUnsigned() = copy(
        evidence = OnchainSendEvidence.Pending,
        txid = null,
        originalInputs = null,
        candidateTxids = emptyList(),
        candidateFeeRates = emptyMap(),
        preparationPending = true,
        restoredFromBackup = false,
    )

    /** The stored proof of an unsigned request payment, beside one of another app and payer. */
    private fun unsignedLegacyBackup(state: PaykitPaymentStateBackup): PaykitLegacyBackup {
        val proof = state.pendingProofs.single().jsonObject
        val original = JsonObject(proof + ("paymentIdentifier" to JsonNull))
        val unrelated = JsonObject(
            original + mapOf(
                "paymentAppId" to JsonPrimitive("unrelated-app"),
                "identity" to JsonPrimitive("other-payer"),
            )
        )
        return PaykitLegacyBackup(
            paymentState = state.copy(activeOnchainAttempt = null, pendingProofs = listOf(original, unrelated)),
        )
    }

    @Test
    fun `a wipe during the Paykit v0 1 fetch keeps the old wallet's fields out of the keychain`() = test {
        stubWalletBackup()
        val walletBackup = vssBackupClient.getObject(BackupCategory.WALLET.name)
        whenever(paykitLegacyBackupStore.load()).thenReturn(null)
        whenever(vssBackupClient.getObject(BackupCategory.WALLET.name)).doSuspendableAnswer {
            sut.setWiping(true)
            walletBackup
        }

        sut.triggerBackup(BackupCategory.WALLET)

        verifyBlocking(paykitLegacyBackupStore, never()) { save(any()) }
    }

    @Test
    fun `keeping the Paykit v0 1 fields never waits for a backup client that isn't set up`() = test {
        stubWalletBackup()
        whenever(paykitLegacyBackupStore.load()).thenReturn(null)
        whenever { vssBackupClient.setup(any()) }.thenReturn(Result.failure(AppError("offline")))

        assertTrue(sut.keepPaykitLegacyBackup().isFailure)

        verifyBlocking(vssBackupClient, never()) { getObject(any()) }

        whenever(paykitLegacyBackupStore.load()).thenReturn(PaykitLegacyBackup())
        assertEquals(PaykitLegacyBackup(), sut.keepPaykitLegacyBackup().getOrThrow(), "What is kept needs no client")
    }

    @Test
    fun `the Paykit v0 1 fields are kept once without an upload, and not while a wipe runs`() = test {
        val state = PaykitPaymentStateBackup(usdt = JsonPrimitive("usdt-kept"))
        stubWalletBackup(paykitPaymentState = state)
        var stored: PaykitLegacyBackup? = null
        whenever(paykitLegacyBackupStore.load()).thenAnswer { stored }
        whenever { paykitLegacyBackupStore.save(any()) }.doSuspendableAnswer {
            stored = it.getArgument(0)
            Unit
        }
        sut.setWiping(true)
        assertTrue(sut.keepPaykitLegacyBackup().isFailure)
        sut.setWiping(false)

        repeat(2) { assertEquals(PaykitLegacyBackup(paymentState = state), sut.keepPaykitLegacyBackup().getOrThrow()) }

        verifyBlocking(paykitLegacyBackupStore) { save(any()) }
        verifyBlocking(vssBackupClient, never()) { putObject(any(), any()) }
    }

    @Test
    fun `wallet backup writes the stored Paykit v0 1 fields back unchanged`() = test {
        val legacyState = PaykitPaymentStateBackup(
            subscriptions = mapOf("sub" to JsonPrimitive("kept")),
            usdt = JsonPrimitive("usdt-kept"),
        )
        stubWalletBackup(paykitPaymentState = legacyState)
        var stored: PaykitLegacyBackup? = null
        whenever(paykitLegacyBackupStore.load()).thenAnswer { stored }
        whenever { paykitLegacyBackupStore.save(any()) }.doSuspendableAnswer {
            stored = it.getArgument(0)
            Unit
        }

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        val payload = json.decodeFromString<WalletBackupV1>(data.firstValue.decodeToString())
        assertEquals(legacyState, payload.paykitPaymentState)
    }

    @Test
    fun `the first wallet backup carries a v0 1 USDT receipt that only this phone held`() = test {
        stubWalletBackup(paykitPaymentState = PaykitPaymentStateBackup(usdt = usdtState(receipt("uploaded"))))
        stubLegacyUsdtPayments("""{"attempts":[],"receipts":[${localReceipt("local")}]}""")

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        assertEquals(usdtState(receipt("uploaded"), receipt("local")), uploadedPaymentState()?.usdt)
    }

    @Test
    fun `unreadable v0 1 USDT payments on this phone do not hold up the wallet backup`() = test {
        val uploaded = PaykitPaymentStateBackup(usdt = usdtState(receipt("uploaded")))
        stubWalletBackup(paykitPaymentState = uploaded)
        stubLegacyUsdtPayments("""{"receipts":[{"wallet":"w"}]}""")

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        assertEquals(uploaded, uploadedPaymentState())
    }

    @Test
    fun `the first wallet backup carries every v0 1 record that only this phone held`() = test {
        val id = """{"paymentRequestId":"new","counterparty":"c"}"""
        val uploaded = json.decodeFromString<PaykitPaymentStateBackup>(
            """{"subscriptions":{"payer":{"acceptances":[{"id":{"paymentRequestId":"old","counterparty":"c"},""" +
                """"acceptedAt":"2025-01-01T00:00:00Z"}],"presentedProposalIds":[]}},""" +
                """"sentReceipts":{"payer":["r1"]}}""",
        )
        stubWalletBackup(paykitPaymentState = uploaded)
        stubLegacyRecords(
            Keychain.Key.PAYKIT_PRESENTED_PAYMENT_REQUESTS to """{"subscriptionStatesByIdentity":{"payer":""" +
                """{"acceptances":[{"id":$id,"acceptedAt":"2026-12-01T00:00:00Z"}]}}}""",
            Keychain.Key.PAYKIT_ACCEPTED_PAYMENT_REQUESTS to """{"payer":[$id]}""",
            Keychain.Key.PAYKIT_ALLOWANCE_STATE to
                """{"statesByIdentity":{"payer":{"endedAllowanceIds":["c:ended"]}}}""",
            Keychain.Key.PAYKIT_PENDING_PAYMENT_PROOFS to """{"proofs":[{"identity":"payer","requestId":$id,""" +
                """"paymentEndpointIdentifier":"btc-lightning-bolt11","kind":"Lightning"}]}""",
        )
        File(tempFolder.root, "datastore").mkdirs()
        File(tempFolder.root, "datastore/paykit_outbound_delivery.json")
            .writeText("""{"identities":{"payer":{"sentReceiptIds":["r2"]}}}""")

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val state = checkNotNull(uploadedPaymentState())
        val acceptances = state.subscriptions.getValue("payer").jsonObject.getValue("acceptances").jsonArray
        assertEquals(
            listOf("old", "new"),
            acceptances.map { it.jsonObject.getValue("id").jsonObject["paymentRequestId"]?.jsonPrimitive?.content },
        )
        assertEquals(json.parseToJsonElement("""{"payer":[$id]}"""), state.acceptedOneTimeRequests)
        assertEquals(json.parseToJsonElement("""{"payer":["r1","r2"]}"""), state.sentReceipts)
        assertEquals(
            json.parseToJsonElement("""["c:ended"]"""),
            state.allowances?.jsonObject?.getValue("payer")?.jsonObject?.get("endedAllowanceIds"),
        )
        assertEquals(id, state.pendingProofs.single().jsonObject["requestId"].toString())
    }

    @Test
    fun `an unreadable v0 1 record leaves the others in the first wallet backup`() = test {
        stubWalletBackup(paykitPaymentState = null)
        stubLegacyRecords(
            Keychain.Key.PAYKIT_ALLOWANCE_STATE to "[]",
            Keychain.Key.PAYKIT_ACCEPTED_PAYMENT_REQUESTS to """{"payer":["accepted"]}""",
        )

        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val state = checkNotNull(uploadedPaymentState())
        assertNull(state.allowances)
        assertEquals(json.parseToJsonElement("""{"payer":["accepted"]}"""), state.acceptedOneTimeRequests)
    }

    @Test
    fun `what another phone on v0 1 records later stays in every upload`() = test {
        val ours = json.decodeFromString<PaykitPaymentStateBackup>(
            """{"acceptedOneTimeRequests":{"alice":["mine"]},"allowances":{"alice":{"endedAllowanceIds":["bob:1"]}}}""",
        )
        val theirs = json.decodeFromString<PaykitPaymentStateBackup>(
            """{"acceptedOneTimeRequests":{"alice":["theirs"]},""" +
                """"allowances":{"alice":{"endedAllowanceIds":["bob:2"]}}}""",
        )

        val uploads = uploadsOver(theirs, PaykitLegacyBackup(paymentState = ours))

        val expected = json.decodeFromString<PaykitPaymentStateBackup>(
            """{"acceptedOneTimeRequests":{"alice":["theirs","mine"]},""" +
                """"allowances":{"alice":{"endedAllowanceIds":["bob:2","bob:1"]}}}""",
        )
        assertEquals(listOf(expected, expected), uploads.map { it.paykitPaymentState })
    }

    @Test
    fun `a phone without allowance history keeps the one of another phone on v0 1 in every upload`() = test {
        val history = """"allowances":{"alice":{"groups":[{"id":"g","allowanceIds":["a1"]}],""" +
            """"journal":[{"attemptId":"j1","stage":"succeeded","isAutomatic":true,"amountSats":12}],""" +
            """"autoPaidSatsByAllowance":{"c:a1":12},"autoPaidRequestIds":[{"paymentRequestId":"r1"}]}}"""
        val theirs = json.decodeFromString<PaykitPaymentStateBackup>("{$history}")

        val uploads = uploadsOver(theirs, PaykitLegacyBackup(paymentState = PaykitPaymentStateBackup()))

        assertEquals(listOf(theirs.allowances, theirs.allowances), uploads.map { it.paykitPaymentState?.allowances })
    }

    @Test
    fun `a proof another phone on v0 1 queues later stays in every upload`() = test {
        fun proof(id: String, vararg fields: Pair<String, JsonElement>) = JsonObject(
            goldenPaymentState().pendingProofs.single().jsonObject + fields +
                ("requestId" to json.parseToJsonElement("""{"paymentRequestId":"$id","counterparty":"c"}""")),
        )
        val lightning = "kind" to JsonPrimitive("bitcoin-bolt11-preimage")
        val (mine, theirs) = listOf("mine", "theirs").map { "proofData" to JsonPrimitive(it) }
        val accepted = proof("accepted", "onchainAcceptanceVerified" to JsonPrimitive(true))
        val stored = PaykitPaymentStateBackup(
            // The started one's send is never applied here: it may have ended on this phone.
            pendingProofs = listOf(
                proof("queued", lightning, theirs),
                proof("both", lightning, theirs),
                accepted,
                proof("started"),
            ),
        )
        val own = PaykitPaymentStateBackup(pendingProofs = listOf(proof("both", lightning, mine)))

        val uploads = uploadsOver(stored, PaykitLegacyBackup(paymentState = own))

        val expected = listOf(proof("queued", lightning, theirs), accepted, proof("both", lightning, mine))
        assertEquals(listOf(expected, expected), uploads.map { it.paykitPaymentState?.pendingProofs })
        assertEquals(expected, paykitLegacyBackupStore.load()?.paymentState?.pendingProofs)
    }

    @Test
    fun `a proof another phone on v0 1 completes later replaces the started one`() = test {
        val started = goldenPaymentState().pendingProofs.single().jsonObject
        val lightning = JsonObject(started + ("kind" to JsonPrimitive("bitcoin-bolt11-preimage")))
        val paid = JsonObject(lightning + ("proofData" to JsonPrimitive("preimage")))

        val uploads = uploadsOver(
            PaykitPaymentStateBackup(pendingProofs = listOf(paid)),
            PaykitLegacyBackup(paymentState = PaykitPaymentStateBackup(pendingProofs = listOf(lightning))),
        )

        assertEquals(List(2) { listOf<JsonElement>(paid) }, uploads.map { it.paykitPaymentState?.pendingProofs })
    }

    @Test
    fun `a request another phone paid counts as paid once this phone has no send for it under way`() = test {
        val (own, theirs) = proofsOfOneRequest()

        val uploads = uploadsOver(PaykitPaymentStateBackup(pendingProofs = listOf(theirs)), own)

        assertEquals(List(2) { listOf<JsonElement>(theirs) }, uploads.map { it.paykitPaymentState?.pendingProofs })
    }

    @Test
    fun `the proof of this phone's send under way stays beside another phone's further one`() = test {
        val (own, theirs) = proofsOfOneRequest()
        val wire = requireNotNull(goldenPaymentState().activeOnchainAttempt)
        whenever(vssStoreIdProvider.getBackupWalletBinding(0)).thenReturn(wire.wallet.binding)
        val sending = wire.restored(wire.wallet.network, wire.wallet.binding, WalletScope.default, 0)
        whenever(onchainSendAttemptStore.current()).thenReturn(sending)
        whenever(onchainSendAttemptStore.backupSnapshot(0)).thenReturn(sending)

        val uploads = uploadsOver(PaykitPaymentStateBackup(pendingProofs = listOf(theirs)), own)

        assertEquals(List(2) { own.paymentState?.pendingProofs }, uploads.map { it.paykitPaymentState?.pendingProofs })
    }

    /** This phone's started on-chain proof, and the one of another phone that paid the same request. */
    private fun proofsOfOneRequest(): Pair<PaykitLegacyBackup, JsonObject> {
        val started = goldenPaymentState().pendingProofs.single().jsonObject
        val txid = JsonPrimitive("12".repeat(32))
        val paid = mapOf(
            "paymentIdentifier" to txid,
            "proofData" to txid,
            "onchainAcceptanceVerified" to JsonPrimitive(true),
        )
        val own = PaykitLegacyBackup(paymentState = PaykitPaymentStateBackup(pendingProofs = listOf(started)))
        return own to JsonObject(started + paid)
    }

    @Test
    fun `the first wallet backup leaves the proof of another phone's send for that phone to finish`() = test {
        val started = goldenPaymentState().pendingProofs.single().jsonObject
        val accepted = JsonObject(started + ("onchainAcceptanceVerified" to JsonPrimitive(true)))
        stubWalletBackup(paykitPaymentState = PaykitPaymentStateBackup(pendingProofs = listOf(started)))
        stubLegacyRecords()
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        val captured = checkNotNull(paykitLegacyBackupStore.load())
        clearInvocations(vssBackupClient)

        val uploads = uploadsOver(PaykitPaymentStateBackup(pendingProofs = listOf(accepted)), captured)

        assertEquals(List(2) { listOf<JsonElement>(accepted) }, uploads.map { it.paykitPaymentState?.pendingProofs })
    }

    @Test
    fun `the payment lists this phone used stay used in every upload`() = test {
        fun sdkState(state: String, versions: String, owners: String) =
            """{"sdkState":"$state","consumedPrivatePaymentListVersions":$versions,""" +
                """"consumedPrivatePaymentListOwners":$owners}"""
        val uploaded = sdkState("uploaded", """{"alice":4,"bob":7}""", """{"alice":"a4","bob":"b7"}""")
        val stored = WalletBackupV1(createdAt = 1, transfers = emptyList(), paykitSdkBackupState = uploaded)
        val storedBytes = json.encodeToString(stored).toByteArray()
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }
            .thenReturn(Result.success(VssItem(BackupCategory.WALLET.name, storedBytes, 1)))
        stubLegacyRecords()
        File(tempFolder.root, "datastore").mkdirs()
        // 3.2 used alice's and carol's lists after its last upload, and none of dave's.
        File(tempFolder.root, "datastore/private_paykit_cache.json").writeText(
            """{"contacts":{"alice":{"consumedPrivatePaymentListVersion":5},"carol":{"remoteEndpoints":[],""" +
                """"consumedPrivatePaymentListVersion":1,"consumedPrivatePaymentListOwner":"c1"},"dave":{}}}""",
        )
        val used = """{"alice":5,"bob":7,"carol":1}"""
        val owners = """{"bob":"b7","carol":"c1"}"""

        // The first upload after the update still finds 3.2's own copy.
        storeWalletCopy(storedBytes)
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        assertEquals(sdkState("uploaded", used, owners), uploadedWallet().paykitSdkBackupState)
        val kept = checkNotNull(paykitLegacyBackupStore.load())
        clearInvocations(vssBackupClient)

        val later = sdkState("later", """{"alice":6,"bob":7}""", """{"alice":"a6"}""")
        val uploads = uploadsOver(PaykitPaymentStateBackup(), kept, later)

        val expected = sdkState("later", """{"alice":6,"bob":7,"carol":1}""", """{"alice":"a6","carol":"c1"}""")
        assertEquals(listOf(expected, expected), uploads.map { it.paykitSdkBackupState })
    }

    @Test
    fun `a restore keeps the v0 1 USDT payments only a recovery record holds`() = test {
        stubWalletBackup(paykitPaymentState = PaykitPaymentStateBackup(usdt = usdtAttempts("both" to false)))
        stubLegacyRecords()
        stubUsdtRecovery()

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(usdtAttempts("new" to true, "both" to true), paykitLegacyBackupStore.load()?.paymentState?.usdt)
    }

    @Test
    fun `a restore without a wallet backup keeps the v0 1 USDT payments of the recovery records`() = test {
        stubLegacyRecords()
        stubUsdtRecovery()

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(usdtAttempts("both" to true, "new" to true), paykitLegacyBackupStore.load()?.paymentState?.usdt)
    }

    @Test
    fun `a USDT recovery by itself adds the v0 1 payments of its records to the ones kept`() = test {
        val uploaded = PaykitPaymentStateBackup(usdt = usdtAttempts("both" to false, "uploaded" to true))
        val stored = WalletBackupV1(
            createdAt = 1,
            transfers = emptyList(),
            paykitSdkBackupState = "sdk",
            paykitPaymentState = uploaded,
        )
        whenever { vssBackupClient.getObject(BackupCategory.WALLET.name) }.thenReturn(
            Result.success(VssItem(BackupCategory.WALLET.name, json.encodeToString(stored).toByteArray(), 1)),
        )
        stubUsdtRecovery()
        val earlier = PaykitPaymentStateBackup(usdt = usdtAttempts("both" to false, "earlier" to true))
        // Before the first upload these fields are still in the uploaded copy only.
        for ((own, other) in listOf(null to "uploaded", PaykitLegacyBackup("sdk", earlier) to "earlier")) {
            var kept = own
            var isLocked = true
            whenever(paykitLegacyBackupStore.load()).thenAnswer { kept }
            whenever { paykitLegacyBackupStore.save(any()) }.doSuspendableAnswer {
                if (isLocked) throw BackupRepoTestError("The keychain is locked")
                kept = it.getArgument(0)
            }
            var isPending = true
            whenever(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name)).thenAnswer { isPending }
            whenever { keychain.delete(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name) }
                .doSuspendableAnswer { isPending = false }

            assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
            assertTrue(isPending, "A recovery that couldn't keep its payments runs again")

            isLocked = false
            sut.performFullRestoreFromLatestBackup().getOrThrow()
            assertFalse(isPending)
            sut.restoreUsdtRecoveryAfterLegacyMigration().getOrThrow()

            val expected = PaykitPaymentStateBackup(usdt = usdtAttempts("new" to true, "both" to true, other to true))
            assertEquals(PaykitLegacyBackup("sdk", expected), kept)
        }
    }

    @Test
    fun `a USDT recovery by itself keeps the v0 1 payments only the wallet backup holds`() = test {
        stubWalletBackup(paykitPaymentState = PaykitPaymentStateBackup(usdt = usdtState(receipt("42161:0xaa:0"))))
        stubUsdtRecovery(usdtAttempts())
        val phoneKeychain = memoryKeychain()
        val legacyBackupStore = PaykitLegacyBackupStore(phoneKeychain, json)
        val sut = createSut(legacyBackupStore = legacyBackupStore, phoneKeychain = phoneKeychain)

        sut.restoreUsdtRecoveryAfterLegacyMigration().getOrThrow()

        assertEquals(setOf("42161:0xaa:0"), legacyBackupStore.recordedUsdtTransfers())
    }

    @Test
    fun `the first merge after an update keeps the usdt transfers another phone on 3 2 recorded`() = test {
        val theirs = PaykitPaymentStateBackup(usdt = usdtState(receipt("42161:0xaa:0")))
        val readable = WalletBackupV1(createdAt = 1, transfers = emptyList(), paykitPaymentState = theirs)
        val unreadable = JsonObject(
            json.encodeToJsonElement(readable).jsonObject + ("createdAt" to JsonPrimitive("unknown")),
        )
        val copies = listOf(json.encodeToString(readable), unreadable.toString())
        for ((copy, isWiped) in listOf(copies[0] to false, copies[1] to false, copies[0] to true)) {
            whenever(vssBackupClient.getObject(BackupCategory.WALLET.name)).thenReturn(
                Result.success(VssItem(BackupCategory.WALLET.name, copy.toByteArray(), 3)),
            )
            val phoneKeychain = memoryKeychain()
            phoneKeychain.upsertString(
                Keychain.Key.PAYKIT_USDT_PAYMENTS.name,
                """{"receipts":[${localReceipt("42161:0xbb:1")}]}""",
            )
            val legacyBackupStore = PaykitLegacyBackupStore(phoneKeychain, json)
            val sut = createSut(legacyBackupStore = legacyBackupStore, phoneKeychain = phoneKeychain)
            whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any())).thenAnswer {
                if (isWiped) sut.setWiping(true)
                it.getArgument<ByteArray>(1)
            }

            sut.mergeOtherPhonesWallet().getOrThrow()

            val isKept = copy == copies[0] && !isWiped
            val own = setOf("42161:0xbb:1")
            assertEquals(if (isKept) own + "42161:0xaa:0" else own, legacyBackupStore.recordedUsdtTransfers())
            assertEquals(isKept, legacyBackupStore.load() != null)
        }
    }

    @Test
    fun `nobody knows the v0 1 usdt transfers once the capture left out this phone's unreadable record`() = test {
        for (theirs in listOf(usdtAttempts("new" to true), usdtState(receipt("42161:0xaa:0")))) {
            stubWalletBackup(paykitPaymentState = PaykitPaymentStateBackup(usdt = theirs))
            val phoneKeychain = memoryKeychain()
            phoneKeychain.upsertString(Keychain.Key.PAYKIT_USDT_PAYMENTS.name, """{"receipts":[{"wallet":"w"}]}""")
            val legacyBackupStore = PaykitLegacyBackupStore(phoneKeychain, json)
            val sut = createSut(legacyBackupStore = legacyBackupStore, phoneKeychain = phoneKeychain)
            whenever(vssBackupClient.mergeJson(eq(BackupCategory.WALLET.name), any(), any()))
                .thenAnswer { it.getArgument<ByteArray>(1) }

            sut.mergeOtherPhonesWallet().getOrThrow()

            assertEquals(theirs, legacyBackupStore.load()?.paymentState?.usdt)
            assertFailsWith<SerializationException> { legacyBackupStore.recordedUsdtTransfers() }
        }
    }

    private fun usdtAttempts(vararg attempts: Pair<String, Boolean>): JsonObject {
        val entries = attempts.joinToString(",") { (id, isStarted) ->
            """{"wallet":"w","quoteId":"$id","paymentStarted":$isStarted,"proof":null,"proofQueued":false}"""
        }
        return json.parseToJsonElement("""{"attempts":[$entries],"receipts":[]}""").jsonObject
    }

    /** A recovery record for each of [payments], by default one with "both" and "new" and one without any. */
    private suspend fun stubUsdtRecovery(
        vararg payments: JsonObject = arrayOf(usdtAttempts("both" to true, "new" to true), usdtAttempts()),
    ) {
        val records = payments
            .map { """{"version":1,"usdtWallet":"signed","paykitUsdtState":$it}""".toByteArray() }
            .associateBy { data ->
                val digest = MessageDigest.getInstance("SHA-256").digest(data)
                "USDT_RECOVERY_V1_" + digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
            }
        whenever { vssBackupClient.listKeys() }.thenReturn(Result.success(records.keys.map { KeyVersion(it, 1) }))
        records.forEach { (key, data) ->
            whenever { vssBackupClient.getObject(key) }.thenReturn(Result.success(VssItem(key, data, 1)))
        }
        whenever { usdtRepo.restoreBackup("signed") }.thenReturn(Result.success(Unit))
    }

    // Only a phone on 3.2 changes the v0.1 SDK state, so another one than this phone's is always newer.
    @Test
    fun `the v0 1 SDK state another phone backs up later replaces this phone's`() = test {
        for ((own, theirs, expected) in listOf(
            Triple("first", "later", "later"),
            Triple(null, "later", "later"),
            Triple("first", null, "first"),
        )) {
            clearInvocations(vssBackupClient)

            val uploads = uploadsOver(PaykitPaymentStateBackup(), PaykitLegacyBackup(own), theirs)

            assertEquals(listOf(expected, expected), uploads.map { it.paykitSdkBackupState })
        }
    }

    /** Two backups of a phone keeping [own], the first of which finds another phone's copy new. */
    private suspend fun uploadsOver(
        theirs: PaykitPaymentStateBackup,
        own: PaykitLegacyBackup,
        theirSdkState: String? = null,
    ): List<WalletBackupV1> {
        val stored = json.encodeToString(
            WalletBackupV1(
                createdAt = 1,
                transfers = emptyList(),
                paykitSdkBackupState = theirSdkState,
                paykitPaymentState = theirs,
            ),
        ).toByteArray()
        stubLegacyRecords()
        paykitLegacyBackupStore.save(own)
        storeWalletCopy(stored)
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
        // The merged copy is now seen, so the client asks only for this phone's copy.
        whenever { vssBackupClient.putMerged(eq(BackupCategory.WALLET.name), any(), any(), any()) }
            .doSuspendableAnswer {
                val value = it.getArgument<suspend () -> ByteArray>(3)()
                vssBackupClient.putObject(BackupCategory.WALLET.name, value)
                    .map { item -> MergedCopy.of(value, item.version) }
            }
        sut.triggerBackup(BackupCategory.WALLET).getOrThrow()

        val data = argumentCaptor<ByteArray>()
        verifyBlocking(vssBackupClient, times(2)) { putObject(eq(BackupCategory.WALLET.name), data.capture()) }
        return data.allValues.map { json.decodeFromString<WalletBackupV1>(it.decodeToString()) }
    }

    private suspend fun stubLegacyUsdtPayments(local: String) =
        stubLegacyRecords(Keychain.Key.PAYKIT_USDT_PAYMENTS to local)

    private suspend fun stubLegacyRecords(vararg records: Pair<Keychain.Key, String>) {
        records.forEach { (key, value) -> whenever(keychain.loadString(key.name)).thenReturn(value) }
        var stored: PaykitLegacyBackup? = null
        whenever(paykitLegacyBackupStore.load()).thenAnswer { stored }
        whenever { paykitLegacyBackupStore.save(any()) }.doSuspendableAnswer {
            stored = it.getArgument(0)
            Unit
        }
    }

    private suspend fun uploadedPaymentState(): PaykitPaymentStateBackup? = uploadedWallet().paykitPaymentState

    private suspend fun uploadedWallet(): WalletBackupV1 {
        val data = argumentCaptor<ByteArray>()
        verify(vssBackupClient).putObject(eq(BackupCategory.WALLET.name), data.capture())
        return json.decodeFromString<WalletBackupV1>(data.firstValue.decodeToString())
    }

    private fun usdtState(vararg receipts: String) =
        json.parseToJsonElement("""{"attempts":[],"receipts":[${receipts.joinToString(",")}]}""")

    /** A receipt as the 3.2 wallet backup writes it. */
    private fun receipt(id: String) = receiptJson(id, """"amountAtomic":42""")

    /** A receipt as 3.2 keeps it on the phone. */
    private fun localReceipt(id: String) = receiptJson(id, """"amount":{"asset":"USDT","atomic":42}""")

    private fun receiptJson(id: String, amount: String) =
        """{"wallet":"w","identity":"i","requestId":{"paymentId":"$id"},"paymentId":"$id","proofEventId":"e",""" +
            """"verified":true,"transferId":"t","receivedAtMillis":1,"underpaid":false,"afterExpiry":false,$amount}"""

    @Test
    fun `restore initializes storage before metadata and retains recovery guards on setup failure`() = test {
        stubPublicAddressRestore("bcrt1qpublic")
        whenever { vssBackupClient.setup() }.thenReturn(
            Result.failure(BackupRepoTestError("storage unavailable")),
            Result.success(Unit),
        )

        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)

        assertTrue(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name))
        assertTrue(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name))
        assertTrue(sut.hasPendingWalletRestore())
        verify(vssBackupClient, never()).getObject(any())

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertFalse(sut.hasPendingWalletRestore())
        assertFalse(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name))
    }

    @Test
    fun `pending public address restore blocks metadata uploads after the transient gate clears`() = test {
        val reservationStore = stubPublicAddressRestore(
            "bcrt1qpublic",
            quarantineFailure = BackupRepoTestError("reservation store unavailable"),
        )
        sut.setRestorePending(true)
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        sut.setRestorePending(false)
        assertFalse(sut.isRestoring.value)
        assertTrue(sut.hasPendingWalletRestore())
        assertFalse(settingsData.value.backupVerified)
        assertEquals("", cacheData.value.onchainAddress)
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())

        val result = sut.triggerBackup(BackupCategory.METADATA)

        assertTrue(result.isFailure)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())
        assertTrue(sut.hasPendingWalletRestore())
        assertFalse(settingsData.value.backupVerified)
    }

    @Test
    fun `first unavailable metadata download remains optional without a pending exposure`() = test {
        val reservationStore = stubPublicAddressRestore("bcrt1qpublic")
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name))
            .thenReturn(Result.failure(BackupRepoTestError("metadata download unavailable")))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(settingsData.value.backupVerified)
        assertFalse(sut.hasPendingWalletRestore())
        assertNull(keychain.loadString(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name))
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())
        sut.triggerBackup(BackupCategory.METADATA).getOrThrow()
        verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
    }

    @Test
    fun `cancelled metadata download permits absent metadata on retry`() = test {
        assertCancelledMetadataDownloadCanRetry(null)
    }

    @Test
    fun `cancelled metadata download permits valid blank metadata on retry`() = test {
        assertCancelledMetadataDownloadCanRetry(metadataEnvelope())
    }

    @Test
    fun `captured blank metadata source requires matching bytes before recovery completes`() = test {
        val reservationStore = stubPublicAddressRestore("")
        val metadata = metadataEnvelope()
        val reservations = createReservationRepo(reservationStore)
        assertFalse(reservations.preparePublicAddressRestore())
        reservations.capturePublicAddressRestoreSource(metadata.toByteArray())
        val source = pendingPublicAddressRestoreRecord("source")
        sut = createSut(reservationRepo = createReservationRepo(reservationStore))

        for (download in listOf(null, "$metadata ")) {
            whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(
                Result.success(
                    download?.let {
                        VssItem(key = BackupCategory.METADATA.name, value = it.toByteArray(), version = 1)
                    },
                ),
            )
            assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
            assertFalse(settingsData.value.backupVerified)
            assertTrue(sut.hasPendingWalletRestore())
            assertEquals(source, pendingPublicAddressRestoreRecord("source"))
            assertTrue(sut.triggerBackup(BackupCategory.METADATA).isFailure)
        }
        verify(vssBackupClient, never()).getObject(BackupCategory.WALLET.name)
        verify(vssBackupClient, never()).putObject(any(), any())

        stubMetadataRestore(envelope = metadata)
        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(settingsData.value.backupVerified)
        assertFalse(sut.hasPendingWalletRestore())
        assertNull(keychain.loadString(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name))
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())
        sut.triggerBackup(BackupCategory.METADATA).getOrThrow()
    }

    @Test
    fun `failed metadata source capture leaves reading guard without interpreting payload`() = test {
        val failure = BackupRepoTestError("source record unavailable")
        val reservationStore = stubPublicAddressRestore("bcrt1qpublic", sourceRecordFailure = failure)
        stubRestoreEnvelope(BackupCategory.METADATA, "{")

        val result = sut.performFullRestoreFromLatestBackup()

        assertEquals(failure, result.exceptionOrNull()?.cause)
        pendingPublicAddressRestoreRecord("reading")
        assertFalse(settingsData.value.backupVerified)
        assertTrue(sut.hasPendingWalletRestore())
        assertEquals("", cacheData.value.onchainAddress)
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())
        verify(reservationStore, never()).update(any())
        verify(preActivityMetadataRepo, never()).migrateBackupPreActivityMetadataJson(any())
        verify(vssBackupClient, never()).getObject(BackupCategory.WALLET.name)
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isFailure)
        verify(vssBackupClient, never()).putObject(any(), any())

        sut = createSut(reservationRepo = createReservationRepo(reservationStore))
        stubMetadataRestore(envelope = metadataEnvelope())
        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(settingsData.value.backupVerified)
        assertFalse(sut.hasPendingWalletRestore())
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())
    }

    @Test
    fun `failed exposure recording keeps retry blocked until metadata recovers the address`() = test {
        val publicAddress = "bcrt1qpublic"
        val reservationStore = stubPublicAddressRestore(
            publicAddress,
            addressRecordFailure = BackupRepoTestError("keychain unavailable"),
        )
        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        val source = pendingPublicAddressRestoreRecord("source")
        assertTrue(source.getValue("fingerprint").jsonPrimitive.content.isNotBlank())
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())
        verify(vssBackupClient, never()).getObject(BackupCategory.WALLET.name)

        sut = createSut(reservationRepo = createReservationRepo(reservationStore))
        val missingMetadata = listOf(
            Result.failure<VssItem?>(BackupRepoTestError("metadata download unavailable")),
            Result.success(null),
            Result.success(
                VssItem(
                    key = BackupCategory.METADATA.name,
                    value = metadataEnvelope().toByteArray(),
                    version = 1,
                ),
            ),
            Result.success(
                VssItem(
                    key = BackupCategory.METADATA.name,
                    value = metadataEnvelope(cache = AppCacheData(onchainAddress = publicAddress)).toByteArray(),
                    version = 1,
                ),
            ),
        )
        for (download in missingMetadata) {
            whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(download)
            assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
            assertFalse(settingsData.value.backupVerified)
            assertTrue(sut.hasPendingWalletRestore())
            assertEquals(source, pendingPublicAddressRestoreRecord("source"))
            assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
            assertTrue(sut.triggerBackup(BackupCategory.METADATA).isFailure)
        }
        verify(vssBackupClient, never()).putObject(any(), any())

        stubMetadataRestore(
            envelope = metadataEnvelope(
                metadata = listOf(preActivityMetadata()),
                cache = AppCacheData(onchainAddress = publicAddress),
            ),
        )
        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(settingsData.value.backupVerified)
        assertFalse(sut.hasPendingWalletRestore())
        assertEquals(setOf(publicAddress), reservationStore.data.first().quarantinedPublicAddresses)
        assertNull(keychain.loadString(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name))
    }

    @Test
    fun `cancelled exposure recording retains its prearmed recovery guard after restart`() = test {
        val reservationStore = stubPublicAddressRestore(
            "bcrt1qpublic",
            addressRecordFailure = CancellationException("cancelled"),
        )

        assertFailsWith<CancellationException> { sut.performFullRestoreFromLatestBackup() }

        assertFalse(sut.isRestoring.value)
        assertFalse(settingsData.value.backupVerified)
        pendingPublicAddressRestoreRecord("source")
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())
        sut = createSut(reservationRepo = createReservationRepo(reservationStore))
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name))
            .thenReturn(Result.failure(BackupRepoTestError("metadata download unavailable")))

        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        assertTrue(sut.hasPendingWalletRestore())
        assertFalse(settingsData.value.backupVerified)
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isFailure)
        verify(vssBackupClient, never()).putObject(any(), any())
    }

    @Test
    fun `cancelled metadata quarantine preserves cancellation and the replacement backup guard`() = test {
        val reservationStore = stubPublicAddressRestore(
            "bcrt1qpublic",
            quarantineFailure = CancellationException("cancelled"),
        )
        var cacheRestored = false

        assertFailsWith<CancellationException> {
            sut.performFullRestoreFromLatestBackup(onCacheRestored = { cacheRestored = true })
        }

        assertFalse(sut.isRestoring.value)
        assertFalse(cacheRestored)
        assertFalse(settingsData.value.backupVerified)
        assertTrue(sut.hasPendingWalletRestore())
        assertEquals("", keychain.loadString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name))
        assertTrue(keychain.exists(Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name))
        assertEquals("bcrt1qpublic", pendingPublicAddressRestoreRecord("address")["address"]?.jsonPrimitive?.content)
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())
        verify(vssBackupClient, never()).getObject(BackupCategory.SETTINGS.name)
        verify(vssBackupClient, never()).getObject(BackupCategory.WALLET.name)
        verify(settingsStore, never()).update(any())
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        verify(vssBackupClient, never()).putObject(any(), any())
    }

    @Test
    fun `a metadata restore keeps spark's backed-up send hashes but holds older invoices until spark lists them`() =
        test {
            val publicAddress = "bcrt1qpublic"
            stubPublicAddressRestore(publicAddress)
            stubMetadataRestore(
                envelope = metadataEnvelope(
                    metadata = listOf(preActivityMetadata()),
                    cache = AppCacheData(onchainAddress = publicAddress, sparkSendHashes = listOf("hash")),
                ),
            )

            sut.performFullRestoreFromLatestBackup().getOrThrow()

            assertEquals(listOf("hash"), cacheData.value.sparkSendHashes)
            assertNotNull(cacheData.value.sparkHistoryUnseededSince)
            assertNotNull(cacheData.value.sparkRestoredAt)
        }

    @Test
    fun `a metadata restore holds the restored tag rows`() = test {
        stubPublicAddressRestore("bcrt1qpublic")
        stubHeldRows(null)

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(listOf(preActivityMetadata()).tagRowIds(), heldRows())
    }

    @Test
    fun `a metadata restore keeps the rates this install already fetched`() = test {
        val rate = FxRate(
            symbol = "BTCUSD", lastPrice = "100000", base = "BTC", baseName = "Bitcoin", quote = "USD",
            quoteName = "US Dollar", currencySymbol = "$", currencyFlag = "", lastUpdatedAt = 1L,
        )
        cacheData.value = cacheData.value.copy(cachedRates = listOf(rate))
        val publicAddress = "bcrt1qpublic"
        stubPublicAddressRestore(publicAddress)
        stubMetadataRestore(
            envelope = metadataEnvelope(
                metadata = listOf(preActivityMetadata()),
                cache = AppCacheData(onchainAddress = publicAddress),
            ),
        )

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertNotNull(cacheData.value.sparkRestoredAt, "the metadata restore ran")
        assertEquals(listOf(rate), cacheData.value.cachedRates)
    }

    @Test
    fun `a metadata restore holds older invoices until the node lists its own sends`() = test {
        val publicAddress = "bcrt1qpublic"
        stubPublicAddressRestore(publicAddress)
        stubMetadataRestore(
            envelope = metadataEnvelope(
                metadata = listOf(preActivityMetadata()),
                cache = AppCacheData(
                    onchainAddress = publicAddress,
                    ldkSendHashes = listOf("hash"),
                    ldkSendHashesSeeded = true,
                ),
            ),
        )

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(listOf("hash"), cacheData.value.ldkSendHashes)
        assertTrue(cacheData.value.ldkSendHashesSeeded)
        assertNotNull(cacheData.value.ldkHistoryUnseededSince)
    }

    @Test
    fun `a metadata restore leaves unknown what the node has yet to tell this phone`() = test {
        val publicAddress = "bcrt1qpublic"
        stubPublicAddressRestore(publicAddress)
        stubMetadataRestore(
            envelope = metadataEnvelope(
                metadata = listOf(preActivityMetadata()),
                cache = AppCacheData(
                    onchainAddress = publicAddress,
                    ldkSendHashes = listOf("hash"),
                    knownChannelCount = 0,
                    ldkSendHashesCompleteAt = 1L,
                ),
            ),
        )
        cacheData.update { it.copy(knownChannelCount = 1, ldkSendHashesCompleteAt = 1L, nodeId = "node") }

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertEquals(listOf("hash"), cacheData.value.ldkSendHashes, "the metadata was restored")
        assertEquals("node", cacheData.value.nodeId, "the recovery phrase alone sets the node id")
        assertNull(cacheData.value.knownChannelCount)
        assertNull(cacheData.value.ldkSendHashesCompleteAt)
    }

    @Test
    fun `restored exposure stays pending when backup requirement persistence fails`() = test {
        val publicAddress = "bcrt1qpublic"
        val reservationStore = stubPublicAddressRestore(publicAddress)
        var failRequirementWrite = true
        doAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            val updated = transform(cacheData.value)
            if (failRequirementWrite && updated.backupStatuses[BackupCategory.WALLET]?.isRequired == true) {
                failRequirementWrite = false
                throw BackupRepoTestError("backup status store unavailable")
            }
            cacheData.update { updated }
        }.whenever(cacheStore).update(any())

        assertTrue(sut.performFullRestoreFromLatestBackup().isFailure)
        assertFalse(settingsData.value.backupVerified)
        assertTrue(sut.hasPendingWalletRestore())
        assertEquals(setOf(publicAddress), reservationStore.data.first().quarantinedPublicAddresses)
        assertEquals(publicAddress, pendingPublicAddressRestoreRecord("address")["address"]?.jsonPrimitive?.content)

        sut = createSut(reservationRepo = createReservationRepo(reservationStore))
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name))
            .thenReturn(Result.failure(BackupRepoTestError("metadata download unavailable")))
        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(settingsData.value.backupVerified)
        assertFalse(sut.hasPendingWalletRestore())
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.WALLET).isRequired)
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.METADATA).isRequired)
        assertTrue(sut.triggerBackup(BackupCategory.METADATA).isFailure)
        verify(vssBackupClient, never()).putObject(any(), any())
    }

    @Test
    fun `wallet acknowledgement automatically resumes blocked metadata observation`() = test {
        val publicAddress = "bcrt1qpublic"
        val reservationStore = stubPublicAddressRestore(publicAddress)
        val legacyMetadata = envelopeWithRawField(
            base = metadataEnvelope(cache = AppCacheData(onchainAddress = publicAddress)),
            field = "tagMetadata",
            rawJson = LEGACY_METADATA_JSON,
        )
        val remote = mutableMapOf(
            BackupCategory.METADATA.name to legacyMetadata.toByteArray(),
            BackupCategory.WALLET.name to """{"version":1,"createdAt":123,"transfers":[]}""".toByteArray(),
        )
        whenever(vssBackupClient.getObject(any())).doSuspendableAnswer {
            val key = it.getArgument<String>(0)
            Result.success(remote[key]?.let { value -> VssItem(key = key, value = value, version = 1) })
        }
        var walletUploadAvailable = false
        val uploadedCategories = mutableListOf<String>()
        whenever(vssBackupClient.putObject(any(), any())).doSuspendableAnswer {
            val key = it.getArgument<String>(0)
            val value = it.getArgument<ByteArray>(1)
            if (key == BackupCategory.WALLET.name && !walletUploadAvailable) {
                Result.failure(BackupRepoTestError("wallet upload unavailable"))
            } else {
                remote[key] = value
                uploadedCategories += key
                Result.success(VssItem(key = key, value = value, version = 1))
            }
        }

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        assertTrue(settingsData.value.backupVerified)
        assertFalse(sut.hasPendingWalletRestore())
        assertEquals(setOf(publicAddress), reservationStore.data.first().quarantinedPublicAddresses)
        assertEquals(legacyMetadata, remote.getValue(BackupCategory.METADATA.name).decodeToString())
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.WALLET).isRequired)
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.METADATA).isRequired)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.WALLET.name), any())

        sut.triggerBackup(BackupCategory.METADATA)
        assertTrue(sut.triggerBackup(BackupCategory.WALLET).isFailure)
        sut.triggerBackup(BackupCategory.METADATA)
        assertEquals(legacyMetadata, remote.getValue(BackupCategory.METADATA.name).decodeToString())
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.WALLET).isRequired)
        assertTrue(cacheData.value.backupStatuses.getValue(BackupCategory.METADATA).isRequired)
        verify(vssBackupClient, never()).putObject(eq(BackupCategory.METADATA.name), any())

        stubBackupObservers()
        sut.startObservingBackups()
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(legacyMetadata, remote.getValue(BackupCategory.METADATA.name).decodeToString())

        try {
            walletUploadAvailable = true
            sut.triggerBackup(BackupCategory.WALLET).getOrThrow()
            val wallet = json.decodeFromString<WalletBackupV1>(
                remote.getValue(BackupCategory.WALLET.name).decodeToString(),
            )
            assertEquals(listOf(publicAddress), wallet.publicPaykitLegacyAddresses)
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(1, uploadedCategories.count { it == BackupCategory.METADATA.name })
            val metadata = json.decodeFromString<MetadataBackupV1>(
                remote.getValue(BackupCategory.METADATA.name).decodeToString(),
            )
            assertEquals("", metadata.cache.onchainAddress)
            assertEquals(BackupCategory.WALLET.name, uploadedCategories.first())
            assertTrue(uploadedCategories.indexOf(BackupCategory.METADATA.name) > 0)
            assertFalse(cacheData.value.backupStatuses.getValue(BackupCategory.WALLET).isRequired)
            assertFalse(cacheData.value.backupStatuses.getValue(BackupCategory.METADATA).isRequired)
        } finally {
            sut.reset()
        }
    }

    @Test
    fun `full restore watches and reveals the restored reserved addresses`() = test {
        stubWalletBackup()

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        inOrder(privatePaykitAddressReservationRepo) {
            verifyBlocking(privatePaykitAddressReservationRepo) { restoreBackup(anyOrNull(), any(), any()) }
            verifyBlocking(privatePaykitAddressReservationRepo) { monitorReservedAddressTypes() }
            verifyBlocking(privatePaykitAddressReservationRepo) { reconcileReservedIndexesWithLdk() }
        }
        // Nothing to wait for while no node runs.
        verifyBlocking(lightningRepo, never()) { watchMonitoredTypes() }
    }

    @Test
    fun `full restore has a running node watch the restored address types before it reveals their addresses`() = test {
        stubWalletBackup()
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))

        sut.performFullRestoreFromLatestBackup().getOrThrow()

        inOrder(privatePaykitAddressReservationRepo, lightningRepo) {
            verifyBlocking(privatePaykitAddressReservationRepo) { monitorReservedAddressTypes() }
            verifyBlocking(lightningRepo) { watchMonitoredTypes() }
            verifyBlocking(privatePaykitAddressReservationRepo) { reconcileReservedIndexesWithLdk() }
        }
    }

    private fun pendingPublicAddressRestoreRecord(type: String): JsonObject {
        val stored = requireNotNull(keychain.loadString(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name))
        return json.parseToJsonElement(stored).jsonObject.also {
            assertEquals(type, it["type"]?.jsonPrimitive?.content)
        }
    }

    private suspend fun assertCancelledMetadataDownloadCanRetry(metadataOnRetry: String?) = coroutineScope {
        val reservationStore = stubPublicAddressRestore("")
        whenever(preActivityMetadataRepo.migrateBackupPreActivityMetadataJson(any())).thenAnswer {
            it.getArgument<String>(0)
        }
        whenever(preActivityMetadataRepo.getAllPreActivityMetadata()).thenReturn(Result.success(emptyList()))
        val downloadStarted = CompletableDeferred<Unit>()
        var holdDownload = true
        val metadata = metadataOnRetry?.let {
            VssItem(key = BackupCategory.METADATA.name, value = it.toByteArray(), version = 1)
        }
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).doSuspendableAnswer {
            if (holdDownload) {
                downloadStarted.complete(Unit)
                awaitCancellation()
            }
            Result.success(metadata)
        }
        val restore = async { sut.performFullRestoreFromLatestBackup() }
        try {
            downloadStarted.await()
        } finally {
            restore.cancelAndJoin()
        }

        assertTrue(restore.isCancelled)
        assertFalse(sut.isRestoring.value)
        assertFalse(settingsData.value.backupVerified)
        assertTrue(sut.hasPendingWalletRestore())
        pendingPublicAddressRestoreRecord("reading")
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())
        verify(vssBackupClient, never()).getObject(BackupCategory.WALLET.name)

        holdDownload = false
        val restartedReservations = createReservationRepo(reservationStore)
        sut = createSut(reservationRepo = restartedReservations)
        sut.setRestorePending(false)
        assertTrue(sut.performFullRestoreFromLatestBackup().isSuccess)

        assertTrue(settingsData.value.backupVerified)
        assertFalse(sut.hasPendingWalletRestore())
        assertNull(keychain.loadString(Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name))
        assertTrue(reservationStore.data.first().quarantinedPublicAddresses.isEmpty())
        whenever(lightningRepo.newAddressInfoForType(any()))
            .thenReturn(Result.success(AddressDerivationInfo("bcrt1qreceive", 0)))
        assertEquals("bcrt1qreceive", restartedReservations.nextReusableReceiveAddress().getOrThrow())
        sut.triggerBackup(BackupCategory.METADATA).getOrThrow()
        verify(vssBackupClient).putObject(eq(BackupCategory.METADATA.name), any())
    }

    private fun stubPublicAddressRestore(
        address: String,
        quarantineFailure: Throwable? = null,
        addressRecordFailure: Throwable? = null,
        sourceRecordFailure: Throwable? = null,
    ): PrivatePaykitReservationStore {
        stubMetadataRestore(
            envelope = metadataEnvelope(
                metadata = listOf(preActivityMetadata()),
                cache = AppCacheData(onchainAddress = address),
            ),
        )
        stubRestoreEnvelope(BackupCategory.WALLET, """{"version":1,"createdAt":123,"transfers":[]}""")
        stubRestoreEnvelope(
            BackupCategory.SETTINGS,
            json.encodeToString(
                SettingsBackupV1(
                    createdAt = 123,
                    settings = SettingsData(
                        sharesPrivatePaykitEndpoints = true,
                        sharesPublicPaykitEndpoints = true,
                        hasConfirmedPublicPaykitEndpoints = true,
                    ),
                ),
            ),
        )
        whenever { settingsStore.restoreFromBackup(any()) }.thenAnswer {
            val payload = it.getArgument<SettingsBackupV1>(0)
            settingsData.update { payload.settings.withPublicSharingDisabledForRestore() }
            Result.success(Unit)
        }
        whenever { settingsStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsData.update(transform)
        }
        whenever { cacheStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(AppCacheData) -> AppCacheData>(0)
            cacheData.update(transform)
        }
        whenever(cacheStore.backupStatuses).thenReturn(cacheData.map { it.backupStatuses })
        whenever { cacheStore.updateBackupStatus(any(), any()) }.thenAnswer {
            val category = it.getArgument<BackupCategory>(0)
            val transform = it.getArgument<(BackupItemStatus) -> BackupItemStatus>(1)
            cacheData.update { cache ->
                val status = cache.backupStatuses[category] ?: BackupItemStatus()
                cache.copy(backupStatuses = cache.backupStatuses + (category to transform(status)))
            }
        }
        val retained = mutableMapOf<String, String>()
        var nextRecordFailure = addressRecordFailure
        var nextSourceFailure = sourceRecordFailure
        whenever(keychain.exists(any())).thenAnswer { it.getArgument<String>(0) in retained }
        whenever(keychain.loadString(any())).thenAnswer { retained[it.getArgument<String>(0)] }
        whenever { keychain.upsertString(any(), any()) }.thenAnswer {
            val key = it.getArgument<String>(0)
            val value = it.getArgument<String>(1)
            if (key == Keychain.Key.PAYKIT_PENDING_PUBLIC_ADDRESS_RESTORE.name) {
                when (json.parseToJsonElement(value).jsonObject["type"]?.jsonPrimitive?.content) {
                    "source" -> nextSourceFailure?.let { failure ->
                        nextSourceFailure = null
                        throw failure
                    }
                    "address" -> nextRecordFailure?.let { failure ->
                        nextRecordFailure = null
                        throw failure
                    }
                }
            }
            retained[key] = value
            Unit
        }
        whenever { keychain.delete(any()) }.thenAnswer {
            retained.remove(it.getArgument<String>(0))
            Unit
        }
        val reservationStore = mock<PrivatePaykitReservationStore>()
        val reservationData = MutableStateFlow(PrivatePaykitReservationData())
        var nextFailure = quarantineFailure
        whenever(reservationStore.data).thenReturn(reservationData)
        whenever { reservationStore.update(any()) }.thenAnswer {
            nextFailure?.let { failure ->
                nextFailure = null
                throw failure
            }
            val transform = it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0)
            reservationData.update(transform)
        }
        sut = createSut(reservationRepo = createReservationRepo(reservationStore))
        return reservationStore
    }

    private fun createReservationRepo(
        reservationStore: PrivatePaykitReservationStore,
    ) = PrivatePaykitAddressReservationRepo(
        ioDispatcher = testDispatcher,
        reservationStore = reservationStore,
        settingsStore = settingsStore,
        coreService = coreService,
        lightningRepo = lightningRepo,
        cacheStore = cacheStore,
        keychain = keychain,
        backupRepo = { sut },
    )
}
